package xyz.mlxkj.cradwallet.data.repository

import androidx.room.withTransaction
import kotlinx.coroutines.flow.Flow
import xyz.mlxkj.cradwallet.data.dao.BankCreditLimitDao
import xyz.mlxkj.cradwallet.data.database.AppDatabase
import xyz.mlxkj.cradwallet.data.database.EntityWriter
import xyz.mlxkj.cradwallet.data.entity.BankCreditLimit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 银行共享授信额度。
 *
 * 删除必须是墓碑：物理删掉之后「额度被删了」就没有载体，而读路径一律过滤
 * `deletedAt IS NULL`，所以墓碑与物理删除在用户看来一样，但墓碑留下了痕迹。
 * 见 [EntityWriter]。
 */
@Singleton
class BankCreditLimitRepository @Inject constructor(
    private val database: AppDatabase,
    private val writer: EntityWriter
) {
    private val dao: BankCreditLimitDao get() = database.bankCreditLimitDao()

    fun observeAll(): Flow<List<BankCreditLimit>> = dao.observeAll()

    suspend fun save(value: BankCreditLimit) = database.withTransaction {
        dao.save(value.copy(updatedAt = System.currentTimeMillis()))
    }

    /**
     * 整家银行的授信置零：把这家银行的**所有币种**逐条墓碑化，而不是 `DELETE`。
     */
    suspend fun deleteBank(bankCode: String) = database.withTransaction {
        dao.rowsForBank(bankCode).forEach { limit ->
            writer.tombstone("bank_credit_limits",
                mapOf("bankCode" to limit.bankCode, "currency" to limit.currency))
        }
    }

    /**
     * 移除一家银行**某个币种**的授信，其它币种不受影响。
     *
     * 银行授信管理页需要按币种单独摘掉一条（`deleteBank` 会连带清掉整家银行），
     * 所以这里下沉到自然键粒度；同样是墓碑，不物理删除。
     */
    suspend fun deleteRow(bankCode: String, currency: String) = database.withTransaction {
        writer.tombstone("bank_credit_limits",
            mapOf("bankCode" to bankCode, "currency" to currency))
    }

    /**
     * 覆盖一家银行的授信：先把它现有的全部币种墓碑化，再写入新的那一条。
     *
     * 「先删后插」换成墓碑语义之后，**同一自然键的行不会累积**：读取一律过滤
     * `deletedAt IS NULL`，而重新建档时 `save` 会把墓碑行的 `deletedAt` 置回
     * NULL（见 [BankCreditLimitDao.revive]）。
     */
    suspend fun replaceBank(value: BankCreditLimit) = database.withTransaction {
        deleteBank(value.bankCode)
        save(value)
    }
}
