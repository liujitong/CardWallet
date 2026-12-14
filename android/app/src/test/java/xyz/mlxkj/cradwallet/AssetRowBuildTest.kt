package xyz.mlxkj.cradwallet

import org.junit.Assert.*
import org.junit.Test
import java.math.BigDecimal
import xyz.mlxkj.cradwallet.data.entity.AccountPosition
import xyz.mlxkj.cradwallet.data.entity.Card
import xyz.mlxkj.cradwallet.data.entity.CardFace
import xyz.mlxkj.cradwallet.data.entity.CardOrganization
import xyz.mlxkj.cradwallet.data.entity.CardType
import xyz.mlxkj.cradwallet.data.entity.FinancialAccount
import xyz.mlxkj.cradwallet.ui.asset.buildAssetRows
import xyz.mlxkj.cradwallet.ui.asset.calculateTotals
import xyz.mlxkj.cradwallet.ui.asset.groupAssetRows
import xyz.mlxkj.cradwallet.ui.asset.groupRowsByBank
import xyz.mlxkj.cradwallet.ui.wallet.buildCardAssetSummaries

/**
 * 资产行的构建规则（DB 28：**账户**驱动）。
 *
 * 这里锁死的关键不变量：
 * 1. **一个账户出一组行**，账户下的卡只提供展示信息，不再决定金额归属。
 *    几张卡共用同一个账户（统一账户）时天然只有一组、也只有一笔，
 *    不需要任何「并账」步骤——那是 6.0.0 删掉的那层间接。
 * 2. **没有卡的账户也会出现**（卡全注销、贷款、投资）。旧模型要靠
 *    `mergeUnifiedDebts` 把它补回来，漏一个分支就是「明明欠着钱，资产页当这家
 *    银行不存在」，4.0.3 与 5.0.0 各踩过一次。
 * 3. 卡名/尾号/卡组织都在**卡面**上，所以用例必须连卡面一起造出来。
 */
class AssetRowBuildTest {

    private data class TestCard(val card: Card, val face: CardFace)

    /** 元 → 分。金额从 CardWallet 起一律是最小货币单位的整数。 */
    private fun yuan(v: Long): Long = v * 100

    private val BANK = "中国工商银行"

    private fun creditCard(
        id: Long,
        name: String,
        org: CardOrganization,
        currency: String = "CNY",
        accountId: Long = 1000L + id,
        institution: String = BANK
    ): TestCard {
        val card = Card(
            id = id,
            institution = institution,
            cardType = CardType.CREDIT,
            baseCurrency = currency,
            accountId = accountId
        )
        val face = CardFace(
            cardId = id,
            cardNumber = "518700000000%04d".format(id),
            cardName = name,
            cardOrganization = org
        )
        return TestCard(card, face)
    }

    private fun facesOf(cards: List<TestCard>): Map<Long, List<CardFace>> =
        cards.associate { it.card.id to listOf(it.face) }

    /** 每张卡**自己的**账户。 */
    private fun ownAccounts(cards: List<TestCard>): List<FinancialAccount> =
        cards.map { t ->
            FinancialAccount(
                id = t.card.accountId!!,
                institutionName = t.card.institution,
                name = "${t.card.institution}信用卡账户",
                accountType = FinancialAccount.TYPE_CREDIT,
                baseCurrency = t.card.baseCurrency
            )
        }

    private fun position(
        accountId: Long,
        currency: String,
        amount: Long?,
        confirmed: Boolean = true,
        type: String = AccountPosition.TYPE_DEBT
    ) = AccountPosition(
        accountId = accountId,
        positionType = type,
        currency = currency,
        amountMinor = amount,
        confirmed = confirmed
    )

    @Test fun eachAccountGetsItsOwnRows() {
        val cards = listOf(
            creditCard(1, "银联白金", CardOrganization.UNIONPAY),
            creditCard(2, "万事达世界", CardOrganization.MASTERCARD)
        )
        val accounts = ownAccounts(cards)
        val rows = buildAssetRows(
            accounts, cards.map { it.card },
            listOf(position(accounts[0].id, "CNY", yuan(100))),
            facesOf(cards)
        )
        // 卡 2 的账户没有头寸：CREDIT 账户给一条金额未知的占位行（让用户有地方录入），
        // 而不是不予显示。
        assertEquals(2, rows.size)
        assertEquals(yuan(100), rows.first { it.fin.id == accounts[0].id }.position.amountMinor)
        val second = rows.first { it.fin.id == accounts[1].id }
        assertNull("没有头寸的账户显示为待配置，而不是零", second.position.amount)
        assertFalse(second.stored)
        assertTrue(second.primaryCurrency)
    }

