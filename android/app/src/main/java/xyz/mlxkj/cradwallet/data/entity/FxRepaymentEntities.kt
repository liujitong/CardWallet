package xyz.mlxkj.cradwallet.data.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * 3.2.4 起这四张表纳入增量同步（21→22 迁移加列）。
 *
 * 理由与 PC 端一致：它们都是**用户输入且丢掉就真丢掉**的数据。还款流水决定账单
 * 已还金额，购汇记录是用户录入的成交价，购汇档案与提醒规则是设置项。
 * 「只追加」「量小」「不常改」都不是不同步的理由。
 */

object RepaymentFxMode {
    const val PENDING = "PENDING"
    const val ISSUER_AUTO = "ISSUER_AUTO"
    const val OTHER_BANK = "OTHER_BANK"
    const val EXISTING_BALANCE = "EXISTING_BALANCE"
}

object FxQuoteType {
    const val VALUATION_MID = "VALUATION_MID"
    const val BANK_SPOT_SELL = "BANK_SPOT_SELL"
    const val ACTUAL_EXECUTED = "ACTUAL_EXECUTED"
}

@Entity(
    tableName = "repayment_fx_profiles",
    indices = [Index("bankCode")]
)
data class RepaymentFxProfile(
    @PrimaryKey val cardId: Long,
    val mode: String = RepaymentFxMode.PENDING,
    val bankCode: String? = null,
    val fixedFeeCny: String = "0",
    val feeRate: String = "0",
    val discountCny: String = "0",
    val updatedAt: Long = System.currentTimeMillis(),
    @ColumnInfo(defaultValue = "NULL") val deletedAt: Long? = null
)

@Entity(
    tableName = "bank_fx_quotes",
    indices = [
        Index(value = ["bankCode", "baseCurrency", "foreignCurrency", "quotedAt"], unique = true),
        Index("quotedAt")
    ]
)
data class BankFxQuote(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val bankCode: String,
    val baseCurrency: String = "CNY",
    val foreignCurrency: String,
    /** 银行原始报价，保持十进制文本，不经过 Double。 */
    val rawRate: String,
    /** 原始报价对应的外币单位，例如 JPY 常见为 100。 */
    val quoteUnit: Int = 1,
    /** 标准化后的“购买 1 单位外币需要多少本位币”。 */
    val normalizedRate: String,
    val quoteType: String = FxQuoteType.BANK_SPOT_SELL,
    val source: String,
    val quotedAt: Long,
    val fetchedAt: Long,
    val manual: Boolean = true
)

@Entity(
    tableName = "fx_purchase_records",
    indices = [Index("statementId"), Index("bankCode"), Index("reversalOfId"),]
)
data class FxPurchaseRecord(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val statementId: Long,
    val bankCode: String,
    val foreignCurrency: String,
    val foreignAmount: String,
    val cnyPaid: String,
    val executedRate: String,
    val feeCny: String = "0",
    val discountCny: String = "0",
    val purchasedAt: Long,
    val notes: String = "",
    val usedForRepayment: Boolean = false,
    /** 冲正记录指向原记录；原记录不删除。 */
    val reversalOfId: Long? = null,
    val createdAt: Long = System.currentTimeMillis(),
    @ColumnInfo(defaultValue = "NULL") val deletedAt: Long? = null
)

@Entity(
    tableName = "fx_purchase_allocations",
    indices = [Index("purchaseId"), Index("statementId"),]
)
data class FxPurchaseAllocation(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val purchaseId: Long,
    val statementId: Long,
    val foreignAmount: String,
    val appliedAt: Long,
    val reversedAt: Long? = null,
    @ColumnInfo(defaultValue = "NULL") val deletedAt: Long? = null
)

@Entity(
    tableName = "fx_alert_rules",
    indices = [Index(value = ["statementId", "ruleType"], unique = true),]
)
data class FxAlertRule(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val statementId: Long,
    val ruleType: String,
    val targetRate: String? = null,
    val enabled: Boolean = true,
    /** 通知去重：同一规则同一自然日只发送一次。 */
    val lastNotifiedDate: String? = null,
    val updatedAt: Long = System.currentTimeMillis(),
    @ColumnInfo(defaultValue = "NULL") val deletedAt: Long? = null
)
