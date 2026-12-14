package xyz.mlxkj.cradwallet.data.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index

/**
 * **账户头寸**（DB 28 起）：一个账户在某一种资产类别、某一个币种上的当前金额。
 *
 * ## 为什么金额必须收在这一张表里
 *
 * 6.0.0 之前金额散在三个地方：`asset_accounts`（以卡为键）、
 * `credit_account_balances`（以统一账户为键）、以及 `loans` / `investments`
 * 自己那一列本金。资产页于是必须「先按卡汇总、再把统一账户欠款 merge 回来」——
 * 那个结构在 4.0.3 与 5.0.0 各引爆过一次 bug。
 *
 * 现在只有一个入口：**账户 → 头寸 → 按币种汇总**。想算「这家银行欠了多少钱」，
 * 就按 `accountId` 把 [TYPE_DEBT] 的头寸加起来，没有第二套口径可对不上。
 *
 * ## 主键为什么必须含 positionType
 *
 * 投资账户在**同一个币种**下会同时有本金与市值两种头寸（`INVESTMENT_PRINCIPAL`
 * 与 `INVESTMENT_VALUE`）。只按 `(accountId, currency)` 会直接撞主键。
 *
 * ## 金额是 NULL 会怎样
 *
 * `amount = null` 表示**未知**，绝不等于 0；`confirmed = false` 的行不进入确定汇总。
 * 这是全项目口径（见 `mergeUnifiedDebts` / `calculateTotals` 的历史注释）：
 * 宁可让汇总显示「部分金额待确认」，也不要把未知当成零算进净资产。
 */
@Entity(
    tableName = "account_positions",
    primaryKeys = ["accountId", "positionType", "currency"],
    foreignKeys = [ForeignKey(entity = FinancialAccount::class, parentColumns = ["id"], childColumns = ["accountId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index(value = ["accountId"])]
)
data class AccountPosition(
    /** 指向 [FinancialAccount]；金额只从账户这一侧归属。 */
    val accountId: Long,

    /** 见 [TYPE_DEBT] 等常量。 */
    val positionType: String,

    /** ISO 4217 币种代码；多币种账户按币种各自一条。 */
    val currency: String,

    /** 当前金额（**最小货币单位**）。NULL = 未知，绝不等于 0。 */
    val amountMinor: Long?,

    /** 用户确认过的金额才参与确定汇总。 */
    val confirmed: Boolean = false,

    /** 展示用标签（如「人民币活期」「美元欠款」）。 */
    @ColumnInfo(defaultValue = "''")
    val label: String = "",

    val updatedAt: Long = System.currentTimeMillis(),
    @ColumnInfo(defaultValue = "NULL") val deletedAt: Long? = null,
) {
    /**
     * 展示用投影：**主单位**（元）。只读，绝不用于累加——累加走 `amountMinor`。
     *
     * 加它而不是改所有界面：读取点有几十处，逐个改会把一次定点化变成几百行的
     * 无关 diff。真正的金额运算（汇总、折算、拆分）一律用 `amountMinor`。
     */
    @get:androidx.room.Ignore
    val amount: Double? get() = amountMinor?.let { toMajor(it).toDouble() }

    /** 主单位（BigDecimal），精确展示用。 */
    fun toMajor(minor: Long): java.math.BigDecimal =
        xyz.mlxkj.cradwallet.data.amount.Amount.toMajor(minor, currency)

    /** 这条头寸是不是「欠出去的钱」（净资产的减项）。 */
    val isLiability: Boolean
        get() = positionType == TYPE_DEBT || positionType == TYPE_LOAN_PRINCIPAL

    companion object {
        /** 存款、活期余额。 */
        const val TYPE_DEPOSIT = "DEPOSIT"

        /** 欠款：信用卡账户的当前欠款。 */
        const val TYPE_DEBT = "DEBT"

        /** 投资本金（买入成本）。 */
        const val TYPE_INVESTMENT_PRINCIPAL = "INVESTMENT_PRINCIPAL"

        /** 投资市值（当前价值）。目前没有写入方，留给「记录市值」这个需求。 */
        const val TYPE_INVESTMENT_VALUE = "INVESTMENT_VALUE"

        /** 贷款未还本金。 */
        const val TYPE_LOAN_PRINCIPAL = "LOAN_PRINCIPAL"

        const val TYPE_OTHER = "OTHER"

        /**
         * 旧 `asset_accounts.kind` → 新 `positionType`。
         *
         * 旧表只有两个值（`DEBIT` / `CREDIT`），语义正好对上存款与欠款。
         * 迁移里用它换算，**不要在迁移里另写一份映射**。
         */
        fun fromLegacyKind(kind: String): String = when (kind.uppercase()) {
            "DEBIT" -> TYPE_DEPOSIT
            "CREDIT" -> TYPE_DEBT
            else -> TYPE_OTHER
        }
    }
}