    /**
     * 卡面缺失时不能崩，也不能显示成空白：卡名退回发卡机构，尾号留空。
     *
     * 这条是 5.0 拆表专门补的——迁移万一没给某张卡补上卡面，界面上不该出现 `null`。
     */
    @Test fun missingFaceFallsBackToInstitutionInsteadOfBlank() {
        val cards = listOf(creditCard(1, "银联白金", CardOrganization.UNIONPAY))
        val accounts = ownAccounts(cards)
        val rows = buildAssetRows(
            accounts, cards.map { it.card },
            listOf(position(accounts.single().id, "CNY", yuan(100))),
            emptyMap()
        )
        val row = rows.single()
        assertEquals("没有卡面时卡名退回发卡机构", BANK, row.cardName)
        assertEquals("没有卡面时尾号留空而不是 null", "", row.tailNumber)
    }

    /**
     * 多张卡共用同一个结算账户（统一账户）时，只出一组行、只算一笔钱。
     *
     * 旧模型这里要做「套卡组取最高再回填」；现在共用账户本身就是唯一的事实，
     * 成员卡从组数据里读到同一笔金额，不需要任何合并步骤。
     */
    @Test fun cardsSharingOneAccountGetASingleGroupWithOneAmount() {
        val sharedAccountId = 5000L
        val cards = listOf(
            creditCard(1, "银联白金", CardOrganization.UNIONPAY, accountId = sharedAccountId),
            creditCard(2, "万事达世界", CardOrganization.MASTERCARD, accountId = sharedAccountId)
        )
        val shared = FinancialAccount(
            id = sharedAccountId,
            institutionName = BANK,
            name = "统一账户",
            accountType = FinancialAccount.TYPE_CREDIT,
            baseCurrency = "CNY"
        )
        val rows = buildAssetRows(
            listOf(shared), cards.map { it.card },
            listOf(position(sharedAccountId, "CNY", 114_683L)),
            facesOf(cards)
        )
        assertEquals("共用账户只出行", 1, rows.size)
        val row = rows.single()
        assertEquals(listOf(1L, 2L), row.cardIds)
        assertTrue(row.shared)
        assertEquals(114_683L, row.position.amountMinor)
        assertEquals(1L, row.ownerCardId)
        assertEquals(2, row.memberLabels.size)
        assertEquals("组名用 id 最小的卡那一套卡面", "银联白金", row.cardName)

        val summaries = buildCardAssetSummaries(rows)
        assertEquals(setOf(1L, 2L), summaries.keys)
        assertTrue(summaries.values.all { it.primary.amountMinor == 114_683L })
        assertTrue(summaries.values.all { it.shared })
        assertEquals(2, summaries.getValue(2L).memberCount)
    }

    @Test fun oneAccountExposesBaseCurrencyPlusEveryForeignCurrency() {
        val cards = listOf(creditCard(1, "银联白金", CardOrganization.UNIONPAY))
        val accounts = ownAccounts(cards)
        val accId = accounts.single().id
        val rows = buildAssetRows(
            accounts, cards.map { it.card },
            listOf(
                position(accId, "CNY", 114_683L),
                position(accId, "USD", yuan(300)),
                position(accId, "JPY", 45000L)
            ),
            facesOf(cards)
        )
        assertEquals(listOf("CNY", "JPY", "USD"), rows.map { it.position.currency })
        assertEquals("本位币排在最前", "CNY", rows.first().position.currency)
        assertTrue(rows.first().primaryCurrency)
        assertFalse(rows.first().foreign)
        assertEquals(2, rows.count { it.foreign })
        assertTrue(rows.all { it.ownerCardId == 1L })
        assertTrue(rows.first { it.position.currency == "USD" }.removable)
        assertEquals(listOf("人民币", "日元", "美元"), rows.map { it.currencyLabel })

        val summaries = buildCardAssetSummaries(rows)
        assertEquals("卡包列表的主账户是本位币", "CNY", summaries.getValue(1L).currency)
        assertEquals(2, summaries.getValue(1L).foreignCount)
        assertEquals(listOf("JPY", "USD"), summaries.getValue(1L).foreignCurrencies)
    }

