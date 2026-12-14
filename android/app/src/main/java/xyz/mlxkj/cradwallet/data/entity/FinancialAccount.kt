package xyz.mlxkj.cradwallet.data.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * **财务账户**（DB 28 起）：账务的唯一主体。
 *
 * ## 为什么要有这张表
 *
 * 4.0 以前「账户」这个概念是缺的：账单日、还款日、欠款全挂在卡上，于是「一张卡 = 一个
 * 账务主体」成了隐含假设。统一账户（4.0.1）打破了这个假设，但当时是**在旧模型旁边又加了
 * 一套账户模型**，两边用 `mergeUnifiedDebts` 合并显示——那个「两套来源再 merge」的结构
 * 在 4.0.3 与 5.0.0 各引爆过一次 bug（概览漏算、授信额度显示已用 ¥0）。
 *
 * 6.0.0 把它彻底立起来：**账户是账户，卡片是卡片，资产是头寸**。
 * 卡只是访问账户的工具，自己不持有任何金额。
 *
 * ## 三张表的分工
 *
 * | 表 | 是什么 | 真相 |
 * | --- | --- | --- |
 * | `financial_accounts`（本表） | 账户 | 账单日 / 还款日 / 账户状态 / 账户类型 |
 * | [AccountPosition] | 头寸 | **所有**金额（存款、欠款、贷款、投资） |
 * | [Card] | 卡片 | 卡片资料、年费合同、当前所属账户 |
 *
 * ## 归属怎么定
 *
 * `cards.accountId` 是卡片归属的**唯一真相**。禁止再用 [CreditCardAccountMember]
 * 或 `banks.creditAccountMode` 猜归属——成员表从 6.0.0 起只是历史台账。
 * 银行统一账户开关从此只决定「多张卡要不要共用一个账户」，不决定数据放哪。
 */
@Entity(
    tableName = "financial_accounts",
    indices = [
        Index(value = ["institutionCode"]),
        Index(value = ["accountType"]),
    ]
)
data class FinancialAccount(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,

    /**
     * 机构代码，与 `banks.code` / `bank_credit_limits.bankCode` 同源。
     *
     * 空字符串表示**非银行账户**（现金、亲友往来等）——账户不再只属于银行，
     * 所以这个字段从 `bankCode` 改名为 `institutionCode` 并且允许为空。
     */
    @ColumnInfo(defaultValue = "''")
    val institutionCode: String = "",

    /** 机构展示名快照。机构改名/删除不影响历史显示。 */
    @ColumnInfo(defaultValue = "''")
    val institutionName: String = "",

    /** 账户显示名，可改。改名只影响显示，不影响归属。 */
    val name: String,

    /** 见 [TYPE_CREDIT] 等常量。 */
    @ColumnInfo(defaultValue = "'CREDIT'")
    val accountType: String = TYPE_CREDIT,

    /** 账户的本位币，用于展示与「同币种相加」的默认口径。 */
    @ColumnInfo(defaultValue = "'CNY'")
    val baseCurrency: String = "CNY",

    /** 账单日。属于**账户**而不是卡片——同一账户下的卡共用同一个账单日。 */
    val billingDay: Int? = null,

    /** 还款日。同上。 */
    val repaymentDay: Int? = null,

    /** [STATUS_ACTIVE] 或 [STATUS_DISABLED]（关闭统一账户后作为只读历史主体保留）。 */
    @ColumnInfo(defaultValue = "'ACTIVE'")
    val status: String = STATUS_ACTIVE,

    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),

    /** 关闭时间；历史账单与还款不因它而删除。 */
    val disabledAt: Long? = null,

    @ColumnInfo(defaultValue = "NULL") val deletedAt: Long? = null,
) {
    val isActive: Boolean get() = status == STATUS_ACTIVE && deletedAt == null

    /** 是信用卡一类（欠款记在它下面），还是存款/投资一类（余额记在它下面）。 */
    val carriesDebt: Boolean get() = accountType == TYPE_CREDIT || accountType == TYPE_LOAN

    companion object {
        const val STATUS_ACTIVE = "ACTIVE"
        const val STATUS_DISABLED = "DISABLED"

        /** 信用卡账户：欠款、账单、还款都记在它下面。 */
        const val TYPE_CREDIT = "CREDIT"

        /** 存款账户：借记卡余额、储蓄账户。 */
        const val TYPE_DEPOSIT = "DEPOSIT"

        /** 贷款账户：一笔贷款的账面本金。 */
        const val TYPE_LOAN = "LOAN"

        /** 投资账户：一笔投资的账面本金。 */
        const val TYPE_INVESTMENT = "INVESTMENT"

        /** 现金：不属于任何金融机构。 */
        const val TYPE_CASH = "CASH"

        const val TYPE_OTHER = "OTHER"

        val ALL_TYPES = listOf(TYPE_CREDIT, TYPE_DEPOSIT, TYPE_LOAN, TYPE_INVESTMENT, TYPE_CASH, TYPE_OTHER)

        /**
         * 新建统一信用账户时的默认显示名。
         *
         * 6.0.0 之前叫「XX银行个人消费账户」；保留这个叫法，因为用户已经认得了。
         */
        fun defaultName(institutionName: String): String = "${institutionName}个人消费账户"

        /** 一笔独立（按卡管理）的信用卡账户的默认名。 */
        fun perCardName(institutionName: String, cardName: String): String =
            if (cardName.isBlank()) "${institutionName}信用卡账户"
            else "$institutionName · $cardName"
    }
}
