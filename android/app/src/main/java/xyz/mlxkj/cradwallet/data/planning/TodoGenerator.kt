package xyz.mlxkj.cradwallet.data.planning

import xyz.mlxkj.cradwallet.data.amount.Amount
import xyz.mlxkj.cradwallet.data.entity.Card
import xyz.mlxkj.cradwallet.data.entity.CardFace
import xyz.mlxkj.cradwallet.data.entity.CardType
import xyz.mlxkj.cradwallet.data.entity.CreditCardStatement
import xyz.mlxkj.cradwallet.data.entity.Investment
import xyz.mlxkj.cradwallet.data.entity.Loan
import xyz.mlxkj.cradwallet.data.statement.StatementDates
import java.util.Calendar

/**
 * 待办中心（2.7）。
 *
 * 待办**不是**用户维护的数据，而是从现有数据实时推导出来的视图：
 * 输入卡片、账单、贷款、投资与汇率状态，输出一份「现在需要人处理什么」的清单。
 * 因此「完成操作后自动消除」不需要任何额外记账——用户把账单录了、把还款记了、
 * 把卡片的账单日补了，下次推导时这一条自然就不存在了。
 *
 * 这也是本文件刻意写成**纯函数 + 纯数据**的原因：没有 Android 依赖，
 * 可以直接被 JVM 单元测试覆盖（见 `TodoGeneratorTest`）。
 */

/** 待办的来源类型。界面用图标与分组，逻辑层只做分类。 */
enum class TodoKind {
    /** 本期账单已出账，但还没录入金额。 */
    MISSING_CURRENT_STATEMENT,

    /** 有未还清的账单，还款日在临界窗口内。 */
    UPCOMING_REPAYMENT,

    /** 有未还清的账单已经过了还款日。 */
    OVERDUE_STATEMENT,

    /** 信用卡缺少账单日或还款日，无法生成提醒。 */
    MISSING_CARD_DATES,

    /** 未结清贷款即将到期。 */
    LOAN_DUE,

    /** 持有中的投资即将到期。 */
    INVESTMENT_MATURITY,

    /** 汇率服务未启用或未填写 API Key。 */
    FX_NOT_CONFIGURED,

    /** 汇率服务已配置，但**一次都没成功过**（断网 / 额度用尽 / 接口报错）。 */
    FX_SYNC_FAILED,

    /**
     * 中国银行官方牌价缺失或不是今天的。
     *
     * 只有手上真的有未结清外币账单时才出现——没有外币账单就没人需要购汇，
     * 这条提示纯属打扰。
     */
    BOC_QUOTE_STALE,
}

/** 待办紧急度，决定排序与配色。 */
enum class TodoPriority {
    /** 已经逾期，最重要。 */
    OVERDUE,

    /** 短期内必须处理（默认 3 天内）。 */
    URGENT,

    /** 窗口内需要处理（默认 7 天内）。 */
    SOON,

    /** 资料缺失或服务配置类，不随时间恶化。 */
    INFO,
}

/** 点击待办后应该去哪里。 */
sealed interface PlanningTarget {
    /** 信用卡账单管理页。 */
    data object Statements : PlanningTarget

    /** 汇率 API 设置页。 */
    data object FxSettings : PlanningTarget

    /** 外币还款助手（购汇渠道与官方牌价都在这里处理）。 */
    data object FxRepayment : PlanningTarget

    /** 某张卡片的编辑页。 */
    data class Card(val cardId: Long) : PlanningTarget

    /** 贷款列表（点进去自行定位）。 */
    data class Loan(val loanId: Long) : PlanningTarget

    /** 投资列表。 */
    data class Investment(val investmentId: Long) : PlanningTarget

    /** 无可跳转目标（理论上不出现，用于兜底）。 */
    data object None : PlanningTarget
}

/**
 * 一条待办。
 *
 * [id] 由「类型 + 业务主键」拼成，稳定可复现：界面用它做 LazyColumn 的 key，
 * 数据没变时列表不会因为排序抖动而闪烁。
 */