    /** 账户名下的卡全部注销后，这笔钱仍然要看得见——旧模型把它藏起来了。 */
    @Test fun accountWithoutAnyCardStaysVisible() {
        val orphan = FinancialAccount(
            id = 9000L,
            institutionName = "招商银行",
            name = "招商银行信用卡账户",
            accountType = FinancialAccount.TYPE_CREDIT,
            baseCurrency = "CNY"
        )
        val rows = buildAssetRows(
            listOf(orphan), emptyList(),
            listOf(position(9000L, "USD", yuan(42))),
            emptyMap()
        )
        assertEquals(1, rows.size)
        val row = rows.single()
        assertEquals(yuan(42), row.position.amountMinor)
        assertEquals("USD", row.position.currency)
        assertEquals(0L, row.ownerCardId)
        assertEquals("没有卡时展示名退回机构名", orphan.institutionName, row.cardName)
    }

    @Test fun groupAssetRowsKeepsOneGroupPerAccountWithAllCurrencies() {
        val cards = listOf(creditCard(1, "银联白金", CardOrganization.UNIONPAY))
        val accounts = ownAccounts(cards)
        val accId = accounts.single().id
        val rows = buildAssetRows(
            accounts, cards.map { it.card },
            listOf(position(accId, "USD", yuan(300)), position(accId, "CNY", 114_683L)),
            facesOf(cards)
        )
        val groups = groupAssetRows(rows)
        assertEquals(1, groups.size)
        val group = groups.single()
        assertEquals(listOf(1L), group.cardIds)
        assertEquals("CNY", group.baseCurrency)
        assertEquals("本位币始终排在最前", "CNY", group.baseRow!!.position.currency)
        assertEquals(1, group.foreignRows.size)
        assertEquals(0, group.pending)
    }

    @Test fun twoCardlessAccountsGetDistinctGroupKeys() {
        // 6.0.0-4 真机崩溃复盘（用户点「招商银行」即闪退，虚拟机 + 真实库复现）：
        //
        // 银行详情页的 LazyColumn 用 "group:${ownerCardId}" 当 item key，而
        // **无卡账户的 ownerCardId 一律是 0**。招商银行名下有多个无卡账户
        // （27→28 迁移按机构建的 CREDIT 账户、以及投资账户）→ 两个分组的 key
        // 都是 "group:0" → Compose 抛 IllegalArgumentException: Key was already
        // used → 点开即崩。工商银行恰好只有一个带头寸的无卡账户，所以幸存。
        //
        // 分组是按**账户**聚合的，key 必须建立在账户 id 上——它才全局唯一。
        val a = FinancialAccount(
            id = 1L, institutionName = "招商银行", name = "招行信用卡账户",
            accountType = FinancialAccount.TYPE_CREDIT, baseCurrency = "CNY"
        )
        val b = FinancialAccount(
            id = 3L, institutionName = "招商银行", name = "招行信用卡账户",
            accountType = FinancialAccount.TYPE_CREDIT, baseCurrency = "CNY"
        )
        val rows = buildAssetRows(
            listOf(a, b), emptyList(),
            // 金额必须非零：无卡账户只在「带非零头寸」时才出现（见
            // `cardlessAccountWithoutMoneyIsNotShown`），0 元会被过滤掉，
            // 那样就凑不出两个分组、也就测不到 key 冲突。
            listOf(position(1L, "CNY", yuan(27)), position(3L, "CNY", yuan(100))),
            emptyMap()
        )
        val groups = groupAssetRows(rows)
        assertEquals(2, groups.size)
        assertEquals(
            "崩溃条件本身：无卡账户的 ownerCardId 都是 0，不能拿它当唯一 key",
            listOf(0L, 0L), groups.map { it.ownerCardId }
        )
        assertEquals(
            "LazyColumn 的 key 必须建立在账户 id 上（全局唯一）",
            listOf(1L, 3L), groups.map { it.accountId }
        )
    }

