package xyz.mlxkj.cradwallet.data.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow
import xyz.mlxkj.cradwallet.data.entity.CardFace

/**
 * 实体卡面读写。
 *
 * 所有查询都按 `cardId` 取「一张逻辑卡下面有几张塑料卡」，并且一律过滤墓碑
 * （`deletedAt IS NULL`）——删卡面是墓碑，不是物理删除。
 */
@Dao
interface CardFaceDao {

    /** 某张逻辑卡的全部卡面，按展示顺序。 */
    @Query("SELECT * FROM `card_faces` WHERE `cardId` = :cardId AND `deletedAt` IS NULL ORDER BY `sortOrder` ASC, `id` ASC")
    fun observeFacesOf(cardId: Long): Flow<List<CardFace>>

    @Query("SELECT * FROM `card_faces` WHERE `cardId` = :cardId AND `deletedAt` IS NULL ORDER BY `sortOrder` ASC, `id` ASC")
    suspend fun facesOf(cardId: Long): List<CardFace>

    /** 批量取卡面：列表页一次查完，避免每张卡各查一次。 */
    @Query("SELECT * FROM `card_faces` WHERE `cardId` IN (:cardIds) AND `deletedAt` IS NULL ORDER BY `cardId` ASC, `sortOrder` ASC, `id` ASC")
    fun observeFacesOfMany(cardIds: List<Long>): Flow<List<CardFace>>

    @Query("SELECT * FROM `card_faces` WHERE `cardId` IN (:cardIds) AND `deletedAt` IS NULL ORDER BY `cardId` ASC, `sortOrder` ASC, `id` ASC")
    suspend fun facesOfMany(cardIds: List<Long>): List<CardFace>

    @Query("SELECT * FROM `card_faces` WHERE `id` = :id AND `deletedAt` IS NULL")
    suspend fun faceById(id: Long): CardFace?

    /** 全量（含墓碑），仅供迁移与备份校验使用。 */
    @Query("SELECT * FROM `card_faces`")
    suspend fun allIncludingDeleted(): List<CardFace>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(face: CardFace): Long

    @Update
    suspend fun update(face: CardFace)

    /** 墓碑：卡面不再参与任何展示，但历史与卡号仍可查。 */
    @Query("UPDATE `card_faces` SET `deletedAt` = :at, `updatedAt` = :at WHERE `id` = :id")
    suspend fun tombstone(id: Long, at: Long)

    /** 把某张逻辑卡的全部卡面一起墓碑（注销整张卡时用）。 */
    @Query("UPDATE `card_faces` SET `deletedAt` = :at, `updatedAt` = :at WHERE `cardId` = :cardId AND `deletedAt` IS NULL")
    suspend fun tombstoneAllOf(cardId: Long, at: Long)

    @Query("UPDATE `card_faces` SET `cardId` = :toCardId, `updatedAt` = :at WHERE `cardId` = :fromCardId AND `deletedAt` IS NULL")
    suspend fun moveAllTo(fromCardId: Long, toCardId: Long, at: Long)
}