data class TodoItem(
    val id: String,
    val kind: TodoKind,
    val priority: TodoPriority,
    val title: String,
    val detail: String,
    /** 关联的时间点（还款日 / 到期日）；纯配置类待办为 null。 */
    val dueMillis: Long?,
    val target: PlanningTarget,
)

/** 待办的推导输入。全部是普通数据，便于构造测试用例。 */
data class TodoInput(
    /** 「今天」的时间戳，由调用方注入，避免纯函数依赖系统时钟。 */
    val todayMillis: Long,
    val cards: List<Card>,
    /**
     * 账单主体卡（见 [billingRepresentativeCards]）：统一账户的银行折叠成一张，
     * 名称与日期用账户的。为空时退回用 [cards]。
     *
     * 与 [cards] 分开是因为**年费提醒仍要逐卡**——年费与免年费条件是实体卡属性。
     */
    val billingCards: List<Card> = emptyList(),
    val statements: List<CreditCardStatement>,
    val loans: List<Loan>,
    val investments: List<Investment>,
    /**
     * 每张逻辑卡的主卡面（按 cardId 分组，取排序最前的一条）。
     *
     * 待办里要展示「卡叫什么、尾号多少」时从这里取，不回查数据库；
     * 调用方应当用 `observeFacesOfMany` 一次查齐后传入（**不要**在纯函数里逐卡查）。
     * 为空（尚未传入卡面）时统一退回银行名 [Card.institution]，绝不返回空白。
     */
    val facesByCard: Map<Long, List<CardFace>> = emptyMap(),
    /**
     * 属于**统一账户**的账户 id（判定只认 `CreditAccountRepository.unifiedAccountsOf`）。
     *
     * 不能拿「`accountId != null`」当统一账户：24 版迁移给**每张**信用卡都补了一个
     * 属于自己的账户，照那个判会把所有卡都当成统一账户。
     */
    val unifiedAccountIds: Set<Long> = emptySet(),
    /**
     * 统一账户 id → 账户名，用于把账单主体显示成账户名。
     *
     * 成员卡的名字（「星巴克联名信用卡」）在统一账户的账单上不该再出现——
     * 账单主体只有账户一个，卡名留给卡包列表。
     */
    val accountNames: Map<Long, String> = emptyMap(),
    /**
     * 汇率服务是否已就绪（总开关打开且接口地址有效）。
     *
     * 注意：API Key 留空时数据源仍可用匿名额度，所以「没填 Key」**不算**未配置，
     * 只有用户明确关掉换算才提示。
     */
    val fxConfigured: Boolean,
    /**
     * 本次运行中汇率服务最近一次**成功**拿到报价的时间（epoch millis）；
     * 一次都没成功过为 null。
     *
     * 1.3 起汇率不落库，所以这里只能是运行态（来自 `FxSettingsStore.status`）：
     * 进程重启后归零，界面据此重新判断「还没取到过汇率」。
     */
    val fxLatestMillis: Long?,
    /**
     * 最近一次汇率拉取**尝试**的时间（epoch millis，成败都算）。
     *
     * 大于 [fxLatestMillis] 即说明到目前为止一次都没成功过，
     * 待办中心据此提示「尚未取到数据」——拿不到就是拿不到，绝不拿旧值冒充。
     */
    val fxLastAttemptMillis: Long? = null,

    /**
     * 中国银行官方牌价最近一次更新成功的时间（null = 一次都没抓到）。
     *
     * 它是「今日购汇指导价」的来源，重要性高于通用汇率 API——后者只用来算区间。
     */
    val bocQuoteMillis: Long? = null,

    /** 是否存在未结清的外币（非 CNY）账单。没有外币账单就不推官方牌价待办。 */
    val hasForeignBill: Boolean = false,
) {
    companion object {
        /** 还款 / 到期提醒的临界天数。 */
        const val REMIND_WINDOW_DAYS = 7

        /** 进入「紧急」的天数。 */
        const val URGENT_WINDOW_DAYS = 3

        /** 投资到期提醒窗口比账单宽一些：投资通常按季 / 按年，不需要 7 天那么急。 */
        const val INVESTMENT_WINDOW_DAYS = 30
    }
}

private const val DAY_MILLIS = 24L * 60 * 60 * 1000

