package xyz.mlxkj.cradwallet.data.creditaccount

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.mlxkj.cradwallet.data.creditaccount.UnifiedAccountPlanner.CONFLICT_ALL_UNKNOWN
import xyz.mlxkj.cradwallet.data.creditaccount.UnifiedAccountPlanner.CONFLICT_DATE_MISMATCH
import xyz.mlxkj.cradwallet.data.creditaccount.UnifiedAccountPlanner.CONFLICT_PAID_EXCEEDS
import xyz.mlxkj.cradwallet.data.creditaccount.UnifiedAccountPlanner.CONFLICT_PARTIAL_UNKNOWN
import xyz.mlxkj.cradwallet.data.creditaccount.UnifiedAccountPlanner.RULE_SHARED_ACCOUNT
import xyz.mlxkj.cradwallet.data.creditaccount.UnifiedAccountPlanner.RULE_STANDALONE
import xyz.mlxkj.cradwallet.data.creditaccount.UnifiedAccountPlanner.planBillingDates
import xyz.mlxkj.cradwallet.data.creditaccount.UnifiedAccountPlanner.planCreditLimits
import xyz.mlxkj.cradwallet.data.creditaccount.UnifiedAccountPlanner.planCurrentDebts
import xyz.mlxkj.cradwallet.data.creditaccount.UnifiedAccountPlanner.planPaymentMoves
import xyz.mlxkj.cradwallet.data.creditaccount.UnifiedAccountPlanner.planStatementMerge
import xyz.mlxkj.cradwallet.data.entity.AccountPosition
import xyz.mlxkj.cradwallet.data.entity.FinancialAccount
import xyz.mlxkj.cradwallet.data.entity.BankCreditLimit
import xyz.mlxkj.cradwallet.data.entity.Card
import xyz.mlxkj.cradwallet.data.entity.CardOrganization
import xyz.mlxkj.cradwallet.data.entity.CardType
import xyz.mlxkj.cradwallet.data.entity.CreditCardStatement
import xyz.mlxkj.cradwallet.data.entity.StatementPayment

/**
 * 统一账户核算内核的测试。
 *
 * 这里的每一条都对应需求里点名的验收点，尤其是那条最容易做错的：
 * **共用账户的那笔钱只算一次，其余一切确定金额求和。**
 *
 * CardWallet 起金额一律是**最小货币单位**的整数（人民币「分」），
 * 所以断言不再带浮点容差——`assertEquals(620_000L, ...)` 就是精确的。
 * 这里的 `yuan()` 只是把「元」写成人能读的样子，真正进出内核的是整数。
 */
class UnifiedAccountPlannerTest {

    /** 元 → 分（人民币 / 美元等两位小数币种）。 */
    private fun yuan(v: Long): Long = v * 100

    private fun card(
        id: Long,
        name: String = "卡$id",
        org: CardOrganization = CardOrganization.UNIONPAY,
        billingDay: Int? = null,
        repaymentDay: Int? = null,
        closed: Boolean = false,
        /** 这张卡的结算账户。默认每张卡一个自己的账户（= 迁移后的常态）。 */
        accountId: Long = 1000L + id,
    ) = Card(
        id = id,
        institution = "招商银行",
        cardType = CardType.CREDIT,
        baseCurrency = "CNY",
        accountId = accountId,
        lifecycleStatus = if (closed) Card.LIFECYCLE_CLOSED else Card.LIFECYCLE_ACTIVE,
    ).also {
        // 账单日 / 还款日属于**账户**，卡上是投影出来的。
        it.account = FinancialAccount(
            id = accountId, name = "卡$id 的账户",
            billingDay = billingDay, repaymentDay = repaymentDay
        )
    }

    /** 一张卡自己的账户上的欠款头寸。默认账户 id 与 `card()` 一致。 */
    private fun debt(cardId: Long, currency: String, amount: Long?, confirmed: Boolean = true) =
        AccountPosition(
            accountId = 1000L + cardId,
            positionType = AccountPosition.TYPE_DEBT,
            currency = currency,
            amountMinor = amount,
            confirmed = confirmed,
            updatedAt = 1L,
        )

