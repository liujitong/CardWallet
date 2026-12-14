package xyz.mlxkj.cradwallet.ui.asset

import xyz.mlxkj.cradwallet.data.amount.Amount
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import xyz.mlxkj.cradwallet.data.repository.CreditAccountRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import xyz.mlxkj.cradwallet.data.currency.CurrencyCatalog
import xyz.mlxkj.cradwallet.data.currency.ExchangeRateRepository
import xyz.mlxkj.cradwallet.data.entity.Bank
import xyz.mlxkj.cradwallet.data.entity.AccountPosition
import xyz.mlxkj.cradwallet.data.entity.Card
import xyz.mlxkj.cradwallet.data.entity.FinancialAccount
import xyz.mlxkj.cradwallet.data.entity.CardFace
import xyz.mlxkj.cradwallet.data.entity.BankCreditLimit
import xyz.mlxkj.cradwallet.data.entity.Loan
import xyz.mlxkj.cradwallet.data.entity.Investment
import xyz.mlxkj.cradwallet.data.repository.BankCreditLimitRepository
import xyz.mlxkj.cradwallet.data.repository.AssetRepository
import xyz.mlxkj.cradwallet.data.repository.BalanceChange
import xyz.mlxkj.cradwallet.data.repository.BalanceChangeOutcome
import xyz.mlxkj.cradwallet.data.repository.BankRepository
import xyz.mlxkj.cradwallet.data.repository.CardRepository
import xyz.mlxkj.cradwallet.data.repository.InvestmentRepository
import xyz.mlxkj.cradwallet.data.repository.LoanRepository
import java.math.BigDecimal
import javax.inject.Inject

/**
 * 一条「卡片 × 币种」的资产视图。
 *
 * 套卡组内同一币种只产出一条（金额在组主卡名下），因此银行汇总与总资产天然只计一次；
 * 从组内任意一张卡进入看到的都是同一个账户、同一笔金额。
 */
data class AssetRow(
    /** 头寸：金额的**唯一**来源（DB 28 起金额挂在账户上）。 */
    val position: AccountPosition,
    /** 它所属的账户：银行名、本位币、卡片归属都从这里来。 */
    val fin: FinancialAccount,
    val linked: Boolean = true,
    /** 该账户下 id 最小的卡；账户没有卡（贷款/投资/卡全注销）时为 0。 */
    val ownerCardId: Long = 0,
    val cardName: String = "",
    val tailNumber: String = "",
    /** 组主卡的本位币，用来标出「主账户」并把外币账户排在后面。 */
    val baseCurrency: String = "",
    val cardChanged: Boolean = false,
    val cardIds: List<Long> = emptyList(),
    /**
     * 组内各卡的展示名，格式「卡名 尾号xxxx · 卡组织」，**顺序与 [cardIds] 一致**。
     *
     * 卡包列表据此把「与哪张卡共享」写清楚；卡组织也带上，是因为同名卡（如两张「银联白金卡」）
     * 只靠尾号不好认。
     */
    val memberLabels: List<String> = emptyList(),
    /** 该子账户是否已落库。本位币占位行（金额尚未配置过）为 false，没有可移除的实体。 */
    val stored: Boolean = true
) {
    /** 兼容读取点：`row.account.x` 仍然可用，值就是头寸。 */
    val account: AccountPosition get() = position

    val bankName: String get() = fin.institutionName.ifBlank { fin.name.ifBlank { "未关联银行" } }

    /** 是否与其它套卡共用同一个金额 */
    val shared: Boolean get() = cardIds.size > 1

    /** 是否是组主卡的本位币账户（主账户）。 */
    val primaryCurrency: Boolean get() = position.currency.equals(baseCurrency, true)

    /** 外币账户 = 币种与本位币不同。 */
    val foreign: Boolean get() = !primaryCurrency

    /** 币种展示文案，如 `CNY 人民币`。 */
    val currencyLabel: String get() = CurrencyCatalog.label(position.currency)

    /** 能否移除：只有落库的、非本位币的外币子账户可以移除。 */
    val removable: Boolean get() = stored && foreign
}

