package xyz.mlxkj.cradwallet.ui.planning

import xyz.mlxkj.cradwallet.data.amount.Amount
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import xyz.mlxkj.cradwallet.data.currency.CurrencyCatalog
import xyz.mlxkj.cradwallet.data.currency.ExchangeRateRepository
import xyz.mlxkj.cradwallet.data.currency.FxSettingsStore
import xyz.mlxkj.cradwallet.data.entity.Card
import xyz.mlxkj.cradwallet.data.entity.CreditCardStatement
import xyz.mlxkj.cradwallet.data.entity.FinancialEvent
import xyz.mlxkj.cradwallet.data.entity.Investment
import xyz.mlxkj.cradwallet.data.entity.Loan
import xyz.mlxkj.cradwallet.data.planning.CalendarEntry
import xyz.mlxkj.cradwallet.data.planning.CalendarInput
import xyz.mlxkj.cradwallet.data.planning.CalendarKind
import xyz.mlxkj.cradwallet.data.planning.billingRepresentativeCards
import xyz.mlxkj.cradwallet.data.repository.CreditAccountRepository
import xyz.mlxkj.cradwallet.data.repository.UnifiedBillingBank
import xyz.mlxkj.cradwallet.data.planning.FxHintRules
import xyz.mlxkj.cradwallet.data.planning.PlanningTarget
import xyz.mlxkj.cradwallet.data.planning.TodoInput
import xyz.mlxkj.cradwallet.data.planning.TodoItem
import xyz.mlxkj.cradwallet.data.planning.TodoPriority
import xyz.mlxkj.cradwallet.data.planning.buildCalendar
import xyz.mlxkj.cradwallet.data.planning.generateTodos
import xyz.mlxkj.cradwallet.data.repository.AssetRepository
import xyz.mlxkj.cradwallet.data.repository.CardRepository
import xyz.mlxkj.cradwallet.data.repository.CreditCardStatementRepository
import xyz.mlxkj.cradwallet.data.repository.FinancialEventRepository
import xyz.mlxkj.cradwallet.data.repository.FxRepaymentRepository
import xyz.mlxkj.cradwallet.data.repository.InvestmentRepository
import xyz.mlxkj.cradwallet.data.repository.LoanRepository
import java.util.Calendar
import javax.inject.Inject

/** 日历的两个预设视图。 */
enum class CalendarRange(val label: String) {
    NEXT_7_DAYS("未来 7 天"),
    THIS_MONTH("本月"),
}

/** 待办的统计摘要，供资产页概览卡一行展示。 */
data class TodoSummary(
    val total: Int = 0,
    val overdue: Int = 0,
    val urgent: Int = 0,
) {
    val hasAnything: Boolean get() = total > 0
    val headline: String
        get() = when {
            total == 0 -> "暂无需要处理的事项"
            overdue > 0 -> "$overdue 项已逾期 · 共 $total 项待处理"
            urgent > 0 -> "$urgent 项临近 · 共 $total 项待处理"
            else -> "$total 项待处理"
        }
}

/** 单币种金额，用于概览卡里的分币种数字。 */
/** 最小货币单位的合计。展示时按 currency 精度还原。 */
data class CurrencyFigure(val currency: String, val amountMinor: Long)

/**
 * 资产页顶部概览所需的全部数字（2.7）。
 *
 * 全部由底层数据推导，不额外存储：账单还了多少、贷款还剩多少，改完原数据这里立刻跟着变。
 * 金额按币种分组、不做折算——与资产页既有口径保持一致，避免给出一个假精确的合计数。
 */
