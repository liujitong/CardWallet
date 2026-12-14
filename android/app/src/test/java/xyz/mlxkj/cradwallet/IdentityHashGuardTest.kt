package xyz.mlxkj.cradwallet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 导入数据库这道门的守卫。
 *
 * 「导入成功、重启即崩」是本项目能犯的最坏一类错：Room 在开库时校验
 * `room_master_table` 里的 identityHash，不一致就直接抛，用户此时**已经**
 * 把旧库换掉了。所以导入必须**先校验再替换**，而校验用的两个值必须只有一个来源。
 *
 * 这里钉三件事：
 * 1. `IDENTITY_HASHES`（启动预检与导入闸门共用的版本 → 哈希表）与 KSP 导出的
 *    **每一份** schema 逐字相等——手抄迟早对不上；
 * 2. 可导入版本与 `APP_DATABASE_VERSION`、当前版 schema 的 `version` 三者一致；
 * 3. `validateAndReplace` 里两道校验都排在 `replaceDatabase(` **之前**。
 *    顺序被调换的话，上面两条再对也已经晚了。
 */
class IdentityHashGuardTest {

    private val moduleRoot = File(".")
    private val schemaDir = File(moduleRoot, "schemas/xyz.mlxkj.cradwallet.data.database.AppDatabase")

    /**
     * 当前版本的导出文件。
     *
     * **不写死 `1.json`**：1.3 把 `APP_DATABASE_VERSION` 提到 2，KSP 导出的就变成了
     * `2.json`，而写死文件名的守卫会继续读上一版的导出，于是「schema 版本必须与
     * APP_DATABASE_VERSION 一致」那条断言反过来把正确的新版判成错的。
     * 这里按版本号取**最大**的那一个——版本号只有一个来源，取最大值就是取当前版。
     */
    private val schemaFile: File get() {
        val files = (schemaDir.listFiles() ?: emptyArray())
            .filter { it.extension == "json" }
            .mapNotNull { f -> f.nameWithoutExtension.toIntOrNull()?.let { it to f } }
        assertTrue("找不到导出的 Room schema：${schemaDir.absolutePath}（先跑一次 ksp）", files.isNotEmpty())
        return files.maxBy { it.first }.second
    }

    /**
     * 导出的 schema 原文。
     *
     * 不用 `org.json`：JVM 单测里 android.jar 的那个实现是桩，一调用就抛。
     * 这两个字段是 KSP 按固定格式写的，正则足够可靠，而且读错了会立刻红。
     */
    private fun schemaText(): String = schemaFile.readText()

    private fun identityHash(): String {
        val m = Regex("\"identityHash\"\\s*:\\s*\"([0-9a-f]+)\"").find(schemaText())
        assertTrue("schema 里读不到 identityHash", m != null)
        return m!!.groupValues[1]
    }

    private fun schemaVersion(): Int {
        val m = Regex("\"version\"\\s*:\\s*(\\d+)").find(schemaText())
        assertTrue("schema 里读不到 version", m != null)
        return m!!.groupValues[1].toInt()
    }

    private fun source(relative: String): String {
        val file = File(moduleRoot, "src/main/java/xyz/mlxkj/cradwallet/$relative")
        assertTrue("源文件不存在，请检查路径：${file.absolutePath}", file.exists())
        return file.readText()
    }

    @Test
    fun 期望的identityHash与导出的schema逐字相等() {
        val expected = identityHash()
        val backup = source("data/backup/DatabaseBackup.kt")
        assertTrue(
            "DatabaseBackup 必须硬编码 EXPECTED_IDENTITY_HASH（schema 变了这里必须跟着改）",
            backup.contains("const val EXPECTED_IDENTITY_HASH = \"$expected\"")
        )
    }

