package xyz.mlxkj.cradwallet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.mlxkj.cradwallet.data.entity.*
import xyz.mlxkj.cradwallet.data.statement.*
import java.math.BigDecimal

/**
 * 截图记录 → 本地卡片 / 账户头寸 / 理财的匹配。
 *
 * 5.0 起**卡号在卡面上**（`Card` 实体没有卡号字段），所以匹配器必须同时拿到
 * `cards`（卡种、本位币、当前账户）与 `faces`（卡号、卡名）。`faces` 是必需参数，
 * 不给默认值——漏传的表现是「识别到 N 条、0 条可更新」这种看起来像识别失败的假故障
 * （2026-10-05 用户截图实测）。
 *
 * 本文件前身是 `BalanceImportMatcherTest`。旧的 `BalanceImportMatcher` 只处理储蓄卡余额，
 * 且对「前缀对不上」会退回只看后四位；新匹配器把三类入口（储蓄卡余额、信用卡欠款、
 * 理财）合成一个，并**刻意取消**那条降级（尾号相同前缀不同 = 另一张卡，不能认）。
 * 旧文件里仍然成立的判据整体迁到这里，方向相反的那条改成 `assertNoTarget`。
 */
class FinancialImportMatcherTest {
    /** 逻辑卡 + 它的卡面。 */
    private data class TestCard(val card: Card, val face: CardFace)

    private fun card(
        id: Long,
        number: String,
        type: CardType = CardType.DEBIT,
        name: String = "测试卡",
        institution: String = "中国工商银行",
        baseCurrency: String = "CNY",
        accountId: Long? = 1000L + id,
    ): TestCard = TestCard(
        Card(
            id = id,
            institution = institution,
            cardType = type,
            baseCurrency = baseCurrency,
            accountId = accountId,
        ),
        CardFace(
            cardId = id,
            cardNumber = number,
            cardName = name,
            cardOrganization = CardOrganization.UNIONPAY,
        )
    )

    private fun faces(cards: List<TestCard>) = cards.map { it.face }

    /**
     * 主单位金额 → 最小货币单位。
     *
     * 金额从 CardWallet 起一律是最小单位的整数。这里刻意**不复用**生产代码的
     * `Amount.fromMajor`——测试要能独立发现换算走偏，镜像实现的断言证明不了什么。
     */
    private fun yuan(v: String): Long {
        val parts = v.split(".")
        require(parts.size == 2 && parts[1].length == 2) { "只支持两位小数：$v" }
        return parts[0].toLong() * 100 + parts[1].toLong()
    }

    /** 这张卡**自己账户**上的头寸。 */
    private fun position(
        cardId: Long,
        type: String = AccountPosition.TYPE_DEPOSIT,
        currency: String = "CNY",
        amount: Long? = null,
        confirmed: Boolean = true,
    ) = AccountPosition(
        accountId = 1000L + cardId,
        positionType = type,
        currency = currency,
        amountMinor = amount,
        confirmed = confirmed,
        updatedAt = 1L,
    )

    private fun debitEntry(
        prefix: String = "6212",
        suffix: String = "0487",
        amount: String = "386.31",
        bankLabel: String = "工商银行",
        currency: String = "CNY",
    ) = FinancialScreenshotEntry(
        ScreenshotEntryKind.DEBIT_BALANCE, ScreenshotSource.UNIONPAY,
        bankLabel, prefix, suffix, BigDecimal(amount), currency,
    )

    private fun match(
        entries: List<FinancialScreenshotEntry>,
        cards: List<TestCard>,
        accounts: List<AccountPosition> = emptyList(),
        investments: List<Investment> = emptyList(),
        banks: List<Bank> = emptyList(),
    ) = matchFinancialEntries(entries, cards.map { it.card }, accounts, investments, banks, faces(cards))

    // ------------------------------------------------------------ 储蓄卡余额

    @Test fun `借记卡余额按前缀与后四位匹配并落到该卡账户的存款头寸`() {
        val cards = listOf(card(1, "6212250909000710487"))
        val rows = match(listOf(debitEntry()), cards)
        assertEquals(1, rows.size)
        assertEquals(1L, rows.single().card?.id)
        assertEquals(AccountPosition.TYPE_DEPOSIT, rows.single().account?.positionType)
        assertEquals("CNY", rows.single().account?.currency)
        assertEquals(FinancialImportStatus.READY, rows.single().status)
        assertTrue("可以更新的条目应默认勾选", rows.single().willUpdate)
    }

