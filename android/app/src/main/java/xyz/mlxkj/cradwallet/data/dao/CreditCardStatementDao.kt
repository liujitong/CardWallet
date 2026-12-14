package xyz.mlxkj.cradwallet.data.dao

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow
import xyz.mlxkj.cradwallet.data.entity.CreditCardStatement

@Dao
interface CreditCardStatementDao {
    @Query("SELECT * FROM credit_card_statements WHERE deletedAt IS NULL ORDER BY statementDate DESC, updatedAt DESC")
    fun observeAll(): Flow<List<CreditCardStatement>>

    @Query("SELECT * FROM credit_card_statements WHERE deletedAt IS NULL ORDER BY statementDate DESC")
    suspend fun getAllOnce(): List<CreditCardStatement>

    @Upsert
    suspend fun upsert(statement: CreditCardStatement): Long

    /**
     * **物理**删除一行账单。
     *
     * 账单不是实体而是可重建的台账记录，见
     * [xyz.mlxkj.cradwallet.data.repository.CreditCardStatementRepository.deleteById]。
     * 保留墓碑会让唯一索引 `(cardId, billingMonth, currency)` 继续被占，
     * 用户就再也记不回同月的账单。
     */
    @Query("DELETE FROM credit_card_statements WHERE id = :id")
    suspend fun deleteByIdHard(id: Long): Int

    /** 同一 (卡片, 月份, 币种) 上遗留的墓碑行：清掉它们才能重建同名账单。 */
    @Query(
        "SELECT * FROM credit_card_statements "
            + "WHERE cardId = :cardId AND billingMonth = :month AND currency = :currency "
            + "AND deletedAt IS NOT NULL"
    )
    suspend fun tombstonedFor(cardId: Long, month: String, currency: String): List<CreditCardStatement>

    /**
     * 同一 (账户, 月份, 币种) 上遗留的墓碑行——账户级账单的清理入口。
     *
     * 账户级账单没有「唯一索引」兜底（`cardId` 为 NULL 时 SQLite 唯一索引不生效），
     * 所以新建前的去重全靠这里 + 保存前的同月查询。
     */
    @Query(
        "SELECT * FROM credit_card_statements "
            + "WHERE accountId = :accountId AND billingMonth = :month AND currency = :currency "
            + "AND subjectType = 'ACCOUNT' AND deletedAt IS NOT NULL"
    )
    suspend fun tombstonedInAccount(accountId: Long, month: String, currency: String): List<CreditCardStatement>

    @Query("SELECT * FROM credit_card_statements WHERE id = :id AND deletedAt IS NULL LIMIT 1")
    suspend fun getById(id: Long): CreditCardStatement?

    /**
     * 指定区间内**仍有待还**的账单。
     *
     * 判定用「账单金额 > 已还金额」而不是 `status = 'UNPAID'`：编辑账单金额后状态可能短暂落后，
     * 那样会给已经还清的账单推送还款提醒。口径与 [CreditCardStatement.isSettled] 保持一致。
     */
    @Query("SELECT * FROM credit_card_statements WHERE deletedAt IS NULL AND amountMinor > paidAmountMinor AND dueDate >= :start AND dueDate < :end")
    suspend fun unpaidDueBetween(start: Long, end: Long): List<CreditCardStatement>

    @Query("SELECT COUNT(*) FROM credit_card_statements WHERE deletedAt IS NULL AND cardId = :cardId AND billingMonth = :month")
    suspend fun countForMonth(cardId: Long, month: String): Int

    /** 账户级账单的「本月是否已录入」判断：按账户查，不看任何一张卡。 */
    @Query(
        "SELECT COUNT(*) FROM credit_card_statements WHERE deletedAt IS NULL "
            + "AND accountId = :accountId AND billingMonth = :month AND subjectType = 'ACCOUNT'"
    )
    suspend fun countForMonthInAccount(accountId: Long, month: String): Int

    @Query("UPDATE credit_card_statements SET dueDate = :dueDate, updatedAt = :now WHERE id = :id AND dueDate = 0")
    suspend fun backfillDueDate(id: Long, dueDate: Long, now: Long)

    /** 账单归属改为个人消费账户（统一模式迁移用）。保留 `cardId` 快照，不清空。 */
    @Query("UPDATE credit_card_statements SET accountId = :accountId, updatedAt = :now WHERE id = :id")
    suspend fun moveToAccount(id: Long, accountId: Long, now: Long)

    /**
     * 把**某张卡自己的**未删除账单整体改挂到 [accountId]（「账单跟卡走」）。
     *
     * 只动 `cardId = :cardId` 且 `subjectType = 'CARD'` 的行：共享账户下多张卡各有各的
     * 账单，搬一张不该连坐；**账户级账单的主体是账户，绝不跟着某一张卡搬家**。
     * 已经挂在 [accountId] 上的行不重写（省掉无谓的 `updatedAt` 变动）。
     */
    @Query(
        "UPDATE credit_card_statements SET accountId = :accountId, updatedAt = :now "
            + "WHERE cardId = :cardId AND subjectType = 'CARD' AND deletedAt IS NULL AND accountId <> :accountId"
    )
    suspend fun moveCardStatementsToAccount(cardId: Long, accountId: Long, now: Long): Int

    /** 该账户下已有的**账户级**账单，用于「同一账户+月份+币种只留一张」的唯一性检查。 */
    @Query(
        "SELECT * FROM credit_card_statements WHERE deletedAt IS NULL "
            + "AND accountId = :accountId AND billingMonth = :month AND currency = :currency "
            + "AND subjectType = 'ACCOUNT'"
    )
    suspend fun findInAccount(accountId: Long, month: String, currency: String): List<CreditCardStatement>

    /**
     * 该账户名下的**全部**账单（含按卡管理的），账户详情页的「本期账单待还」读它。
     *
     * 与 [accountLevelOf] 的差别：单卡账户的账单主体是卡（`CARD`），
     * 但它仍然挂在账户上；只取 ACCOUNT 会让账户页显示「没有未结清的账单」。
     */
    @Query(
        "SELECT * FROM credit_card_statements WHERE deletedAt IS NULL AND accountId = :accountId "
            + "ORDER BY statementDate DESC"
    )
    suspend fun allOfAccount(accountId: Long): List<CreditCardStatement>

    /** 该账户的**账户级**账单（统一账户、本月是否已录入、提醒去重读它）。 */
    @Query(
        "SELECT * FROM credit_card_statements WHERE deletedAt IS NULL AND accountId = :accountId "
            + "AND subjectType = 'ACCOUNT' ORDER BY statementDate DESC"
    )
    suspend fun accountLevelOf(accountId: Long): List<CreditCardStatement>
}
