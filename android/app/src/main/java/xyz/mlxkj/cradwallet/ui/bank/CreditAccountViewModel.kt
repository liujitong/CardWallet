package xyz.mlxkj.cradwallet.ui.bank

import xyz.mlxkj.cradwallet.data.amount.Amount
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import xyz.mlxkj.cradwallet.data.entity.Bank
import xyz.mlxkj.cradwallet.data.entity.BankRewardPoint
import xyz.mlxkj.cradwallet.data.entity.CardFace
import xyz.mlxkj.cradwallet.data.entity.FinancialAccount
import xyz.mlxkj.cradwallet.data.repository.CardRepository
import xyz.mlxkj.cradwallet.data.repository.CreditAccountRepository
import xyz.mlxkj.cradwallet.data.repository.EnableDecisions
import xyz.mlxkj.cradwallet.data.repository.EnablePreview
import xyz.mlxkj.cradwallet.data.repository.DisablePreview
import xyz.mlxkj.cradwallet.data.repository.DisableDecisions
import xyz.mlxkj.cradwallet.data.repository.DisableDecision
import javax.inject.Inject

/**
 * 银行详情里「信用卡账务模式」的开关与迁移预览。
 *
 * 单独成 ViewModel 而不是塞进 `BankManagementViewModel`：后者已经很大，
 * 而统一账户涉及预览→确认→事务执行三段状态，混在一起会让「银行表单」和
 * 「账务迁移」互相污染（改个名字都可能触发一次预览重算）。
 */
