package xyz.mlxkj.cradwallet.data.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * 贷款/欠款（大负债）记录。2.0BA 新增。
 *
 * 与卡片的 [AccountPosition] 不同，这里没有「卡」的概念——记录的是一笔独立的负债：
 * 银行 + 金额 + 目的 + 还款到期日 + 备注。即使用户将来还清或重组，本条记录本身
 * 不会被删除（与卡片的实例化欠款不挂钩），与 [AccountPosition] 的多币种快照策略一致：
 * 「删数据不动历史」。
 *
 * 主键自增（[id]）；[currency] 是 ISO 4217 币种，与 [AccountPosition.currency] 同源，
 * 后续在「资产页」按币种分组汇总时可直接复用折算通道。
 *
 * 2.0BA 曾预留 `interestRate` 字段，但始终只写 0.0、从未被读取，2.1 已通过
 * `MIGRATION_15_16` 删除（见 [xyz.mlxkj.cradwallet.data.database.MIGRATION_15_16]）。
 */
@Entity(
    tableName = "loans",
    indices = [Index("bankCode"), Index("currency"), Index(value = ["accountId"])]
)
data class Loan(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    /** 银行代码，对应 [Bank.code]（如 "ICBC"、"CDB"）。冗余存 displayName 在 [bankName] 里以兜底。 */
    val bankCode: String,
    /** 快照：建记录时的银行显示名。银行被改名/删除也不影响历史显示。 */
    val bankName: String,
    /**
     * **原始本金**（借出金额，最小货币单位）。
     *
     * 与「剩余未还本金」是两个不同的事实：剩余本金记在该账户的
     * `LOAN_PRINCIPAL` 头寸上，会随还款变化；这里是签约时的原始金额，不变。
     * 汇总负债只取头寸，这里仅供展示与对比。
     */
    val originalPrincipalMinor: Long,
    /** ISO 4217 币种代码，如 "CNY"、"USD"。 */
    val currency: String,
    /** 贷款用途，如 "房贷"、"车贷"、"装修"。 */
    val purpose: String,
    /** 还款到期日（epochMillis）。null 表示无固定到期日/已结清。 */
    val dueDate: Long?,
    /** 备注。 */
    val notes: String,
    /** 是否已结清。已结清的贷款默认折叠、仍保留在历史中。 */
    @ColumnInfo(defaultValue = "0")
    val settled: Boolean = false,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    /**
     * 它对应的结算账户（DB 28 起）。
     *
     * 这笔贷款现在的**账面金额**记在 `account_positions` 上，本表从 DB 28 起
     * 只保留业务条款（期限、用途、备注等）。两者靠这个外键对上。
     *
     * 必须**在实体里声明**：27→28 的迁移会给这张表 `ADD COLUMN accountId`，
     * 实体不声明就等于让 Room 与真实表结构分叉，跨端等价守卫会当场报红。
     */
    @ColumnInfo(defaultValue = "NULL")
    val accountId: Long? = null,
    val deletedAt: Long? = null
) {
    /** 展示用投影：原始本金（主单位）。只读，**不参与负债汇总**（汇总取头寸）。 */
    @get:androidx.room.Ignore
    val principal: Double get() = xyz.mlxkj.cradwallet.data.amount.Amount.toMajor(originalPrincipalMinor, currency).toDouble()

}
