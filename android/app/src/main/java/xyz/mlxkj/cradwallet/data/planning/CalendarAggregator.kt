package xyz.mlxkj.cradwallet.data.planning

import xyz.mlxkj.cradwallet.data.amount.Amount
import xyz.mlxkj.cradwallet.data.entity.Card
import xyz.mlxkj.cradwallet.data.entity.CardFace
import xyz.mlxkj.cradwallet.data.entity.CardType
import xyz.mlxkj.cradwallet.data.entity.CreditCardStatement
import xyz.mlxkj.cradwallet.data.entity.FinancialEvent
import xyz.mlxkj.cradwallet.data.entity.Investment
import xyz.mlxkj.cradwallet.data.entity.Loan
import xyz.mlxkj.cradwallet.data.statement.StatementDates
import java.util.Calendar

/**
 * 财务日历（2.7）。
 *
 * 把分散在各处的「未来某个日子会发生什么」聚合成一条时间线：
 * 账单日、还款日（带待还金额）、贷款到期日、投资到期或赎回、汇率较优提醒、
 * 以及用户自定义的资金事项。
 *
 * 与 [generateTodos] 一样是**纯函数**：注入「今天」，不读系统时钟、不碰数据库，
 * 输出只依赖输入数据，因此可以用固定日期把每个分支钉死在单元测试里。
 */

/** 日历条目的类型，决定图标与配色。 */
enum class CalendarKind {
    /** 信用卡固定的出账日（周期性事件，来自卡片资料）。 */
    STATEMENT_DAY,

    /** 账单到期还款日，带本期待还金额。 */
    REPAYMENT_DUE,

    /** 贷款到期日。 */
    LOAN_DUE,

    /** 投资到期或预计赎回日。 */
    INVESTMENT_MATURITY,

    /** 汇率较优提醒：今天换汇 / 还款比区间内大多数日子都划算。 */
    FX_HINT,

    /** 用户自定义的资金事项。 */
    CUSTOM,
}

/**
 * 日历上的一条事项。
 *
 * 金额不在这里格式化：聚合层只负责「数值 + 币种」，
 * 符号、小数位这些展示规则统一留给界面（`CurrencyCatalog`）。
 */
data class CalendarEntry(
    val id: String,
    val dateMillis: Long,
    val kind: CalendarKind,
    val title: String,
    val subtitle: String,
    /** 最小货币单位；null = 未知/不适用。 */
    val amountMinor: Long? = null,
    val currency: String? = null,
    val target: PlanningTarget,
    /** 已还清的账单仍留在日历上，但显示为完成态。 */
    val completed: Boolean = false,
)

/** 日历聚合的输入。 */
data class CalendarInput(
    val todayMillis: Long,
    val cards: List<Card>,
    /**
     * 账单主体卡（见 [billingRepresentativeCards]）：统一账户的银行折叠成一张。
     *
     * 只用于「每月账单日」这类**按卡展开的循环条目**；还款日条目跟着账单走
     * （账单已归属账户），年费相关不在这里。为空时退回用 [cards]。
     */
    val billingCards: List<Card> = emptyList(),
    val statements: List<CreditCardStatement>,
    val loans: List<Loan>,
    val investments: List<Investment>,
    val events: List<FinancialEvent>,
    /**
     * 每张逻辑卡的主卡面（按 cardId 分组，取排序最前的一条），用于日历里展示卡名与尾号。
     * 调用方用 `observeFacesOfMany` 一次查齐后传入；为空时退回银行名。
     */
    val facesByCard: Map<Long, List<CardFace>> = emptyMap(),
    /**
     * 统一账户 id 集合（判定只认 `CreditAccountRepository.unifiedAccountsOf`）。
     *
     * **不要拿 `card.accountId != null` 代替**：24 版迁移给每张信用卡都补了一个
     * 属于自己的账户，照那个判会把所有卡都当成统一账户。
     */
    val unifiedAccountIds: Set<Long> = emptySet(),
    /** 统一账户 id → 账户名：日历属于「提醒」，成员卡的卡名不该出现在这里。 */
    val accountNames: Map<Long, String> = emptyMap(),
    /**
     * 汇率较优提醒。由调用方（ViewModel）用汇率历史算好后传入——
     * 汇率是异步且依赖网络的，放进纯函数会毁掉可测试性。
     */
    val fxHints: List<CalendarEntry> = emptyList(),
)

/** 逾期条目最多回溯多久：再往前的历史已经没有「待处理」的意义。 */
private const val OVERDUE_LOOKBACK_DAYS = 30

