package xyz.mlxkj.cradwallet.data.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * 银行/金融机构实体
 *
 * code 为主键（如 "ICBC"），Card.institution 存储 displayName 用于显示。
 */
@Entity(tableName = "banks")
data class Bank(
    @PrimaryKey
    val code: String,
    /** 显示名称，如"中国工商银行" */
    val displayName: String,
    /** 横板 Logo SVG */
    val horizontalLogoSvg: String = "",
    /** 小 Logo SVG */
    val smallLogoSvg: String = "",
    /** 品牌色 ARGB，如 "#FFC41230" */
    val brandColor: String = "#FF888888",
    // 二进制图片数据（PNG/JPG），优先于 SVG 显示
    val horizontalLogoData: ByteArray? = null,
    val horizontalLogoMimeType: String? = null,
    val smallLogoData: ByteArray? = null,
    val smallLogoMimeType: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    /**
     * 该行的信用卡账务模式：[CARD_MODE_PER_CARD]（按卡片分别管理，默认）或
     * [CARD_MODE_UNIFIED]（该行信用卡统一账户）。
     *
     * 默认一律 `PER_CARD`，**绝不按银行名称猜测**，也不内置任何银行名单 ——
     * 用户自己添加的银行同样能开启。只影响信用卡，借记卡/贷款/投资与借记卡套卡不受影响。
     */
    @ColumnInfo(defaultValue = "'PER_CARD'")
    val creditAccountMode: String = CARD_MODE_PER_CARD
) {
    companion object {
        const val CARD_MODE_PER_CARD = "PER_CARD"
        const val CARD_MODE_UNIFIED = "UNIFIED"
    }
}
