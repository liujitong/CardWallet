package xyz.mlxkj.cradwallet.ui.wallet

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import xyz.mlxkj.cradwallet.data.entity.AccountPosition
import xyz.mlxkj.cradwallet.data.entity.Bank
import xyz.mlxkj.cradwallet.data.entity.Card
import xyz.mlxkj.cradwallet.data.entity.CardFace
import xyz.mlxkj.cradwallet.data.entity.CardOrganizationLogo
import xyz.mlxkj.cradwallet.data.entity.CardType
import xyz.mlxkj.cradwallet.data.entity.CardWithFaces
import xyz.mlxkj.cradwallet.data.entity.withFaces
import xyz.mlxkj.cradwallet.data.repository.AssetRepository
import xyz.mlxkj.cradwallet.data.repository.BankRepository
import xyz.mlxkj.cradwallet.data.repository.CardRepository
import xyz.mlxkj.cradwallet.data.repository.CreditAccountRepository
import xyz.mlxkj.cradwallet.data.repository.UnifiedCardInfo
import xyz.mlxkj.cradwallet.data.repository.LogoRepository
import xyz.mlxkj.cradwallet.ui.asset.AssetRow
import xyz.mlxkj.cradwallet.ui.asset.buildAssetRows
import xyz.mlxkj.cradwallet.util.ImageUtils
import javax.inject.Inject

/**
 * 卡包列表上每张卡的资产摘要。
 *
 * 关键点：**套卡组的金额记在组主卡名下**，成员卡自己并没有账户行。
 * 所以这里必须按「组」解析账户再回填到组内每一张卡，否则成员卡会错误地显示「待配置」。
 */
data class CardAssetSummary(
    /** 主账户（本位币），套卡组内所有卡共用同一条。 */
    val primary: AccountPosition,
    /** 主账户是否已落库；false 表示金额还没配置过。 */
    val stored: Boolean,
    /** 是否与其它套卡共用账户。 */
    val shared: Boolean,
    val memberCount: Int,
    /** 组内各卡的展示名，格式「卡名 尾号xxxx · 卡组织」。 */
    val memberLabels: List<String>,
    /**
     * 该摘要所属卡所在的**信用卡统一账户**；null 表示这张卡按卡管理。
     *
     * 统一账户的欠款与额度都在账户上（开启时卡级欠款行已墓碑化），
     * 所以卡包上不再显示每张卡各自的欠款，改用「归属：XX个人消费账户」。
     */
    val unified: UnifiedCardInfo? = null,

    /** 组内各卡的 id，**顺序与 [memberLabels] 一致**；卡包列表据此排除自己、只展示其它成员。 */
    val memberIds: List<Long> = emptyList(),
    /** 外币子账户（不含本位币）。 */
    val foreign: List<AccountPosition>
) {
    val currency: String get() = primary.currency
    val foreignCount: Int get() = foreign.size
    val foreignCurrencies: List<String> get() = foreign.map { it.currency }
}

/** 从「组 × 币种」的资产行里，为每一张卡回填主账户摘要。 */
fun buildCardAssetSummaries(
    rows: List<AssetRow>,
    unifiedByCard: Map<Long, UnifiedCardInfo> = emptyMap(),
): Map<Long, CardAssetSummary> {
    val map = mutableMapOf<Long, CardAssetSummary>()
    rows.groupBy { it.fin.id }.forEach { (_, groupRows) ->
        val primary = groupRows.firstOrNull { it.primaryCurrency } ?: groupRows.first()
        val summary = CardAssetSummary(
            primary = primary.position,
            stored = primary.stored,
            shared = primary.cardIds.size > 1,
            memberCount = primary.cardIds.size,
            memberLabels = primary.memberLabels,
            memberIds = primary.cardIds,
            unified = primary.cardIds.firstNotNullOfOrNull { unifiedByCard[it] },
            foreign = groupRows.filter { it.foreign }.map { it.position }
        )
        primary.cardIds.forEach { map[it] = summary }
    }
    return map
}