@HiltViewModel
class CreditAccountViewModel @Inject constructor(
    private val repository: CreditAccountRepository,
    private val cardRepository: CardRepository,
) : ViewModel() {

    private val _preview = MutableStateFlow<EnablePreview?>(null)
    val preview: StateFlow<EnablePreview?> = _preview.asStateFlow()

    private val _disablePreview = MutableStateFlow<DisablePreview?>(null)
    val disablePreview: StateFlow<DisablePreview?> = _disablePreview.asStateFlow()

    private val _account = MutableStateFlow<FinancialAccount?>(null)
    val account: StateFlow<FinancialAccount?> = _account.asStateFlow()

    private val _points = MutableStateFlow<List<BankRewardPoint>>(emptyList())
    val points: StateFlow<List<BankRewardPoint>> = _points.asStateFlow()

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    /** 进入对话框时拉一次：当前账户、积分，并把预览算好但不落库。 */
    fun load(bank: Bank) {
        viewModelScope.launch {
            // 「该行现有的账户」要按统一口径取：迁移后每张卡都有自己的账户，
            // 用 activeAccountOf 会把按卡管理的银行也显示成一个统一账户。
            _account.value = repository.unifiedAccountOfBank(bank.code)
            _points.value = repository.pointsOf(bank.code)
            _preview.value = if (bank.creditAccountMode == Bank.CARD_MODE_UNIFIED) null
            else repository.previewEnable(bank)
        }
    }

    fun consumeMessage() { _message.value = null }

    // 「两张卡共享账户」的界面入口 2026-09-26 从卡片详情页搬到了
    // 「我的 → 基础资料与服务 → 账户管理」：那里同时能建、能加、能拆，
    // 卡片页只保留「归属账户」一个入口。原先的 shareXXX 随之删掉——
    // 留着就又是两个入口指向同一件事，而口径由
    // CreditAccountRepository.shareAccountWith / shareCandidatesFor 独自持有。

    // ---------------------------------------------------------- 账户详情页

    private val _balances = MutableStateFlow<List<xyz.mlxkj.cradwallet.data.entity.AccountPosition>>(emptyList())
    val balances: StateFlow<List<xyz.mlxkj.cradwallet.data.entity.AccountPosition>> =
        _balances.asStateFlow()

    private val _activeMembers = MutableStateFlow<List<xyz.mlxkj.cradwallet.data.entity.Card>>(emptyList())
    val activeMembers: StateFlow<List<xyz.mlxkj.cradwallet.data.entity.Card>> = _activeMembers.asStateFlow()

    private val _historicMembers = MutableStateFlow<List<xyz.mlxkj.cradwallet.data.entity.Card>>(emptyList())
    val historicMembers: StateFlow<List<xyz.mlxkj.cradwallet.data.entity.Card>> =
        _historicMembers.asStateFlow()

    private val _statements = MutableStateFlow<List<xyz.mlxkj.cradwallet.data.entity.CreditCardStatement>>(emptyList())
    val statements: StateFlow<List<xyz.mlxkj.cradwallet.data.entity.CreditCardStatement>> =
        _statements.asStateFlow()

    private val _limits = MutableStateFlow<List<xyz.mlxkj.cradwallet.data.entity.BankCreditLimit>>(emptyList())
    val limits: StateFlow<List<xyz.mlxkj.cradwallet.data.entity.BankCreditLimit>> = _limits.asStateFlow()

    /** 成员卡（含历史注销）的卡面：名字/尾号/卡组织都在 [CardFace] 上，详情页据此外显。 */
    private val _faces = MutableStateFlow<Map<Long, List<CardFace>>>(emptyMap())
    val faces: StateFlow<Map<Long, List<CardFace>>> = _faces.asStateFlow()

    /** 卡片详情页用：这张卡所属的统一账户（null 表示按卡管理）。 */
    private val _memberAccount = MutableStateFlow<FinancialAccount?>(null)
    val memberAccount: StateFlow<FinancialAccount?> = _memberAccount.asStateFlow()

    /** 账户详情页的保存：改名与统一日期。改完立即重载，界面马上反映。 */
    fun saveAccount(accountId: Long, name: String, billingDay: Int?, repaymentDay: Int?) {
        viewModelScope.launch {
            _busy.value = true
            runCatching { repository.updateAccountDetails(accountId, name, billingDay, repaymentDay) }
                .onSuccess {
                    loadAccount(accountId)
                    _message.value = "已保存"
                }
                .onFailure { _message.value = "保存失败：${it.message ?: "未知错误"}" }
            _busy.value = false
        }
    }

    /**
     * 直接登记某个币种的当前欠款；金额为留空表示「金额未知」。
     *
     * 账户开启时源数据本来未确认的币种，迁移后仍然是未知——这里给用户一个
     * 明确补录的入口，而不是让账户页永远显示「暂无欠款记录」。
     */
    fun setDebt(accountId: Long, currency: String, amountText: String) {
        viewModelScope.launch {
            val trimmed = amountText.trim()
            val amount = if (trimmed.isEmpty()) null
            else Amount.parse(trimmed, currency)
            runCatching {
                repository.setDebt(accountId, currency, amount)
                loadAccount(accountId)
                _message.value = if (amount == null) "已标记为金额未知" else "已记录欠款"
            }.onFailure { _message.value = "保存失败：${it.message ?: "未知错误"}" }
        }
    }

    fun loadForCard(cardId: Long) {
        // 必须是「统一账户」而不是「任何归属账户」：迁移后每张卡都有自己的账户，
        // 用 accountOfCard 会让每张卡都显示成归属某个账户，等于把日期也交出去了。
        viewModelScope.launch { _memberAccount.value = repository.unifiedAccountOfCard(cardId) }
    }

    /** 打开账户详情页时加载：一个账户的全部事实都在这里。 */
    fun loadAccount(accountId: Long) {
        viewModelScope.launch {
            val account = repository.accountById(accountId) ?: return@launch
            _account.value = account
            _balances.value = repository.balancesOf(accountId)
            val active = repository.activeMembers(accountId)
            val historic = repository.historicMembers(accountId)
            _activeMembers.value = active
            _historicMembers.value = historic
            val ids = (active + historic).map { it.id }
            // facesOfMany 已经按 cardId 分好组，不要再 groupBy 一次。
            _faces.value = cardRepository.facesOfMany(ids)
            _statements.value = repository.statementsOf(accountId)
            _limits.value = repository.creditLimitsOf(account.institutionCode)
            _points.value = repository.pointsOf(account.institutionCode)
        }
    }

    /**
     * 开启统一模式。
     *
     * 冲突没解决（账单日/还款日不一致且用户没给值）时直接拒绝执行——
     * 宁可让用户多填一次，也不能替他选一个还款日。
     */
    fun enable(bank: Bank, decisions: EnableDecisions) {
        viewModelScope.launch {
            _busy.value = true
            runCatching { repository.enable(bank, decisions) }
                .onSuccess { _ ->
                    _account.value = repository.unifiedAccountOfBank(bank.code)
                    _points.value = repository.pointsOf(bank.code)
                    _preview.value = null
                    _message.value = "已开启「${bank.displayName}」的信用卡统一账户"
                }
                .onFailure { _message.value = "开启失败：${it.message ?: "未知错误"}" }
            _busy.value = false
        }
    }

    /** First stage of closing: show balances and receiving cards, with no write. */
    fun previewDisable(bank: Bank) {
        viewModelScope.launch {
            runCatching { repository.previewDisable(bank) }
                .onSuccess { _disablePreview.value = it }
                .onFailure { _message.value = "无法准备关闭：${it.message ?: "未知错误"}" }
        }
    }

    fun disable(bank: Bank, decisions: DisableDecisions) {
        viewModelScope.launch {
            _busy.value = true
            runCatching { repository.disable(bank, decisions) }
                .onSuccess {
                    _account.value = null
                    _preview.value = repository.previewEnable(bank)
                    _disablePreview.value = null
                    _message.value = "已关闭统一账户；欠款已转移到承接卡，历史账单与还款完整保留"
                }
                .onFailure { _message.value = "关闭失败：${it.message ?: "未知错误"}" }
            _busy.value = false
        }
    }

    fun savePoint(bank: Bank, id: Long, name: String, amountText: String) {
        val amount = amountText.filter { it.isDigit() }.toLongOrNull() ?: return
        if (name.isBlank()) return
        viewModelScope.launch {
            repository.savePoint(
                BankRewardPoint(
                    id = id,
                    bankCode = bank.code,
                    bankName = bank.displayName,
                    name = name.trim(),
                    amount = amount,
                    updatedAt = System.currentTimeMillis()
                )
            )
            _points.value = repository.pointsOf(bank.code)
        }
    }

    fun deletePoint(point: BankRewardPoint) {
        viewModelScope.launch {
            repository.deletePoint(point)
            _points.value = repository.pointsOf(point.bankCode)
        }
    }
}
