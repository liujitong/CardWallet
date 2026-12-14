package xyz.mlxkj.cradwallet.ui.wallet

import xyz.mlxkj.cradwallet.data.amount.Amount
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import xyz.mlxkj.cradwallet.data.entity.Bank
import xyz.mlxkj.cradwallet.data.entity.Card
import xyz.mlxkj.cradwallet.data.entity.CardFace
import xyz.mlxkj.cradwallet.data.entity.CardFaceType
import xyz.mlxkj.cradwallet.data.entity.CardOrganization
import xyz.mlxkj.cradwallet.data.entity.CardOrganizationLogo
import xyz.mlxkj.cradwallet.data.entity.CardType
import xyz.mlxkj.cradwallet.data.repository.BankRepository
import xyz.mlxkj.cradwallet.data.repository.CardLevelRepository
import xyz.mlxkj.cradwallet.data.repository.CardRepository
import xyz.mlxkj.cradwallet.data.repository.CreditAccountRepository
import xyz.mlxkj.cradwallet.data.repository.LogoRepository
import javax.inject.Inject

/**
 * 一张「非主卡面」的草稿：**副卡**或**套卡的另一个卡组织版本**。
 *
 * 这两件事在 5.0 里是同一种东西（同一张逻辑卡下的另一张卡面），所以共用一份
 * 草稿类型，界面不给它们写两套分支——只有 [isSupplementary] 一个标记不同。
 */
data class FaceDraft(
    val id: Long = 0L,
    val cardNumber: String = "",
    val cardName: String = "",
    val cardOrganization: CardOrganization = CardOrganization.UNIONPAY,
    val cardLevel: String? = null,
    /** true = 副卡（账务同样归本卡）；false = 套卡的另一个卡组织版本。 */
    val isSupplementary: Boolean = false,
)

/** 表单 UI 状态 */
data class CardFormState(
    val id: Long = 0,
    val institution: String = "",
    val cardNumber: String = "",
    val cardName: String = "",
    val cardType: CardType = CardType.DEBIT,
    val cardOrganization: CardOrganization = CardOrganization.UNIONPAY,
    val cardLevel: String? = null,
    val baseCurrency: String = "CNY",
    val cardFaceType: CardFaceType = CardFaceType.PRESET,
    val cardFaceImage: ByteArray? = null,
    /**
     * 除主卡面之外的其它卡面。
     *
     * 主卡面由上面那组卡号 / 卡种 / 卡组织 / 等级 / 卡面图字段承载（这样绝大多数
     * 单卡用户看到的表单和以前一模一样），这里只放剩下的——**一套取值口径，
     * 不做两份表单**。
     */
    val extraFaces: List<FaceDraft> = emptyList(),
    /** 用户删掉的既有卡面 id：保存时写墓碑，不物理删除。 */
    val removedFaceIds: List<Long> = emptyList(),
    // 信用卡字段
    val billingDay: Int? = null,
    val repaymentDay: Int? = null,
    /** 年费（最小货币单位）。 */
    val annualFeeMinor: Long? = null,
    val feeWaiverCondition: String? = null,
    val annualFeeCycleStartMonth: Int = 1,
    /** 年费消费门槛（最小货币单位）。 */
    val annualFeeSpendThresholdMinor: Long? = null,
    val annualFeeTransactionThreshold: Int? = null,
    val annualFeeWaiverOperator: String = Card.ANNUAL_FEE_OPERATOR_AND,
    val notes: String? = null,
    val lifecycleStatus: String = "ACTIVE",
    val createdAt: Long = 0L,
    // 表单状态
    val isEditMode: Boolean = false,
    val isSaving: Boolean = false,
    val saveSuccess: Boolean = false,
    val errorMessage: String? = null
)

