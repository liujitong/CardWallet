package xyz.mlxkj.cradwallet.data.entity

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * 卡组织 Logo 实体
 *
 * 支持两种格式存储：
 * - svgData: SVG XML 文本（矢量，可编辑）
 * - imageData + mimeType: PNG/JPG 二进制数据（位图，从文件或 URL 下载）
 * 显示优先级：imageData > svgData > 默认占位
 */
@Entity(tableName = "card_organization_logos")
data class CardOrganizationLogo(
    @PrimaryKey
    val organization: String,  // 对应 CardOrganization.name，如 "VISA", "UNIONPAY"
    /** Logo 显示名称 */
    val displayName: String,
    /** SVG 原始 XML 文本（当 imageData 为 null 时使用） */
    val svgData: String = "",
    /** 二进制图片数据（PNG/JPG），优先于 svgData 显示 */
    val imageData: ByteArray? = null,
    /** 图片 MIME 类型，如 "image/png", "image/jpeg" */
    val mimeType: String? = null,
    /** 创建时间戳 */
    val createdAt: Long = System.currentTimeMillis(),
    /** 更新时间戳 */
    val updatedAt: Long = System.currentTimeMillis()
)
