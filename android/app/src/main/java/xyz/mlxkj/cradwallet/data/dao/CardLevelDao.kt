package xyz.mlxkj.cradwallet.data.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow
import xyz.mlxkj.cradwallet.data.entity.CardOrganizationLevel

/** 等级操作结果 */
sealed class LevelChangeResult {
    /** 成功 */
    data object Success : LevelChangeResult()
    /** 同一卡组织下已存在同名等级 */
    data object NameConflict : LevelChangeResult()
    /** 有卡片正在使用该等级，禁止删除 */
    data class InUse(val cardCount: Int) : LevelChangeResult()
}

@Dao
interface CardLevelDao {

    /** 观察全部卡组织等级 */
    @Query("SELECT * FROM card_organization_levels ORDER BY organization ASC, sortOrder ASC, levelName ASC")
    fun observeAll(): Flow<List<CardOrganizationLevel>>

    /** 一次性查询某卡组织的等级列表 */
    @Query("SELECT * FROM card_organization_levels WHERE organization = :organization ORDER BY sortOrder ASC, levelName ASC")
    suspend fun getByOrganizationOnce(organization: String): List<CardOrganizationLevel>

    /** 新增等级；同名（同组织）已存在时忽略 */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(level: CardOrganizationLevel): Long

    // 5.0 起「卡组织 + 等级」都在卡面（card_faces）上，不在 cards 上了——
    // 一张逻辑卡下可以有多个卡组织、多个等级（套卡与主副卡）。
    // 所以这里的计数与级联都要改查 card_faces，口径是「有多少张实体卡在用这个等级」。

    /** 统计使用该等级的**卡面**数量（一张卡有多个卡面就计多次，这才是界面的真实占用）。 */
    @Query("SELECT COUNT(*) FROM card_faces WHERE cardOrganization = :organization AND cardLevel = :levelName AND deletedAt IS NULL")
    suspend fun countCardsUsingLevel(organization: String, levelName: String): Int

    /** 级联更新引用该等级的卡面（供重命名事务内调用） */
    @Query("UPDATE card_faces SET cardLevel = :newLevel, updatedAt = :timestamp WHERE cardOrganization = :organization AND cardLevel = :oldLevel AND deletedAt IS NULL")
    suspend fun updateCardsLevel(organization: String, oldLevel: String, newLevel: String, timestamp: Long): Int

    @Query("DELETE FROM card_organization_levels WHERE organization = :organization AND levelName = :levelName")
    suspend fun delete(organization: String, levelName: String): Unit

    /**
     * 重命名等级并在同一事务中级联更新引用它的卡片。
     *
     * Room 将整个方法包裹在事务中：等级表的新增、卡片更新、旧行删除要么全部成功，
     * 要么全部回滚，进程被杀或失败重试都不会出现"卡片改了但等级表没改"的中间状态。
     *
     * @return [LevelChangeResult.Success] 成功；[LevelChangeResult.NameConflict] 新名称已存在。
     */
    @Transaction
    suspend fun renameLevelWithCards(organization: String, oldName: String, newName: String): LevelChangeResult {
        val trimmed = newName.trim()
        if (trimmed.isEmpty() || trimmed == oldName) return LevelChangeResult.NameConflict
        val existing = getByOrganizationOnce(organization)
        if (existing.any { it.levelName == trimmed }) return LevelChangeResult.NameConflict
        val old = existing.firstOrNull { it.levelName == oldName }
            ?: return LevelChangeResult.NameConflict
        val now = System.currentTimeMillis()
        // 1. 先写入新等级（保留原排序位置）
        insert(CardOrganizationLevel(organization, trimmed, old.sortOrder, old.createdAt, now))
        // 2. 级联更新所有引用旧名称的卡片
        updateCardsLevel(organization, oldName, trimmed, now)
        // 3. 删除旧等级行
        delete(organization, oldName)
        return LevelChangeResult.Success
    }

    /**
     * 删除等级；若仍有卡片使用该等级则拒绝删除。
     *
     * @return [LevelChangeResult.Success] 成功；[LevelChangeResult.InUse] 有卡片使用，未做任何改动。
     */
    @Transaction
    suspend fun deleteLevelIfUnused(organization: String, levelName: String): LevelChangeResult {
        val count = countCardsUsingLevel(organization, levelName)
        if (count > 0) return LevelChangeResult.InUse(count)
        delete(organization, levelName)
        return LevelChangeResult.Success
    }
}