@HiltViewModel
class AddEditCardViewModel @Inject constructor(
    private val repository: CardRepository,
    private val creditAccountRepository: CreditAccountRepository,
    private val bankRepository: BankRepository,
    private val logoRepository: LogoRepository,
    private val cardLevelRepository: CardLevelRepository,
    savedStateHandle: SavedStateHandle
) : ViewModel() {

    private val cardId: Long = savedStateHandle.get<Long>("cardId") ?: 0L

    private val _formState = MutableStateFlow(CardFormState())
    val formState: StateFlow<CardFormState> = _formState.asStateFlow()

    /** 数据库中的银行列表，用于下拉选择 */
    val banks: StateFlow<List<Bank>> = bankRepository.getAllBanks()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** 数据库中的卡组织 Logo 列表，用于下拉选择 */
    val logos: StateFlow<List<CardOrganizationLogo>> = logoRepository.getAllLogos()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** 数据库中所有卡组织等级（含 organization 字段，按当前表单卡组织过滤） */
    private val allLevels = cardLevelRepository.observeAll()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** 当前所选卡组织可选的等级名称（由用户在卡组织管理中维护） */
    val availableLevelNames: StateFlow<List<String>> =
        combine(_formState, allLevels) { state, levels ->
            levels.filter { it.organization == state.cardOrganization.name }
                .map { it.levelName }
        }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /**
     * 卡组织名 → 该组织下的等级名。
     *
     * 「其它卡面」每张各有自己的卡组织，等级选项必须按**它自己**的组织取，
     * 不能沿用主卡面那份 [availableLevelNames]——那会让银联的等级出现在 VISA 的
     * 下拉里。收成一张表，界面按行取。
     */
    val levelNamesByOrganization: StateFlow<Map<String, List<String>>> = allLevels
        .map { levels ->
            // 等级表的 `organization` 存的就是**卡组织代码字符串**（如 "VISA"），
            // 与 `CardOrganization.name` 同源，不是枚举本身——别再写成 `.name`。
            levels.groupBy { it.organization }
                .mapValues { (_, rows) -> rows.map { it.levelName } }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    init {
        if (cardId > 0) {
            loadCard(cardId)
        }
    }

    private fun loadCard(id: Long) {
        viewModelScope.launch {
            val card = repository.getCardByIdOnce(id)
            // 卡面已经不在 Card 上：一次取齐全部卡面，第一张（按 sortOrder, id）
            // 回填到表单的卡面字段，其余进「其它卡面」。没有卡面（迁移失败/数据损坏）
            // 时字段留空，界面不会崩。
            val faces = repository.facesOf(id)
            val face = faces.firstOrNull()
            card?.let {
                _formState.value = CardFormState(
                    id = it.id,
                    institution = it.institution,
                    cardNumber = face?.cardNumber ?: "",
                    cardName = face?.cardName ?: "",
                    cardType = it.cardType,
                    cardOrganization = face?.cardOrganization ?: CardOrganization.UNIONPAY,
                    cardLevel = face?.cardLevel,
                    baseCurrency = it.baseCurrency,
                    cardFaceType = face?.cardFaceType ?: CardFaceType.PRESET,
                    cardFaceImage = face?.cardFaceImage,
                    extraFaces = faces.drop(1).map { f ->
                        FaceDraft(
                            id = f.id,
                            cardNumber = f.cardNumber,
                            cardName = f.cardName,
                            cardOrganization = f.cardOrganization,
                            cardLevel = f.cardLevel,
                            isSupplementary = f.isSupplementary,
                        )
                    },
                    billingDay = it.billingDay,
                    repaymentDay = it.repaymentDay,
                    annualFeeMinor = it.annualFeeMinor,
                    feeWaiverCondition = it.feeWaiverCondition,
                    annualFeeCycleStartMonth = it.annualFeeCycleStartMonth,
                    annualFeeSpendThresholdMinor = it.annualFeeSpendThresholdMinor,
                    annualFeeTransactionThreshold = it.annualFeeTransactionThreshold,
                    annualFeeWaiverOperator = it.annualFeeWaiverOperator,
                    notes = it.notes,
                    lifecycleStatus = it.lifecycleStatus,
                    createdAt = it.createdAt,
                    isEditMode = true
                )
            }
        }
    }

    // ─── 表单字段更新方法 ───

    fun updateInstitution(value: String) = update { it.copy(institution = value) }
    fun updateCardNumber(value: String) = update { it.copy(cardNumber = value.replace("\\s".toRegex(), "")) }
    fun updateCardName(value: String) = update { it.copy(cardName = value) }
    fun updateCardType(value: CardType) = update { it.copy(cardType = value) }
    /**
     * 切换卡组织：若当前等级不属于新组织的等级列表，则清空等级待用户重选，
     * 避免跨组织残留无意义的等级（旧代码/自定义文本同理，由用户显式重选）。
     */
    fun updateCardOrganization(value: CardOrganization) = update { state ->
        val stillValid = state.cardLevel != null &&
                allLevels.value.any { it.organization == value.name && it.levelName == state.cardLevel }
        if (stillValid || state.cardLevel == null) {
            state.copy(cardOrganization = value)
        } else {
            state.copy(cardOrganization = value, cardLevel = null)
        }
    }
    fun updateCardLevel(value: String?) = update { it.copy(cardLevel = value) }
    fun updateBaseCurrency(value: String) = update { it.copy(baseCurrency = value) }
    fun updateCardFaceType(value: CardFaceType) = update { it.copy(cardFaceType = value) }
    fun updateCardFaceImage(value: ByteArray?) = update { it.copy(cardFaceImage = value) }
    fun updateBillingDay(value: Int?) = update { it.copy(billingDay = value) }
    fun updateRepaymentDay(value: Int?) = update { it.copy(repaymentDay = value) }
    fun updateAnnualFee(value: Long?) = update { it.copy(annualFeeMinor = value) }
    fun updateFeeWaiverCondition(value: String?) = update { it.copy(feeWaiverCondition = value) }
    fun updateAnnualFeeCycleStartMonth(value: Int) = update { it.copy(annualFeeCycleStartMonth = value.coerceIn(1, 12)) }
    fun updateAnnualFeeSpendThreshold(value: Long?) = update { it.copy(annualFeeSpendThresholdMinor = value) }
    fun updateAnnualFeeTransactionThreshold(value: Int?) = update { it.copy(annualFeeTransactionThreshold = value) }
    fun updateAnnualFeeWaiverOperator(value: String) = update { it.copy(annualFeeWaiverOperator = value) }
    fun updateNotes(value: String?) = update { it.copy(notes = value) }
    fun updateLifecycleStatus(value: String) = update { it.copy(lifecycleStatus = value) }

    // ─── 其它卡面（副卡 / 套卡的另一个卡组织版本） ───
    //
    // 这两个需求在 5.0 里是**同一种结构**（同一逻辑卡下的多张卡面），所以只有
    // 一个「加一张卡面」的动作 + 一个「这是副卡」的开关。不要在这里分出两个入口：
    // 一旦分成「加副卡」「加套卡」，底下就又变成两套逻辑，迟早对不上。

    fun addExtraFace() = update { it.copy(extraFaces = it.extraFaces + FaceDraft()) }

    /**
     * 删掉第 [index] 张其它卡面。
     *
     * 数据库里真实存在的（`id > 0`）要记进 [CardFormState.removedFaceIds]，
     * 保存时写墓碑——**不能只从草稿里去掉**，那样重新进页面它又回来了。
     * 主卡面不在这份列表里，所以不存在「把最后一张卡面删掉」的情况：
     * 逻辑卡永远至少有一张卡面。
     */
    fun removeExtraFace(index: Int) = update { state ->
        val face = state.extraFaces.getOrNull(index) ?: return@update state
        state.copy(
            extraFaces = state.extraFaces.filterIndexed { i, _ -> i != index },
            removedFaceIds = if (face.id > 0L) state.removedFaceIds + face.id
            else state.removedFaceIds,
        )
    }

    fun updateExtraFace(index: Int, transform: (FaceDraft) -> FaceDraft) = update { state ->
        if (index !in state.extraFaces.indices) state
        else state.copy(
            extraFaces = state.extraFaces.mapIndexed { i, f -> if (i == index) transform(f) else f }
        )
    }

    fun updateExtraCardNumber(index: Int, value: String) =
        updateExtraFace(index) { it.copy(cardNumber = value.filterNot { ch -> ch.isWhitespace() }) }

    fun updateExtraCardName(index: Int, value: String) =
        updateExtraFace(index) { it.copy(cardName = value) }

    /** 换卡组织时清掉等级：等级是按卡组织维护的列表，跨组织残留没有意义。 */
    fun updateExtraOrganization(index: Int, value: CardOrganization) =
        updateExtraFace(index) { it.copy(cardOrganization = value, cardLevel = null) }

    fun updateExtraLevel(index: Int, value: String?) =
        updateExtraFace(index) { it.copy(cardLevel = value) }

    fun updateExtraSupplementary(index: Int, value: Boolean) =
        updateExtraFace(index) { it.copy(isSupplementary = value) }

    /** 保存卡片（逻辑卡）+ 同步它的主卡面（实体卡） */
    fun save() {
        val state = _formState.value
        // 基本验证
        if (state.institution.isBlank()) {
            _formState.value = state.copy(errorMessage = "请选择发卡银行")
            return
        }
        if (state.cardNumber.isBlank()) {
            _formState.value = state.copy(errorMessage = "请输入卡号")
            return
        }
        if (state.cardName.isBlank()) {
            _formState.value = state.copy(errorMessage = "请输入卡种名称")
            return
        }
        // 其它卡面：卡号与卡种名都不能空。空着一半的卡面画不出卡，也认不出是哪张，
        // 留着只会让用户以后在卡包里看到一张白卡。
        state.extraFaces.forEachIndexed { index, face ->
            val where = if (face.isSupplementary) "第 ${index + 1} 张副卡" else "第 ${index + 1} 个卡面版本"
            if (face.cardNumber.isBlank()) {
                _formState.value = state.copy(errorMessage = "$where：请输入卡号")
                return
            }
            if (face.cardName.isBlank()) {
                _formState.value = state.copy(errorMessage = "$where：请输入卡种名称")
                return
            }
        }

        viewModelScope.launch {
            _formState.value = _formState.value.copy(isSaving = true, errorMessage = null)
            try {
                // Card 上已经没有卡号/卡种/卡组织/等级/卡面，只写逻辑卡本身。
                val card = Card(
                    id = if (state.isEditMode) state.id else 0,
                    institution = state.institution,
                    cardType = state.cardType,
                    baseCurrency = state.baseCurrency,
                    annualFeeMinor = if (state.cardType == CardType.CREDIT) state.annualFeeMinor else null,
                    feeWaiverCondition = if (state.cardType == CardType.CREDIT) state.feeWaiverCondition else null,
                    annualFeeCycleStartMonth = state.annualFeeCycleStartMonth,
                    annualFeeSpendThresholdMinor = if (state.cardType == CardType.CREDIT) state.annualFeeSpendThresholdMinor else null,
                    annualFeeTransactionThreshold = if (state.cardType == CardType.CREDIT) state.annualFeeTransactionThreshold else null,
                    annualFeeWaiverOperator = state.annualFeeWaiverOperator,
                    notes = state.notes?.takeIf { it.isNotBlank() },
                    lifecycleStatus = state.lifecycleStatus,
                    createdAt = if (state.isEditMode && state.createdAt > 0) state.createdAt else System.currentTimeMillis(),
                    updatedAt = System.currentTimeMillis()
                )

                // 先落逻辑卡，拿到它的 id，再写/更新主卡面。
                val cardId = if (state.isEditMode) {
                    repository.update(card)
                    state.id
                } else {
                    repository.insert(card)
                }

                val existing = repository.primaryFaceOf(cardId)
                val face = CardFace(
                    id = existing?.id ?: 0,
                    cardId = cardId,
                    cardNumber = state.cardNumber,
                    cardName = state.cardName,
                    cardOrganization = state.cardOrganization,
                    cardLevel = state.cardLevel,
                    cardFaceType = state.cardFaceType,
                    cardFaceImage = state.cardFaceImage,
                    // 既有卡面保留副卡标记与排序，不要因为编辑主卡信息而翻掉它
                    isSupplementary = existing?.isSupplementary ?: false,
                    sortOrder = existing?.sortOrder ?: 0
                )
                if (existing != null) repository.updateFace(face) else repository.insertFace(face)

                // 账单日 / 还款日属于**结算账户**，不在这里写到卡上（卡上已经没这两列了）。
                // 顺便保证新卡有自己的账户——没有它，这张卡没有任何地方可以存金额。
                repository.getCardByIdOnce(cardId)?.let { saved ->
                    creditAccountRepository.ensureOwnAccount(
                        saved,
                        if (saved.cardType == CardType.CREDIT) state.billingDay else null,
                        if (saved.cardType == CardType.CREDIT) state.repaymentDay else null
                    )
                }

                // 其它卡面：先墓碑用户删掉的，再按表单顺序 upsert。
                // 顺序不能反——先 upsert 再墓碑的话，如果某条刚好复用同一个 id
                // （同一会话里删了又加），墓碑会把刚写进去的那行盖掉。
                state.removedFaceIds.forEach { repository.deleteFace(it) }
                state.extraFaces.forEachIndexed { index, draft ->
                    val row = CardFace(
                        id = draft.id,
                        cardId = cardId,
                        cardNumber = draft.cardNumber,
                        cardName = draft.cardName,
                        cardOrganization = draft.cardOrganization,
                        cardLevel = draft.cardLevel,
                        // 其它卡面固定走程序化卡面：实拍图是「这张塑料卡长什么样」，
                        // 只有主卡面需要（也是唯一会被压缩/上传得动的一张大图）。
                        cardFaceType = CardFaceType.PRESET,
                        isSupplementary = draft.isSupplementary,
                        // +1：主卡面占 0，其它卡面按表单顺序排后面。
                        sortOrder = index + 1,
                    )
                    if (draft.id > 0L) repository.updateFace(row) else repository.insertFace(row)
                }

                _formState.value = _formState.value.copy(isSaving = false, saveSuccess = true)
            } catch (e: Exception) {
                _formState.value = _formState.value.copy(
                    isSaving = false,
                    errorMessage = "保存失败: ${e.message}"
                )
            }
        }
    }

    fun clearError() {
        _formState.value = _formState.value.copy(errorMessage = null)
    }

    private inline fun update(transform: (CardFormState) -> CardFormState) {
        _formState.value = transform(_formState.value)
    }
}