data class CurrencyTotal(val currency: String, val deposits: BigDecimal, val debts: BigDecimal) {
    val net: BigDecimal get() = deposits - debts
    val label: String get() = CurrencyCatalog.label(currency)
}

/**
 * 一个套卡组（或一张独立卡片）在资产页上的卡片单元，内含它的全部币种子账户。
 */
data class AssetGroup(
    /** 分组的聚合键（账户 id），全局唯一。LazyColumn 的 key 必须用它——
     *  不能用 [ownerCardId]：无卡账户的 ownerCardId 一律是 0，银行名下有
     *  ≥2 个无卡账户（迁移建的 CREDIT 账户、投资账户）时 key 重复，
     *  Compose 直接抛 `Key "group:0" was already used`（6.0.0-4 真机复现）。 */
    val accountId: Long,
    val ownerCardId: Long,
    val cardIds: List<Long>,
    val bankName: String,
    /** 账户在库里的名字（`financial_accounts.name`）。**多张卡共用同一个账户时**
     *  卡片块用它当标题：显示「碰巧排第一」那张卡的名字会误导——用户点开看到的
     *  是整个账户的卡片列表，不是那一张卡（6.0.0-6 用户截图指出）。 */
    val accountName: String,
    val cardName: String,
    val tailNumber: String,
    val kind: String,
    val baseCurrency: String,
    val linked: Boolean,
    val cardChanged: Boolean,
    val memberLabels: List<String>,
    val rows: List<AssetRow>
) {
    /** 是否与其它套卡共用账户 */
    val shared: Boolean get() = cardIds.size > 1

    /**
     * 是不是「卡片类」账户（信用卡 / 储蓄卡）。
     *
     * 贷款与投资账户**也带头寸、也参与总览合计**，但它们各自有专属区块
     * （「贷款」「投资」）负责渲染；留在卡片区会让同一笔钱显示两遍
     * ——6.0.0-6 用户截图：招商的投资 7705.74 在「卡片」和「投资」各出现一次，
     * 而且卡片区那块因为没卡，标题退化成机构名、尾号是空的。
     */
    val isCardAccount: Boolean
        get() = kind == FinancialAccount.TYPE_CREDIT || kind == FinancialAccount.TYPE_DEPOSIT

    val baseRow: AssetRow? get() = rows.firstOrNull { it.primaryCurrency } ?: rows.firstOrNull()
    val foreignRows: List<AssetRow> get() = rows.filter { it.foreign }
    val pending: Int get() = rows.count { !it.position.confirmed }
}

data class BankAssets(
    val bankName: String,
    val groups: List<AssetGroup>
) {
    val rows: List<AssetRow> get() = groups.flatMap { it.rows }

    /**
     * 「卡片」区只画**卡片类**账户（信用卡 / 储蓄卡）。
     *
     * 贷款与投资的账户同样在 [groups] 里（它们的头寸要参与 [totals] 与总览合计），
     * 但它们各有专属区块，再在卡片区画一次就是同一笔钱显示两遍（6.0.0-6 用户截图）。
     */
    val cardGroups: List<AssetGroup> get() = groups.filter { it.isCardAccount }

    /**
     * 按币种合计。**直接由头寸算出**——不再需要「先把统一账户欠款 merge 回来」
     * 这一步（`mergeUnifiedDebts` 已删除）。那个「两套来源再合并」的结构是
     * 4.0.3 与 5.0.0 两次漏算的共同根源。
     */
    val totals: List<CurrencyTotal> get() = calculateTotals(rows.map { it.position })
    val pending: Int get() = rows.count { !it.position.confirmed }
}

