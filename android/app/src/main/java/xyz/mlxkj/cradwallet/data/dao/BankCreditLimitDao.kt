package xyz.mlxkj.cradwallet.data.dao

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow
import xyz.mlxkj.cradwallet.data.entity.BankCreditLimit

/**
 * 银行共享授信额度。
 *
 * 3.2.4 起这张表纳入增量同步（21→22 迁移加列）：**读查询一律过滤 `deletedAt IS
 * NULL`**，否则用户「删掉」的授信还会出现在界面上。
 *
 * 这里**不再提供物理删除**。删除语义由
 * [xyz.mlxkj.cradwallet.data.repository.BankCreditLimitRepository] 用墓碑实现：
 * 物理删掉的行无法把「这条被删了」同步给第二台设备。
 */
@Dao
interface BankCreditLimitDao {
    @Query("SELECT * FROM bank_credit_limits WHERE deletedAt IS NULL ORDER BY bankName, currency")
    fun observeAll(): Flow<List<BankCreditLimit>>

    /**
     * 按自然键取一行（含墓碑行）。
     *
     * 给 `save` 用：用户把额度删掉再重新填一个值时，要能定位到那条**已墓碑化**
     * 的旧行把它复活——否则会插入一条新行，而新行又撞上墓碑行的 uuid。
     */
    @Query("SELECT * FROM bank_credit_limits WHERE bankCode = :bankCode AND currency = :currency LIMIT 1")
    suspend fun row(bankCode: String, currency: String): BankCreditLimit?

    @Query("SELECT * FROM bank_credit_limits WHERE bankCode = :bankCode AND deletedAt IS NULL")
    suspend fun rowsForBank(bankCode: String): List<BankCreditLimit>

    /**
     * 把一条已墓碑化的行复活：`@Upsert` 只按主键覆盖列，**不会**把 `deletedAt`
     * 置回 NULL，必须显式清掉，否则用户重新填写的额度在界面上不出现。
     */
    @Query("UPDATE bank_credit_limits SET deletedAt = NULL WHERE bankCode = :bankCode AND currency = :currency")
    suspend fun revive(bankCode: String, currency: String)

    @Upsert
    suspend fun upsert(value: BankCreditLimit)

    /**
     * 写入一条授信，必要时把同自然键的墓碑行复活。
     *
     * 放在 `@Transaction` 里，保证「复活 + 覆盖」要么都成，要么都不成。
     */
    @Transaction
    suspend fun save(value: BankCreditLimit) {
        revive(value.bankCode, value.currency)
        upsert(value)
    }
}