    @Test fun `金额与库里一致时为无变化且不预选`() {
        val cards = listOf(card(1, "6212250909000710487"))
        val rows = match(listOf(debitEntry()), cards, listOf(position(1, amount = yuan("386.31"))))
        assertEquals(FinancialImportStatus.UNCHANGED, rows.single().status)
        assertTrue("没有变化就不该默认勾选", !rows.single().selected)
    }

    /** 卡片从没配置过余额时，占位头寸也要能被写进去。 */
    @Test fun `库里没有这条头寸时给出占位而不是失败`() {
        val cards = listOf(card(1, "6212250909000710487"))
        val row = match(listOf(debitEntry()), cards).single()
        assertEquals(FinancialImportStatus.READY, row.status)
        assertNull(row.account?.amountMinor)
        assertEquals("CNY", row.account?.currency)
    }

    @Test fun `卡号完全对不上时不给目标`() {
        val cards = listOf(card(1, "6212250909000710487"))
        val row = match(listOf(debitEntry(prefix = "9999", suffix = "1111")), cards).single()
        assertEquals(FinancialImportStatus.NO_TARGET, row.status)
        assertTrue(row.card == null)
        assertTrue(!row.willUpdate)
    }

    /** 卡号对上了，但库里多的是一位数——不能因为「包含」就认。 */
    @Test fun `后四位必须逐位相等`() {
        val cards = listOf(card(1, "6212250909000710487"))
        val row = match(listOf(debitEntry(suffix = "0488")), cards).single()
        assertEquals(FinancialImportStatus.NO_TARGET, row.status)
    }

    /**
     * 尾号相同、**前缀不同** = 另一张卡，绝不能认。
     *
     * 旧 `BalanceImportMatcher` 在这里会退回「只看后四位」并匹配成功——那正是
     * 「尾号一样、发卡行不同」时把 A 卡的余额写进 B 卡的入口。新匹配器取消了这条
     * 降级，本用例把方向反过来钉死。
     */
    @Test fun `前缀冲突时不退回只看后四位`() {
        val cards = listOf(card(1, "6222250909000710487"))
        val row = match(listOf(debitEntry(prefix = "6212")), cards).single()
        assertEquals(FinancialImportStatus.NO_TARGET, row.status)
        assertTrue(!row.willUpdate)
    }

    /** 截图没给够前缀位数时才允许只看后四位，且必须唯一命中。 */
    @Test fun `前缀为空时按后四位唯一命中`() {
        val cards = listOf(card(1, "6222250909000710487"))
        val row = match(listOf(debitEntry(prefix = "")), cards).single()
        assertEquals(1L, row.card?.id)
        assertEquals(FinancialImportStatus.READY, row.status)
    }

    /** 截图是储蓄卡余额；只对上信用卡时不能自动写，否则会把欠款当存款。 */
    @Test fun `只对上信用卡时类型不符`() {
        val cards = listOf(card(1, "6212250909000710487", type = CardType.CREDIT))
        val row = match(listOf(debitEntry()), cards).single()
        assertEquals(FinancialImportStatus.WRONG_CARD_TYPE, row.status)
        assertTrue(!row.willUpdate)
    }

    /** 两张卡尾号与前缀都一样时**不猜**，交给用户自己核对。 */
    @Test fun `多张同号卡时标记为候选冲突`() {
        val cards = listOf(
            card(1, "6212250909000710487", name = "卡A"),
            card(2, "6212250909000710487", name = "卡B"),
        )
        val row = match(listOf(debitEntry()), cards).single()
        assertEquals(FinancialImportStatus.AMBIGUOUS, row.status)
        assertTrue(!row.willUpdate)
    }

    /** 匹配到的头寸必须是**库里那一条**：写库时的乐观并发校验要靠它做等值比较。 */
    @Test fun `原样透出库里那条头寸`() {
        val cards = listOf(card(1, "6212250909000710487"))
        val stored = position(1, amount = yuan("100.00"))
        val row = match(listOf(debitEntry()), cards, listOf(stored)).single()
        assertEquals(stored, row.account)
        assertEquals(yuan("100.00"), row.account?.amountMinor!!)
    }

