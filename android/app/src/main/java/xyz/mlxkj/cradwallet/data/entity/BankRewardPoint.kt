package xyz.mlxkj.cradwallet.data.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * 银行积分。
 *
 * 积分属于**银行级**而不是账户级：即使银行没有启用统一账户，同一家银行的多张卡
 * 也可能共用一份积分。所以它挂在银行下，不在信用卡统一账户里。
 *
 * 按「如无必要勿增实体」：只存名称与当前数量，**不做**积分流水、兑换、自动对账、
 * 到期日与到期提醒。
 */
@Entity(
    tableName = "bank_reward_points",
    indices = [Index(value = ["bankCode"])]
)
data class BankRewardPoint(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    /** 银行代码；与 `bank_credit_limits.bankCode` 同源。 */
    val bankCode: String,
    val bankName: String,
    /** 可自定义名称，如「通用积分」「航空里程」。 */
    val name: String,
    val amount: Long = 0,
    val updatedAt: Long = System.currentTimeMillis(),
    @ColumnInfo(defaultValue = "NULL")
    val deletedAt: Long? = null
) {
    companion object {
        const val DEFAULT_NAME = "通用积分"
    }
}