/** 把时间戳落到当天 0 点，避免「差 23 小时」被算成 0 天。 */
private fun startOfDay(millis: Long): Long = Calendar.getInstance().apply {
    timeInMillis = millis
    set(Calendar.HOUR_OF_DAY, 0)
    set(Calendar.MINUTE, 0)
    set(Calendar.SECOND, 0)
    set(Calendar.MILLISECOND, 0)
}.timeInMillis

/** 自然日差值：[to] 比 [from] 晚几天，可为负。 */
internal fun daysBetween(from: Long, to: Long): Long =
    Math.round((startOfDay(to) - startOfDay(from)).toDouble() / DAY_MILLIS)

/** `yyyy-MM`，与账单的 `billingMonth` 口径一致。 */
internal fun billingMonthOf(millis: Long): String {
    val calendar = Calendar.getInstance().apply { timeInMillis = millis }
    return "%04d-%02d".format(calendar.get(Calendar.YEAR), calendar.get(Calendar.MONTH) + 1)
}

/**
 * 推导全部待办，已按「紧急度 → 时间」排好序。
 *
 * 排序规则：逾期最前，其后按日期升序；无日期的资料类待办排在最后
 * （它们会一直在，不该抢占最上面本就需要马上处理的条目）。
 */
fun generateTodos(input: TodoInput): List<TodoItem> {
    val todos = mutableListOf<TodoItem>()
    // 已注销的卡片不再参与任何提醒——这是「注销」与「删除」的关键差别之一。
    val activeCards = input.cards.filter { it.lifecycleStatus != Card.LIFECYCLE_CLOSED }
    val creditCards = activeCards.filter { it.cardType == CardType.CREDIT }

    // 账单类待办按「账单主体」走：银行启用统一账户后，该行多张卡是同一个账单主体，
    // 逐卡生成会重复提醒。年费与「缺日期」仍用原始卡列表——年费属于实体卡。
    val billingCards = input.billingCards.ifEmpty { creditCards }
        .filter { it.lifecycleStatus != Card.LIFECYCLE_CLOSED }

    todos += missingCardDateTodos(billingCards, input)
    todos += statementTodos(input, billingCards)
    todos += loanTodos(input)
    todos += investmentTodos(input)
    todos += fxTodos(input)

    return todos.sortedWith(
        compareBy<TodoItem> { it.priority.ordinal }
            .thenBy { it.dueMillis ?: Long.MAX_VALUE }
            .thenBy { it.id }
    )
}

/**
 * 账单主体键：**这一个主体的账单**由 `(键, 账单月)` 唯一确定。
 *
 * 统一账户的账单归账户（`statement.accountId`），按卡管理的账单归卡。判断
 * 「本期账单录了没有」两侧必须走同一个口径，否则会天天催用户重复录入——
 * 代表卡是按**银行**挑 id 最小的一张（[billingRepresentativeCards]），
 * 而合并账单留下的 keeper 是按**月 + 币种**各挑各的
 * （见 `CreditAccountRepository.enable`），两者本来就可能不是同一张卡；
 * 用户若在某个月先按卡记、后来才开统一账户，卡侧键更是彻底对不上。
 */
internal fun billingSubjectKey(cardId: Long?, accountId: Long?, unifiedAccountIds: Set<Long>): String =
    if (accountId != null && accountId in unifiedAccountIds) "account:$accountId" else "card:${cardId ?: accountId}"

/**
 * **已记录账单**的主体键：直接读账单自己的 `subjectType`。
 *
 * 不能再用「这张卡现在是否属于统一账户」推：账单是写入那一刻的事实，
 * 卡后来注销、解绑、全部移出都不该让它换一个主体键——换了就会被当成「本期没录」，
 * 于是天天重复催用户。
 */
internal fun statementSubjectKey(statement: CreditCardStatement): String =
    if (statement.isAccountLevel) "account:${statement.accountId}" else "card:${statement.cardId ?: statement.accountId}"

/**
 * 账单主体的显示名：统一账户用账户名，否则用「银行 + 卡种名」。
 *
 * 统一账户开启后**成员卡的名字不该再出现**在待办与提醒里（用户 2026-09-22 拍板）：
 * 账单主体只有账户一个，卡名留给卡包列表。
 */