/** 把「一个账户 × 一个币种」的行聚合成「一个账户一个单元」的展示结构。 */
fun groupAssetRows(rows: List<AssetRow>): List<AssetGroup> = rows.groupBy { it.fin.id }
    .map { (_, list) ->
        val first = list.first()
        AssetGroup(
            accountId = first.fin.id,
            ownerCardId = first.ownerCardId,
            cardIds = first.cardIds,
            bankName = first.bankName,
            accountName = first.fin.name,
            cardName = first.cardName,
            tailNumber = first.tailNumber,
            kind = first.fin.accountType,
            baseCurrency = first.baseCurrency,
            linked = first.linked,
            cardChanged = first.cardChanged,
            memberLabels = first.memberLabels,
            rows = list.sortedWith(compareBy({ !it.primaryCurrency }, { it.position.currency }))
        )
    }

fun groupByBank(groups: List<AssetGroup>): List<BankAssets> = groups.groupBy { it.bankName }
    .map { (name, gs) -> BankAssets(name, gs) }.sortedBy { it.bankName }

/** 便捷重载（名称不同，避免 JVM 擦除冲突）：直接从行聚合到按银行分组。 */
fun groupRowsByBank(rows: List<AssetRow>): List<BankAssets> = groupByBank(groupAssetRows(rows))

/**
 * 按币种把**头寸**合计成 [CurrencyTotal]。
 *
 * 头寸是金额的唯一来源，所以这里不需要任何「再补一个来源进来」的参数。
 * 贷款本金与信用卡欠款一起算进 `debts` 一侧——它们都是欠出去的钱；
 * 投资本金进 `deposits` 一侧——它是持有的资产。迁移只给**未结清**的贷款与
 * 投资建头寸，所以这里不必再按 `settled` 过滤一次。
 */
fun calculateTotals(positions: List<AccountPosition>): List<CurrencyTotal> = positions
    .filter { it.confirmed && it.amountMinor != null }
    .groupBy { CurrencyCatalog.normalize(it.currency) }
    .map { (currency, rows) ->
        // 金额一律是最小单位的整数，先按整数求和再一次性还原成主单位——
        // 不经过 double，就不会出现 1000.10 - 200.05 = 800.049999… 那种尾差。
        fun sum(vararg types: String) = rows.filter { it.positionType in types }
            .fold(BigDecimal.ZERO) { total, row -> total + Amount.toMajor(row.amountMinor!!, currency) }
        CurrencyTotal(
            currency,
            sum(AccountPosition.TYPE_DEPOSIT, AccountPosition.TYPE_INVESTMENT_PRINCIPAL),
            sum(AccountPosition.TYPE_DEBT, AccountPosition.TYPE_LOAN_PRINCIPAL)
        )
    }.sortedBy { it.currency }

/**
 * 构建资产行：**一个账户 × 一个币种 = 一行**。
 *
 * DB 28 起金额挂在账户上（`account_positions`），所以资产页由**账户**驱动。
 * 账户下的卡只提供展示信息（卡名 / 尾号 / 「共享」标记），**不再决定金额归属**——
 * 这正是 6.0.0 要删掉的那层间接。
 *
 * 三个行为差异，都是有意的：
 *
 * 1. **没有卡但有余额的账户也会出现**（统一账户名下卡全注销、贷款、投资）。
 *    旧模型里这种账户的欠款要靠 `mergeUnifiedDebts` 补回来，漏一个分支就是
 *    「明明欠着钱，资产页当这家银行不存在」——4.0.3 与 5.0.0 各踩过一次。
 *    但**没有卡、且没有任何非零头寸**的账户不显示：那是卡片并账 / 套卡共享之后
 *    被腾空的历史账户，画出来只会是「¥0 / 待配置」的噪音（6.0.0-5）。
 * 2. **只显示真实存在的头寸**：账户没有头寸的币种不再造「本位币占位行」。
 *    占位行只给**有卡**的账户（新卡还没录欠款时需要那个入口）；
 *    无卡账户没有任何地方能让用户「配置」它，不给占位行。
 * 3. **不再有套卡并账**：套卡在 DB 26 就已经是「一张逻辑卡多个卡面」，
 *    成员卡本来就共用一个账户，没有任何东西需要并。
 */
