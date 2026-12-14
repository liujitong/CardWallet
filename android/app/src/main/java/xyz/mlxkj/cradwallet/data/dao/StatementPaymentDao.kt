package xyz.mlxkj.cradwallet.data.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import kotlinx.coroutines.flow.Flow
import xyz.mlxkj.cradwallet.data.entity.StatementPayment

/**
 * 信用卡还款流水（2.7 部分还款）。
 *
 * 每笔还款在写入时同时：
 * - 增加所属账单的 `paidAmount`（在 `CreditCardStatementRepository.recordPayment` 的同一事务里完成）；
 * - 可选地扣减该卡同币种的当前负债。
 *
 * 撤销一笔还款**不删记录**，而是再写一条金额为负的冲正流水（备注里记录它冲的是哪一条），
 * 规则见 [xyz.mlxkj.cradwallet.data.statement.PaymentLedger]。因此这里的读接口会把
 * 冲正行一并返回，由调用方按 `PaymentLedger.reversalOf(notes)` 区分。
 *
 * ## 3.2.4（21→22）：这张表纳入增量同步
 *
 * 于是有两条硬约束：
 *
 * 1. **读查询一律过滤 `deletedAt IS NULL`**——不过滤的话，删掉账单之后它的流水
 *    还会被统计进「本月已还」；
 * 2. **不再提供物理删除**。账单删除时由 `CreditCardStatementRepository.deleteById`
 *    逐条写墓碑：物理删掉的行没有任何载体能表达「这条被删了」，也就同步不到
 *    第二台设备，它下次同步会把自己那份推回来。
 *
 * ## 2026-09-26 修正
 *
 * 上面第 2 条的理由（同步）**在 2 代已不成立**：增量同步那一整套随 2 代一起删掉了，
 * 没有「第二台设备」会把流水推回来。而现在账单改为真删除，从属流水也必须真删，
 * 否则账单没了、流水还占着行，「账要平」的对账会看到一个没有主体的负额流水。
 * 因此新增 [deleteByIdHard]，只供账单删除路径使用。
 */
@Dao
interface StatementPaymentDao {

    @Query("SELECT * FROM statement_payments WHERE deletedAt IS NULL ORDER BY paidAt DESC")
    fun observeAll(): Flow<List<StatementPayment>>

    @Query(
        "SELECT * FROM statement_payments WHERE statementId = :statementId "
            + "AND deletedAt IS NULL ORDER BY paidAt DESC"
    )
    fun observeFor(statementId: Long): Flow<List<StatementPayment>>

    @Query("SELECT * FROM statement_payments WHERE id = :id AND deletedAt IS NULL LIMIT 1")
    suspend fun getById(id: Long): StatementPayment?

    /** 含墓碑行：写路径要用它判断该更新还是该插入。 */
    @Query("SELECT * FROM statement_payments WHERE id = :id LIMIT 1")
    suspend fun row(id: Long): StatementPayment?

    @Query(
        "SELECT * FROM statement_payments WHERE statementId = :statementId "
            + "AND deletedAt IS NULL ORDER BY paidAt ASC, id ASC"
    )
    suspend fun rowsFor(statementId: Long): List<StatementPayment>

    /** 含墓碑行：[CreditCardStatementRepository.deleteById] 要逐条墓碑化。 */
    @Query(
        "SELECT * FROM statement_payments WHERE statementId = :statementId "
            + "ORDER BY paidAt ASC, id ASC"
    )
    suspend fun allRowsFor(statementId: Long): List<StatementPayment>

    @Query(
        "SELECT * FROM statement_payments WHERE paidAt >= :from AND paidAt < :to "
            + "AND deletedAt IS NULL ORDER BY paidAt DESC"
    )
    suspend fun between(from: Long, to: Long): List<StatementPayment>

    @Insert
    suspend fun insert(value: StatementPayment): Long

    /**
     * **物理**删除一条流水，只用于「账单被真删除」这条路径。
     *
     * 撤销还款不走它——撤销是再写一条负额冲正流水（见 [PaymentLedger]）。
     * 这里删的是跟着账单一起消失的从属数据。
     */
    @Query("DELETE FROM statement_payments WHERE id = :id")
    suspend fun deleteByIdHard(id: Long): Int

    /**
     * 把流水改挂到合并后的账户账单上（统一模式迁移用）。
     *
     * 只改归属，**不改金额符号、时间、备注**——撤销本来就靠负额流水表达，
     * 迁移时绝不能「合并同类项」或删掉看起来重复的流水。
     */
    @Query("UPDATE statement_payments SET statementId = :targetId WHERE id = :id")
    suspend fun retarget(id: Long, targetId: Long)
}