    /** 只改本位币账户：同一张卡的外币子账户不该被这次导入碰到。 */
    @Test fun `外币子头寸不参与储蓄卡余额匹配`() {
        val cards = listOf(card(1, "6212250909000710487"))
        val usd = position(1, currency = "USD", amount = yuan("300.00"))
        val row = match(listOf(debitEntry()), cards, listOf(usd)).single()
        assertEquals("CNY", row.account?.currency)
        assertNull(row.account?.amountMinor)
    }

    /** 卡还在库里但没有账户时，仍要给出占位目标（写库方负责补建账户）。 */
    @Test fun `卡没有结算账户时给出占位目标`() {
        val cards = listOf(card(1, "6212250909000710487", accountId = null))
        val row = match(listOf(debitEntry()), cards).single()
        assertEquals(FinancialImportStatus.READY, row.status)
        assertNull(row.account?.amountMinor)
    }

    // ------------------------------------------------------------ 信用卡欠款

    @Test fun `信用卡欠款只认信用卡且金额正存`() {
        val entry = FinancialScreenshotEntry(
            ScreenshotEntryKind.CREDIT_DEBT, ScreenshotSource.ICBC,
            "中国工商银行", "5381", "2807", BigDecimal("1172.40"),
        )
        val cards = listOf(
            card(1, "5381000000002807", CardType.CREDIT),
            card(2, "5381000000002807", CardType.DEBIT, accountId = null),
        )
        val rows = match(listOf(entry), cards)
        assertEquals(1L, rows.single().card?.id)
        assertEquals(AccountPosition.TYPE_DEBT, rows.single().account?.positionType)
        assertTrue(rows.single().willUpdate)
    }

    // ------------------------------------------------------------ 同一目标的去重与冲突

    /**
     * 同一张卡出现两条记录、金额相同 → 只写一次。
     *
     * 同一次 OCR 把一行切成两行、或同一张卡有两个卡面时就会这样；逐条写入会把同一笔钱
     * 写进同一个头寸两遍。
     */
    @Test fun `同一目标的重复记录只保留一条`() {
        val cards = listOf(card(1, "6212250909000710487"))
        val rows = match(listOf(debitEntry(), debitEntry()), cards)
        assertEquals(1, rows.size)
        assertEquals(FinancialImportStatus.READY, rows.single().status)
    }

    /** 同一目标、金额互相矛盾 → **不猜**，全部标成冲突且不可勾选。 */
    @Test fun `同一目标金额冲突时全部不可勾选`() {
        val cards = listOf(card(1, "6212250909000710487"))
        val rows = match(
            listOf(debitEntry(amount = "386.31"), debitEntry(amount = "400.00")),
            cards,
        )
        assertEquals(2, rows.size)
        assertTrue(rows.all { it.status == FinancialImportStatus.CONFLICT })
        assertTrue(rows.none { it.willUpdate })
    }

    /** 金额比较走十进制规范化：`386.310` 与 `386.31` 是同一笔，不该报冲突。 */
    @Test fun `同一目标等值金额的写法差异不算冲突`() {
        val cards = listOf(card(1, "6212250909000710487"))
        val rows = match(
            listOf(debitEntry(amount = "386.31"), debitEntry(amount = "386.310")),
            cards,
        )
        assertEquals(1, rows.size)
    }

    // ------------------------------------------------------------ 理财

    @Test fun `理财按产品名精确命中已有记录`() {
        val entry = FinancialScreenshotEntry(
            ScreenshotEntryKind.INVESTMENT, ScreenshotSource.CMB,
            "招商银行", amount = BigDecimal("7703.21"), productName = "兴银理财56号B",
        )
        val existing = Investment(8, "CMB", "招商银行", 700_000L, "CNY", "兴银理财56号B")
        val matched = match(listOf(entry), emptyList(), investments = listOf(existing)).single()
        assertEquals(8L, matched.investment?.id)
        assertEquals(FinancialImportStatus.READY, matched.status)

        val created = match(
            listOf(entry.copy(productName = "朝朝宝")), emptyList(),
            banks = listOf(Bank("CMB", "招商银行")),
        ).single()
        assertEquals(0L, created.investment?.id)
        assertEquals("CMB", created.investment?.bankCode)
    }