private fun billingLabelOf(card: Card, input: TodoInput): String {
    val accountId = card.accountId
    if (accountId != null && accountId in input.unifiedAccountIds) {
        val name = input.accountNames[accountId]?.takeIf { it.isNotBlank() }
        if (name != null) return name
    }
    val name = input.facesByCard[card.id]?.firstOrNull()?.cardName?.takeIf { it.isNotBlank() }
    return if (name != null) "${card.institution} $name" else card.institution
}

/**
 * 一条账单的展示名：统一账户用账户名，其余用**出账那一刻**的卡名与尾号快照。
 *
 * 快照仍是按卡管理账单的正确口径（卡后来改名了，历史账单也该显示当年的名字）；
 * 但统一账户的账单主体是账户，再说一遍成员卡名就等于把用户明令消失的东西放回来。
 */
private fun statementLabelOf(statement: CreditCardStatement, input: TodoInput): String {
    if (statement.isAccountLevel) {
        val name = input.accountNames[statement.accountId]?.takeIf { it.isNotBlank() }
        if (name != null) return name
    }
    return "${statement.institutionSnapshot} ${statement.cardNameSnapshot} 尾号${statement.cardTailSnapshot}"
}

/** 信用卡没配账单日 / 还款日，任何账单与提醒都无从谈起，单独提一条。 */
private fun missingCardDateTodos(
    creditCards: List<Card>,
    input: TodoInput,
): List<TodoItem> {
    // 只对**信用卡**提这条待办：借记卡没有账单日/还款日的概念，
    // 混进来就是每天催用户去填一个根本不存在的字段。
    val incomplete = creditCards
        .filter { it.cardType == CardType.CREDIT }
        .filter { it.billingDay == null || it.repaymentDay == null }
    if (incomplete.isEmpty()) return emptyList()
    return incomplete.map { card ->
        val missing = buildList {
            if (card.billingDay == null) add("账单日")
            if (card.repaymentDay == null) add("还款日")
        }.joinToString("和")
        val label = billingLabelOf(card, input)
        TodoItem(
            id = "card-dates-${card.id}",
            kind = TodoKind.MISSING_CARD_DATES,
            priority = TodoPriority.INFO,
            title = "$label 未配置$missing",
            detail = "补齐「$missing」后才能生成账单提醒与还款提醒。" +
                "如果是统一账户，请到「银行管理 → 信用卡账务模式」里统一设置；" +
                "单张卡则在卡片编辑页设置。",
            dueMillis = null,
            target = PlanningTarget.Card(card.id),
        )
    }
}