fun buildAssetRows(
    accounts: List<FinancialAccount>,
    cards: List<Card>,
    positions: List<AccountPosition>,
    facesByCard: Map<Long, List<CardFace>>
): List<AssetRow> {
    val cardsByAccount = cards.filter { it.accountId != null }.groupBy { it.accountId!! }
    val positionsByAccount = positions.groupBy { it.accountId }
    return accounts.filter { it.deletedAt == null }
        // 无卡账户只有**带非零金额的头寸**才出现。
        //
        // 背景：卡片并入统一账户 / 套卡共享之后，被腾空的原账户按设计**保留**
        // （账户是账务主体，历史账单与还款挂在它上面），于是库里会积累一批
        // 「没有任何卡」的账户。它们以前会以「人民币 ¥0」乃至「待配置」的形式
        // 出现在资产页与银行详情页里——用户既看不懂也无从处理（6.0.0-5 复现：
        // 招商名下 6 个这样的块）。
        //
        // 有真实余额（非零）的无卡账户照常显示，一分钱都不会被藏起来。
        .filter { fin ->
            val members = cardsByAccount[fin.id].orEmpty()
            if (members.isNotEmpty()) return@filter true
            positionsByAccount[fin.id].orEmpty().any { it.amount != null && it.amount != 0.0 }
        }
        .flatMap { fin ->
        // 代表卡只从**正 id** 里挑。历史上拆套卡用过负数 id（29→30 已改回正数），
        // 而负 id 比任何正数都小 —— `sortedBy { it.id }.first()` 会选中它，
        // 结果资产页点这个账户打不开卡片（6.0.0-8 用户实测）。留一道防御，
        // 免得日后再有别的路径写进异常 id。
        val members = cardsByAccount[fin.id].orEmpty().sortedBy { it.id }
        // 展示与点击必须是同一张卡，否则会出现「看到的是 A、点开是 B」：
        // 与 ownerCardId 一样只取正 id 的卡。
        val head = members.firstOrNull { it.id > 0L }
        val headFace = head?.let { facesByCard[it.id]?.firstOrNull() }
        val stored = positionsByAccount[fin.id].orEmpty()
        // 占位行只给**有卡**的账户：新卡还没录欠款时需要一个录入入口；
        // 无卡账户没有任何地方能让用户「配置」它，占位行纯是噪音。
        val visible = if (stored.isEmpty() && fin.carriesDebt && members.isNotEmpty()) {
            listOf(placeholderPosition(fin))
        } else {
            stored
        }
        visible
            .sortedWith(compareBy({ !it.currency.equals(fin.baseCurrency, true) }, { it.currency }))
            .map { position ->
                AssetRow(
                    position = position,
                    fin = fin,
                    ownerCardId = head?.id ?: 0L,
                    linked = true,
                    cardName = headFace?.cardName?.takeIf { it.isNotBlank() }
                        ?: fin.institutionName.ifBlank { fin.name },
                    tailNumber = headFace?.tailNumber?.takeIf { it.isNotBlank() } ?: "",
                    baseCurrency = fin.baseCurrency,
                    cardChanged = members.any {
                        it.cardType != head?.cardType || it.institution != head?.institution
                    },
                    cardIds = members.map { it.id },
                    memberLabels = members.map { card ->
                        val faceName = facesByCard[card.id]?.firstOrNull()?.cardName?.takeIf { it.isNotBlank() }
                        faceName?.let { "${card.institution} · $it" } ?: card.institution
                    },
                    stored = stored.isNotEmpty(),
                )
            }
    }
}

/**
 * 账户还没有任何头寸时给一个「金额未知」的占位行。
 *
 * [AccountPosition.amount] 为 null 表示**未知**，绝不当作零；`stored = false`
 * 让界面知道这一行还不能「移除」。
 */
