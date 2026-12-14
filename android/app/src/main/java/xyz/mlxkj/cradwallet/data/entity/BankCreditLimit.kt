package xyz.mlxkj.cradwallet.data.entity

import androidx.room.ColumnInfo
import androidx.room.Entity

/** 银行按币种授予的共享信用额度；不归属于单张卡。 */
@Entity(
    tableName = "bank_credit_limits",
    primaryKeys = ["bankCode", "currency"]
)
data class BankCreditLimit(
    val bankCode: String,
    val bankName: String,
    val currency: String,
    /** 授信额度（最小货币单位）。 */
    val amountMinor: Long,
    val updatedAt: Long = System.currentTimeMillis(),
    @ColumnInfo(defaultValue = "NULL") val deletedAt: Long? = null
) {
    /** 展示用投影：主单位。只读。 */
    @get:androidx.room.Ignore
    val amount: Double get() = xyz.mlxkj.cradwallet.data.amount.Amount.toMajor(amountMinor, currency).toDouble()

}