/** 账单相关：本期未录入 + 即将还款 + 已经逾期。 */
private fun statementTodos(input: TodoInput, creditCards: List<Card>): List<TodoItem> {
    val todos = mutableListOf<TodoItem>()

    // ① 本期账单已出账但还没录入金额。
    val cardsWithDates = creditCards.filter { it.billingDay != null }
    // 「已录入」按**账单主体**判，不按 cardId：统一账户的账单挂在 accountId 上，
    // 拿代表卡的 id 去查会永远查不到（`StatementReminderReceiver` 早已踩过同一个坑）。
    val recordsByKey = input.statements
        .map { statementSubjectKey(it) to it.billingMonth }
        .toHashSet()
    var unrecorded = 0
    val unrecordedNames = mutableListOf<String>()
    cardsWithDates.forEach { card ->
        val today = Calendar.getInstance().apply { timeInMillis = input.todayMillis }
        val statementDate = StatementDates.statementDate(
            today.get(Calendar.YEAR), today.get(Calendar.MONTH) + 1, card.billingDay
        )
        // 只在本期账单日已过、且确实没有记录时才提醒，避免月初就开始催。
        val subjectKey = billingSubjectKey(card.id, card.accountId, input.unifiedAccountIds)
        if (statementDate in 1..input.todayMillis &&
            (subjectKey to billingMonthOf(statementDate)) !in recordsByKey
        ) {
            unrecorded++
            unrecordedNames += billingLabelOf(card, input)
        }
    }
    if (unrecorded > 0) {
        TodoItem(
            id = "missing-statements",
            kind = TodoKind.MISSING_CURRENT_STATEMENT,
            priority = TodoPriority.SOON,
            title = "$unrecorded 张信用卡尚未录入本期账单",
            detail = unrecordedNames.joinToString("、"),
            dueMillis = null,
            target = PlanningTarget.Statements,
        ).let(todos::add)
    }

    // ② 未结清账单：逾期与临期。是否结清以金额为准，见 CreditCardStatement.isSettled。
    input.statements.filter { !it.isSettled && it.dueDate > 0 }
        .forEach { statement ->
            val daysLeft = daysBetween(input.todayMillis, statement.dueDate)
            val label = statementLabelOf(statement, input)
            val remaining = (statement.amountMinor - statement.paidAmountMinor).coerceAtLeast(0L)
            when {
                daysLeft < 0 -> todos += TodoItem(
                    id = "statement-overdue-${statement.id}",
                    kind = TodoKind.OVERDUE_STATEMENT,
                    priority = TodoPriority.OVERDUE,
                    title = "${statement.institutionSnapshot}账单已逾期 ${-daysLeft} 天",
                    detail = "$label · 待还 ${Amount.toPlainString(remaining, statement.currency)} ${statement.currency}",
                    dueMillis = statement.dueDate,
                    target = PlanningTarget.Statements,
                )

                daysLeft <= TodoInput.REMIND_WINDOW_DAYS -> todos += TodoItem(
                    id = "statement-due-${statement.id}",
                    kind = TodoKind.UPCOMING_REPAYMENT,
                    priority = if (daysLeft <= TodoInput.URGENT_WINDOW_DAYS) TodoPriority.URGENT
                    else TodoPriority.SOON,
                    title = "${statement.institutionSnapshot}信用卡 ${daysLeft} 天后还款",
                    detail = "$label · 待还 ${Amount.toPlainString(remaining, statement.currency)} ${statement.currency}",
                    dueMillis = statement.dueDate,
                    target = PlanningTarget.Statements,
                )
            }
        }

    return todos
}

/** 未结清贷款即将到期（默认 7 天内）。 */
private fun loanTodos(input: TodoInput): List<TodoItem> = input.loans
    .filter { !it.settled && it.dueDate != null }
    .mapNotNull { loan ->
        val due = loan.dueDate ?: return@mapNotNull null
        val daysLeft = daysBetween(input.todayMillis, due)
        when {
            daysLeft < 0 -> TodoItem(
                id = "loan-overdue-${loan.id}",
                kind = TodoKind.LOAN_DUE,
                priority = TodoPriority.OVERDUE,
                title = "${loan.purpose.ifBlank { "贷款" }}已逾期 ${-daysLeft} 天",
                detail = "${loan.bankName} · ${Amount.toPlainString(loan.originalPrincipalMinor, loan.currency)} ${loan.currency}",
                dueMillis = due,
                target = PlanningTarget.Loan(loan.id),
            )

            daysLeft <= TodoInput.REMIND_WINDOW_DAYS -> TodoItem(
                id = "loan-due-${loan.id}",
                kind = TodoKind.LOAN_DUE,
                priority = if (daysLeft <= TodoInput.URGENT_WINDOW_DAYS) TodoPriority.URGENT
                else TodoPriority.SOON,
                title = "${loan.purpose.ifBlank { "贷款" }}将在 $daysLeft 天内到期",
                detail = "${loan.bankName} · ${Amount.toPlainString(loan.originalPrincipalMinor, loan.currency)} ${loan.currency}",
                dueMillis = due,
                target = PlanningTarget.Loan(loan.id),
            )

            else -> null
        }
    }