    // ------------------------------------------------ 6.0.0-5：空壳账户不再显示

    @Test fun cardlessAccountWithoutMoneyIsNotShown() {
        // 卡片并账 / 套卡共享会把原账户腾空，而账户按设计**保留**
        // （历史账单与还款挂在它上面），于是库里会积累一批「没有任何卡」的账户。
        // 它们以前会在资产页显示成「人民币 ¥0」乃至「待配置」——用户既看不懂
        // 也无从处理（真实库复现：招商详情页 6 个这样的块）。
        //
        // 规则：无卡账户只在**带非零金额的头寸**时才出现。有余额的照旧显示，
        // 一分钱都不会被藏起来。
        val emptyShell = FinancialAccount(
            id = 1L, institutionName = "招商银行", name = "招行信用卡账户",
            accountType = FinancialAccount.TYPE_CREDIT, baseCurrency = "CNY"
        )
        val withMoney = FinancialAccount(
            id = 2L, institutionName = "招商银行", name = "招行投资账户",
            accountType = FinancialAccount.TYPE_INVESTMENT, baseCurrency = "CNY"
        )
        val rows = buildAssetRows(
            listOf(emptyShell, withMoney), emptyList(),
            listOf(
                position(1L, "CNY", 0L),   // 空壳账户上的 0 元欠款
                position(
                    2L, "CNY", 770_574L,
                    type = AccountPosition.TYPE_INVESTMENT_PRINCIPAL
                )
            ),
            emptyMap()
        )
        assertEquals("无卡 + 无非零头寸的账户不该出现", 1, rows.size)
        assertEquals("无卡但有余额的账户照常显示", 2L, rows.single().fin.id)
    }

    @Test fun cardlessAccountIsNotShownEvenWhenItCarriesDebt() {
        // 「金额未知」占位行是给**有卡**账户的录入入口（新卡还没录欠款）。
        // 无卡账户没有任何地方能让用户「配置」它，给占位行只会变成一个
        // 永远消不掉的「待配置」——真实库里工商/招商详情页各有一个。
        val cardless = FinancialAccount(
            id = 9L, institutionName = "中国工商银行", name = "工行信用卡账户",
            accountType = FinancialAccount.TYPE_CREDIT, baseCurrency = "CNY"
        )
        val rows = buildAssetRows(listOf(cardless), emptyList(), emptyList(), emptyMap())
        assertTrue("无卡、无头寸的信用卡账户整个不出现", rows.isEmpty())
    }

    @Test fun cardedAccountStillGetsPlaceholderRow() {
        // 反过来必须成立：有卡但还没录欠款 → 仍然给占位行（录入入口）。
        val cards = listOf(creditCard(1, "银联白金", CardOrganization.UNIONPAY))
        val rows = buildAssetRows(
            ownAccounts(cards), cards.map { it.card }, emptyList(), facesOf(cards)
        )
        assertEquals(1, rows.size)
        assertNull("新卡还没录欠款 → 待配置，而不是 0", rows.single().position.amount)
        assertFalse(rows.single().stored)
    }

    @Test fun portfolioTotalsMergeSameCurrencyAcrossBanks() {
        // 资产页顶部「资产概览」以前写的是 `banks.flatMap { it.totals }`——即
        // 「银行 × 币种」摊平，同一币种会按银行各占一块。真实库 8 家银行里有 5 家
        // 有人民币账户，于是用户看到的是「资产概览多了好多人民币账户」。
        //
        // 概览是**全局**视角，必须按币种合并成一条。这里锁住这个口径：
        // 两家银行各一笔人民币，合并后只应剩一条 CNY，金额是两者之和。
        val cmb = creditCard(1, "招行卡", CardOrganization.UNIONPAY, institution = "招商银行")
        val icbc = creditCard(2, "工行卡", CardOrganization.UNIONPAY, institution = "中国工商银行")
        val cards = listOf(cmb, icbc)
        val accounts = ownAccounts(cards)
        val rows = buildAssetRows(
            accounts, cards.map { it.card },
            listOf(
                position(accounts[0].id, "CNY", yuan(100), type = AccountPosition.TYPE_DEPOSIT),
                position(accounts[1].id, "CNY", yuan(250), type = AccountPosition.TYPE_DEPOSIT)
            ),
            facesOf(cards)
        )
        val totals = calculateTotals(rows.map { it.position })
        assertEquals("同一币种跨银行必须合并成一条", 1, totals.size)
        assertEquals("CNY", totals.single().currency)
        assertEquals(
            "金额是各银行之和",
            // `stripTrailingZeros()` 之后要 toPlainString()：BigDecimal("350")
            // 与 3.5E+2 的 scale 不同，直接比会假失败（项目里踩过）。
            "350", totals.single().deposits.stripTrailingZeros().toPlainString()
        )
    }

