package xyz.mlxkj.cradwallet.data.repository

import androidx.room.withTransaction
import kotlinx.coroutines.flow.Flow
import xyz.mlxkj.cradwallet.data.dao.FinancialEventDao
import xyz.mlxkj.cradwallet.data.database.AppDatabase
import xyz.mlxkj.cradwallet.data.database.EntityWriter
import xyz.mlxkj.cradwallet.data.entity.FinancialEvent

/**
 * 用户自定义资金事项仓库（2.7 财务日历）。
 *
 * 与其它仓库一致：写入前统一刷新 [FinancialEvent.updatedAt]，其余业务判断
 * （和账单 / 贷款 / 投资去重、是否即将到期）一律放在聚合层。删除走墓碑，见 [EntityWriter]。
 */
class FinancialEventRepository(
    private val dao: FinancialEventDao,
    private val database: AppDatabase,
    private val writer: EntityWriter
) {

    fun observeAll(): Flow<List<FinancialEvent>> = dao.observeAll()

    suspend fun between(from: Long, to: Long): List<FinancialEvent> = dao.between(from, to)

    suspend fun getById(id: Long): FinancialEvent? = dao.getById(id)

    suspend fun upsert(event: FinancialEvent): Long = database.withTransaction {
        dao.upsert(event.copy(updatedAt = System.currentTimeMillis()))
    }

    suspend fun deleteById(id: Long) = database.withTransaction {
        writer.tombstone("financial_events", mapOf("id" to id))
        Unit
    }
}
