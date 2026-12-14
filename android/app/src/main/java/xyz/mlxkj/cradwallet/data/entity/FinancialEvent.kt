package xyz.mlxkj.cradwallet.data.entity
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
@Entity(tableName = "financial_events", indices = [Index("eventDate")])
data class FinancialEvent(
    @PrimaryKey(autoGenerate = true) val id: Long = 0, val title: String, val eventDate: Long,
    val amountMinor: Long? = null, val currency: String = "CNY", val notes: String = "",
    val completed: Boolean = false, val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val deletedAt: Long? = null
) {
    /** 展示用投影：金额（主单位）。只读。 */
    @get:androidx.room.Ignore
    val amount: Double? get() = amountMinor?.let { xyz.mlxkj.cradwallet.data.amount.Amount.toMajor(it, currency).toDouble() }

}
