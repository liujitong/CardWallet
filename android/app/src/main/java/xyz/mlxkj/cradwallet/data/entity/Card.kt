package xyz.mlxkj.cradwallet.data.entity

import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.ForeignKey
import androidx.room.Index

/**
 * 银行卡（**逻辑卡**）实体。
 *
 * 采用单表 + 可空字段策略：借记卡和信用卡共用一张表，
 * 信用卡专属字段为 nullable，通过 cardType 区分逻辑。
 *
 * ## 5.0 起这一行是「逻辑卡」，不再是一张塑料卡
 *
 * 一张逻辑卡代表**一个卡账户**：账单日、还款日、额度、欠款、账单、积分、生命周期
 * 都在这里，而且**只有一份**。它下面可以挂 1..N 张实体卡（[CardFace]）：
 *
 * * 只有一张 → 普通单卡；
 * * 多张且卡组织不同 → **套卡**（银联 + VISA / 万事达，本来就是同一张卡）；
 * * 多张且带副卡标记 → **主卡 + 副卡**（账务全归这张逻辑卡）。
 *
 * 所以**这里没有任何卡号、卡组织、卡面、卡种、等级字段**——那五列 5.0 起在
 * [CardFace] 上。往这里加回一个 `cardNumber` 就等于造出第二个「这张卡的卡号是
 * 多少」的答案，两套答案迟早对不上。
 *
 * 需要展示卡面时取 [CardFace]，不要在这里找。
 */