data class HomeMetrics(
    /** 信用卡未还合计（本期账单剩余待还）。 */
    val creditDue: List<CurrencyFigure> = emptyList(),
    /** 未来 7 天内需要还的金额。 */
    val dueNext7Days: List<CurrencyFigure> = emptyList(),
    /** 本月已经还掉的金额（按实际还款记录汇总）。 */
    val paidThisMonth: List<CurrencyFigure> = emptyList(),
    /** 未结清贷款余额合计。 */
    val loanBalance: List<CurrencyFigure> = emptyList(),
    /** 持有中的投资金额合计。 */
    val investmentTotal: List<CurrencyFigure> = emptyList(),
    /** 最需要先处理的三项待办。 */
    val topTodos: List<TodoItem> = emptyList(),
) {
    val isEmpty: Boolean
        get() = creditDue.isEmpty() && dueNext7Days.isEmpty() && paidThisMonth.isEmpty() &&
            loanBalance.isEmpty() && investmentTotal.isEmpty() && topTodos.isEmpty()
}

/**
 * 待办中心与财务日历的共享 ViewModel（2.7）。
 *
 * 两者是同一批数据的两种排法：待办按「紧急度」排，日历按「日期」排。
 * 因此这里只订阅一次底层数据流，再分别喂给 [generateTodos] 与 [buildCalendar] 两个纯函数；
 * 资产页概览卡也复用本 ViewModel，不必在资产页重复订阅一遍账单与汇率。
 */