private fun placeholderPosition(fin: FinancialAccount) = AccountPosition(
    accountId = fin.id,
    positionType = AccountPosition.TYPE_DEBT,
    currency = fin.baseCurrency,
    amountMinor = null,
    confirmed = false,
    label = "",
    updatedAt = fin.updatedAt,
)

@HiltViewModel
class AssetViewModel @Inject constructor(
    private val assetRepository: AssetRepository,
    private val cardRepository: CardRepository,
    bankRepository: BankRepository,
    loanRepository: LoanRepository,
    investmentRepository: InvestmentRepository,
    private val creditLimitRepository: BankCreditLimitRepository,
    val exchangeRates: ExchangeRateRepository,
    private val creditAccountRepository: CreditAccountRepository
) : ViewModel() {
    val error = MutableStateFlow<String?>(null)
    val saving = MutableStateFlow(false)

    /** 一次性提示（如外币账户清零被自动移除），界面消费后清除。 */
    val notice = MutableStateFlow<String?>(null)

    fun clearNotice() {
        notice.value = null
    }
    val bankMap: StateFlow<Map<String, Bank>> = bankRepository.getAllBanks()
        .map { banks -> banks.associateBy { it.displayName } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())
    val cards: StateFlow<List<Card>> = cardRepository.getAllCards()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /**
     * 全量卡面，按 cardId 分组。资产页一张卡的名字/尾号/卡组织都来自卡面，
     * 一次性用 [CardRepository.observeFacesOfMany] 查齐，列表/循环里**不要**逐卡查询。
     */
    val cardFaces: StateFlow<Map<Long, List<CardFace>>> =
        cards.flatMapLatest { list ->
            // 空分支的 emptyMap() 必须写全类型参数：只写 `emptyMap()` 会被推断成
            // Map<Nothing, Nothing>，与另一支合并后 flatMapLatest 只能推出 Map<*, *>，
            // 下游 `cardFaces[id]?.firstOrNull()` 就全部失去类型。
            if (list.isEmpty()) flowOf(emptyMap<Long, List<CardFace>>())
            else cardRepository.observeFacesOfMany(list.map { it.id })
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    /**
     * 资产页由**账户**驱动。
     *
     * 旧模型是「按卡」的：金额挂卡上，统一账户的欠款得再补一次，于是有两套来源。
     * 现在遍历账户、取其头寸就行——**没有第二套来源**。
     */
    private val allAccounts: StateFlow<List<FinancialAccount>> = creditAccountRepository
        .observeAccounts()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val rows: StateFlow<List<AssetRow>> =
        combine(
            allAccounts,
            cards,
            assetRepository.observeAll(),
            cardFaces
        ) { accounts, cardList, positions, faces ->
            buildAssetRows(accounts, cardList, positions, faces)
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val groups: StateFlow<List<AssetGroup>> = rows
        .map { groupAssetRows(it) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /**
     * 按银行分组。
     *
     * 不再需要「把统一账户欠款补回这家银行」那一步：欠款现在就是账户下的头寸，
     * 而账户本来就会出现在这里——**连一张在用卡都没有的账户也不会漏**。
     */
    val banks: StateFlow<List<BankAssets>> = groups
        .map { groupByBank(it) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    // 贷款 / 投资的**列表**仍然单独展示，但它们的金额不再另算一份汇总：
    // 未结清的贷款与投资在迁移里已经有了自己的账户与头寸，资产页的合计直接由头寸
    // 得出，再按 `loans` / `investments` 加一遍就是同一笔钱数两次。

    val activeLoans: StateFlow<List<Loan>> = loanRepository.observeActive()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val activeInvestments: StateFlow<List<Investment>> = investmentRepository.observeActive()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val creditLimits: StateFlow<List<BankCreditLimit>> = creditLimitRepository.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /**
     * 授信额度可视化数据：每家银行的已用额度按今日汇率折算到该行授信币种，再按币种分组。
     *
     * **为什么放在 ViewModel 而不是 Composable**：折算要经汇率仓库（挂起调用），
     * 写成界面里的 `LaunchedEffect` 会让「先渲染空、再异步填」成为常态，
     * 而且每次重组都可能取消上一次还没跑完的计算，结果就是**卡片永远不出现**。
     * 这里用 flow 串行算完再交给界面，界面只负责渲染一个稳定的列表。
     */
    val creditFacilities: StateFlow<List<CurrencyFacility>> = flow {
        combine(creditLimits, banks) { limits, bankList -> limits to bankList }
            .collect { (limits, bankList) ->
                emit(buildCreditFacilities(limits, bankList, exchangeRates))
            }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    // 授信的**写入**不在这里：它属于「基础资料与服务 → 银行授信额度」那一页。
    // 以前本类有一份 `saveCreditLimit`，与那一份并存的结果是两套语义不一致
    // （这里保存会连带清掉该行其它币种），删掉它——写入口只允许有一个。

    /** 仅持有中（未赎回）的投资条目数量，用于资产页跳投资 Tab 时显示计数。 */
    val activeInvestmentCount: StateFlow<Int> = investmentRepository.observeActive()
        .map { it.size }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    /** 仅持有中（未结清）的贷款条目数量，用于资产页跳贷款 Tab 时显示计数。 */
    val activeLoanCount: StateFlow<Int> = loanRepository.observeActive()
        .map { it.size }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    /** 新增外币子账户（默认待配置），不影响本位币账户，也不做任何汇率折算。 */
    /** 给某个**账户**加一个币种头寸。卡不再持有金额，所以入口键是账户。 */
    fun addCurrency(accountId: Long, currency: String, onAdded: () -> Unit = {}) {
        if (saving.value) return
        saving.value = true
        error.value = null
        viewModelScope.launch {
            try {
                assetRepository.addCurrencyPosition(accountId, currency)
                onAdded()
            } catch (e: CancellationException) {
                throw e
            } catch (e: IllegalArgumentException) {
                error.value = e.message
            } catch (e: IllegalStateException) {
                error.value = e.message ?: "新增币种账户失败，请重试"
            } catch (e: Exception) {
                error.value = "新增币种账户失败，原数据未改变，请重试。"
            } finally {
                saving.value = false
            }
        }
    }

    /** 移除外币子账户。本位币账户不允许移除（仓库层会拒绝）。 */
    /** 移除一个外币头寸。账户本位币那条不允许移除（仓库层会拒绝）。 */
    fun removeCurrency(position: AccountPosition, baseCurrency: String, onRemoved: () -> Unit = {}) {
        if (saving.value) return
        saving.value = true
        error.value = null
        viewModelScope.launch {
            try {
                assetRepository.removeCurrencyPosition(position, baseCurrency)
                onRemoved()
            } catch (e: CancellationException) {
                throw e
            } catch (e: IllegalStateException) {
                error.value = e.message
            } catch (e: Exception) {
                error.value = "移除失败，账户未改变，请重试。"
            } finally {
                saving.value = false
            }
        }
    }

    fun save(position: AccountPosition, input: String, mode: BalanceChange, onSaved: () -> Unit) {
        if (saving.value) return
        saving.value = true
        error.value = null
        viewModelScope.launch {
            try {
                val outcome = assetRepository.changeBalance(position, input, mode)
                if (outcome == BalanceChangeOutcome.REMOVED_ZERO_BALANCE) {
                    notice.value = "${CurrencyCatalog.label(position.currency)} 账户余额已归零并自动移除，如需可重新添加。"
                }
                onSaved()
            } catch (e: CancellationException) {
                throw e
            } catch (e: IllegalArgumentException) {
                error.value = e.message
            } catch (e: IllegalStateException) {
                error.value = e.message ?: "保存失败，请重试"
            } catch (e: Exception) {
                error.value = "保存失败，原金额未被清空，请重试。"
            } finally {
                saving.value = false
            }
        }
    }
}