/** 持有中的投资即将到期（窗口更宽，优先级最低）。 */
private fun investmentTodos(input: TodoInput): List<TodoItem> = input.investments
    .filter { !it.settled && it.maturityDate != null }
    .mapNotNull { investment ->
        val due = investment.maturityDate ?: return@mapNotNull null
        val daysLeft = daysBetween(input.todayMillis, due)
        if (daysLeft > TodoInput.INVESTMENT_WINDOW_DAYS) return@mapNotNull null
        TodoItem(
            id = "investment-maturity-${investment.id}",
            kind = TodoKind.INVESTMENT_MATURITY,
            priority = if (daysLeft < 0) TodoPriority.OVERDUE
            else if (daysLeft <= TodoInput.URGENT_WINDOW_DAYS) TodoPriority.URGENT
            else TodoPriority.SOON,
            title = if (daysLeft < 0) "投资已于 ${-daysLeft} 天前到期"
            else "投资将在 $daysLeft 天内到期",
            detail = "${investment.bankName.ifBlank { "未指定机构" }} · ${Amount.toPlainString(investment.costMinor, investment.currency)} ${investment.currency}",
            dueMillis = due,
            target = PlanningTarget.Investment(investment.id),
        )
    }

/**
 * 汇率服务：未配置 / 同步失败 / 缓存过期，三者互斥（按严重程度取最靠前的一条）。
 *
 * 顺序有讲究：没配置就别谈同步结果；同步失败比「数据有点旧」更需要人去看一眼，
 * 因此也排在前。三条都指向同一个页面——汇率 API 设置。
 */
/**
 * 汇率相关待办。
 *
 * 2.8.1 起两条口径彻底分开，这是待办不再乱报的关键：
 * - **中国银行官方牌价**给「今日指导价」，没抓到或不是今天的，且手上有外币账单 → 值得提示；
 * - **通用汇率 API** 只给「近 7 / 30 日的相对区间」，是辅助参考。它和中行牌价差着点差，
 *   本来就不该混算金额，所以**只有一次都没成功过**（完全没有缓存可退）时才进待办；
 *   曾经成功、只是这次失败 → 界面继续用旧缓存，不进待办，不再每次断网都弹一条。
 */
private fun fxTodos(input: TodoInput): List<TodoItem> {
    val items = mutableListOf<TodoItem>()
    if (input.hasForeignBill) {
        val boc = input.bocQuoteMillis
        val bocDays = boc?.let { daysBetween(it, input.todayMillis) }
        if (boc == null || (bocDays != null && bocDays >= 1)) {
            items += TodoItem(
                id = "boc-quote-stale",
                kind = TodoKind.BOC_QUOTE_STALE,
                priority = TodoPriority.INFO,
                title = "中国银行牌价需要更新",
                detail = if (boc == null) {
                    "还没有中国银行官方牌价，今日购汇指导价与预计成本暂时只能估算。进入外币还款助手获取一次即可。"
                } else {
                    "官方牌价还是 $bocDays 天前的，今日指导价可能已经变化。进入外币还款助手刷新。"
                },
                dueMillis = null,
                target = PlanningTarget.FxRepayment,
            )
        }
    }
    if (!input.fxConfigured) {
        items += TodoItem(
            id = "fx-not-configured",
            kind = TodoKind.FX_NOT_CONFIGURED,
            priority = TodoPriority.INFO,
            title = "汇率服务未配置",
            detail = "通用汇率只用于折算展示与购汇区间参考，不影响已保存的金额，也不影响中国银行牌价。",
            dueMillis = null,
            target = PlanningTarget.FxSettings,
        )
        return items
    }
    val latest = input.fxLatestMillis
    val lastAttempt = input.fxLastAttemptMillis
    // 只有「尝试过但一次都没成功」才算故障；一次都没尝试过说明当前没有外币需求，
    // 或者刚启动还没走到需要汇率的页面——那不是故障，不打扰用户。
    val neverSucceeded = latest == null && lastAttempt != null
    if (neverSucceeded) {
        items += TodoItem(
            id = "fx-sync-failed",
            kind = TodoKind.FX_SYNC_FAILED,
            priority = TodoPriority.INFO,
            title = "汇率服务尚未取到数据",
            detail = "这次运行还没成功取到任何汇率，外币折算与购汇区间暂时不可用；金额本身不受影响，进入汇率设置可立即重试。",
            dueMillis = null,
            target = PlanningTarget.FxSettings,
        )
    }
    return items
}

// 金额展示统一走 Amount.toPlainString（最小单位 → 主单位，按币种精度）。
