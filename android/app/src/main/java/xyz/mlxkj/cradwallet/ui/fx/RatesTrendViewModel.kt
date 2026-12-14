package xyz.mlxkj.cradwallet.ui.fx

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import xyz.mlxkj.cradwallet.data.amount.Amount
import xyz.mlxkj.cradwallet.data.currency.CurrencyCatalog
import xyz.mlxkj.cradwallet.data.currency.ExchangeRateRepository
import xyz.mlxkj.cradwallet.data.currency.FxSettingsStore
import xyz.mlxkj.cradwallet.data.currency.RateQuote
import xyz.mlxkj.cradwallet.data.currency.RateWindow
import xyz.mlxkj.cradwallet.data.entity.ActiveCurrencyPair
import xyz.mlxkj.cradwallet.data.fxrepayment.WINDOW_30_DAY
import xyz.mlxkj.cradwallet.data.fxrepayment.WINDOW_7_DAY
import xyz.mlxkj.cradwallet.data.fxrepayment.analyzeRates
import xyz.mlxkj.cradwallet.data.fxrepayment.RateAnalysis
import xyz.mlxkj.cradwallet.data.repository.AssetRepository
import java.math.BigDecimal
import java.time.LocalDate
import javax.inject.Inject

/** 走势窗口：标签 + 天数 + 与外币还款助手**同一组**样本门槛。 */
enum class TrendWindow(val label: String, val days: Int) {
    SEVEN("近 7 日", 7),
    THIRTY("近 30 日", 30);

    val rule get() = if (this == SEVEN) WINDOW_7_DAY else WINDOW_30_DAY
}

/** 一个币种在某一窗口下的完整快照：实时价 + 序列 + 结论。 */
data class TrendRow(
    val currency: String,
    val live: RateQuote?,
    val series: List<RateQuote>,
    val analysis: RateAnalysis?,
    val error: String? = null
)

data class RatesTrendState(
    val pairs: List<ActiveCurrencyPair> = emptyList(),
    val currencies: List<String> = emptyList(),
    val selected: String? = null,
    val window: TrendWindow = TrendWindow.THIRTY,
    val row: TrendRow? = null,
    val loading: Boolean = false,
    val enabled: Boolean = true
) {
    /** 没有外币可看时的空状态文案。 */
    val emptyHint: String
        get() = if (enabled) "目前没有带外币余额或欠款的账户，也就没有需要折算的币种。"
        else "汇率换算已关闭：打开「汇率 API 设置」里的开关后才会显示走势。"
}

/**
 * 「汇率走势」页的状态持有者：实时汇率 + 近 7/30 日序列，**一律不落库**。
 *
 * 与 PC 端 `ui/pages/rates.py` 同源：两端用同一组窗口门槛
 * （`WINDOW_7_DAY` / `WINDOW_30_DAY`），所以同一个币种在两端看到的结论一致。
 *
 * 三条不可让的语义：
 * 1. 方向是「1 外币 = X 人民币」——[ExchangeRateRepository] 的报价本身就是这个方向，
 *    界面不做倒数，也不做二次换算；
 * 2. 取不到就是没有：失败的币种 [TrendRow.error] 记原因，**绝不**退回旧值或 1:1；
 * 3. 样本不够就明说「历史数据不足」，不拿 3 天冒充一个月。
 */
@HiltViewModel
class RatesTrendViewModel @Inject constructor(
    private val assetRepository: AssetRepository,
    private val exchangeRates: ExchangeRateRepository,
    private val fxSettingsStore: FxSettingsStore
) : ViewModel() {

    private val _state = MutableStateFlow(RatesTrendState())
    val state: StateFlow<RatesTrendState> = _state.asStateFlow()

    private var loadJob: Job? = null

    /** 用户手动选择的币种；没选过就自动选第一个。 */
    private var pinned: String? = null

    init {
        viewModelScope.launch {
            combine(
                assetRepository.observeActivePairs(),
                fxSettingsStore.settings
            ) { pairs, settings -> pairs to settings.enabled }
                .collect { (pairs, enabled) ->
                    val currencies = pairs.map { it.currency }.distinct().sorted()
                    val selected = pinned?.takeIf { it in currencies } ?: currencies.firstOrNull()
                    val changed = _state.value.currencies != currencies ||
                        _state.value.selected != selected ||
                        _state.value.enabled != enabled
                    _state.value = _state.value.copy(
                        pairs = pairs,
                        currencies = currencies,
                        selected = selected,
                        enabled = enabled
                    )
                    if (changed) load()
                }
        }
    }

    fun selectCurrency(currency: String) {
        if (currency == _state.value.selected) return
        pinned = currency
        _state.value = _state.value.copy(selected = currency)
        load()
    }

    fun selectWindow(window: TrendWindow) {
        if (window == _state.value.window) return
        _state.value = _state.value.copy(window = window)
        load()
    }

    /** 重新拉取：换窗口、换币种、以及用户点「重新获取」都走这里。 */
    fun load() {
        loadJob?.cancel()
        val currency = _state.value.selected ?: return
        val window = _state.value.window
        if (!_state.value.enabled) {
            _state.value = _state.value.copy(row = null, loading = false)
            return
        }
        loadJob = viewModelScope.launch {
            _state.value = _state.value.copy(loading = true, row = null)
            val live = runCatching { exchangeRates.rate(currency, "CNY", LocalDate.now()) }.getOrNull()
            val series = runCatching {
                exchangeRates.windowStats(
                    currency, "CNY",
                    if (window == TrendWindow.SEVEN) RateWindow.LAST_7_DAYS else RateWindow.LAST_30_DAYS
                ).samples
            }.getOrNull().orEmpty()

            val rates = series.map { BigDecimal.valueOf(it.rate) }
            val analysis = live?.let { quote ->
                // 样本覆盖天数：序列里不同日期的个数。跨度不足时 analyzeRates 自己会说
                // 「历史数据不足」，这里不提前替它下结论。
                val span = series.map { it.asOf }.distinct().size
                analyzeRates(
                    current = BigDecimal.valueOf(quote.rate),
                    samples = rates,
                    purchaseAmount = BigDecimal.ONE,
                    rule = window.rule,
                    spanDays = span
                )
            }
            _state.value = _state.value.copy(
                loading = false,
                row = TrendRow(
                    currency = currency,
                    live = live,
                    series = series,
                    analysis = analysis,
                    error = if (live == null) "没有取到 ${currency} 对人民币的汇率，稍后重试或检查汇率设置。" else null
                )
            )
        }
    }
}
