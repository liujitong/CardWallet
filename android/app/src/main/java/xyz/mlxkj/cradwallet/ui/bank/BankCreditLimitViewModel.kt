package xyz.mlxkj.cradwallet.ui.bank

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import xyz.mlxkj.cradwallet.data.amount.Amount
import xyz.mlxkj.cradwallet.data.currency.CurrencyCatalog
import xyz.mlxkj.cradwallet.data.currency.ExchangeRateRepository
import xyz.mlxkj.cradwallet.data.entity.Bank
import xyz.mlxkj.cradwallet.data.entity.BankCreditLimit
import xyz.mlxkj.cradwallet.data.entity.Card
import xyz.mlxkj.cradwallet.data.entity.CardFace
import xyz.mlxkj.cradwallet.data.repository.AssetRepository
import xyz.mlxkj.cradwallet.data.repository.BankCreditLimitRepository
import xyz.mlxkj.cradwallet.data.repository.BankRepository
import xyz.mlxkj.cradwallet.data.repository.CardRepository
import xyz.mlxkj.cradwallet.data.repository.CreditAccountRepository
import xyz.mlxkj.cradwallet.ui.asset.AssetRow
import xyz.mlxkj.cradwallet.ui.asset.CurrencyFacility
import xyz.mlxkj.cradwallet.ui.asset.LIABILITY_TYPES
import xyz.mlxkj.cradwallet.ui.asset.buildAssetRows
import xyz.mlxkj.cradwallet.ui.asset.buildCreditFacilitiesByCode
import xyz.mlxkj.cradwallet.ui.asset.usedInCurrency
import java.math.BigDecimal
import javax.inject.Inject

/**
 * 一家「银行 × 币种」的授信与它的负债率。
 *
 * [limitMinor] 为 `null` 表示**这家银行这个币种还没配额度**——页面一样要把它列出来：
 * 用户只看得到「哪里还没配」，才谈得上补；届时 [ratio] 自然是 `null`（分母都没有），
 * 而不是假装成 0%。
 */
data class BankCreditRow(
    val bankCode: String,
    val bankName: String,
    val currency: String,
    /** 授信额度（最小货币单位）；`null` = 未配置。 */
    val limitMinor: Long?,
    /** 已用额度（主单位，已折算到 [currency]）。 */
    val used: BigDecimal,
    /** 已用额度是否算全了（外币缺今日汇率为 false）。 */
    val complete: Boolean
) {
    /** 授信额度（主单位）；未配置按 0 显示，但 **不要拿它算比例**。 */
    val limit: BigDecimal get() = limitMinor?.let { Amount.toMajor(it, currency) } ?: BigDecimal.ZERO
    val configured: Boolean get() = limitMinor != null

    /**
     * 负债率 = 已用 / 授信。
     *
     * 三种「算不出来」都返回 `null`：**没有额度**、**额度为 0**、**外币缺今日汇率**。
     * 它们都表示「不知道」，界面必须显示「—」而不是 0%。
     */
    val ratio: Float?
        get() = if (!configured || limit.signum() <= 0 || !complete) null
        else (used.toDouble() / limit.toDouble()).coerceIn(0.0, 1.0).toFloat()
}

/**
 * 银行授信额度管理（「基础资料与服务」里的独立入口）。
 *
 * ## 为什么要有单独的 ViewModel
 *
 * 以前配额度只有一个入口：**某张信用卡的详情页**。问题有两个：
 *
 * 1. **看不见全貌**：授信是银行给的、跨卡共享的东西，放在「一张卡」下面，
 *    用户根本不知道自己一共配了几家、哪家还没配（6.0.0 用户反馈）。
 * 2. **找不到入口**：管理、汇总是「设置」性质的一次性动作，却要从卡片往里钻两层。
 *
 * 这一页把「所有银行的授信 × 负债率」摊开，配、改、删都在同一处完成。
 *
 * ## 已用额度怎么来
 *
 * **只从头寸来**（`account_positions`）。欠款挂在**账户**上，账户带着机构代码
 * 与 `bank_credit_limits.bankCode` 同源按代码匹配——不是再数一遍卡片，也不是去读账单。
 * 币种之间不折算：[usedInCurrency] 把这家银行名下所有负债头寸按今日汇率折到该行授信的
 * 币种，缺汇率就标记 `complete = false`，界面显示「算不出来」而不是给个假数。
 */
