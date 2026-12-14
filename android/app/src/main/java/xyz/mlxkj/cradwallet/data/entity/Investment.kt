package xyz.mlxkj.cradwallet.data.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * 投资/外部资产。2.0BA 新增。
 *
 * 用户的投资账户可能与发卡行没关系，因此这里也走 [Bank] 但允许 bankCode 为空字符串
 * （表示用户自建/未知机构）。同样，每条投资按币种独立记录，多币种场景下分别建条目，
 * 不做汇率折算。
 *
 * 主键自增；结清/赎回后保留 [settled] = true，不删除历史。
 */
@Entity(
    tableName = "investments",
    indices = [Index("bankCode"), Index("currency"), Index(value = ["accountId"])]
)
data class Investment(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    /** 银行代码，对应 [Bank.code]。允许空字符串表示非银行机构。 */
    val bankCode: String,
    /** 快照：建记录时的银行/机构显示名。 */
    val bankName: String,
    /**
     * **投入成本**（最小货币单位）。
     *
     * 与「当前估值」是两个不同的事实：当前估值记在该账户的 `INVESTMENT_VALUE`
     * 头寸上。净资产只按头寸算一次（有估值取估值，否则取本金），成本只用于算收益，
     * 绝不把成本和估值相加。
     */
    val costMinor: Long = 0,
    /** ISO 4217 币种代码。 */
    val currency: String,
    /** 备注（产品名/平台/账号等）。 */
    val notes: String,
    /** 到期或预计赎回日期；null 表示没有固定日期。 */
    val maturityDate: Long? = null,
    /** 是否已赎回。已赎回的仍然保留，统计界面默认折叠。 */
    @ColumnInfo(defaultValue = "0")
    val settled: Boolean = false,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    /**
     * 它对应的结算账户（DB 28 起）。
     *
     * 这笔投资现在的**账面金额**记在 `account_positions` 上，本表从 DB 28 起
     * 只保留业务条款（期限、用途、备注等）。两者靠这个外键对上。
     *
     * 必须**在实体里声明**：27→28 的迁移会给这张表 `ADD COLUMN accountId`，
     * 实体不声明就等于让 Room 与真实表结构分叉，跨端等价守卫会当场报红。
     */
    @ColumnInfo(defaultValue = "NULL")
    val accountId: Long? = null,
    val deletedAt: Long? = null
) {
    /** 展示用投影：投入成本（主单位）。只读，**不参与净资产**（净资产取头寸）。 */
    @get:androidx.room.Ignore
    val principal: Double get() = xyz.mlxkj.cradwallet.data.amount.Amount.toMajor(costMinor, currency).toDouble()

}
