package xyz.mlxkj.cradwallet.ui.profile

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import xyz.mlxkj.cradwallet.data.entity.CardFace
import xyz.mlxkj.cradwallet.data.entity.CardType
import xyz.mlxkj.cradwallet.data.repository.CardRepository
import xyz.mlxkj.cradwallet.data.repository.CreditAccountRepository
import xyz.mlxkj.cradwallet.data.repository.DetachResult
import xyz.mlxkj.cradwallet.data.repository.ManagedCard
import xyz.mlxkj.cradwallet.data.repository.ShareAccountResult
import xyz.mlxkj.cradwallet.data.repository.ShareCandidate
import xyz.mlxkj.cradwallet.data.repository.SharedAccountSummary
import javax.inject.Inject

/**
 * 「我的 → 基础资料与服务 → 账户管理」。
 *
 * 只管**用户自己把两张卡关联起来**的那类共用账户（≥2 张卡共用一个账户，且该行
 * 没开银行级统一账户）。银行级统一账户有自己的开关（银行管理页），不在这里动——
 * 两处同时能改同一份数据只会让口径打架。
 *
 * 2026-09-26：卡片详情页里那个「账户共享」区块搬到这里了。它原本挂在卡片页，
 * 但那里已经有「归属的统一账户」入口，**两张平行的入口指向同一份关联**，
 * 用户分不清「共享 vs 统一」有什么区别；账户相关的操作统一回到这一个页面。
 */
