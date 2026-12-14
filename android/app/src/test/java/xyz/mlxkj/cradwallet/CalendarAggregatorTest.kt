package xyz.mlxkj.cradwallet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.mlxkj.cradwallet.data.entity.FinancialAccount

import xyz.mlxkj.cradwallet.data.entity.Card
import xyz.mlxkj.cradwallet.data.entity.CardOrganization
import xyz.mlxkj.cradwallet.data.entity.CardType
import xyz.mlxkj.cradwallet.data.entity.CreditCardStatement
import xyz.mlxkj.cradwallet.data.entity.FinancialEvent
import xyz.mlxkj.cradwallet.data.entity.Investment
import xyz.mlxkj.cradwallet.data.entity.Loan
import xyz.mlxkj.cradwallet.data.planning.CalendarEntry
import xyz.mlxkj.cradwallet.data.planning.CalendarInput
import xyz.mlxkj.cradwallet.data.planning.CalendarKind
import xyz.mlxkj.cradwallet.data.planning.PlanningTarget
import xyz.mlxkj.cradwallet.data.planning.buildCalendar
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * 财务日历的聚合规则（2.7）。
 *
 * 与待办一样，[buildCalendar] 注入「今天」并显式接收区间，因此每个用例都能用固定日期
 * 精确断言「哪一天、出现了哪一条」。重点覆盖：
 * - 账单日是**周期性**的（来自卡片资料），还款日只能来自真实账单；
 * - 已还清的账单仍然留在日历上，只是标为完成；
 * - 已注销卡片不再产生新事项，但历史账单照常显示；
 * - 区间外的条目一律不出现。
 */
class CalendarAggregatorTest {

    private val format = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { isLenient = false }
    private fun day(value: String): Long = format.parse(value)!!.time

    private fun text(millis: Long): String = format.format(java.util.Date(millis))

    /** 本月视图：2026-09-01 00:00 → 2026-10-01 00:00。 */
    private val from = startOfDay(day("2026-09-01"))
    private val to = startOfDay(day("2026-10-01"))

