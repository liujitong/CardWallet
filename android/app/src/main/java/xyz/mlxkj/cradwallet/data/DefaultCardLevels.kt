package xyz.mlxkj.cradwallet.data

import xyz.mlxkj.cradwallet.data.entity.CardOrganizationLevel

/**
 * 默认卡组织卡片等级数据
 *
 * 各卡组织等级体系依据公开资料整理（2026-09 核对）：
 * - 银联：普卡 / 金卡 / 白金卡 / 钻石卡
 * - VISA：Classic 普卡 / Gold 金卡 / Platinum 白金卡 / Signature 御玺卡 / Infinite 无限卡
 * - 万事达：Standard 标准卡 / Gold 金卡 / Platinum 白金卡 / Titanium 钛金卡 / World 世界卡 / World Elite 世界之极卡
 * - 美国运通：Green 绿卡 / Gold 金卡 / Platinum 白金卡 / Centurion 百夫长黑金卡
 * - JCB：普卡 / 金卡 / 白金卡 / GRAND 御尊卡 / THE CLASS 至尊卡
 * - 大莱：普卡 / 金卡 / 白金卡；Discover 无明确等级体系，仅普卡
 *
 * 等级名称统一采用「英文代码 + 中文名」写法（如 "DIAMOND钻石卡"），用户可在
 * 卡组织管理界面按组织增改删；改名会级联更新引用它的卡片，有卡片引用的等级不能删除。
 */
object DefaultCardLevels {

    /**
     * 默认卡等级数据版本号。
     * 当默认等级列表被修改时递增此值，并在 MainActivity 中按 LOGO_DATA_VERSION
     * 的既有模式提示老用户同步。首次写入（版本 1）通过数据库迁移 8→9 完成，
     * 属于不涉及用户决策的技术性预置数据，无需弹窗确认。
     */
    const val CARD_LEVEL_DATA_VERSION = 1

    /** 各卡组织的默认等级列表（sortOrder 从低到高） */
    fun all(): List<CardOrganizationLevel> =
        levels("UNIONPAY", listOf(
            "STANDARD普卡", "GOLD金卡", "PLATINUM白金卡", "DIAMOND钻石卡"
        )) + levels("VISA", listOf(
            "CLASSIC普卡", "GOLD金卡", "PLATINUM白金卡", "SIGNATURE御玺卡", "INFINITE无限卡"
        )) + levels("MASTERCARD", listOf(
            "STANDARD标准卡", "GOLD金卡", "PLATINUM白金卡", "TITANIUM钛金卡",
            "WORLD世界卡", "WORLD ELITE世界之极卡"
        )) + levels("AMEX", listOf(
            "GREEN绿卡", "GOLD金卡", "PLATINUM白金卡", "CENTURION百夫长黑金卡"
        )) + levels("JCB", listOf(
            "STANDARD普卡", "GOLD金卡", "PLATINUM白金卡", "GRAND御尊卡", "THE CLASS至尊卡"
        )) + levels("DINERS", listOf(
            "STANDARD普卡", "GOLD金卡", "PLATINUM白金卡"
        )) + levels("DISCOVER", listOf(
            "STANDARD普卡"
        )) + levels("OTHER", listOf(
            "STANDARD普卡", "GOLD金卡", "PLATINUM白金卡", "DIAMOND钻石卡"
        ))

    /**
     * 旧版本（1.0F–1.0FG）卡片等级固定代码 → 新等级名称的映射，按卡组织区分。
     *
     * 旧版 CardLevelDropdown 只允许从固定代码列表选择（STANDARD/GOLD/PLATINUM/TITANIUM/
     * DIAMOND/INFINITE/SIGNATURE/WORLD/WORLD_ELITE/CENTURION/BUSINESS_GOLD/BUSINESS_PLATINUM），
 * 因此数据库中旧值均为这些代码之一，映射不会覆盖用户自定义文本。
     * 仅当旧代码在该卡组织的新等级表中确有对应等级时才转换；
     * 无对应（如 UNIONPAY 卡上的 CENTURION、商务卡系列）则保留原值，
     * 展示层 CardFormatter.levelDisplayName 仍按旧代码显示中文名。
     */
    val LEGACY_CODE_MIGRATIONS: Map<String, Map<String, String>> = mapOf(
        "UNIONPAY" to mapOf(
            "STANDARD" to "STANDARD普卡",
            "GOLD" to "GOLD金卡",
            "PLATINUM" to "PLATINUM白金卡",
            "DIAMOND" to "DIAMOND钻石卡"
        ),
        "VISA" to mapOf(
            "STANDARD" to "CLASSIC普卡",
            "GOLD" to "GOLD金卡",
            "PLATINUM" to "PLATINUM白金卡",
            "SIGNATURE" to "SIGNATURE御玺卡",
            "INFINITE" to "INFINITE无限卡"
        ),
        "MASTERCARD" to mapOf(
            "STANDARD" to "STANDARD标准卡",
            "GOLD" to "GOLD金卡",
            "PLATINUM" to "PLATINUM白金卡",
            "TITANIUM" to "TITANIUM钛金卡",
            "WORLD" to "WORLD世界卡",
            "WORLD_ELITE" to "WORLD ELITE世界之极卡"
        ),
        "AMEX" to mapOf(
            "STANDARD" to "GREEN绿卡",
            "GOLD" to "GOLD金卡",
            "PLATINUM" to "PLATINUM白金卡",
            "CENTURION" to "CENTURION百夫长黑金卡"
        ),
        "JCB" to mapOf(
            "STANDARD" to "STANDARD普卡",
            "GOLD" to "GOLD金卡",
            "PLATINUM" to "PLATINUM白金卡"
        ),
        "DINERS" to mapOf(
            "STANDARD" to "STANDARD普卡",
            "GOLD" to "GOLD金卡",
            "PLATINUM" to "PLATINUM白金卡"
        ),
        "DISCOVER" to mapOf(
            "STANDARD" to "STANDARD普卡"
        ),
        "OTHER" to mapOf(
            "STANDARD" to "STANDARD普卡",
            "GOLD" to "GOLD金卡",
            "PLATINUM" to "PLATINUM白金卡",
            "DIAMOND" to "DIAMOND钻石卡"
        )
    )

    private fun levels(organization: String, names: List<String>): List<CardOrganizationLevel> =
        names.mapIndexed { index, name ->
            CardOrganizationLevel(
                organization = organization,
                levelName = name,
                sortOrder = index
            )
        }
}