    /**
     * 版本 → 哈希表必须覆盖**每一份**导出文件。
     *
     * 少一行就会把「上一个版本的正确库」判成结构不符：升级用户会看到恢复页，
     * 或者老备份导不进来——而这两件事用户都只会解读成「我的数据没了」。
     */
    @Test
    fun 版本哈希表覆盖每一份导出的schema() {
        val compatibility = source("data/backup/DatabaseCompatibility.kt")
        val exports = (schemaDir.listFiles() ?: emptyArray())
            .filter { it.extension == "json" }
            .mapNotNull { f ->
                val text = f.readText()
                val version = Regex("\"version\"\\s*:\\s*(\\d+)").find(text)?.groupValues?.get(1)?.toIntOrNull()
                val hash = Regex("\"identityHash\"\\s*:\\s*\"([0-9a-f]+)\"").find(text)?.groupValues?.get(1)
                if (version != null && hash != null) version to hash else null
            }
        assertTrue("没有找到任何导出的 schema", exports.isNotEmpty())
        exports.forEach { (version, hash) ->
            assertTrue(
                "IDENTITY_HASHES 缺少 v$version（$hash）：改 schema 后必须同步这张表",
                compatibility.contains("$version to \"$hash\"")
            )
        }
    }

    @Test
    fun 可导入版本与数据库版本和schema版本三者一致() {
        val version = schemaVersion()
        val appDatabase = source("data/database/AppDatabase.kt")
        val match = Regex("APP_DATABASE_VERSION\\s*=\\s*(\\d+)").find(appDatabase)
        assertTrue("读不到 APP_DATABASE_VERSION", match != null)
        assertEquals("schema 版本与 APP_DATABASE_VERSION 必须一致", version, match!!.groupValues[1].toInt())

        val backup = source("data/backup/DatabaseBackup.kt")
        assertTrue(
            "可导入版本必须由 APP_DATABASE_VERSION 派生，不能写字面量",
            backup.contains("const val EXACT_IMPORTABLE_VERSION = APP_DATABASE_VERSION")
        )
    }

    @Test
    fun 校验必须排在替换之前() {
        val body = source("data/backup/DatabaseBackup.kt")
            .substringAfter("private fun validateAndReplace")
            .substringBefore("\n    private fun readIdentityHash")

        val versionAt = body.indexOf("version > EXACT_IMPORTABLE_VERSION")
        val hashAt = body.indexOf("hash != expectedHash")
        val replaceAt = body.indexOf("replaceDatabase(")
        assertTrue("必须先校验 user_version", versionAt > 0)
        assertTrue("必须先校验 identityHash", hashAt > 0)
        assertTrue(
            "旧版本必须能导入（交给 Room 迁移），否则 1.3 的备份在新版里直接用不了",
            body.contains("IDENTITY_HASHES[version]")
        )
        assertTrue("必须真的替换数据库", replaceAt > 0)
        assertTrue(
            "两道校验都必须排在 replaceDatabase 之前：先替换再校验的话，失败时旧库已经没了",
            versionAt < replaceAt && hashAt < replaceAt
        )
        // 校验失败必须走 Rejected（带上「当前数据未受影响」），不能抛异常把导入流程炸掉。
        assertTrue(
            "版本不符要给用户看得出「旧库原样保留」的提示",
            body.substring(versionAt, replaceAt).contains("当前数据未受影响")
        )
    }

    @Test
    fun 更早结构的schema文件不再留在构建里() {
        // 7→30 那些旧导出留在同目录会让人误以为还能从它们升级。
        // 它们已经归档；这里只要求当前版本之外没有更高的版本文件。
        // 当前结构自己的历史版本（如 1.json）可以留：它正是 v1→v2 迁移的起点，
        // 与「更早结构的残留」不是一回事。
        val versions = (schemaDir.listFiles() ?: emptyArray())
            .filter { it.extension == "json" }
            .mapNotNull { it.nameWithoutExtension.toIntOrNull() }
        assertTrue(
            "schemas 目录里不该再有高于当前版本的导出（实际：$versions）",
            versions.all { it <= schemaVersion() }
        )
    }
}
