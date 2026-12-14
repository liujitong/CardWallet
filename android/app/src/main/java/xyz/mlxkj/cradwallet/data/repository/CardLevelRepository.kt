package xyz.mlxkj.cradwallet.data.repository

import kotlinx.coroutines.flow.Flow
import xyz.mlxkj.cradwallet.data.dao.CardLevelDao
import xyz.mlxkj.cradwallet.data.dao.LevelChangeResult
import xyz.mlxkj.cradwallet.data.entity.CardOrganizationLevel

class CardLevelRepository(private val dao: CardLevelDao) {

    fun observeAll(): Flow<List<CardOrganizationLevel>> = dao.observeAll()

    suspend fun getByOrganizationOnce(organization: String): List<CardOrganizationLevel> =
        dao.getByOrganizationOnce(organization)

    /**
     * 新增等级。
     * @return false 表示同名等级已存在，未写入。
     */
    suspend fun addLevel(organization: String, levelName: String): Boolean =
        dao.insert(
            CardOrganizationLevel(
                organization = organization,
                levelName = levelName.trim()
            )
        ) != -1L

    /** 重命名等级并级联更新卡片（事务内完成，见 CardLevelDao.renameLevelWithCards） */
    suspend fun renameLevel(organization: String, oldName: String, newName: String): LevelChangeResult =
        dao.renameLevelWithCards(organization, oldName, newName)

    /** 删除等级；有卡片使用时返回 [LevelChangeResult.InUse] 且不改动任何数据 */
    suspend fun deleteLevel(organization: String, levelName: String): LevelChangeResult =
        dao.deleteLevelIfUnused(organization, levelName)
}