@Entity(
    tableName = "cards",
    foreignKeys = [
        ForeignKey(
            entity = FinancialAccount::class,
            parentColumns = ["id"],
            childColumns = ["accountId"],
            // 账户被彻底删除时，卡片回到「未归属」而不是跟着消失：
            // 注销 / 解绑卡片绝不能让卡片资料也一起没了。
            onDelete = ForeignKey.SET_NULL
        )
    ],
    indices = [Index(value = ["accountId"])]
)
data class Card(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,

    // ─── 基本信息 ───
    /** 发卡机构代码，与 `banks.code` 同源；空串 = 机构档案里没有（历史数据）。 */
    @androidx.room.ColumnInfo(defaultValue = "''")
    val institutionCode: String = "",

    /** 发卡机构展示名，如"中国工商银行"。同一逻辑卡下的所有实体卡都同属一家银行。 */
    val institution: String,
    /** 卡片类型: DEBIT / CREDIT */
    val cardType: CardType,

    // ─── 等级 & 货币 ───
    /** 本位币 ISO 4217 代码，默认 CNY */
    val baseCurrency: String = "CNY",

    // ─── 信用卡专属字段（借记卡均为 null） ───
    //
    // 账单日 / 还款日 / 积分**不在这里**（DB 28 起）：前两个属于**账户**
    // （同一账户下的卡共用同一个账单日），积分属于**银行**。它们以属性形式投影进来。
    /** 年费金额（**最小货币单位**，见 [xyz.mlxkj.cradwallet.data.amount.Amount]）；null = 未设置。 */
    val annualFeeMinor: Long? = null,
    /** 免年费条件描述，如"刷满6次免次年年费" */
    val feeWaiverCondition: String? = null,
    /** 年费周期起始月（1–12）。规则始终按该卡自己的年费周期计算。 */
    @androidx.room.ColumnInfo(defaultValue = "1") val annualFeeCycleStartMonth: Int = 1,
    /** 周期内累计消费金额门槛（最小货币单位）；null 表示不设金额条件。 */
    val annualFeeSpendThresholdMinor: Long? = null,
    /** 周期内刷卡次数门槛；null 表示不设次数条件。 */
    val annualFeeTransactionThreshold: Int? = null,
    /** 两项条件均存在时的关系：AND 或 OR。 */
    @androidx.room.ColumnInfo(defaultValue = "'AND'") val annualFeeWaiverOperator: String = ANNUAL_FEE_OPERATOR_AND,

    // ─── 其他 ───
    /** 备注 */
    val notes: String? = null,
    /**
     * 卡片生命周期：[LIFECYCLE_ACTIVE] / [LIFECYCLE_PAUSED] / [LIFECYCLE_FROZEN] / [LIFECYCLE_CLOSED]。
     *
     * 「注销」用 [LIFECYCLE_CLOSED] 表达，**不是删除**：卡片不再出现在默认卡包与未来提醒里，
     * 但资料、历史账单与资产调整记录全部保留，也不允许再新增账单。
     */
    @androidx.room.ColumnInfo(defaultValue = "'ACTIVE'")
    val lifecycleStatus: String = LIFECYCLE_ACTIVE,
    /** 排序权重，值越小越靠前 */
    val sortOrder: Int = 0,
    /** 创建时间戳 (epoch millis) */
    val createdAt: Long = System.currentTimeMillis(),
    /** 更新时间戳 (epoch millis) */
    val updatedAt: Long = System.currentTimeMillis(),
    /**
     * 这张卡当前所属的账户 —— **卡片归属的唯一真相**。
     *
     * 几张卡指向同一个账户 = 它们共用一个结算主体（金额只统计一次）。
     * CardWallet 起不允许再有第二份「当前归属」（旧的
     * `credit_card_account_members` 已整体移出运行库）。
     *
     * `null` 只出现在尚未补录归属的历史数据上；历史缺失归属走审计清单单独处理，
     * **不靠默认绑定猜测**。新建有效卡片必须选账户或建账户。
     */
    @androidx.room.ColumnInfo(defaultValue = "NULL")
    val accountId: Long? = null,
    val deletedAt: Long? = null
) {
    /**
     * 这张卡的结算账户（**不是数据库列**）。
     *
     * 由 [xyz.mlxkj.cradwallet.data.repository.CardRepository.attachAccounts] 在加载卡片时
     * 一并挂上，和卡面同一个套路。放在类体而不是构造参数上：Room 不接受构造参数上的
     * `@Ignore`，会报 `param:account -> matched property:unmatched`。
     */
    /** 展示用投影：年费（主单位）。只读。 */
    @get:androidx.room.Ignore
    val annualFee: Double? get() = annualFeeMinor?.let { major(it) }
    /** 展示用投影：年费消费门槛（主单位）。只读。 */
    @get:androidx.room.Ignore
    val annualFeeSpendThreshold: Double? get() = annualFeeSpendThresholdMinor?.let { major(it) }

    private fun major(minor: Long): Double = xyz.mlxkj.cradwallet.data.amount.Amount.toMajor(minor, baseCurrency).toDouble()

    @androidx.room.Ignore
    var account: FinancialAccount? = null

    // ─── 从账户投影（DB 28 起，卡上不再存这两列） ───
    //
    // 必须写 `@get:Ignore`：这是**没有后备字段**的计算属性，Room 会把它当成实体属性、
    // 要求构造函数里有同名参数。投影而不是冗余存储，所以取值口径只有
    // [FinancialAccount] 一处，20 多处 `card.billingDay` 的读取一行都不用改。

    /** 账单日。同一账户下的卡共用同一个值，这就是统一账户「成员卡只读继承」的含义。 */
    @get:androidx.room.Ignore
    val billingDay: Int? get() = account?.billingDay

    /** 还款日。同上。 */
    @get:androidx.room.Ignore
    val repaymentDay: Int? get() = account?.repaymentDay


    /** 是否已经注销：不再出现在默认卡包、待办与提醒中。 */
    val closed: Boolean get() = lifecycleStatus == LIFECYCLE_CLOSED

    /** 是否仍在正常使用（默认卡包只展示这一档）。 */
    val active: Boolean get() = lifecycleStatus == LIFECYCLE_ACTIVE

    companion object {
        const val LIFECYCLE_ACTIVE = "ACTIVE"
        const val LIFECYCLE_PAUSED = "PAUSED"
        const val LIFECYCLE_FROZEN = "FROZEN"
        const val LIFECYCLE_CLOSED = "CLOSED"
        const val ANNUAL_FEE_OPERATOR_AND = "AND"
        const val ANNUAL_FEE_OPERATOR_OR = "OR"

        /** 生命周期取值与中文名，界面选择器与校验共用同一份，避免两处漂移。 */
        val LIFECYCLE_LABELS: Map<String, String> = linkedMapOf(
            LIFECYCLE_ACTIVE to "正常使用",
            LIFECYCLE_PAUSED to "暂停使用",
            LIFECYCLE_FROZEN to "已冻结",
            LIFECYCLE_CLOSED to "已注销"
        )

        /** 由存储值取中文名；未知取值原样返回，不猜测。 */
        fun lifecycleLabel(value: String): String = LIFECYCLE_LABELS[value] ?: value
    }
}

// ─── 枚举定义 ───

enum class CardType(val displayName: String) {
    DEBIT("借记卡"),
    CREDIT("信用卡")
}

enum class CardOrganization(val displayName: String) {
    UNIONPAY("银联"),
    VISA("VISA"),
    MASTERCARD("万事达"),
    AMEX("American Express"),
    JCB("JCB"),
    OTHER("其他")
}

enum class CardFaceType {
    PRESET,  // 预设模板（渐变 + Logo）
    CUSTOM   // 用户上传图片
}
