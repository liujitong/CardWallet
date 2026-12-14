package xyz.mlxkj.cradwallet.data.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.ColumnInfo

/**
 * 信用卡月度账单。金额保留原账单币种，不与当前欠款互相覆盖。
 *
 * ## 账单主体有两种（`subjectType`）
 *
 * - [SUBJECT_ACCOUNT]：**账户级账单**。主体是 [accountId]，一家银行统一结算时
 *   一个月只有一条。`cardId` 只是「这笔账当初从哪张卡出来」的留痕，可以为空——
 *   账户还在、成员卡全注销了也照样出账、照样显示、照样还款。
 * - [SUBJECT_CARD]：**按卡管理的账单**。主体是 [cardId]，[accountId] 是这张卡
 *   当时的结算账户（负债落在这里），同样不随卡片搬家改写。
 *
 * 1.4 之前没有这一列，账户级账单被「钉」在当时 id 最小的成员卡上；那张卡一注销，
 * 整段账户历史就被界面标成「卡片已注销」，还款也无法同步减负债。现在的判据
 * 只看 `subjectType`，**绝不再拿某张卡是否还活着来判定一张账单是否有效**。
 */
@Entity(
    tableName = "credit_card_statements",
    indices = [
        Index(value = ["cardId"]),
        Index(value = ["accountId"]),
        Index(value = ["subjectType"]),
        Index(value = ["cardId", "billingMonth", "currency"], unique = true)
    ]
)
data class CreditCardStatement(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    /**
     * 出账卡留痕。账户级账单在「一张未注销的成员卡都没有」时写 null——
     * 账单主体是账户，没有卡也必须能记账。
     */
    val cardId: Long? = null,
    /**
     * **账单的财务归属：账户**。非空。
     *
     * 账户级账单里它就是主体；按卡管理的账单里它是这张卡的结算账户。
     * 换绑卡片、注销卡片都不改写 [accountId]，所以历史账单的真实归属不会跟着漂。
     */
    val accountId: Long,
    /**
     * 账单主体：[SUBJECT_ACCOUNT] / [SUBJECT_CARD]。
     *
     * 老库（v2）里的行由迁移按「账户是否算统一账户」回填，不是默认按卡。
     */
    @ColumnInfo(defaultValue = "'CARD'") val subjectType: String = SUBJECT_CARD,
    val cardNameSnapshot: String,
    val institutionSnapshot: String,
    val cardTailSnapshot: String,
    /** YYYY-MM，单卡同月可分别记录多种币种。 */
    val billingMonth: String,
    /** 实际出账日期，epoch millis。 */
    val statementDate: Long,
    val currency: String,
    /** 本期账单金额（最小货币单位）。 */
    val amountMinor: Long,
    val notes: String = "",
    /** [STATUS_UNPAID] / [STATUS_PAID]。 */
    @ColumnInfo(defaultValue = "'UNPAID'") val status: String = STATUS_UNPAID,
    /** 本期实际到期还款日；0 表示卡片日期资料不足，待配置。 */
    @ColumnInfo(defaultValue = "0") val dueDate: Long = 0,
    val paidAt: Long? = null,
    /** NONE / APPLIED：防止重复扣减当前负债。 */
    @ColumnInfo(defaultValue = "'NONE'") val debtAdjustmentStatus: String = "NONE",
    @ColumnInfo(defaultValue = "0") val debtAdjustedAmountMinor: Long = 0,
    /** 累计已还金额（2.7 部分还款）。全部还清时等于 [amount]，同时 [status] 变为已还清。 */
    @ColumnInfo(defaultValue = "0") val paidAmountMinor: Long = 0,
    /** 最低还款额，可选录入；只作记录与提示，不参与还款计算。 */
    val minimumPaymentMinor: Long? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val deletedAt: Long? = null
) {
    /** 展示用投影：本期金额（主单位）。只读。 */
    @get:androidx.room.Ignore
    val amount: Double get() = major(amountMinor)
    /** 展示用投影：累计已还（主单位）。只读。 */
    @get:androidx.room.Ignore
    val paidAmount: Double get() = major(paidAmountMinor)
    /** 展示用投影：最低还款额（主单位）。只读。 */
    @get:androidx.room.Ignore
    val minimumPayment: Double? get() = minimumPaymentMinor?.let { major(it) }
    /** 展示用投影：已扣减负债（主单位）。只读。 */
    @get:androidx.room.Ignore
    val debtAdjustedAmount: Double get() = major(debtAdjustedAmountMinor)

    private fun major(minor: Long): Double = xyz.mlxkj.cradwallet.data.amount.Amount.toMajor(minor, currency).toDouble()

    /** 是否为账户级账单：日期、归属、还款一律看账户，不看任何一张卡。 */
    @get:androidx.room.Ignore
    val isAccountLevel: Boolean get() = subjectType == SUBJECT_ACCOUNT

    /** 剩余待还金额，永不为负。 */
    val remaining: Long get() = (amountMinor - paidAmountMinor).coerceAtLeast(0)

    /**
     * 是否已结清。
     *
     * 以「剩余待还是否为 0」为准，而不是读 [status]：编辑账单金额、迁移旧数据等路径都可能让
     * 两者短暂不一致，而金额才是用户真正关心的事实。日历、待办、列表统一按它判断，
     * 才不会出现「已还清却提示已逾期」这类自相矛盾的展示。
     */
    val isSettled: Boolean get() = remaining == 0L

    companion object {
        const val STATUS_UNPAID = "UNPAID"
        const val STATUS_PAID = "PAID"

        /** 账户级账单：主体是账户，一个月一条。 */
        const val SUBJECT_ACCOUNT = "ACCOUNT"

        /** 按卡管理的账单：主体是卡片。 */
        const val SUBJECT_CARD = "CARD"
    }
}