@HiltViewModel
class BankCreditLimitViewModel @Inject constructor(
    private val limitRepository: BankCreditLimitRepository,
    private val assetRepository: AssetRepository,
    private val cardRepository: CardRepository,
    private val creditAccountRepository: CreditAccountRepository,
    bankRepository: BankRepository,
    private val exchangeRates: ExchangeRateRepository
) : ViewModel() {

    val error = MutableStateFlow<String?>(null)
    val saving = MutableStateFlow(false)

    /** 银行列表，给「选一家银行」用；用户自己加的银行同样在内。 */
    val banks: StateFlow<List<Bank>> = bankRepository.getAllBanks()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val limits: StateFlow<List<BankCreditLimit>> = limitRepository.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val accounts = creditAccountRepository.observeAccounts()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val cards: StateFlow<List<Card>> = cardRepository.getAllCards()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /**
     * 机构代码 → 这家银行名下的全部资产行。
     *
     * 这里只需要「金额」不需要「卡面」，所以第四参数传空表；
     * 复用 [buildAssetRows] 而不是自己写一遍遍历，是为了保证「哪些账户算有数据」
     * 这条规则与资产页完全一致。
     */
    private val rowsByCode: StateFlow<Map<String, List<AssetRow>>> = combine(
        accounts,
        cards,
        assetRepository.observeAll()
    ) { accountList, cardList, positions ->
        buildAssetRows(accountList, cardList, positions, emptyMap<Long, List<CardFace>>())
            .filter { it.fin.institutionCode.isNotBlank() }
            .groupBy { it.fin.institutionCode }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    /**
     * 各行明细：**已配置的**与**欠着钱但还没配**的都在这里。
     *
     * 折算要经汇率仓库（挂起调用），所以放在 ViewModel 里算完再交给界面——
     * 写在 Composable 的 `LaunchedEffect` 里会被重组取消，结果就是列表永远空的。
     */
    val rows: StateFlow<List<BankCreditRow>> = flow {
        combine(limits, rowsByCode) { l, m -> l to m }
            .collect { (limitList, map) -> emit(buildRows(limitList, map)) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** 按币种汇总（复用资产页那块环形图的数据结构）。 */
    val facilities: StateFlow<List<CurrencyFacility>> = flow {
        combine(limits, rowsByCode) { l, m -> l to m }
            .collect { (limitList, map) -> emit(buildCreditFacilitiesByCode(limitList, map, exchangeRates)) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /**
     * 保存一家银行某个币种的授信；填 0 等于移除这一条。
     *
     * **只动这一个币种**——同行的其它币种不受影响（早先在卡片页保存时会连带
     * 清掉整家银行，这是那一版的行为，管理页按币种独立）。
     */
    fun save(bank: Bank, currency: String, input: String, onSaved: () -> Unit) {
        if (saving.value) return
        val text = input.trim().replace(",", "")
        val value = text.toBigDecimalOrNull()
        if (value == null || value < BigDecimal.ZERO) {
            error.value = "请输入不小于 0 的授信额度"
            return
        }
        viewModelScope.launch {
            saving.value = true
            error.value = null
            try {
                val code = CurrencyCatalog.normalize(currency)
                if (value.signum() == 0) {
                    limitRepository.deleteRow(bank.code, code)
                } else {
                    limitRepository.save(
                        BankCreditLimit(
                            bankCode = bank.code,
                            bankName = bank.displayName,
                            currency = code,
                            amountMinor = Amount.fromMajor(value, code)
                        )
                    )
                }
                onSaved()
            } catch (_: Exception) {
                error.value = "授信额度保存失败，原数据未改变"
            } finally {
                saving.value = false
            }
        }
    }

    /** 移除一家银行某个币种的授信配置（墓碑，读路径立刻不再显示）。 */
    fun remove(row: BankCreditRow) {
        viewModelScope.launch {
            try {
                limitRepository.deleteRow(row.bankCode, row.currency)
            } catch (_: Exception) {
                error.value = "移除失败，请重试"
            }
        }
    }

    private suspend fun buildRows(
        limits: List<BankCreditLimit>,
        rowsByCode: Map<String, List<AssetRow>>
    ): List<BankCreditRow> {
        val out = mutableListOf<BankCreditRow>()
        val configured = mutableSetOf<String>()
        limits.forEach { limit ->
            val currency = CurrencyCatalog.normalize(limit.currency)
            configured += "${limit.bankCode}|$currency"
            val usage = usedInCurrency(currency, rowsByCode[limit.bankCode].orEmpty(), exchangeRates)
            out += BankCreditRow(limit.bankCode, limit.bankName, currency, limit.amountMinor, usage.first, usage.second)
        }
        // 欠着钱但还没配额度的银行也要列出来：用户得先看见「这家没配」，才谈得上补。
        // **零欠款不算欠**：库里正常的零外币欠款已经被移除，但本位币的 0 会保留
        // （表达「已结清」），拿它去催「未配置授信」是拿一个已经还清的币种烦人。
        rowsByCode.forEach { (code, rows) ->
            rows.filter {
                it.position.positionType in LIABILITY_TYPES &&
                    it.position.confirmed &&
                    it.position.amountMinor != null &&
                    it.position.amountMinor != 0L
            }
                .groupBy { CurrencyCatalog.normalize(it.position.currency) }
                .forEach { (currency, list) ->
                    if ("$code|$currency" in configured) return@forEach
                    // 没有目标币种时**不折算**：原币种多少就是多少，别凭空凑一个 CNY 数。
                    val used = list.fold(BigDecimal.ZERO) { sum, row ->
                        sum + Amount.toMajor(row.position.amountMinor!!, currency)
                    }
                    out += BankCreditRow(code, rows.first().bankName, currency, null, used, true)
                }
        }
        return out.sortedWith(compareBy({ it.currency }, { !it.configured }, { it.bankName }))
    }
}