    // ---------------------------------------------------------- 1. 当前欠款

    @Test
    fun 共用账户只算一次_独立账户求和_得到6200() {
        // 与需求原文同形状的验收：一笔 5,000（被两张卡共用）+ 独立卡 1,200 → 6,200。
        // 旧模型要靠「套卡组取最高」才能得到这个结果；账户模型里它**天然成立**：
        // 共用一个账户就是一笔钱，不需要任何合并规则。
        val sharedId = 9000L
        val cards = listOf(
            card(1, "银联卡", accountId = sharedId),
            card(2, "Visa 卡", CardOrganization.VISA, accountId = sharedId),
            card(3, "独立卡"),
        )
        val accounts = listOf(
            position(sharedId, "CNY", yuan(5_000)),
            position(1000L + 3, "CNY", yuan(1_200)),
        )

        val plan = planCurrentDebts(cards, accounts)
        val cny = plan.debts.single { it.currency == "CNY" }

        assertEquals("既不是 5,000（丢了独立卡）也不是 10,000（共用账户被算了两次）",
            yuan(6_200), cny.amount!!)
        assertTrue(cny.confirmed)
        assertEquals(2, cny.sources.size)
        val group = cny.sources.single { it.rule == RULE_SHARED_ACCOUNT }
        assertEquals("共用账户只贡献一笔", yuan(5_000), group.amount!!)
        assertEquals(listOf(1L, 2L), group.cardIds)
        val standalone = cny.sources.single { it.rule == RULE_STANDALONE }
        assertEquals(yuan(1_200), standalone.amount!!)
    }

    /** 直接按 `(账户, 类型, 币种)` 造头寸的辅助。 */
    private fun position(accountId: Long, currency: String, amount: Long?, confirmed: Boolean = true) =
        AccountPosition(
            accountId = accountId,
            positionType = AccountPosition.TYPE_DEBT,
            currency = currency,
            amountMinor = amount,
            confirmed = confirmed,
            updatedAt = 1L,
        )

    @Test
    fun 全部未确认时保持待配置而不是零() {
        val cards = listOf(card(1), card(2))
        val accounts = listOf(debt(1, "CNY", null, confirmed = false), debt(2, "CNY", null, confirmed = false))

        val plan = planCurrentDebts(cards, accounts)
        val cny = plan.debts.single()

        assertNull("未知金额绝不能落成 0", cny.amount)
        assertFalse(cny.confirmed)
        assertTrue(plan.conflicts.any { it.code == CONFLICT_ALL_UNKNOWN })
    }

    @Test
    fun 部分未确认时只对确定值求和并留冲突() {
        val cards = listOf(card(1), card(2))
        val accounts = listOf(debt(1, "CNY", yuan(3_000)), debt(2, "CNY", null, confirmed = false))

        val plan = planCurrentDebts(cards, accounts)
        val cny = plan.debts.single()

        assertEquals(yuan(3_000), cny.amount!!)
        assertTrue(plan.conflicts.any { it.code == CONFLICT_PARTIAL_UNKNOWN })
    }

    @Test
    fun 多币种互不干扰() {
        val cards = listOf(card(1))
        val accounts = listOf(debt(1, "CNY", yuan(1_000)), debt(1, "USD", yuan(200)))

        val plan = planCurrentDebts(cards, accounts)

        assertEquals(2, plan.debts.size)
        assertEquals("不同币种永远不直接相加", yuan(1_000), plan.debts.single { it.currency == "CNY" }.amount!!)
        assertEquals(yuan(200), plan.debts.single { it.currency == "USD" }.amount!!)
    }

    @Test
    fun 注销卡的欠款仍计入并在来源上标注() {
        val cards = listOf(card(1), card(2, closed = true))
        val accounts = listOf(debt(1, "CNY", yuan(1_000)), debt(2, "CNY", yuan(500)))

        val plan = planCurrentDebts(cards, accounts)

        assertEquals("注销卡的钱不能凭空消失", yuan(1_500), plan.debts.single().amount!!)
        assertTrue(plan.debts.single().sources.any { it.label.contains("已注销") })
    }