@HiltViewModel
class AccountManagementViewModel @Inject constructor(
    private val creditAccountRepository: CreditAccountRepository,
    private val cardRepository: CardRepository,
) : ViewModel() {

    private val _accounts = MutableStateFlow<List<SharedAccountSummary>>(emptyList())
    val accounts: StateFlow<List<SharedAccountSummary>> = _accounts.asStateFlow()

    private val faces: StateFlow<Map<Long, List<CardFace>>> =
        cardRepository.getOpenCardsByType(CardType.CREDIT)
            .flatMapLatest { cards ->
                if (cards.isEmpty()) flowOf(emptyMap())
                else cardRepository.observeFacesOfMany(cards.map { it.id })
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    /**
     * 可以发起「与其他卡共享账户」的信用卡（全部在用信用卡）。
     *
     * 先选哪一张是自由的；第二步能选谁由 [loadShareCandidates] 决定——
     * 能不能共享是**银行约束**（同一家银行、另一张卡），不是用户拍脑袋的地方。
     */
    val sourceCards: StateFlow<List<ShareCandidate>> = combine(
        cardRepository.getOpenCardsByType(CardType.CREDIT), faces
    ) { cards, facesByCard ->
        cards.map { card ->
            val face = facesByCard[card.id]?.firstOrNull()
            val name = face?.cardName?.takeIf { it.isNotBlank() } ?: card.institution
            val tail = face?.tailNumber?.takeIf { it.isNotBlank() }
            ShareCandidate(
                cardId = card.id,
                title = name,
                subtitle = buildList {
                    add(card.institution)
                    tail?.let { add("尾号$it") }
                    face?.let { add(it.cardOrganization.name) }
                }.joinToString(" · ")
            )
        }.sortedBy { it.title }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** 第二步的候选卡（与 [cardId] 同行的其他信用卡）。 */
    private val _shareCandidates = MutableStateFlow<List<ShareCandidate>>(emptyList())
    val shareCandidates: StateFlow<List<ShareCandidate>> = _shareCandidates.asStateFlow()

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    /** 一次性提示（Snackbar），读完即清。 */
    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    init {
        refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            _accounts.value = creditAccountRepository.sharedAccounts()
        }
    }

    /** 可加入 [accountId] 的候选卡：查完交给界面弹选择框。 */
    fun loadCandidates(accountId: Long, onReady: (List<ShareCandidate>) -> Unit) {
        viewModelScope.launch {
            onReady(creditAccountRepository.joinCandidatesFor(accountId))
        }
    }

    /**
     * 把 [card] 移出它所在的共用账户。
     *
     * [takeOver] 是「这张卡带走多少欠款」（币种 → 金额），由用户在对话框里填；
     * 不带走就传空或 0，欠款仍留在共用账户上。
     */
    fun detach(card: ManagedCard, takeOver: Map<String, Double>) {
        viewModelScope.launch {
            _busy.value = true
            runCatching { creditAccountRepository.detachFromShared(card.cardId, takeOver) }
                .onSuccess { result ->
                    _message.value = detachMessage(card, result)
                    refresh()
                }
                .onFailure { error ->
                    _message.value = error.message ?: "移出失败"
                }
            _busy.value = false
        }
    }

    fun join(card: ShareCandidate, account: SharedAccountSummary) {
        viewModelScope.launch {
            _busy.value = true
            runCatching { creditAccountRepository.joinAccount(card.cardId, account.accountId) }
                .onSuccess { result ->
                    _message.value = when {
                        result.alreadyShared -> "「${card.title}」已经在这个账户上了"
                        result.archivedPositions > 0 ->
                            "「${card.title}」已加入「${account.accountName}」；它原来账户上的金额已归档（账户上本来就有这笔账，相加会算重）"
                        else -> "「${card.title}」已加入「${account.accountName}」"
                    }
                    refresh()
                }
                .onFailure { error -> _message.value = error.message ?: "加入失败" }
            _busy.value = false
        }
    }

    /** 下一步能跟谁共享：查完交给界面弹第二步选择框。 */
    fun loadShareCandidates(cardId: Long, onReady: (List<ShareCandidate>) -> Unit) {
        viewModelScope.launch {
            val list = creditAccountRepository.shareCandidatesFor(cardId)
            _shareCandidates.value = list
            onReady(list)
        }
    }

    /**
     * 把 [source] 这张卡的账务并到 [target] 所在的账户上。
     *
     * 金额怎么搬由仓储决定（目标账户已有同币种时不相加，原那条归档，避免算重），
     * 这里只负责把结果说清楚——**搬了几条、归档了几条**必须在提示里出现，
     * 否则用户看到「金额没变」会以为操作失败了。
     */
    fun shareAccounts(source: ShareCandidate, target: ShareCandidate) {
        viewModelScope.launch {
            _busy.value = true
            runCatching { creditAccountRepository.shareAccountWith(source.cardId, target.cardId) }
                .onSuccess { result -> _message.value = shareMessage(source, target, result); refresh() }
                .onFailure { error -> _message.value = error.message ?: "共享失败" }
            _busy.value = false
        }
    }

    fun consumeMessage() {
        _message.value = null
    }

    private fun shareMessage(
        source: ShareCandidate,
        target: ShareCandidate,
        result: ShareAccountResult
    ): String = buildString {
        if (result.alreadyShared) {
            append("「${source.title}」与「${target.title}」本来就在同一个账户上")
            return@buildString
        }
        append("「${source.title}」已与「${target.title}」共用「${result.targetAccountName}」")
        if (result.movedPositions > 0) append("，搬过去 ${result.movedPositions} 条金额")
        if (result.archivedPositions > 0) {
            append("；目标账户已有同币种的金额，原来的 ${result.archivedPositions} 条已归档（相加会算重）")
        }
    }

    private fun detachMessage(card: ManagedCard, result: DetachResult): String {
        val base = "「${card.title}」已移出，现在用自己的账户记账"
        val taken = result.takenCurrencies
        if (taken.isEmpty()) return "$base；欠款仍记在原来的共用账户上"
        val tail = when (result.remainingCards) {
            1 -> "；共用账户现在只剩一张卡，不再算共用账户了"
            else -> ""
        }
        return "$base；带走了 ${taken.joinToString("、")} 的欠款$tail"
    }
}
