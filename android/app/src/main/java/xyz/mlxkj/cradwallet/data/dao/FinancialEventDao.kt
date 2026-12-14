package xyz.mlxkj.cradwallet.data.dao

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow
import xyz.mlxkj.cradwallet.data.entity.FinancialEvent

/**
 * 用户自定义资金事项的读写（2.7 财务日历的自定义条目）。
 *
 * 只做 IO：事项本身没有「类型」概念，日历上按 [FinancialEvent.eventDate] 排序展示；
 * 是否与账单 / 贷款 / 投资重叠由聚合层判断，这里不做任何业务判断。
 */
@Dao
interface FinancialEventDao {

    @Query("SELECT * FROM financial_events WHERE deletedAt IS NULL ORDER BY eventDate ASC, id ASC")
    fun observeAll(): Flow<List<FinancialEvent>>

    @Query("SELECT * FROM financial_events WHERE deletedAt IS NULL AND eventDate >= :from AND eventDate < :to ORDER BY eventDate ASC, id ASC")
    suspend fun between(from: Long, to: Long): List<FinancialEvent>

    @Query("SELECT * FROM financial_events WHERE id = :id AND deletedAt IS NULL LIMIT 1")
    suspend fun getById(id: Long): FinancialEvent?

    @Upsert
    suspend fun upsert(value: FinancialEvent): Long

    @Query("DELETE FROM financial_events WHERE id = :id")
    suspend fun deleteById(id: Long)
}