    private fun startOfDay(millis: Long): Long = Calendar.getInstance().apply {
        timeInMillis = millis
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    private fun card(
        id: Long = 1L,
        institution: String = "招商银行",
        cardName: String = "经典白金卡",
        tail: String = "5678",
        billingDay: Int? = 5,
        repaymentDay: Int? = 25,
        type: CardType = CardType.CREDIT,
        lifecycle: String = Card.LIFECYCLE_ACTIVE,
    ) = Card(
        id = id,
        institution = institution,
        cardType = type,
        lifecycleStatus = lifecycle,
    ).also {
        it.account = FinancialAccount(billingDay = billingDay, repaymentDay = repaymentDay, name = "测试账户")
    }

    /** 元 → 分，让下面的金额写成人能读的样子。 */
    private fun yuan(v: Long): Long = v * 100

    private fun statement(
        id: Long = 1L,
        cardId: Long = 1L,
        amount: Long = yuan(1000),
        paidAmount: Long = 0L,
        dueDate: Long = day("2026-09-25"),
        currency: String = "CNY",
        /** 显式指定状态，用于构造「状态与已还金额不一致」的脏数据；默认按金额推导。 */
        status: String? = null,
    ) = CreditCardStatement(
        id = id,
        cardId = cardId,
        accountId = 1000L + cardId,
        cardNameSnapshot = "经典白金卡",
        institutionSnapshot = "招商银行",
        cardTailSnapshot = "5678",
        billingMonth = "2026-09",
        statementDate = day("2026-09-05"),
        currency = currency,
        amountMinor = amount,
        dueDate = dueDate,
        paidAmountMinor = paidAmount,
        status = status
            ?: if (paidAmount >= amount) CreditCardStatement.STATUS_PAID else CreditCardStatement.STATUS_UNPAID,
    )

    private fun loan(
        id: Long = 1L,
        dueDate: Long? = day("2026-09-15"),
        settled: Boolean = false,
    ) = Loan(
        id = id, bankCode = "ICBC", bankName = "工商银行", originalPrincipalMinor = yuan(500_000),
        currency = "CNY", purpose = "房贷", dueDate = dueDate, notes = "", settled = settled,
    )

    private fun investment(
        id: Long = 1L,
        maturityDate: Long? = day("2026-09-20"),
        settled: Boolean = false,
    ) = Investment(
        id = id, bankCode = "", bankName = "某理财", costMinor = yuan(100_000),
        currency = "CNY", notes = "", maturityDate = maturityDate, settled = settled,
    )

    private fun event(
        id: Long = 1L,
        title: String = "交车位租金",
        eventDate: Long = day("2026-09-08"),
        amount: Long? = yuan(3000),
        completed: Boolean = false,
    ) = FinancialEvent(id = id, title = title, eventDate = eventDate, amountMinor = amount, completed = completed)

    private fun input(
        cards: List<Card> = listOf(card()),
        statements: List<CreditCardStatement> = emptyList(),
        loans: List<Loan> = emptyList(),
        investments: List<Investment> = emptyList(),
        events: List<FinancialEvent> = emptyList(),
        fxHints: List<CalendarEntry> = emptyList(),
    ) = CalendarInput(
        todayMillis = day("2026-09-10"),
        cards = cards,
        statements = statements,
        loans = loans,
        investments = investments,
        events = events,
        fxHints = fxHints,
    )

    private fun List<CalendarEntry>.of(kind: CalendarKind) = filter { it.kind == kind }

    // ─── 账单日 ───

    @Test
    fun `账单日按卡片资料逐月展开`() {
        val entries = buildCalendar(input(), from, to).of(CalendarKind.STATEMENT_DAY)
        assertEquals(1, entries.size)
        assertEquals("2026-09-05", text(entries.single().dateMillis))
        assertEquals("招商银行 账单日", entries.single().title)
        assertEquals(PlanningTarget.Card(1L), entries.single().target)
    }

    @Test
    fun `账单日落在区间外就不出现`() {
        // 账单日 20 号，但只看 9 月 1 日到 9 月 10 日。
        val entries = buildCalendar(input(cards = listOf(card(billingDay = 20))), from, startOfDay(day("2026-09-10")))
        assertTrue(entries.none { it.kind == CalendarKind.STATEMENT_DAY })
    }

    @Test
    fun `没有账单日的卡片不产生账单日条目`() {
        val entries = buildCalendar(input(cards = listOf(card(billingDay = null))), from, to)
        assertTrue(entries.none { it.kind == CalendarKind.STATEMENT_DAY })
    }

    @Test
    fun `已注销卡片不再产生账单日`() {
        val entries = buildCalendar(input(cards = listOf(card(lifecycle = Card.LIFECYCLE_CLOSED))), from, to)
        assertTrue(entries.none { it.kind == CalendarKind.STATEMENT_DAY })
    }

    // ─── 还款日 ───

    @Test
    fun `还款日带待还金额`() {
        val entries = buildCalendar(input(statements = listOf(statement(amount = yuan(1000), paidAmount = yuan(400)))), from, to)
        val due = entries.single { it.kind == CalendarKind.REPAYMENT_DUE }
        assertEquals("2026-09-25", text(due.dateMillis))
        assertEquals(yuan(1000), due.amountMinor!!)
        assertEquals("CNY", due.currency)
        assertTrue("应显示剩余 600", due.subtitle.contains("600"))
    }

    @Test
    fun `已还清的账单标记为完成并留在日历上`() {
        val entries = buildCalendar(input(statements = listOf(statement(amount = yuan(1000), paidAmount = yuan(1000)))), from, to)
        val due = entries.single { it.kind == CalendarKind.REPAYMENT_DUE }
        assertTrue(due.completed)
        assertEquals("招商银行 已还清", due.title)
    }

    @Test
    fun `状态写着未还清但只要已还金额覆盖账单就算完成`() {
        // 旧数据或编辑金额后可能留下 status 与金额不一致的记录，
        // 判定以金额为准，否则日历会把一张已经不欠钱的账单继续当成待还。
        val stale = statement(
            amount = yuan(1000),
            paidAmount = yuan(1000),
            status = CreditCardStatement.STATUS_UNPAID,
        )
        val due = buildCalendar(input(statements = listOf(stale)), from, to)
            .single { it.kind == CalendarKind.REPAYMENT_DUE }
        assertTrue(due.completed)
        assertTrue("完成态不应再写待还金额", !due.subtitle.contains("待还"))
    }

    @Test
    fun `缺少还款日的账单不进入日历`() {
        val entries = buildCalendar(input(statements = listOf(statement(dueDate = 0L))), from, to)
        assertTrue(entries.none { it.kind == CalendarKind.REPAYMENT_DUE })
    }

    @Test
    fun `区间内的逾期账单仍然显示`() {
        val entries = buildCalendar(input(statements = listOf(statement(dueDate = day("2026-09-01")))), from, to)
        assertTrue(entries.any { it.kind == CalendarKind.REPAYMENT_DUE })
    }

    @Test
    fun `超过三十天的历史账单不再进入日历`() {
        val entries = buildCalendar(input(statements = listOf(statement(dueDate = day("2026-07-01")))), from, to)
        assertTrue(entries.none { it.kind == CalendarKind.REPAYMENT_DUE })
    }

    @Test
    fun `已注销卡片的历史账单照常显示`() {
        val entries = buildCalendar(
            input(cards = listOf(card(lifecycle = Card.LIFECYCLE_CLOSED)), statements = listOf(statement())),
            from, to
        )
        assertTrue(entries.any { it.kind == CalendarKind.REPAYMENT_DUE })
    }

    // ─── 贷款与投资 ───

    @Test
    fun `贷款到期日进入日历`() {
        val entries = buildCalendar(input(loans = listOf(loan())), from, to)
        val due = entries.single { it.kind == CalendarKind.LOAN_DUE }
        assertEquals("2026-09-15", text(due.dateMillis))
        assertEquals(PlanningTarget.Loan(1L), due.target)
    }

    @Test
    fun `已结清贷款不进入日历`() {
        val entries = buildCalendar(input(loans = listOf(loan(settled = true))), from, to)
        assertTrue(entries.none { it.kind == CalendarKind.LOAN_DUE })
    }

    @Test
    fun `投资到期日进入日历`() {
        val entries = buildCalendar(input(investments = listOf(investment())), from, to)
        val due = entries.single { it.kind == CalendarKind.INVESTMENT_MATURITY }
        assertEquals("2026-09-20", text(due.dateMillis))
        assertEquals(PlanningTarget.Investment(1L), due.target)
    }

    @Test
    fun `已赎回投资不进入日历`() {
        val entries = buildCalendar(input(investments = listOf(investment(settled = true))), from, to)
        assertTrue(entries.none { it.kind == CalendarKind.INVESTMENT_MATURITY })
    }

    // ─── 自定义事项 ───

    @Test
    fun `自定义事项进入日历且可标记完成`() {
        val entries = buildCalendar(
            input(events = listOf(event(), event(id = 2L, title = "交物业费", completed = true))),
            from, to
        )
        val custom = entries.of(CalendarKind.CUSTOM)
        assertEquals(2, custom.size)
        assertTrue(custom.first { it.title == "交物业费" }.completed)
        assertTrue(custom.none { it.title == "交物业费" && !it.completed })
    }

    @Test
    fun `自定义事项超出区间则不显示`() {
        val entries = buildCalendar(input(events = listOf(event(eventDate = day("2026-11-01")))), from, to)
        assertTrue(entries.none { it.kind == CalendarKind.CUSTOM })
    }

    // ─── 汇率提醒 ───

    @Test
    fun `汇率提醒只在区间内保留`() {
        val inside = CalendarEntry("fx-1", day("2026-09-12"), CalendarKind.FX_HINT, "1 USD 处于近 7 日最低", "", target = PlanningTarget.FxSettings)
        val outside = CalendarEntry("fx-2", day("2026-10-20"), CalendarKind.FX_HINT, "过期提醒", "", target = PlanningTarget.FxSettings)
        val entries = buildCalendar(input(fxHints = listOf(inside, outside)), from, to)
        assertEquals(listOf("fx-1"), entries.of(CalendarKind.FX_HINT).map { it.id })
    }

    // ─── 排序与整体 ───

    @Test
    fun `全部条目按日期升序`() {
        val entries = buildCalendar(
            input(
                statements = listOf(statement()),
                loans = listOf(loan()),
                investments = listOf(investment()),
                events = listOf(event()),
            ),
            from, to
        )
        val dates = entries.map { it.dateMillis }
        assertEquals(dates.sorted(), dates)
        assertEquals("2026-09-05", text(dates.first()))
        assertEquals("2026-09-25", text(dates.last()))
    }

    @Test
    fun `同一天有条目时结果稳定不抖动`() {
        val first = buildCalendar(input(statements = listOf(statement(), statement(id = 2L))), from, to).map { it.id }
        val second = buildCalendar(input(statements = listOf(statement(), statement(id = 2L))), from, to).map { it.id }
        assertEquals(first, second)
    }

    @Test
    fun `完全没有数据时区间内没有任何条目`() {
        val entries = buildCalendar(input(cards = emptyList()), from, to)
        assertTrue(entries.isEmpty())
    }
}