@HiltViewModel
class PlanningViewModel @Inject constructor(
    cardRepository: CardRepository,
    private val statementRepository: CreditCardStatementRepository,
    private val loanRepository: LoanRepository,
    private val investmentRepository: InvestmentRepository,
    private val eventRepository: FinancialEventRepository,
    private val assetRepository: AssetRepository,
    private val fxSettingsStore: FxSettingsStore,
    private val exchangeRates: ExchangeRateRepository,
    private val fxRepaymentRepository: FxRepaymentRepository,
    private val creditAccountRepository: CreditAccountRepository,
) : ViewModel() {

    /** 全部卡片：在用的与非在用的合并，生命周期过滤交给纯函数处理。 */
    private val cards: StateFlow<List<Card>> =
        combine(cardRepository.getAllCards(), cardRepository.getInactiveCards()) { active, inactive ->
            active + inactive
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** 在用的统一账户（银行显示名 → 账户名与统一日期），用于折叠账单主体。 */
    private val unifiedBanks: StateFlow<Map<String, UnifiedBillingBank>> =
        creditAccountRepository.observeBillingBanks()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    // 声明在 cards 之后：Kotlin 按声明顺序初始化属性，前向引用会编译失败
    private val cardsWithUnifiedBanks: StateFlow<Pair<List<Card>, Map<String, UnifiedBillingBank>>> =
        combine(cards, unifiedBanks) { allCards, banks -> allCards to banks }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList<Card>() to emptyMap())

    private val statements: StateFlow<List<CreditCardStatement>> = statementRepository.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val loans: StateFlow<List<Loan>> = loanRepository.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val investments: StateFlow<List<Investment>> = investmentRepository.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** 自定义资金事项，直接暴露给日历页做增删改。 */
    val events: StateFlow<List<FinancialEvent>> = eventRepository.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** 汇率是否处于可用状态：总开关打开且接口地址非空（留空 Key 仍有匿名额度）。 */
    private val fxConfigured: StateFlow<Boolean> = fxSettingsStore.settings
        .map { it.enabled && it.baseUrl.isNotBlank() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    /**
     * 汇率服务的运行态时间戳（来自 [FxSettingsStore.status]，**不落库**）。
     *
     * 1.3 起汇率不缓存，所以「有没有拿到数据」只剩这一次运行的记录：
     * 进程重启后归零，待办据此重新判断，绝不拿三天前的缓存冒充今天的汇率。
     */
    private val fxLatestMillis: StateFlow<Long?> = fxSettingsStore.status
        .map { it.lastSuccessAt.takeIf { at -> at > 0L } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    private val fxLastAttemptMillis: StateFlow<Long?> = fxSettingsStore.status
        .map { it.lastAttemptAt.takeIf { at -> at > 0L } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    /** 汇率较优提醒（由汇率历史异步算出，注入纯函数）。 */
    private val fxHints = MutableStateFlow<List<CalendarEntry>>(emptyList())

    /** 五元组打包，避免多层 combine 嵌套难以阅读。 */
    private data class Core(
        val cards: List<Card>,
        val statements: List<CreditCardStatement>,
        val loans: List<Loan>,
        val investments: List<Investment>,
        val events: List<FinancialEvent>,
        /**
         * 账单主体卡：银行启用信用卡统一账户后，该行多张卡折叠成一张
         * （名称与账单日/还款日换成账户的），保证提醒与日历不按成员卡重复。
         */
        val billingCards: List<Card> = emptyList(),
        /**
         * 统一账户 id 集合。**不能拿 `card.accountId != null` 代替**：
         * 24 版迁移给每张信用卡都补了一个属于自己的账户，那样判会把所有卡都算成统一账户。
         */
        val unifiedAccountIds: Set<Long> = emptySet(),
        /** 统一账户 id → 账户名，待办里把账单主体显示成账户名而不是成员卡名。 */
        val accountNames: Map<Long, String> = emptyMap(),
    )

    private val core: StateFlow<Core> =
        combine(cardsWithUnifiedBanks, statements, loans, investments, events) { cu, s, l, i, e ->
            val (allCards, banks) = cu
            Core(
                cards = allCards,
                statements = s,
                loans = l,
                investments = i,
                events = e,
                billingCards = billingRepresentativeCards(allCards, banks),
                // 在用的统一账户 + **已经记过账户级账单的账户**：后者可能因为成员卡
                // 全部注销/移出而不再算「统一账户」，但历史账单的主体仍是它，
                // 少了这一半，待办会把「本期已录入」判成「没录」而天天重复提醒。
                unifiedAccountIds = banks.values.map { it.accountId }.toSet() +
                    s.filter { it.isAccountLevel }.map { it.accountId },
                accountNames = banks.values.associate { it.accountId to it.accountName },
            )
        }.stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5000),
            Core(emptyList(), emptyList(), emptyList(), emptyList(), emptyList())
        )

    /** 中国银行官方牌价最近一次更新时间（null = 一次都没抓到过）。 */
    private val bocQuoteMillis: StateFlow<Long?> = fxRepaymentRepository.observeOfficialUpdatedAt()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    /** 待办列表：按紧急度排序，数据一变自动重算，因此「做完就消失」是天然行为。 */
    val todos: StateFlow<List<TodoItem>> =
        combine(core, fxConfigured, fxLatestMillis, fxLastAttemptMillis, bocQuoteMillis) { c, configured, latest, lastAttempt, boc ->
            generateTodos(
                TodoInput(
                    todayMillis = System.currentTimeMillis(),
                    cards = c.cards,
                    billingCards = c.billingCards,
                    statements = c.statements,
                    loans = c.loans,
                    investments = c.investments,
                    fxConfigured = configured,
                    fxLatestMillis = latest,
                    fxLastAttemptMillis = lastAttempt,
                    bocQuoteMillis = boc,
                    hasForeignBill = c.statements.any {
                        !it.isSettled && CurrencyCatalog.normalize(it.currency).let { code -> code.isNotEmpty() && code != "CNY" }
                    },
                    unifiedAccountIds = c.unifiedAccountIds,
                    accountNames = c.accountNames,
                )
            )
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val todoSummary: StateFlow<TodoSummary> = todos
        .map { list ->
            TodoSummary(
                total = list.size,
                overdue = list.count { it.priority == TodoPriority.OVERDUE },
                urgent = list.count { it.priority == TodoPriority.URGENT },
            )
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), TodoSummary())

    /** 资产页概览卡：把「欠多少、还了多少、还剩多少」摊平成一行行数字。 */
    val homeMetrics: StateFlow<HomeMetrics> = combine(core, todos) { c, todoList ->
        val now = System.currentTimeMillis()
        val monthStart = Calendar.getInstance().apply {
            timeInMillis = now
            set(Calendar.DAY_OF_MONTH, 1)
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val weekEnd = now + 7L * 24 * 60 * 60 * 1000

        val unpaid = c.statements.filter { !it.isSettled }
        val paidThisMonth = c.statements.filter { statement ->
            val paidAt = statement.paidAt ?: return@filter false
            statement.paidAmount > 0.0 && paidAt >= monthStart
        }

        HomeMetrics(
            creditDue = unpaid.filter { it.remaining > 0L }
                .groupBy { it.currency }
                .map { (currency, rows) -> CurrencyFigure(currency, rows.sumOf { it.remaining }) }
                .sortedByDescending { it.amountMinor },
            dueNext7Days = unpaid
                .filter { it.dueDate in now..weekEnd && it.remaining > 0L }
                .groupBy { it.currency }
                .map { (currency, rows) -> CurrencyFigure(currency, rows.sumOf { it.remaining }) }
                .sortedByDescending { it.amountMinor },
            paidThisMonth = paidThisMonth
                .groupBy { it.currency }
                .map { (currency, rows) -> CurrencyFigure(currency, rows.sumOf { it.paidAmountMinor }) }
                .sortedByDescending { it.amountMinor },
            loanBalance = c.loans.filter { !it.settled }
                .groupBy { it.currency }
                .map { (currency, rows) -> CurrencyFigure(currency, rows.sumOf { it.originalPrincipalMinor }) }
                .sortedByDescending { it.amountMinor },
            investmentTotal = c.investments.filter { !it.settled }
                .groupBy { it.currency }
                .map { (currency, rows) -> CurrencyFigure(currency, rows.sumOf { it.costMinor }) }
                .sortedByDescending { it.amountMinor },
            topTodos = todoList.take(3),
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), HomeMetrics())

    /** 日历视图选择。 */
    val range = MutableStateFlow(CalendarRange.NEXT_7_DAYS)
    /** 当前视图下的日历事项。 */
    val calendarEntries: StateFlow<List<CalendarEntry>> =
        combine(core, fxHints, range) { c, hints, selected ->
            val (from, to) = windowOf(selected)
            buildCalendar(
                CalendarInput(
                    todayMillis = System.currentTimeMillis(),
                    cards = c.cards,
                    billingCards = c.billingCards,
                    statements = c.statements,
                    loans = c.loans,
                    investments = c.investments,
                    events = c.events,
                    unifiedAccountIds = c.unifiedAccountIds,
                    accountNames = c.accountNames,
                    fxHints = hints,
                ),
                from,
                to,
            )
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    init {
        viewModelScope.launch {
            // 依赖变动（新增外币、还清欠款）时重算，汇率提示才会跟着更新。
            assetRepository.observeAll().collect { refreshFxHints(it) }
        }
    }

    /**
     * 计算「今日汇率是否处于近期最低」，产出日历上的换汇提示。
     *
     * 只针对**外币欠款**：欠款以卡片本位币计价，汇率越低还款成本越低，因此越低越值得提醒；
     * 存款侧（持有外币）恰好相反，不做同类提示，避免给出误导性建议。
     *
     * 判定规则全部在纯函数 [FxHintRules.evaluate] 里：近 7 日是最低就先给一条，
     * 如果本地历史确实够长（覆盖近一个月），且今天同时也是近 30 日最低，
     * 就升级成「近 30 日最低」——这个结论更有价值，但必须真的有数据支撑，
     * 样本不足时只字不提，绝不编一个窗口出来。
     */
    private suspend fun refreshFxHints(positions: List<xyz.mlxkj.cradwallet.data.entity.AccountPosition>) {
        // 本位币属于**账户**，[cards] 已经不再是它的来源（多张卡可能共用一个账户）。
        val baseOf = creditAccountRepository.accountsByIds(positions.map { it.accountId })
            .mapValues { (_, account) -> CurrencyCatalog.normalize(account.baseCurrency) }
        val debts = positions.filter { position ->
            position.positionType == xyz.mlxkj.cradwallet.data.entity.AccountPosition.TYPE_DEBT &&
                position.confirmed && (position.amountMinor ?: 0L) != 0L
        }
        val hints = mutableListOf<CalendarEntry>()
        val today = java.time.LocalDate.now()
        debts.forEach { account ->
            val base = baseOf[account.accountId] ?: return@forEach
            val foreign = CurrencyCatalog.normalize(account.currency)
            if (foreign == base || foreign.isEmpty() || base.isEmpty()) return@forEach
            val seven = runCatching {

                exchangeRates.windowStats(foreign, base, xyz.mlxkj.cradwallet.data.currency.RateWindow.LAST_7_DAYS, today)
            }.getOrNull() ?: return@forEach
            val todayQuote = runCatching { exchangeRates.rate(foreign, base, today) }.getOrNull()
                ?: return@forEach
            // 只有 7 日窗口成立才需要去看 30 日（少一次网络请求，也少一次误报机会）。
            val thirty = if (seven.samples.isNotEmpty()) runCatching {
                exchangeRates.windowStats(foreign, base, xyz.mlxkj.cradwallet.data.currency.RateWindow.LAST_30_DAYS, today)
            }.getOrNull() else null
            val hint = FxHintRules.evaluate(
                today = today,
                quote = todayQuote,
                sevenDays = seven,
                thirtyDays = thirty ?: xyz.mlxkj.cradwallet.data.currency.RateWindowStats(
                    xyz.mlxkj.cradwallet.data.currency.RateWindow.LAST_30_DAYS, foreign, base, emptyList()
                ),
            ) ?: return@forEach
            hints += CalendarEntry(
                id = "fx-hint-$foreign-$base",
                dateMillis = System.currentTimeMillis(),
                kind = CalendarKind.FX_HINT,
                title = "1 $foreign 处于${hint.windowLabel}",
                subtitle = "当前 1 $foreign = ${FxHintRules.formatRate(hint.rate)} $base，换汇还款更划算（仅供参考）。",
                target = PlanningTarget.FxSettings,
            )
        }
        fxHints.value = hints
    }

    // ─── 自定义资金事项 ───

    fun saveEvent(existing: FinancialEvent?, title: String, dateMillis: Long, amount: Long?, currency: String, notes: String, completed: Boolean, onDone: (String?) -> Unit) {
        val trimmed = title.trim()
        if (trimmed.isEmpty()) {
            onDone("请填写事项名称")
            return
        }
        viewModelScope.launch {
            runCatching {
                eventRepository.upsert(
                    FinancialEvent(
                        id = existing?.id ?: 0L,
                        title = trimmed,
                        eventDate = dateMillis,
                        amountMinor = amount,
                        currency = CurrencyCatalog.normalize(currency).ifEmpty { "CNY" },
                        notes = notes.trim(),
                        completed = completed,
                        createdAt = existing?.createdAt ?: System.currentTimeMillis(),
                    )
                )
            }.onSuccess { onDone(null) }.onFailure { onDone("保存失败：${it.message ?: "未知错误"}") }
        }
    }

    fun deleteEvent(id: Long) = viewModelScope.launch { eventRepository.deleteById(id) }

    fun setEventCompleted(event: FinancialEvent, completed: Boolean) = viewModelScope.launch {
        runCatching { eventRepository.upsert(event.copy(completed = completed)) }
    }
}

/** 视图 → [from, to) 时间区间。 */
private fun windowOf(range: CalendarRange): Pair<Long, Long> {
    val start = Calendar.getInstance().apply {
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }
    val from = start.timeInMillis
    return when (range) {
        CalendarRange.NEXT_7_DAYS -> {
            val end = Calendar.getInstance().apply { timeInMillis = from; add(Calendar.DAY_OF_YEAR, 7) }
            from to end.timeInMillis
        }
        CalendarRange.THIS_MONTH -> {
            val monthStart = Calendar.getInstance().apply {
                timeInMillis = from
                set(Calendar.DAY_OF_MONTH, 1)
            }
            val nextMonth = Calendar.getInstance().apply {
                timeInMillis = monthStart.timeInMillis
                add(Calendar.MONTH, 1)
            }
            // 「本月」视图从月初开始，逾期条目才能一并看到。
            monthStart.timeInMillis to nextMonth.timeInMillis
        }
    }
}
