package xyz.mlxkj.cradwallet.data.entity

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * 一张**实体卡**（卡面）。
 *
 * 5.0 起「一张卡」被拆成两层：[Card] 是逻辑卡，负责**一切账务**——账单日、还款日、
 * 额度、欠款、账单、积分、生命周期都只在逻辑卡上有一份；本表只描述**这张塑料卡片
 * 本身**：卡号、卡组织、卡种名称、等级、卡面图。
 *
 * ## 为什么必须拆开
 *
 * 拆开之前「一张卡」同时承担两件事，于是下面三个需求没有一个能干净地实现：
 *
 * * **副卡**：副卡的账务全部归主卡（账单日、还款日、欠款都跟主卡走），
 *   但卡面、卡种、等级可以不同。账务与外观不在一层，就只能到处写
 *   「如果是副卡就读主卡的日期」，迟早漏一处。
 * * **套卡**（银联 + VISA / 万事达）：它们**本来就是同一张卡**，只是两个卡组织。
 *   拆开后就是「同一逻辑卡下的两个卡面」，不需要任何合并逻辑。
 * * **统一账户**：账单主体只有「账户」或「逻辑卡」两种，实体卡面根本不参与，
 *   「成员卡还单独出账单」这类问题从结构上就不存在。
 *
 * ## 副卡与套卡是同一种东西
 *
 * 两者都是「同一逻辑卡下的多个卡面」，区别只在本表的 [isSupplementary]：
 *
 * * `false` 且同一逻辑卡下有多个 → **套卡**（不同卡组织的两张塑料卡）；
 * * `true` → **副卡**（附属卡，账务同样归这张逻辑卡）。
 *
 * 因此「副卡属于主卡」「套卡就是一张卡」在底层是**同一条规则**，不需要两套管逻辑。
 *
 * ## 不要在这里放账务字段
 *
 * 任何与钱、日期、额度有关的字段都必须放在 [Card] 上。往这里加一个 `billingDay`，
 * 就等于又造出第二个「这张卡的账单日是哪天」的答案。
 */
@Entity(
    tableName = "card_faces",
    foreignKeys = [
        ForeignKey(
            entity = Card::class,
            parentColumns = ["id"],
            childColumns = ["cardId"],
            // 逻辑卡被彻底删除时，它的卡面也没有独立存在的意义。
            // 注意日常操作是「注销」（改 lifecycleStatus），不会走到这里。
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index(value = ["cardId"])]
)
data class CardFace(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,

    /** 所属逻辑卡。账务一律看这一张，卡面自己不记账。 */
    val cardId: Long,

    // ─── 实体卡自身的信息 ───

    /** 完整卡号。副卡有自己的卡号，所以卡号在卡面这一层。 */
    val cardNumber: String,

    /**
     * 卡种名称，如「哈尔滨第九届亚冬会联名卡」。
     *
     * 放在卡面而不是逻辑卡上，是因为副卡的卡种可能跟主卡不同
     * （例如主卡是白金卡、副卡是同系列的金卡）。
     */
    val cardName: String,

    /** 卡组织：UNIONPAY / VISA / MASTERCARD / AMEX / JCB / OTHER。套卡的区分就在这一列。 */
    val cardOrganization: CardOrganization,

    /** 卡片等级：PLATINUM / GOLD / STANDARD / 自定义文字。副卡可以与主卡不同。 */
    val cardLevel: String? = null,

    // ─── 卡面外观 ───

    /** 卡面类型: PRESET（白色默认）/ CUSTOM（自定义图片）。 */
    val cardFaceType: CardFaceType = CardFaceType.PRESET,

    /** 自定义卡面图片二进制数据（仅 cardFaceType=CUSTOM 时使用）。 */
    val cardFaceImage: ByteArray? = null,

    // ─── 与主卡的关系 ───

    /**
     * 是否副卡（附属卡）。
     *
     * `true` 表示这张塑料卡是别人名下开出来的附属卡：账务全部归 [cardId] 那张逻辑卡，
     * 界面上标注「副卡」。`false` 而同一逻辑卡下有多张，就是套卡（不同卡组织）。
     *
     * 注意它**不影响任何账务计算**——副卡与主卡共用同一份账务，这是由「账务只在
     * 逻辑卡上」这个结构保证的，不是靠这个标记去 if 出来的。标记只用于展示。
     */
    val isSupplementary: Boolean = false,

    /** 展示顺序，值小的排前面。主卡面建议在最前。 */
    val sortOrder: Int = 0,

    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    /**
     * 同步实体的版本号。**必须有 `DEFAULT 1`**，与其它同步实体一致。
     *
     * 少了默认值，任何「不走 Room 的裸 INSERT」都会撞 `NOT NULL constraint failed`——
     * 迁移、PC 侧夹具、跨端互操作样本全是裸 SQL。2026-09-22 在 PC 的互操作夹具上
     * 真踩过一次。
     */
    val deletedAt: Long? = null
) {
    /** 卡号后四位，界面上到处都用。 */
    val tailNumber: String get() = cardNumber.takeLast(4)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CardFace) return false
        return id == other.id &&
            cardId == other.cardId &&
            cardNumber == other.cardNumber &&
            cardName == other.cardName &&
            cardOrganization == other.cardOrganization &&
            cardLevel == other.cardLevel &&
            cardFaceType == other.cardFaceType &&
            (cardFaceImage contentEquals other.cardFaceImage) &&
            isSupplementary == other.isSupplementary &&
            sortOrder == other.sortOrder &&
            deletedAt == other.deletedAt
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + cardId.hashCode()
        result = 31 * result + cardNumber.hashCode()
        result = 31 * result + cardName.hashCode()
        result = 31 * result + cardOrganization.hashCode()
        result = 31 * result + (cardLevel?.hashCode() ?: 0)
        return result
    }
}