@HiltViewModel
class CardListViewModel @Inject constructor(
    private val repository: CardRepository,
    private val logoRepository: LogoRepository,
    private val bankRepository: BankRepository,
    assetRepository: AssetRepository,
    private val creditAccountRepository: CreditAccountRepository,
    // 显式写 @param: ，明确注解只作用于构造参数（Hilt 读取的就是参数位置），
    // 避免 Kotlin 未来把注解同时应用到 backing field 时改变语义。
    @param:ApplicationContext private val context: Context
) : ViewModel() {

    /**
     * 每张卡的主账户摘要。走的是资产页同一套 [buildAssetRows]，保证两处口径一致：
     * 套卡组内任意一张卡都拿到组主卡那一笔金额，独立卡片拿到自己的账户。
     */
    /** 成员卡 → 所属统一账户；账户开关一变，卡包上的归属就跟着变。 */
    private val unifiedCards: StateFlow<Map<Long, UnifiedCardInfo>> =
        creditAccountRepository.observeCardsInUnifiedAccounts()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    /**
     * 卡面已经拆到 [CardFace]，列表展示的卡名/尾号/卡组织都要从卡面取。
     * 这里一次性把全部卡面查齐（**不是**在循环里逐卡查），后面的 `assetSummaries`
     * 与 `allCards` 都复用它。声明必须排在使用它的地方之前——Kotlin 的属性
     * 初始化是按书写顺序来的，写在后面会报「must be initialized」。
     */
    private val facesByCard: StateFlow<Map<Long, List<CardFace>>> = repository.getAllCards()
        .flatMapLatest { cards -> repository.observeFacesOfMany(cards.map { it.id }) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    val assetSummaries: StateFlow<Map<Long, CardAssetSummary>> =
        combine(
            repository.getAllCards(),
            assetRepository.observeAll(),
            creditAccountRepository.observeAccounts(),
            facesByCard,
            unifiedCards,
        ) { cards, positions, accounts, faces, unified ->
            buildCardAssetSummaries(buildAssetRows(accounts, cards, positions, faces), unified)
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    companion object {
        private const val PREFS_NAME = "card_wallet_migration"
        private const val KEY_IMAGE_MIGRATION_DONE = "image_compression_migration_done"
        /** 超过此大小的卡面图片需要压缩迁移（2MB） */
        private const val MIGRATION_THRESHOLD = 2 * 1024 * 1024
    }

    init {
        // 一次性迁移：压缩旧版本存储的大尺寸卡面图片
        viewModelScope.launch {
            runImageMigrationIfNeeded()
        }
    }

    /** 拼成「逻辑卡 + 它的卡面」供列表展示。列表里**不要**逐卡查库。 */
    val allCards: StateFlow<List<CardWithFaces>> =
        combine(repository.getAllCards(), facesByCard) { cards, faces -> cards.withFaces(faces) }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5000),
                initialValue = emptyList()
            )

    val debitCards: StateFlow<List<CardWithFaces>> = allCards
        .map { list -> list.filter { it.card.cardType == CardType.DEBIT } }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = emptyList()
        )

    val creditCards: StateFlow<List<CardWithFaces>> = allCards
        .map { list -> list.filter { it.card.cardType == CardType.CREDIT } }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = emptyList()
        )

    /** 卡组织 Logo 映射表：organization -> Logo */
    val logoMap: StateFlow<Map<String, CardOrganizationLogo>> = logoRepository.getAllLogos()
        .map { list -> list.associateBy { it.organization } }
        .stateIn(
            viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = emptyMap()
        )

    /** 银行映射表：displayName -> Bank */
    val bankMap: StateFlow<Map<String, Bank>> = bankRepository.getAllBanks()
        .map { list -> list.associateBy { it.displayName } }
        .stateIn(
            viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = emptyMap()
        )

    /**
     * 改卡片生命周期状态（暂停 / 冻结 / 注销）。
     *
     * 卡包页**只提供状态切换**，不提供永久删除：日常「不用这张卡了」的正确操作是
     * 暂停、冻结或注销，卡片资料与历史账单都会留着。真正删除放在「我的 → 历史卡片」，
     * 且必须手动输入卡号后四位确认。
     */
    fun setLifecycle(card: Card, status: String) {
        viewModelScope.launch {
            repository.update(card.copy(lifecycleStatus = status))
        }
    }

    /**
     * 一次性迁移：压缩旧版本中未压缩的大尺寸卡面图片。
     * 使用 SharedPreferences 标记确保只执行一次；中断后重试安全。
     *
     * 卡面图片现在在 [CardFace] 上，这里用 `observeFacesOfMany` 一次取齐全部卡面，
     * 找出超过阈值的再 `updateFace` 写回压缩后的图（原来的
     * `getCardsWithLargeImage` / `compressCardFaceImage` 在卡面拆分后已移除）。
     */
    private suspend fun runImageMigrationIfNeeded() = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_IMAGE_MIGRATION_DONE, false)) return@withContext

        try {
            val cards = repository.getAllCards().first()
            val facesByCard = if (cards.isEmpty()) emptyMap()
            else repository.observeFacesOfMany(cards.map { it.id }).first()
            val largeFaces = facesByCard.values.flatten()
                .filter { (it.cardFaceImage?.size ?: 0) > MIGRATION_THRESHOLD }
            for (face in largeFaces) {
                val imageBytes = face.cardFaceImage ?: continue
                try {
                    val compressed = ImageUtils.processCardFaceImage(imageBytes)
                    if (compressed != null) {
                        repository.updateFace(face.copy(cardFaceImage = compressed))
                    }
                } catch (e: OutOfMemoryError) {
                    // 单张图片压缩失败（OOM），跳过继续处理其他卡片
                } catch (e: Exception) {
                    // 其他异常也跳过
                }
            }
        } catch (_: Exception) {
            // 查询失败，不标记完成，下次启动重试
            return@withContext
        }

        prefs.edit().putBoolean(KEY_IMAGE_MIGRATION_DONE, true).apply()
    }
}