/**
 * 生成 [fromMillis, toMillis) 区间内的日历事项，按时间升序。
 *
 * 口径说明：
 * - **账单日**是周期性事件，直接按卡片资料里的账单日逐月展开，
 *   所以「本期账单还没录」也能在日历上看到账单日；
 * - **还款日**来自真实账单记录（只有账单才知道要还多少），已还清的也保留，标记为完成；
 * - 已逾期但未还的条目仍然列出（最多回溯 30 天），否则「本月」视图会看不到欠着的账；
 * - 已注销卡片不再产生任何新事项，但历史账单里的还款日照常显示
 *   （账单自带快照，与卡片是否还在无关）。
 */
fun buildCalendar(input: CalendarInput, fromMillis: Long, toMillis: Long): List<CalendarEntry> {
    val entries = mutableListOf<CalendarEntry>()
    val activeCards = input.cards.filter { it.lifecycleStatus != Card.LIFECYCLE_CLOSED }

    // 账单日循环条目按账单主体展开：一个统一账户只出一条，不按成员卡重复。
    val billingCards = (input.billingCards.ifEmpty { activeCards })
        .filter { it.lifecycleStatus != Card.LIFECYCLE_CLOSED }
    entries += recurringStatementDays(billingCards, input, fromMillis, toMillis)
    entries += repaymentEntries(input, fromMillis, toMillis)
    entries += loanEntries(input, fromMillis, toMillis)
    entries += investmentEntries(input, fromMillis, toMillis)
    entries += customEventEntries(input, fromMillis, toMillis)
    entries += input.fxHints.filter { it.dateMillis in fromMillis until toMillis }

    return entries.sortedWith(compareBy({ it.dateMillis }, { it.kind.ordinal }, { it.id }))
}

/**
 * 一条账单在日历上的主体展示名。
 *
 * 统一账户的账单主体只有账户，成员卡的卡名（「星巴克联名信用卡」）属于卡包列表，
 * 在待办与提醒里都不该再出现（用户 2026-09-22 拍板）。按卡管理的账单仍用
 * **出账那一刻**的卡名与尾号快照——卡后来改名了，历史账单也该显示当年的名字。
 */
private fun statementSubjectLabelOf(statement: CreditCardStatement, input: CalendarInput): String {
    // 判据只看账单自己的主体类型：账户级账单的账户名与成员卡是否还在无关。
    if (statement.isAccountLevel) {
        val name = input.accountNames[statement.accountId]?.takeIf { it.isNotBlank() }
        if (name != null) return name
    }
    return "${statement.cardNameSnapshot} 尾号${statement.cardTailSnapshot}"
}

/** 按卡片资料里的账单日，把 [from, to) 区间内的每一次出账日都展开。 */
private fun recurringStatementDays(
    creditCards: List<Card>,
    input: CalendarInput,
    fromMillis: Long,
    toMillis: Long,
): List<CalendarEntry> {
    val result = mutableListOf<CalendarEntry>()
    creditCards.filter { it.billingDay != null }.forEach { card ->
        // 区间最长按「本月」算，逐月枚举即可覆盖（最多跨两个月）。
        monthStarts(fromMillis, toMillis).forEach { (year, month) ->
            val date = StatementDates.statementDate(year, month, card.billingDay)
            if (date in fromMillis until toMillis) {
                // 统一账户显示账户名；按卡管理时才用卡面的卡名 / 尾号，没有卡面就退回银行名。
                val accountId = card.accountId
                val unifiedName = accountId
                    ?.takeIf { it in input.unifiedAccountIds }
                    ?.let { input.accountNames[it]?.takeIf { name -> name.isNotBlank() } }
                val face = input.facesByCard[card.id]?.firstOrNull()
                val subtitle = when {
                    unifiedName != null -> unifiedName
                    face != null -> "${face.cardName} 尾号${face.tailNumber}"
                    else -> card.institution
                }
                result += CalendarEntry(
                    id = "statement-day-${card.id}-$year-$month",
                    dateMillis = date,
                    kind = CalendarKind.STATEMENT_DAY,
                    title = "${card.institution} 账单日",
                    subtitle = subtitle,
                    target = PlanningTarget.Card(card.id),
                )
            }
        }
    }
    return result
}