    @Test
    fun 借记卡不进入信用卡统一账户核算() {
        val debitCard = card(9).copy(cardType = CardType.DEBIT)
        val accounts = listOf(
            position(1000L + 9, "CNY", yuan(8_888)).copy(positionType = AccountPosition.TYPE_DEPOSIT),
            debt(1, "CNY", yuan(1_000)),
        )

        val plan = planCurrentDebts(listOf(card(1), debitCard), accounts)

        assertEquals(yuan(1_000), plan.debts.single().amount!!)
    }

    // ---------------------------------------------------------- 2. 历史账单

    private fun statement(
        id: Long,
        cardId: Long,
        month: String = "2026-09",
        currency: String = "CNY",
        amount: Long,
        paid: Long = 0L,
        minimum: Long? = null,
        due: Long = 100L,
    ) = CreditCardStatement(
        id = id,
        cardId = cardId,
        accountId = 1000L + cardId,
        cardNameSnapshot = "卡$cardId",
        institutionSnapshot = "招商银行",
        cardTailSnapshot = "000$cardId",
        billingMonth = month,
        statementDate = 10L,
        currency = currency,
        amountMinor = amount,
        paidAmountMinor = paid,
        minimumPaymentMinor = minimum,
        dueDate = due,
    )

    @Test
    fun 历史账单按月份币种合并时求和而不是取最高() {
        // 两张卡 9 月各欠 3,000 与 2,500：合并后必须是 5,500，取最高会丢 2,500
        val rows = listOf(statement(1, 1, amount = yuan(3_000)), statement(2, 2, amount = yuan(2_500)))

        val plan = planStatementMerge(rows)
        val merged = plan.drafts.single()

        assertEquals(yuan(5_500), merged.amount)
        assertEquals(CreditCardStatement.STATUS_UNPAID, merged.status)
        assertEquals(listOf(1L, 2L), merged.sourceStatementIds)
        assertTrue("原卡名与尾号留在历史快照里", merged.notes.contains("尾号0001"))
    }

    @Test
    fun 不同币种或不同月份不合并() {
        val rows = listOf(
            statement(1, 1, currency = "CNY", amount = yuan(100)),
            statement(2, 1, currency = "USD", amount = yuan(100)),
            statement(3, 1, month = "2026-10", currency = "CNY", amount = yuan(100)),
        )

        assertEquals(3, planStatementMerge(rows).drafts.size)
    }

    @Test
    fun 已还金额求和且不得超过账单金额_状态由剩余重新推导() {
        val rows = listOf(
            statement(1, 1, amount = yuan(1_000), paid = yuan(600)),
            statement(2, 2, amount = yuan(1_000), paid = yuan(700)),
        )

        val plan = planStatementMerge(rows)
        val merged = plan.drafts.single()

        assertEquals(yuan(2_000), merged.amount)
        assertEquals(yuan(1_300), merged.paidAmount)
        assertEquals("还有 700 未还，不能因为两张都还过就判成已结清",
            CreditCardStatement.STATUS_UNPAID, merged.status)
        assertNull(merged.paidAt)
    }

    @Test
    fun 合计已还超过账单金额时截断并留下冲突() {
        // 两张卡各记了 1,200 已还，但账单合计才 2,000：合计 2,400 超过账单本身
        val rows = listOf(
            statement(1, 1, amount = yuan(1_000), paid = yuan(1_200)),
            statement(2, 2, amount = yuan(1_000), paid = yuan(1_200)),
        )

        val plan = planStatementMerge(rows)
        val merged = plan.drafts.single()

        assertEquals("已还不得超过账单金额", yuan(2_000), merged.paidAmount)
        assertEquals("截断后剩余为 0，状态由剩余推导", CreditCardStatement.STATUS_PAID, merged.status)
        assertTrue(plan.conflicts.any { it.code == CONFLICT_PAID_EXCEEDS })
    }

