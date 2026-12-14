package xyz.mlxkj.cradwallet.data.dao

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow
import xyz.mlxkj.cradwallet.data.entity.Loan

/**
 * 贷款（大负债）记录读写。
 *
 * 与 [AssetDao] 类似，这里只做 IO，不做汇总、不做折算。
 * 业务逻辑（按银行分组、按币种汇总等）在 ViewModel / 资产页汇总。
 */
@Dao
interface LoanDao {

    @Query("SELECT * FROM loans WHERE deletedAt IS NULL ORDER BY dueDate IS NULL, dueDate ASC, createdAt DESC")
    fun observeAll(): Flow<List<Loan>>

    @Query("SELECT * FROM loans WHERE settled = 0 AND deletedAt IS NULL ORDER BY dueDate IS NULL, dueDate ASC, createdAt DESC")
    fun observeActive(): Flow<List<Loan>>

    @Query("SELECT * FROM loans WHERE id = :id AND deletedAt IS NULL LIMIT 1")
    suspend fun getById(id: Long): Loan?

    @Upsert
    suspend fun upsert(loan: Loan): Long

    @Query("DELETE FROM loans WHERE id = :id")
    suspend fun deleteById(id: Long): Unit
}