    // ------------------------------------------------ 6.0.0-6：卡片区只放卡片类账户

    @Test fun investmentAccountStaysOutOfTheCardSection() {
        // 用户截图（6.0.0-6）：招商银行详情页的「卡片」区多出一块
        // 「招商银行 / 尾号(空) / 人民币 ￥7705.74」，而同一笔钱在下面的
        // 「投资」区又出现一次——一笔钱显示两遍。
        //
        // 根因：卡片区直接画 `bank.groups`，而贷款 / 投资账户也在里面。
        // 它们**必须留在 groups 里**（头寸要参与总览合计），
        // 但卡片区只能取 `cardGroups`。
        val cards = listOf(creditCard(1, "银联白金", CardOrganization.UNIONPAY))
        val investmentId = 300000002L
        // 投资账户与卡同属一家银行（真实场景里投资账户也挂在银行下），
        // 这样 `groupRowsByBank` 只会分出一家银行，便于断言。
        val accounts = ownAccounts(cards) + listOf(
            FinancialAccount(
                id = investmentId, institutionName = BANK, name = "${BANK}投资账户",
                accountType = FinancialAccount.TYPE_INVESTMENT, baseCurrency = "CNY"
            )
        )
        val rows = buildAssetRows(
            accounts, cards.map { it.card },
            listOf(
                position(accounts[0].id, "CNY", yuan(100)),
                position(
                    investmentId, "CNY", 770_574L,
                    type = AccountPosition.TYPE_INVESTMENT_PRINCIPAL
                )
            ),
            facesOf(cards)
        )
        val bank = groupRowsByBank(rows).single()
        assertEquals("投资账户要留在 groups（总览合计要用它的头寸）", 2, bank.groups.size)
        assertEquals("卡片区只能有一个卡片类账户", 1, bank.cardGroups.size)
        assertEquals(FinancialAccount.TYPE_CREDIT, bank.cardGroups.single().kind)
        assertEquals(investmentId, bank.groups.first { !it.isCardAccount }.accountId)
    }

    @Test fun sharedAccountGroupCarriesTheAccountNameNotTheFirstCardName() {
        // 多张卡共用一个账户（统一账户 / 套卡）时，卡片块的标题必须用**账户名**：
        // 这一块代表整个账户、点开看到的也是账户下的卡片列表，显示「碰巧排第一」
        // 那张卡的名字会误导（6.0.0-6 用户反馈：「卡片应该是那个统一账户的名称」）。
        val shared = 500L
        val a = creditCard(1, "运通工程师卡", CardOrganization.UNIONPAY, accountId = shared)
        val b = creditCard(2, "花嫁卡", CardOrganization.UNIONPAY, accountId = shared)
        val rows = buildAssetRows(
            listOf(
                FinancialAccount(
                    id = shared, institutionName = "招商银行", name = "招商银行个人消费账户",
                    accountType = FinancialAccount.TYPE_CREDIT, baseCurrency = "CNY"
                )
            ),
            listOf(a.card, b.card),
            listOf(position(shared, "CNY", yuan(27))),
            facesOf(listOf(a, b))
        )
        val group = groupAssetRows(rows).single()
        assertTrue("两张卡共用一个账户 → 应标记为共享", group.shared)
        assertEquals(
            "共享账户的标题取自账户名，而不是第一张卡的卡名",
            "招商银行个人消费账户", group.accountName
        )
        assertEquals("共享账户仍是卡片类账户，要出现在卡片区", 1,
            groupRowsByBank(rows).single().cardGroups.size)
    }
}
