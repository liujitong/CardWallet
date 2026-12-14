package xyz.mlxkj.cradwallet.data.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow
import xyz.mlxkj.cradwallet.data.entity.Card
import xyz.mlxkj.cradwallet.data.entity.CardType

@Dao
interface CardDao {

    /** 获取所有卡片（按 sortOrder 升序，再按创建时间降序） */
    @Query("SELECT * FROM cards WHERE deletedAt IS NULL AND lifecycleStatus = 'ACTIVE' ORDER BY sortOrder ASC, createdAt DESC")
    fun getAllCards(): Flow<List<Card>>

    @Query("SELECT * FROM cards WHERE deletedAt IS NULL ORDER BY sortOrder ASC, createdAt DESC")
    fun observeEveryCard(): Flow<List<Card>>

    @Query("SELECT * FROM cards WHERE deletedAt IS NULL ORDER BY sortOrder ASC, createdAt DESC")
    suspend fun getAllCardsOnce(): List<Card>

    /** 按卡片类型筛选 */
    @Query("SELECT * FROM cards WHERE deletedAt IS NULL AND cardType = :type AND lifecycleStatus = 'ACTIVE' ORDER BY sortOrder ASC, createdAt DESC")
    fun getCardsByType(type: CardType): Flow<List<Card>>

    /**
     * 按卡片类型取**未注销**的卡片（含暂停使用与已冻结）。
     *
     * 与 [getCardsByType] 的差别在于「已经暂停 / 冻结的卡还要不要记账」：
     * 默认卡包只放 [Card.LIFECYCLE_ACTIVE]，但暂停或冻结的卡账还是要还，
     * 所以账单录入与提醒设置用这个查询——只有**已注销**的卡才不允许再新增账单。
     */
    @Query("SELECT * FROM cards WHERE deletedAt IS NULL AND cardType = :type AND lifecycleStatus != 'CLOSED' ORDER BY sortOrder ASC, createdAt DESC")
    fun getOpenCardsByType(type: CardType): Flow<List<Card>>

    @Query("SELECT * FROM cards WHERE deletedAt IS NULL AND lifecycleStatus != 'ACTIVE' ORDER BY updatedAt DESC")
    fun getInactiveCards(): Flow<List<Card>>

    /** 按 ID 获取单张卡片 */
    @Query("SELECT * FROM cards WHERE id = :id")
    fun getCardById(id: Long): Flow<Card?>

    /** 按 ID 获取单张卡片（一次性查询，用于详情页） */
    @Query("SELECT * FROM cards WHERE id = :id")
    suspend fun getCardByIdOnce(id: Long): Card?

    /** 批量查询仍然存在的卡片 id（用于过滤套卡关系中指向已删除卡片的悬空成员） */
    @Query("SELECT id FROM cards WHERE id IN (:ids)")
    suspend fun getExistingIds(ids: List<Long>): List<Long>

    /**
     * 该结算账户下的全部卡片（含已注销——历史成员必须留着）。
     *
     * 4.0.2 起「哪张卡属于哪个账户」只看 `cards.accountId`：
     * 成员关系表不再参与判断，避免两个地方各说一套。
     */
    @Query("SELECT * FROM cards WHERE accountId = :accountId AND deletedAt IS NULL ORDER BY id")
    suspend fun cardsOfAccount(accountId: Long): List<Card>

    /** 改归属（含解除：`accountId = NULL`）。只读一句话 slogan 之外的东西。 */
    @Query("UPDATE cards SET accountId = :accountId, updatedAt = :at WHERE id = :cardId")
    suspend fun setAccountId(cardId: Long, accountId: Long?, at: Long)

    /** 批量按 id 取卡片（套卡合并时一次读齐组内卡片，避免 N 次查询） */
    @Query("SELECT * FROM cards WHERE id IN (:ids) ORDER BY id")
    suspend fun getCardsByIds(ids: List<Long>): List<Card>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(card: Card): Long

    @Update
    suspend fun update(card: Card): Unit

    @Delete
    suspend fun delete(card: Card): Unit

    @Query("DELETE FROM cards WHERE id = :id")
    suspend fun deleteById(id: Long): Unit

    // 卡面图 5.0 起不在 cards 上了（在 card_faces），所以这里不再提供按图大小查卡的方法。
    // 需要压缩卡面图请走 CardFaceDao / CardRepository.getFacesWithLargeImage。
}
