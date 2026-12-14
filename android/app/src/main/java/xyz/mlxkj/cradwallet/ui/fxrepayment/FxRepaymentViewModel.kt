package xyz.mlxkj.cradwallet.ui.fxrepayment

import xyz.mlxkj.cradwallet.data.amount.Amount
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import xyz.mlxkj.cradwallet.data.currency.CurrencyCatalog
import xyz.mlxkj.cradwallet.data.currency.ExchangeRateRepository
import xyz.mlxkj.cradwallet.data.currency.RateQuote
import xyz.mlxkj.cradwallet.data.currency.RateWindow
import xyz.mlxkj.cradwallet.data.database.AppDatabase
import xyz.mlxkj.cradwallet.data.entity.*
import xyz.mlxkj.cradwallet.data.fxrepayment.*
import xyz.mlxkj.cradwallet.data.repository.CardRepository
import xyz.mlxkj.cradwallet.data.repository.FxRepaymentRepository
import java.math.BigDecimal
import java.text.SimpleDateFormat
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Date
import java.util.Locale
import javax.inject.Inject

/** 今日指导价的来源。口径不同，界面必须标出来，不能让用户把参考价当成交价。 */
object FxQuoteSource {
    /** 用户为购汇银行手动录入的现汇卖出价。 */
    const val MANUAL = "MANUAL"

    /** 中国银行官方外汇牌价（现汇卖出价）——唯一的官方信源。 */
    const val BOC_OFFICIAL = "BOC_OFFICIAL"

    /** 通用汇率 API 的中间价，只能算「大概多少钱」，不是成交价。 */
    const val VALUATION_ESTIMATE = "VALUATION_ESTIMATE"

    /** 什么都没有。 */
    const val NONE = "NONE"
}

data class FxAssistantRow(
    val statement: CreditCardStatement,
    val card: Card?,
    val issuerBank: Bank?,
    val bank: Bank?,
    val profile: RepaymentFxProfile?,
    val quote: BankFxQuote?,
    val quoteIsEstimate: Boolean,
    /** 今日指导价来自哪里（见 [FxQuoteSource]）。 */
    val quoteSource: String,
    /** 给界面直接显示的一句话来源说明（含银行名与牌价时间）。 */
    val quoteSourceLabel: String,
    /** 中国银行官方现汇卖出价（每 1 外币），没有官方牌价时为 null。 */
    val officialRate: BigDecimal?,
    val officialQuotedAt: Long?,
    val existingForeign: BigDecimal,
    val reservedForeign: BigDecimal,
    val cost: RepaymentCost?,
    val seven: RateAnalysis?,
    val thirty: RateAnalysis?,
    val daysToDue: Long,
    val advice: String,
    val purchases: List<FxPurchaseRecord>,
    val alerts: List<FxAlertRule>
)

data class FxAssistantState(
    val rows: List<FxAssistantRow> = emptyList(),
    val banks: List<Bank> = emptyList(),
    val pendingProfiles: Int = 0,
    val message: String? = null,
    /** 中国银行官方牌价最近一次更新时间；null 表示一次都没抓到过。 */
    val officialUpdatedAt: Long? = null,
    /** 官方牌价覆盖的币种数量。 */
    val officialCurrencies: Int = 0,
    val refreshingOfficial: Boolean = false,
    /** 官方牌价抓取结果提示（成功更新时间 / 失败原因 + 缓存时间）。 */
    val officialNote: String? = null
)

private data class MoneyData(
    val statements: List<CreditCardStatement>,
    val profiles: List<RepaymentFxProfile>,
    val quotes: List<BankFxQuote>,
    val purchases: List<FxPurchaseRecord>,
    /** 通用汇率 API 的近 30 日估值序列：{币种: 按日期升序的报价}，方向「1 外币 = X CNY」。 */
    val valuation: Map<String, List<RateQuote>>,
    val alerts: List<FxAlertRule>
)
private data class ReferenceData(val cards: List<Card>, val assets: List<AccountPosition>, val banks: List<Bank>, val faces: Map<Long, List<CardFace>>)

