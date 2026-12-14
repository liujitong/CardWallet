package xyz.mlxkj.cradwallet.data.dao

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow
import xyz.mlxkj.cradwallet.data.entity.Investment

/**
 * 投资记录读写。
 */
@Dao
interface InvestmentDao {

    @Query("SELECT * FROM investments WHERE deletedAt IS NULL ORDER BY createdAt DESC")
    fun observeAll(): Flow<List<Investment>>

    @Query("SELECT * FROM investments WHERE settled = 0 AND deletedAt IS NULL ORDER BY createdAt DESC")
    fun observeActive(): Flow<List<Investment>>

    @Query("SELECT * FROM investments WHERE id = :id AND deletedAt IS NULL LIMIT 1")
    suspend fun getById(id: Long): Investment?

    @Upsert
    suspend fun upsert(investment: Investment): Long

    @Query("DELETE FROM investments WHERE id = :id")
    suspend fun deleteById(id: Long): Unit
}
