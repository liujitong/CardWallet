package xyz.mlxkj.cradwallet.data.repository

import androidx.room.withTransaction
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import xyz.mlxkj.cradwallet.data.dao.AssetDao
import xyz.mlxkj.cradwallet.data.dao.CardDao
import xyz.mlxkj.cradwallet.data.dao.CardFaceDao
import xyz.mlxkj.cradwallet.data.database.AppDatabase
import xyz.mlxkj.cradwallet.data.database.EntityWriter
import xyz.mlxkj.cradwallet.data.entity.Card
import xyz.mlxkj.cradwallet.data.entity.CardFace
import xyz.mlxkj.cradwallet.data.entity.CardType

class CardRepository(
    private val cardDao: CardDao,
    private val cardFaceDao: CardFaceDao,
    private val assetDao: AssetDao,
    private val database: AppDatabase,
    private val writer: EntityWriter,
    private val creditAccountRepository: CreditAccountRepository
) {

    // ⚠️ 所有产出 `Card` 的读路径都必须经过 [attachAccounts]。
    // `card.billingDay` / `repaymentDay` 是从结算账户**投影**出来的（DB 28 起卡上不再存），
    // 漏挂一处，那条路径上的日期会静默变成 null——账单日算不出来不会报错，
    // 只会让提醒不响，属于最难发现的一类漏改。

    /**
     * 把结算账户挂到卡片上（非数据库列，见 [Card.account]）。
     *
     * 批量查一次再回填，不在循环里逐卡查库。
     */
    suspend fun attachAccounts(cards: List<Card>): List<Card> {
        val ids = cards.mapNotNull { it.accountId }.distinct()
        if (ids.isEmpty()) return cards
        val byId = creditAccountRepository.accountsByIds(ids)
        return cards.map { card -> card.also { it.account = it.accountId?.let(byId::get) } }
    }

    fun getAllCards(): Flow<List<Card>> = cardDao.getAllCards().map { attachAccounts(it) }

    fun getCardsByType(type: CardType): Flow<List<Card>> =
        cardDao.getCardsByType(type).map { attachAccounts(it) }

    /**
     * 未注销的卡片（含暂停使用、已冻结）。
     *
     * 账单录入与提醒设置用它：已注销卡片不允许再新增账单，但暂停 / 冻结的卡账还要还。
     */
    fun getOpenCardsByType(type: CardType): Flow<List<Card>> =
        cardDao.getOpenCardsByType(type).map { attachAccounts(it) }

    fun getInactiveCards(): Flow<List<Card>> = cardDao.getInactiveCards().map { attachAccounts(it) }

    fun getCardById(id: Long): Flow<Card?> = cardDao.getCardById(id).map {
        it?.let { card -> attachAccounts(listOf(card)).first() }
    }

    suspend fun getCardByIdOnce(id: Long): Card? =
        cardDao.getCardByIdOnce(id)?.let { attachAccounts(listOf(it)).first() }

    /**
     * 新增一张卡。
     *
     * `uuid` 不再派生（4.0 去掉了跨端同步）：留 NULL 即可，全仓库没有读取它的地方。
     * 历史上这里交给 `SyncJournal` 按自然键算 uuid 是为了让两台设备各自建的同名卡配成
     * 同一行——那个需求已经不存在了，派生逻辑连同 `uuid` 的回填一起停在迁移链里
     * （见 [xyz.mlxkj.cradwallet.data.database.SyncIdentity]）。
     */
    suspend fun insert(card: Card): Long = database.withTransaction {
        val id = cardDao.insert(card)
        creditAccountRepository.joinIfUnified(card.copy(id = id))
        id
    }

    /**
     * 编辑卡片的**基本信息**。
     *
     * ⚠️ 归属（`cards.accountId`）**不归这个动作管**——它由归属操作专门维护
     * （开启统一账户 `enable()`、新卡加入 `joinIfUnified()`、摘出 `detachCard()`）。
     *
     * 这里必须**显式保住原归属**：表单构造的 `Card` 通常不带 `accountId`
     * （实体默认值就是 null），而 `@Update` 是**全字段覆盖**，直接写下去会把
     * 归属清成 NULL；紧接着 `ensureOwnAccount()` 见卡没有账户就会**新建一个**，
     * 原来那笔欠款留在旧账户上、卡改挂空账户——用户看到的是
     * 「改了一下卡片，欠款就没了」，而旧账户在界面上没有任何修改入口
     * （6.0.0-7 用户实测：「欠款金额就消失了，就交给了银行，而且银行是没有任何
     * 修改方式的」）。实测触发门槛极低：编辑**任意一张**卡都会中招。
     */
    suspend fun update(card: Card) = database.withTransaction {
        val existing = cardDao.getCardByIdOnce(card.id)
        val updated = card.copy(
            accountId = card.accountId ?: existing?.accountId,
            updatedAt = System.currentTimeMillis()
        )
        cardDao.update(updated)
        creditAccountRepository.joinIfUnified(updated)
    }

    /**
     * 永久删除一张卡片（高风险，只允许从「我的 → 历史卡片」页确认后调用）。
     *
     * **清理范围**：只删卡片行本身，以及指向它的套卡共享关系（两个方向都清，
     * 否则组主卡被删后成员卡会指向一张不存在的卡）。
     *
     * **刻意不做级联删除**：历史账单（`credit_card_statements`）、还款流水
     * （`statement_payments`）、资产调整记录（`asset_accounts` / `shared_asset_merges`）
     * 一律保留。这些记录都带银行 / 卡名 / 尾号快照，卡片没了仍然看得懂、对得上账；
     * 反过来，如果删除卡片时顺手把它们删掉，用户几年的还款历史会一次误操作蒸发，
     * 而且「注销」这个更温和的选项也就没有意义了。
     *
     * 删除后这些历史账单仍会参与还款提醒——这是有意的：钱还没还完，
     * 就不该因为卡片被删而停止提醒。
     */
    suspend fun delete(card: Card) = deleteById(card.id)

    suspend fun deleteById(id: Long) = database.withTransaction {
        val card = cardDao.getCardByIdOnce(id)
        // 卡片与它的资产账户、套卡关系**三张表都走墓碑**，不做物理删除。
        // 读路径一律过滤 `deletedAt IS NULL`，所以墓碑与物理删除在界面上等价，
        // 但墓碑保留了「这里曾经有一条」的痕迹，也不会让 `(cardId, currency)`
        // 这类主键上的旧行与新行相撞。
        // 金额挂在**账户**上而不是卡上，所以要墓碑的是这张卡独占的那个账户的头寸。
        // 账户还被别的在用卡共用时（统一账户成员、套卡）不能动——那会连坐别人的钱。
        val ownAccountId = card?.accountId
        if (ownAccountId != null) {
            val otherLiveCards = cardDao.getAllCardsOnce()
                .filter { it.accountId == ownAccountId && it.id != id && it.deletedAt == null }
            if (otherLiveCards.isEmpty()) {
                for (position in assetDao.getPositionsOfAccount(ownAccountId)) {
                    writer.tombstone(
                        "account_positions",
                        mapOf(
                            "accountId" to ownAccountId,
                            "positionType" to position.positionType,
                            "currency" to position.currency,
                        )
                    )
                }
            }
        }
        // 卡面跟着一起墓碑：逻辑卡都没了，它的塑料卡也不该再出现在任何地方。
        // 这里刻意**不**物理删除——卡号与卡种是历史账单对账时唯一能认出是哪张卡的
        // 线索，墓碑保留这些线索，读路径过滤掉即可。
        cardFaceDao.tombstoneAllOf(id, System.currentTimeMillis())
        if (card != null) {
            writer.tombstone("cards", mapOf("id" to id))
        }
    }

    // ------------------------------------------------------------ 实体卡面

    /**
     * 一张逻辑卡下面的全部实体卡面：主卡、副卡、套卡的另一个卡组织版本。
     *
     * 这是「这张卡长什么样」的唯一入口——`Card` 上已经没有卡号、卡面这些字段了。
     */
    fun observeFacesOf(cardId: Long): Flow<List<CardFace>> = cardFaceDao.observeFacesOf(cardId)

    suspend fun facesOf(cardId: Long): List<CardFace> = cardFaceDao.facesOf(cardId)

    /** 一次性批量取卡面（非 Flow），按 cardId 分组。 */
    suspend fun facesOfMany(cardIds: List<Long>): Map<Long, List<CardFace>> =
        if (cardIds.isEmpty()) emptyMap() else cardFaceDao.facesOfMany(cardIds).groupBy { it.cardId }

    /** 批量取卡面并分组：列表页不应该每张卡各查一次库。 */
    fun observeFacesOfMany(cardIds: List<Long>): Flow<Map<Long, List<CardFace>>> =
        if (cardIds.isEmpty()) flowOf(emptyMap<Long, List<CardFace>>())
        else cardFaceDao.observeFacesOfMany(cardIds).map { it.groupBy { face -> face.cardId } }

    suspend fun faceById(id: Long): CardFace? = cardFaceDao.faceById(id)

    /**
     * 主卡面：展示时用来代表这张逻辑卡的那一张。
     *
     * 取排序最靠前的卡面（不是「第一张副卡」），没有卡面时返回 null——
     * 调用方必须处理空，不能假设每张卡一定有卡面（迁移失败或数据损坏时可能没有）。
     */
    suspend fun primaryFaceOf(cardId: Long): CardFace? = cardFaceDao.facesOf(cardId).firstOrNull()

    suspend fun insertFace(face: CardFace): Long = database.withTransaction {
        cardFaceDao.insert(face)
    }

    suspend fun updateFace(face: CardFace) = database.withTransaction {
        cardFaceDao.update(face.copy(updatedAt = System.currentTimeMillis()))
    }

    /** 删一张卡面（墓碑）。最后一张卡面也允许删——逻辑卡还在，账务不会跟着消失。 */
    suspend fun deleteFace(id: Long) = database.withTransaction {
        cardFaceDao.tombstone(id, System.currentTimeMillis())
    }

    /** 查询自定义卡面图片超过指定字节数的卡面（用于迁移压缩）。 */
    suspend fun getFacesWithLargeImage(maxBytes: Int): List<CardFace> =
        cardFaceDao.allIncludingDeleted().filter { face ->
            face.deletedAt == null && (face.cardFaceImage?.size ?: 0) > maxBytes
        }

    /** 压缩并更新单个卡面的图片（迁移用）。 */
    suspend fun compressFaceImage(face: CardFace, compressedBytes: ByteArray) {
        updateFace(face.copy(cardFaceImage = compressedBytes))
    }

}