/** 账单的还款日：带待还金额，已还清的标记完成。 */
private fun repaymentEntries(
    input: CalendarInput,
    fromMillis: Long,
    toMillis: Long
): List<CalendarEntry> {
    val lookbackStart = fromMillis - OVERDUE_LOOKBACK_DAYS * 24L * 60 * 60 * 1000
    return input.statements
        .filter { it.dueDate > 0 }
        .filter { it.dueDate < toMillis && it.dueDate >= lookbackStart }
        .map { statement ->
            val paid = statement.isSettled
            CalendarEntry(
                id = "repayment-${statement.id}",
                dateMillis = statement.dueDate,
                kind = CalendarKind.REPAYMENT_DUE,
                title = if (paid) "${statement.institutionSnapshot} 已还清"
                else "${statement.institutionSnapshot} 还款日",
                subtitle = buildString {
                    append(statementSubjectLabelOf(statement, input))
                    if (!paid) append(" · 待还 ") .append(Amount.toPlainString(statement.remaining, statement.currency))
                        .append(' ').append(statement.currency)
                },
                amountMinor = statement.amountMinor,
                currency = statement.currency,
                target = PlanningTarget.Statements,
                completed = paid,
            )
        }
}

/** 未结清贷款的到期日。 */
private fun loanEntries(
    input: CalendarInput,
    fromMillis: Long,
    toMillis: Long
): List<CalendarEntry> {
    val lookbackStart = fromMillis - OVERDUE_LOOKBACK_DAYS * 24L * 60 * 60 * 1000
    return input.loans
        .filter { !it.settled && it.dueDate != null }
        .mapNotNull { loan -> loan.dueDate?.let { loan to it } }
        .filter { (_, due) -> due < toMillis && due >= lookbackStart }
        .map { (loan, due) ->
            CalendarEntry(
                id = "loan-due-${loan.id}",
                dateMillis = due,
                kind = CalendarKind.LOAN_DUE,
                title = "${loan.purpose.ifBlank { "贷款" }}到期",
                subtitle = "${loan.bankName} · ${Amount.toPlainString(loan.originalPrincipalMinor, loan.currency)} ${loan.currency}",
                amountMinor = loan.originalPrincipalMinor,
                currency = loan.currency,
                target = PlanningTarget.Loan(loan.id),
            )
        }
}

/** 持有中的投资到期 / 预计赎回。 */
private fun investmentEntries(
    input: CalendarInput,
    fromMillis: Long,
    toMillis: Long
): List<CalendarEntry> {
    val lookbackStart = fromMillis - OVERDUE_LOOKBACK_DAYS * 24L * 60 * 60 * 1000
    return input.investments
        .filter { !it.settled && it.maturityDate != null }
        .mapNotNull { investment -> investment.maturityDate?.let { investment to it } }
        .filter { (_, due) -> due < toMillis && due >= lookbackStart }
        .map { (investment, due) ->
            CalendarEntry(
                id = "investment-maturity-${investment.id}",
                dateMillis = due,
                kind = CalendarKind.INVESTMENT_MATURITY,
                title = "投资到期 / 赎回",
                subtitle = buildString {
                    append(investment.bankName.ifBlank { "未指定机构" })
                    if (investment.notes.isNotBlank()) append(" · ").append(investment.notes)
                },
                amountMinor = investment.costMinor,
                currency = investment.currency,
                target = PlanningTarget.Investment(investment.id),
            )
        }
}

/** 用户自定义资金事项。 */
private fun customEventEntries(
    input: CalendarInput,
    fromMillis: Long,
    toMillis: Long
): List<CalendarEntry> = input.events
    .filter { it.eventDate in fromMillis until toMillis }
    .map { event ->
        CalendarEntry(
            id = "event-${event.id}",
            dateMillis = event.eventDate,
            kind = CalendarKind.CUSTOM,
            title = event.title,
            subtitle = event.notes.ifBlank { "自定义资金事项" },
            amountMinor = event.amountMinor,
            currency = event.amountMinor?.let { event.currency },
            target = PlanningTarget.None,
            completed = event.completed,
        )
    }

/**
 * 枚举 [from, to) 覆盖到的所有「年 + 月」。
 *
 * 区间通常不超过一个月，但要能正确处理跨月与跨年（例如 12/28 → 1/5）。
 */
private fun monthStarts(fromMillis: Long, toMillis: Long): List<Pair<Int, Int>> {
    val result = mutableListOf<Pair<Int, Int>>()
    val endCalendar = Calendar.getInstance().apply { timeInMillis = toMillis }
    val cursor = Calendar.getInstance().apply {
        timeInMillis = fromMillis
        set(Calendar.DAY_OF_MONTH, 1)
    }
    var guard = 0
    while (!cursor.after(endCalendar) && guard < 24) {
        result += cursor.get(Calendar.YEAR) to (cursor.get(Calendar.MONTH) + 1)
        cursor.add(Calendar.MONTH, 1)
        guard++
    }
    return result
}

// 金额展示统一走 Amount.toPlainString（最小单位 → 主单位，按币种精度）,
// 不再各自写一份 Double 格式化——两处口径迟早会分叉。
