package xyz.mlxkj.cradwallet.data.entity
import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
@Entity(
    tableName = "statement_payments",
    indices = [Index("statementId")]
)
data class StatementPayment(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val statementId: Long,
    /** 本次还款金额（最小货币单位）。 */
    val amountMinor: Long,
    val currency: String,
    val paidAt: Long,
    val adjustedDebt: Boolean,
    val adjustedAmountMinor: Long,
    val notes: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    @ColumnInfo(defaultValue = "NULL") val deletedAt: Long? = null
) {
    /** 展示用投影：本次还款金额（主单位）。只读。 */
    @get:androidx.room.Ignore
    val amount: Double get() = major(amountMinor)
    /** 展示用投影：扣减的负债（主单位）。只读。 */
    @get:androidx.room.Ignore
    val adjustedAmount: Double get() = major(adjustedAmountMinor)

    private fun major(minor: Long): Double = xyz.mlxkj.cradwallet.data.amount.Amount.toMajor(minor, currency).toDouble()

}