    @Test fun `繁体产品名命中简体记录`() {
        val entry = FinancialScreenshotEntry(
            ScreenshotEntryKind.INVESTMENT, ScreenshotSource.CMB,
            "招商銀行", amount = BigDecimal("7703.21"), productName = "興銀理財興銀添利天天利56號B",
        )
        val existing = Investment(9, "CMB", "招商银行", 700_000L, "CNY", "兴银理财兴银添利天天利56号B")
        val row = match(listOf(entry), emptyList(), investments = listOf(existing)).single()
        assertEquals(9L, row.investment?.id)
        assertEquals(FinancialImportStatus.READY, row.status)
    }

    /**
     * 需求点名的例子：`興銀理財穩利…56號B` 必须与 `兴银理财稳利…56号B` 命中同一条。
     *
     * 这条曾经是**不成立**的——归一表里有 `'券' -> '券'` 这种无意义自映射，
     * 却漏了「穩」，于是「穩利」还原不成「稳利」，整个繁体名匹配不上。
     * 该用例把它锁死，PC 侧有对称的一条。
     */
    @Test fun `需求点名的繁体名命中简体记录`() {
        val entry = FinancialScreenshotEntry(
            ScreenshotEntryKind.INVESTMENT, ScreenshotSource.CMB,
            "招商銀行", amount = BigDecimal("8888.00"), productName = "興銀理財穩利…56號B",
        )
        val existing = Investment(11, "CMB", "招商银行", 100_000L, "CNY", "兴银理财稳利…56号B")
        val row = match(listOf(entry), emptyList(), investments = listOf(existing)).single()
        assertEquals("繁体名必须命中简体记录", 11L, row.investment?.id)
        assertEquals(FinancialImportStatus.READY, row.status)
    }

    /** 理财条目不参与「按账户头寸去重」——它落到的是条款表，不是头寸。 */
    @Test fun `理财不参与按账户去重`() {
        val entry = FinancialScreenshotEntry(
            ScreenshotEntryKind.INVESTMENT, ScreenshotSource.CMB,
            "招商银行", amount = BigDecimal("100.00"), productName = "朝朝宝",
        )
        val rows = match(
            listOf(entry, entry), emptyList(),
            banks = listOf(Bank("CMB", "招商银行")),
        )
        assertEquals(2, rows.size)
    }

    // ------------------------------------------------------------ 银行名归一

    private val banks = listOf(
        Bank("BOC", "中国银行"),
        Bank("ICBC", "中国工商银行"),
        Bank("CMB", "招商银行"),
    )

    @Test fun `圈号与繁体字形噪声被归一成标准机构名`() {
        assertEquals("中国银行", resolveBankLabel("⑤中国銀行", banks))
        assertEquals("招商银行", resolveBankLabel("公招商銀銀行", banks))
        assertEquals("中国工商银行", resolveBankLabel("中国工商银行", banks))
    }

    /**
     * 匹配成功的行展示**库里那张卡的机构名**，OCR 出来的银行名只作兜底。
     *
     * 「国工商銀銀行」丢了一个「中」，任何有限的字形规则都还原不出「中国工商银行」——
     * 它本来也不该靠猜：这张卡是靠**卡号**认出来的，机构名直接从库里取。
     */
    @Test fun `匹配成功的行用标准机构名覆盖乱码银行名`() {
        val cards = listOf(card(1, "6212250909000710487"))
        val row = match(listOf(debitEntry(bankLabel = "国工商銀銀行")), cards, banks = banks).single()
        assertEquals("中国工商银行", row.bankDisplay)
    }

    /** 没匹配上时保留（有限归一化后的）原文，比编一个银行名更诚实。 */
    @Test fun `未匹配的行保留原文银行名`() {
        val cards = listOf(card(1, "6212250909000710487"))
        val row = match(
            listOf(debitEntry(bankLabel = "国工商銀銀行", prefix = "9999", suffix = "1111")),
            cards, banks = banks,
        ).single()
        assertEquals(FinancialImportStatus.NO_TARGET, row.status)
        assertEquals("国工商銀銀行", row.bankDisplay)
    }
}
