package xyz.mlxkj.cradwallet.data.entity

import androidx.room.Entity

/**
 * 卡组织卡片等级实体
 *
 * 每个卡组织（organization，如 "UNIONPAY"、"VISA"）拥有自己的等级列表，
 * levelName 为「英文代码+中文名」混排形式，如 "DIAMOND钻石卡"、"PLATINUM白金卡"。
 *
 * 卡片（cards.cardLevel）直接存储所选等级的 levelName 文本。
 * 因此：
 * - 重命名等级时必须在同一事务中级联更新 cards.cardLevel（见 CardLevelDao.renameLevelWithCards）；
 * - 已有卡片使用的等级不允许删除（见 CardLevelDao.deleteLevelIfUnused）。
 *
 * 不对 cards 建外键约束：历史卡片可能存有旧版本等级代码或用户自定义文本，
 * 硬外键会让 8→9 迁移和历史数据写入失败；关联与保护由 DAO 层事务逻辑保证。
 */
@Entity(
    tableName = "card_organization_levels",
    primaryKeys = ["organization", "levelName"]
)
data class CardOrganizationLevel(
    /** 卡组织代码，与 card_organization_logos.organization / CardOrganization.name 对应，如 "VISA" */
    val organization: String,
    /** 等级名称（英文+中文），如 "DIAMOND钻石卡"，同一组织内唯一 */
    val levelName: String,
    /** 排序权重，值越小越靠前（等级从低到高） */
    val sortOrder: Int = 0,
    /** 创建时间戳 (epoch millis) */
    val createdAt: Long = System.currentTimeMillis(),
    /** 更新时间戳 (epoch millis) */
    val updatedAt: Long = System.currentTimeMillis()
)
