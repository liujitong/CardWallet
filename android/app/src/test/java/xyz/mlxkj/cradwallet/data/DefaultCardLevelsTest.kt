package xyz.mlxkj.cradwallet.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 默认卡等级数据与旧代码映射的一致性测试。
 *
 * 这些约束是数据库迁移 8→9 校验（迁移后不允许残留可映射的旧代码）
 * 与 UI 级联改名的正确性前提：
 * - 旧代码映射的目标等级必须存在于对应组织的默认等级表中，
 *   否则迁移后卡片值会与等级表脱节；
 * - 同组织内等级名必须唯一，否则复合主键插入会被 IGNORE 静默丢弃，
 *   造成等级缺失。
 */
class DefaultCardLevelsTest {

    private val defaults = DefaultCardLevels.all()

    @Test
    fun `八个默认卡组织均有等级数据`() {
        val orgs = defaults.map { it.organization }.toSet()
        assertEquals(
            setOf(
                "UNIONPAY", "VISA", "MASTERCARD", "AMEX",
                "JCB", "DINERS", "DISCOVER", "OTHER"
            ),
            orgs
        )
        orgs.forEach { org ->
            assertTrue("组织 $org 的等级列表不应为空", defaults.count { it.organization == org } > 0)
        }
    }

    @Test
    fun `同组织内等级名唯一`() {
        val duplicated = defaults
            .groupBy { "${it.organization}|${it.levelName}" }
            .filterValues { it.size > 1 }
            .keys
        assertTrue("存在重复的组织+等级名：$duplicated", duplicated.isEmpty())
    }

    @Test
    fun `每个组织内 sortOrder 从 0 连续递增`() {
        defaults.groupBy { it.organization }.forEach { (org, levels) ->
            val orders = levels.map { it.sortOrder }.sorted()
            assertEquals(
                "组织 $org 的 sortOrder 应为 0..n-1 连续递增：$orders",
                (0 until levels.size).toList(),
                orders
            )
        }
    }

    @Test
    fun `等级名非空且不含首尾空白`() {
        defaults.forEach { level ->
            assertTrue(
                "组织 ${level.organization} 存在空等级名",
                level.levelName.isNotBlank() && level.levelName == level.levelName.trim()
            )
        }
    }

    @Test
    fun `旧代码映射的目标等级均存在于该组织默认等级表`() {
        DefaultCardLevels.LEGACY_CODE_MIGRATIONS.forEach { (org, codeMap) ->
            val levelNames = defaults
                .filter { it.organization == org }
                .map { it.levelName }
                .toSet()
            assertTrue("组织 $org 缺少默认等级表，但存在旧代码映射", levelNames.isNotEmpty())
            codeMap.forEach { (oldCode, newName) ->
                assertTrue(
                    "组织 $org 的旧代码 $oldCode 映射到不存在的等级「$newName」",
                    newName in levelNames
                )
            }
        }
    }

    @Test
    fun `旧代码映射的 key 是纯代码且不指向自身`() {
        // 旧版 UI 只写入固定代码（全大写/下划线），映射 key 不应包含新命名（含中文）
        DefaultCardLevels.LEGACY_CODE_MIGRATIONS.forEach { (_, codeMap) ->
            codeMap.forEach { (oldCode, newName) ->
                assertTrue("旧代码 $oldCode 应为纯代码形式（不含中文）", oldCode == oldCode.uppercase() && !oldCode.any { it > '\u007F' })
                assertTrue("旧代码 $oldCode 不应映射到自身", oldCode != newName)
            }
        }
    }

    @Test
    fun `无旧代码对应的等级仅限设计内允许的新增选项`() {
        // 旧版固定代码中不存在对应项的等级（用户新选的可选项，非迁移目标），
        // 新增此类等级时必须在此登记，防止无意间遗漏旧代码映射。
        val allowedUnmapped = mapOf(
            "JCB" to setOf("GRAND御尊卡", "THE CLASS至尊卡")
        )
        DefaultCardLevels.LEGACY_CODE_MIGRATIONS.forEach { (org, codeMap) ->
            val levelNames = defaults
                .filter { it.organization == org }
                .map { it.levelName }
                .toSet()
            val mappedTargets = codeMap.values.toSet()
            val unmapped = levelNames - mappedTargets
            val allowed = allowedUnmapped[org].orEmpty()
            assertTrue(
                "组织 $org 存在未登记的无旧代码对应等级 ${unmapped - allowed}",
                unmapped.all { it in allowed }
            )
        }
    }
}
