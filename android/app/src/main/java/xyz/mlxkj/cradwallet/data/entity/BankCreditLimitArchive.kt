package xyz.mlxkj.cradwallet.data.entity

import androidx.room.Entity

/** 14→15 升级时保留的旧版多币种授信配置，仅用于恢复与审计。 */
@Entity(
    tableName = "bank_credit_limit_archive",
    primaryKeys = ["bankCode", "currency", "updatedAt"]
)
data class BankCreditLimitArchive(
    val bankCode: String,
    val bankName: String,
    val currency: String,
    val amountMinor: Long,
    val updatedAt: Long,
    val archivedAt: Long
)