@HiltViewModel
class FxRepaymentViewModel @Inject constructor(
    private val repository: FxRepaymentRepository,
    private val database: AppDatabase,
    private val cardRepository: CardRepository,
    private val bocSource: BocSpotSellSource,
    private val exchangeRates: ExchangeRateRepository
) : ViewModel() {
    private val message = MutableStateFlow<String?>(null)
    private val refreshingOfficial = MutableStateFlow(false)
    private val officialNote = MutableStateFlow<String?>(null)
    private val purchaseAndAlerts = combine(repository.observePurchases(), repository.observeAlertRules()) { p, a -> p to a }
    /**
     * 通用汇率 API 的估值序列（1.3 起**实时拉取，不落库**）。
     *
     * 原来是 `fx_rates` 表的一条 Flow；表删了之后改成「进入助手时按需拉一次」——
     * 只拉真的有外币账单/欠款的那些币种，并且一次拉满近 30 天供两个窗口共用。
     */
    private val valuation = MutableStateFlow<Map<String, List<RateQuote>>>(emptyMap())
    private val money = combine(
        database.creditCardStatementDao().observeAll(), repository.observeProfiles(),
        repository.observeQuotes(), purchaseAndAlerts, valuation
    ) { a, b, c, d, v -> MoneyData(a, b, c, d.first, v, d.second) }
    private val reference = database.cardDao().observeEveryCard().flatMapLatest { cards ->
        val ids = cards.map { it.id }
        val facesFlow = if (ids.isEmpty()) flowOf(emptyMap()) else cardRepository.observeFacesOfMany(ids)
        combine(
            flowOf(cards),
            database.assetDao().observeAll(),
            database.bankDao().getAllBanks(),
            facesFlow
        ) { a, b, c, faces -> ReferenceData(a, b, c, faces) }
    }

    init {
        // 进入助手时若官方牌价不是今天的，自动拉一次；已有今天的数据就别浪费流量。
        // 手上没有外币账单时干脆不联网——没有购汇需求，抓了也没人看。
        viewModelScope.launch {
            val bills = runCatching { database.creditCardStatementDao().getAllOnce() }.getOrDefault(emptyList())
            val debts = runCatching { database.assetDao().getAllOnce() }.getOrDefault(emptyList())
            val foreignCurrencies = (bills.map { CurrencyCatalog.normalize(it.currency) } +
                debts.map { CurrencyCatalog.normalize(it.currency) })
                .filter { it.isNotEmpty() && it != "CNY" }.distinct()
            val needsOfficial = bills.any {
                !it.isSettled && CurrencyCatalog.normalize(it.currency).let { code -> code.isNotEmpty() && code != "CNY" }
            } || debts.any { it.confirmed && (it.amount ?: 0.0) > 0.0 &&
                CurrencyCatalog.normalize(it.currency).let { code -> code.isNotEmpty() && code != "CNY" } }
            if (!needsOfficial && foreignCurrencies.isEmpty()) return@launch
            val last = runCatching { repository.officialUpdatedAt() }.getOrNull()
            if (last == null || Instant.ofEpochMilli(last).atZone(ZoneId.systemDefault()).toLocalDate() != LocalDate.now()) {
                refreshOfficial()
            }
            refreshValuation(foreignCurrencies)
        }
    }

    /**
     * 拉一批币种的近 30 日估值序列（实时，不落库）。
     *
     * 方向与旧 `fx_rates` 缓存完全一致：`base = 外币`、`quote = CNY`，即
     * 「1 外币 = X 人民币」——[buildState] 里的筛选条件因此一个字都不用改。
     * 失败的币种**不出现在 map 里**，界面据此显示「尚未获取牌价」，
     * 绝不拿旧值或 1:1 冒充。
     */
    private suspend fun refreshValuation(currencies: List<String>) {
        if (currencies.isEmpty()) {
            valuation.value = emptyMap()
            return
        }
        val out = mutableMapOf<String, List<RateQuote>>()
        for (code in currencies) {
            val stats = runCatching {
                exchangeRates.windowStats(code, "CNY", RateWindow.LAST_30_DAYS)
            }.getOrNull() ?: continue
            val samples = stats.samples.filter { it.valid && it.base == code && it.quote == "CNY" }
            if (samples.isNotEmpty()) out[code] = samples
        }
        valuation.value = out
    }

    val state: StateFlow<FxAssistantState> = combine(money, reference, message, refreshingOfficial, officialNote) { money, ref, note, busy, official ->
        buildState(money, ref, note, busy, official)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), FxAssistantState())

    private fun buildState(
        data: MoneyData,
        ref: ReferenceData,
        note: String?,
        busy: Boolean,
        official: String?
    ): FxAssistantState {
        val officialQuotes = data.quotes.filter { !it.manual && it.quoteType == FxQuoteType.BANK_SPOT_SELL && it.baseCurrency == "CNY" }
        val cards = ref.cards.associateBy { it.id }
        val profiles = data.profiles.associateBy { it.cardId }
        val banks = ref.banks.associateBy { it.code }
        val now = System.currentTimeMillis()
        val today = LocalDate.now()
        val dayMs = 86_400_000L
        // 外币余额挂在头寸上（属于账户），所以「哪些卡是借记卡」要换算成「哪些账户」。
        val debitAccountIds = ref.cards.filter { it.cardType == CardType.DEBIT }
            .mapNotNull { it.accountId }.toSet()
        // 头寸 → 展示用卡片。一个账户可能有多张共用它的卡，取 id 最小的那张。
        val cardByAccount = ref.cards.mapNotNull { c -> c.accountId?.let { it to c } }
            .groupBy({ it.first }, { it.second })
            .mapValues { (_, list) -> list.minByOrNull { it.id }!! }
        // 已有账单按**账户 + 币种**去重：账户级账单没有出账卡，按卡去重会漏掉它，
        // 于是同一笔外币欠款被「真实账单 + 虚拟跟踪行」算两遍。
        val realPairs = data.statements.filter { !it.isSettled }
            .map { it.accountId to CurrencyCatalog.normalize(it.currency) }.toSet()
        val virtualDebts = ref.assets.mapNotNull { account ->
            val card = cardByAccount[account.accountId]
            val currency = CurrencyCatalog.normalize(account.currency)
            val amount = account.amountMinor ?: 0L
            if (card?.cardType != CardType.CREDIT || !account.confirmed || currency == "CNY" ||
                amount <= 0L || (account.accountId to currency) in realPairs) return@mapNotNull null
            // 卡名与尾号只在卡面上（5.0 起 cards 上没有了）。没有卡面就退回银行名，
            // 尾号留空——界面上宁可缺一个尾号，也不要显示 "null"。
            val vFace = ref.faces[card.id]?.firstOrNull()
            // 负 id 是仅供界面走势分析的内存目标，不写入数据库、不伪造月度账单。
            CreditCardStatement(
                id = -(card.id * 10_000 + currency.sumOf { it.code }),
                cardId = card.id,
                accountId = account.accountId,
                cardNameSnapshot = vFace?.cardName?.takeIf { it.isNotBlank() } ?: card.institution,
                institutionSnapshot = card.institution,
                cardTailSnapshot = vFace?.cardNumber?.filter(Char::isDigit)?.takeLast(4) ?: "",
                billingMonth = "未出账",
                statementDate = 0,
                currency = currency,
                amountMinor = amount,
                notes = "外币欠款走势跟踪"
            )
        }
        val rows = (data.statements + virtualDebts)
            .filter { !it.isSettled && CurrencyCatalog.normalize(it.currency) != "CNY" }
            .map { bill ->
                val card = bill.cardId?.let { cards[it] }
                val profile = bill.cardId?.let { profiles[it] }
                val issuerCode = ref.banks.firstOrNull { it.displayName == bill.institutionSnapshot }?.code
                val bankCode = profile?.bankCode ?: issuerCode?.takeIf { profile?.mode == RepaymentFxMode.ISSUER_AUTO }
                val bank = bankCode?.let(banks::get)
                // 今日指导价：本行手动录入 > 中国银行官方牌价 > 通用汇率（只能算估算）。
                val officialQuote = officialQuotes.filter { it.foreignCurrency == bill.currency }.maxByOrNull { it.quotedAt }
                val manualQuotes = data.quotes.filter {
                    it.manual && it.bankCode == bankCode && it.foreignCurrency == bill.currency &&
                        it.baseCurrency == "CNY" && it.quoteType == FxQuoteType.BANK_SPOT_SELL
                }
                val latestManual = manualQuotes.maxByOrNull { it.quotedAt }
                // 近 30 日估值序列：方向「1 外币 = X CNY」（与旧 fx_rates 缓存一致）。
                val valuationRows = data.valuation[bill.currency].orEmpty()
                val latestValuation = valuationRows.maxByOrNull { it.asOf }
                val source = when {
                    latestManual != null -> FxQuoteSource.MANUAL
                    officialQuote != null -> FxQuoteSource.BOC_OFFICIAL
                    latestValuation != null -> FxQuoteSource.VALUATION_ESTIMATE
                    else -> FxQuoteSource.NONE
                }
                val rate = when (source) {
                    FxQuoteSource.MANUAL -> decimal(latestManual!!.normalizedRate)
                    FxQuoteSource.BOC_OFFICIAL -> decimal(officialQuote!!.normalizedRate)
                    FxQuoteSource.VALUATION_ESTIMATE -> BigDecimal.valueOf(latestValuation!!.rate)
                    else -> null
                }
                val estimate = source == FxQuoteSource.VALUATION_ESTIMATE
                val sourceLabel = when (source) {
                    FxQuoteSource.MANUAL -> "手动录入 · ${bank?.displayName ?: bankCode ?: "购汇银行"}"
                    FxQuoteSource.BOC_OFFICIAL -> "中国银行官方牌价 · ${quoteTime(officialQuote!!.quotedAt)}"
                    FxQuoteSource.VALUATION_ESTIMATE -> "通用汇率估算 · 非成交价"
                    else -> "尚未获取牌价"
                }
                val purchases = data.purchases.filter { it.statementId == bill.id }
                val reserved = purchases.filter { !it.usedForRepayment }.fold(BigDecimal.ZERO) { acc, row -> acc + decimal(row.foreignAmount) }.max(BigDecimal.ZERO)
                val held = ref.assets.filter {
                    it.accountId in debitAccountIds &&
                        it.positionType == xyz.mlxkj.cradwallet.data.entity.AccountPosition.TYPE_DEPOSIT &&
                        it.currency == bill.currency && it.confirmed
                }
                    .fold(BigDecimal.ZERO) { acc, row -> acc + BigDecimal.valueOf(row.amount ?: 0.0) }.max(BigDecimal.ZERO)
                /**
                 * 剩余待还金额（**主单位**）。
                 *
                 * `CreditCardStatement.remaining` 是最小货币单位的 Long（CNY 的分），
                 * 而 [calculateRepaymentCost] 与 [analyzeRates] 全都吃主单位。历史上
                 * 这里直接 `BigDecimal.valueOf(remaining)`，于是一笔 100.00 的账单
                 * 被算成 10000.00——购汇成本、区间分析、建议全部跟着大 100 倍
                 * （2026-10-14 用户报障，已由 `FxRepaymentAmountTest` 钉住）。
                 */
                val remaining = Amount.toMajor(bill.remaining, bill.currency)
                val cost = rate?.takeIf { it.signum() > 0 }?.let {
                    calculateRepaymentCost(RepaymentCostInput(
                        remaining,
                        if (profile?.mode == RepaymentFxMode.EXISTING_BALANCE) held else BigDecimal.ZERO,
                        reserved, it, decimal(profile?.fixedFeeCny), decimal(profile?.feeRate), decimal(profile?.discountCny)
                    ))
                }
                /**
                 * 近 N 日的相对高低区间。
                 *
                 * **只用通用汇率 API 的序列**：银行卖出价和中间价差着一个点差，
                 * 把中国银行卖出价塞进中间价序列里比百分位，会永远显示「偏高」。
                 * 因此「区间位置」由同一口径的估值序列决定，「今日价格数值」由中行牌价给出，
                 * 两者在界面上分开标注，不混为一谈。
                 */
                fun analysis(days: Long, rule: RateWindowRule): RateAnalysis? {
                    val current = latestValuation?.let { BigDecimal.valueOf(it.rate) } ?: return null
                    val dated: List<Pair<LocalDate, BigDecimal>> = valuationRows
                        .mapNotNull { row -> row.asOf.let { it to BigDecimal.valueOf(row.rate) } }
                        .filter { (date, _) -> !date.isBefore(today.minusDays(days - 1)) }
                    val span = dated.map { it.first }.distinct().count()
                    return analyzeRates(current, dated.map { pair -> pair.second }, cost?.purchaseForeign ?: remaining, rule, span)
                }
                val seven = analysis(7, WINDOW_7_DAY)
                val thirty = analysis(30, WINDOW_30_DAY)
                val dueDate = if (bill.dueDate > 0) Instant.ofEpochMilli(bill.dueDate).atZone(ZoneId.systemDefault()).toLocalDate() else null
                val daysToDue = dueDate?.let { Duration.between(today.atStartOfDay(), it.atStartOfDay()).toDays() } ?: Long.MAX_VALUE
                val label = thirty?.takeIf { it.sufficient }?.label ?: seven?.label.orEmpty()
                FxAssistantRow(
                    bill, card, issuerCode?.let(banks::get), bank, profile,
                    when (source) {
                        FxQuoteSource.MANUAL -> latestManual
                        FxQuoteSource.BOC_OFFICIAL -> officialQuote
                        else -> null
                    },
                    estimate, source, sourceLabel,
                    officialQuote?.normalizedRate?.let(::decimal), officialQuote?.quotedAt,
                    held, reserved, cost,
                    seven, thirty, daysToDue,
                    if (bill.id < 0) "尚未出账：已按当前外币欠款开始跟踪走势，账单生成后再登记购汇。"
                    else if (daysToDue == Long.MAX_VALUE) "尚未配置还款日，请先完善卡片资料。"
                    else urgencyAdvice(daysToDue, label), purchases,
                    data.alerts.filter { it.statementId == bill.id }
                )
            }
            .sortedWith(compareBy<FxAssistantRow> {
                when {
                    it.daysToDue < 0 -> 0
                    it.daysToDue == 0L -> 1
                    it.daysToDue <= 3 -> 2
                    it.thirty?.label in setOf("较优", "历史最低") || it.seven?.label in setOf("较优", "历史最低") -> 3
                    else -> 4
                }
            }.thenBy { it.statement.dueDate })
        return FxAssistantState(
            rows = rows,
            banks = ref.banks,
            pendingProfiles = rows.count { it.profile == null || it.profile.mode == RepaymentFxMode.PENDING },
            message = note,
            officialUpdatedAt = officialQuotes.maxByOrNull { it.quotedAt }?.quotedAt,
            officialCurrencies = officialQuotes.map { it.foreignCurrency }.distinct().size,
            refreshingOfficial = busy,
            officialNote = official,
        )
    }

    /** 牌价时间的展示格式：`MM-dd HH:mm`，避免跨年歧义又不用写年份。 */
    private fun quoteTime(millis: Long): String =
        SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(Date(millis))

    /**
     * 刷新中国银行官方牌价。
     *
     * 失败时不清除任何历史价格：界面继续使用最近一次缓存并标出缓存时间，
     * 提示语里也写明失败原因，用户可自行到银行渠道核对或手动录入。
     */
    fun refreshOfficial() = viewModelScope.launch {
        if (refreshingOfficial.value) return@launch
        refreshingOfficial.value = true
        val result = bocSource.fetch()
        if (result.error == null) {
            val inserted = repository.saveOfficialQuotes(result.rows, System.currentTimeMillis())
            officialNote.value = if (inserted > 0) {
                "已更新中国银行牌价 ${result.rows.size} 个币种（新增 $inserted 条）"
            } else {
                "中国银行牌价没有变化（仍为 ${quoteTime(repository.officialUpdatedAt() ?: System.currentTimeMillis())} 的报价）"
            }
        } else {
            val cached = repository.officialUpdatedAt()
            officialNote.value = if (cached == null) {
                "获取中国银行牌价失败：${result.error}。暂无缓存，可在下方手动录入。"
            } else {
                "获取中国银行牌价失败：${result.error}。继续使用 ${quoteTime(cached)} 的缓存。"
            }
        }
        refreshingOfficial.value = false
    }

    fun clearOfficialNote() { officialNote.value = null }

    fun saveProfile(cardId: Long, mode: String, bank: String?, fixed: String, percent: String, discount: String) = viewModelScope.launch {
        runCatching {
            repository.saveProfile(RepaymentFxProfile(cardId, mode, bank, decimal(fixed).toPlainString(), decimal(percent).divide(BigDecimal(100)).toPlainString(), decimal(discount).toPlainString()))
        }.onSuccess { message.value = "购汇方式已保存" }.onFailure { message.value = it.message }
    }

    fun addQuote(bank: String, currency: String, raw: String, unit: Int) = viewModelScope.launch {
        repository.addManualQuote(bank, currency, raw, unit, System.currentTimeMillis())
            .onSuccess { message.value = "银行现汇卖出价已记录" }.onFailure { message.value = it.message }
    }

    fun addPurchase(row: FxAssistantRow, foreign: String, cny: String, fee: String, discount: String, notes: String) = viewModelScope.launch {
        if (row.statement.id < 0) { message.value = "当前欠款尚未出账，可先查看走势；账单生成后再登记购汇"; return@launch }
        val bank = row.bank?.code
        if (bank == null) { message.value = "请先配置购汇银行"; return@launch }
        repository.recordPurchase(row.statement, bank, foreign, cny, fee, discount, System.currentTimeMillis(), notes)
            .onSuccess { message.value = "实际购汇已记录，账单仍需单独确认还款" }.onFailure { message.value = it.message }
    }

    fun setUsed(id: Long, used: Boolean) = viewModelScope.launch { repository.markUsed(id, used) }
    fun reverse(id: Long, reason: String) = viewModelScope.launch {
        repository.reversePurchase(id, reason).onSuccess { message.value = "已冲正并保留原始记录" }.onFailure { message.value = it.message }
    }
    fun saveAlerts(statementId: Long, target: String?, seven: Boolean, thirty: Boolean, urgent: Boolean, overdue: Boolean) = viewModelScope.launch {
        if (statementId < 0) { message.value = "未出账欠款会自动跟踪，账单提醒将在出账后开放"; return@launch }
        listOf("TARGET" to (target?.takeIf { decimal(it).signum() > 0 }), "SEVEN_GOOD" to null, "THIRTY_GOOD" to null, "DUE_3" to null, "OVERDUE" to null)
            .zip(listOf(target?.let { decimal(it).signum() > 0 } ?: false, seven, thirty, urgent, overdue))
            .forEach { (entry, enabled) -> repository.saveAlertRule(FxAlertRule(statementId = statementId, ruleType = entry.first, targetRate = entry.second, enabled = enabled)) }
        message.value = "提醒设置已保存"
    }
    fun clearMessage() { message.value = null }
}