    @Test
    fun 还款日与账单日取最早以便不漏提醒() {
        val rows = listOf(
            statement(1, 1, amount = yuan(100), due = 300L),
            statement(2, 2, amount = yuan(100), due = 200L),
        )
        assertEquals(200L, planStatementMerge(rows).drafts.single().dueDate)
    }

    // ---------------------------------------------------------- 3. 还款流水

    @Test
    fun 还款流水全部迁移且保持时间与冲正语义() {
        val rows = listOf(statement(1, 1, amount = yuan(1_000)), statement(2, 2, amount = yuan(1_000)))
        val payments = mapOf(
            1L to listOf(
                StatementPayment(id = 1, statementId = 1, amountMinor = yuan(500), currency = "CNY",
                    paidAt = 20L, adjustedDebt = true, adjustedAmountMinor = yuan(500), notes = "第一次"),
                // 冲正是一条负额流水，绝不能被当成重复记录去掉
                StatementPayment(id = 2, statementId = 1, amountMinor = -yuan(500), currency = "CNY",
                    paidAt = 30L, adjustedDebt = true, adjustedAmountMinor = -yuan(500), notes = "撤销"),
            ),
            2L to listOf(
                StatementPayment(id = 3, statementId = 2, amountMinor = yuan(300), currency = "CNY",
                    paidAt = 10L, adjustedDebt = true, adjustedAmountMinor = yuan(300), notes = ""),
            ),
        )

        val moves = planPaymentMoves(rows, payments)

        assertEquals("一条流水都不能丢", 3, moves.size)
        assertEquals(listOf(3L, 1L, 2L), moves.map { it.payment.id })
        assertTrue(moves.all { it.targetKey == "2026-09|CNY" })
        assertTrue(moves.any { it.payment.amountMinor < 0 && it.payment.notes == "撤销" })
    }

    // ---------------------------------------------------------- 5. 额度与日期

    @Test
    fun 共享额度原值搬运不按卡数累加() {
        val limits = listOf(
            BankCreditLimit(bankCode = "CMB", bankName = "招商银行", currency = "CNY", amountMinor = yuan(50_000)),
            BankCreditLimit(bankCode = "CMB", bankName = "招商银行", currency = "USD", amountMinor = yuan(5_000)),
        )

        val planned = planCreditLimits(limits)

        assertEquals(2, planned.size)
        assertEquals("三张卡共享 5 万，迁移后仍应是 5 万", yuan(50_000), planned.first().amountMinor)
    }

    @Test
    fun 日期一致才预填_不一致必须交给用户确认() {
        val same = listOf(card(1, billingDay = 5, repaymentDay = 25), card(2, billingDay = 5, repaymentDay = 25))
        val ok = planBillingDates(same)
        assertEquals(5, ok.billingDay)
        assertEquals(25, ok.repaymentDay)
        assertTrue(ok.conflicts.isEmpty())

        val different = listOf(card(1, billingDay = 5, repaymentDay = 25), card(2, billingDay = 8, repaymentDay = 25))
        val plan = planBillingDates(different)
        assertNull("不得静默挑一张卡的账单日", plan.billingDay)
        assertEquals(25, plan.repaymentDay)
        assertTrue(plan.conflicts.any { it.code == CONFLICT_DATE_MISMATCH })
    }

    // ---------------------------------------------------------- 6. 与既有语义一致

    @Test
    fun 共用账户的那笔钱就算一笔() {
        val sharedId = 9100L
        val cards = listOf(card(1, accountId = sharedId), card(2, accountId = sharedId))
        val accounts = listOf(position(sharedId, "CNY", yuan(300)))

        val cny = planCurrentDebts(cards, accounts).debts.single()

        assertEquals(yuan(300), cny.amount!!)
        assertEquals("不能因为有两张卡就加两次", 1, cny.sources.size)
        assertEquals(RULE_SHARED_ACCOUNT, cny.sources.single().rule)
    }
}
