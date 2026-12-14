package xyz.mlxkj.cradwallet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.mlxkj.cradwallet.data.database.APP_DATABASE_VERSION
import xyz.mlxkj.cradwallet.data.database.RoomBaseline
import java.io.File

/**
 * 迁移用的规范 DDL 必须与 Room 导出的 schema 逐字一致。
 *
 * 这不是「代码好看」的问题：v2 及更早有一部分表是 PC 端手写 DDL 建的，列默认值与 Room
 * 期望不同。Room 打开库后逐表比对 `TableInfo`，**任何一张表不符就整库迁移失败**，
 * 用户看到的是「无法完成数据升级」——而那时旧的库还没换掉，App 就是打不开。
 *
 * 所以 [RoomBaseline] 这份拷贝一旦和实体漂移，用户就再也升级不上来。这里钉四件事：
 *
 * 1. 基线里的版本号与 `APP_DATABASE_VERSION` 一致；
 * 2. 每条建表语句都能在导出的 `createSql` 里**逐字**找到（只差 `${TABLE_NAME}` 占位符）；
 * 3. 每条索引语句同理，且重建后不会漏建索引；
 * 4. 迁移代码真的用了这份基线（而不是又手写一份 DDL 走回老路）。
 */
class RoomBaselineTest {

    private val schemaDir = File(".", "schemas/xyz.mlxkj.cradwallet.data.database.AppDatabase")
    private val migrationSource = File(
        "src/main/java/xyz/mlxkj/cradwallet/data/database/AppDatabase.kt"
    )

    /**
     * 当前版本的导出文件：取**版本号最大**的那份。
     *
     * 不写死文件名——写死 `1.json` 的守卫在版本号提到 2 之后会继续读上一版，
     * 于是「必须一致」的断言反过来把正确的新版判成错的（1.3 踩过）。
     */
    private val schemaText: String by lazy {
        val files = (schemaDir.listFiles() ?: emptyArray())
            .filter { it.extension == "json" }
            .mapNotNull { f -> f.nameWithoutExtension.toIntOrNull()?.let { it to f } }
        assertTrue("找不到导出的 Room schema：${schemaDir.absolutePath}（先跑一次 ksp）", files.isNotEmpty())
        files.maxBy { it.first }.second.readText()
    }

    private fun exportedCreateSql(table: String): String? {
        val m = Regex(
            "\"tableName\"\\s*:\\s*\"$table\"[\\s\\S]*?\"createSql\"\\s*:\\s*\"([^\"]*)\""
        ).find(schemaText) ?: return null
        return m.groupValues[1]
    }

    @Test
    fun baselineVersionMatchesDatabaseVersion() {
        assertEquals(
            "RoomBaseline 是给哪个版本生成的？必须与 APP_DATABASE_VERSION 一致",
            APP_DATABASE_VERSION,
            RoomBaseline.VERSION
        )
    }

    @Test
    fun everyBaselineDdlComesFromExportedSchema() {
        assertTrue("基线不能是空的", RoomBaseline.CREATE_TABLES.isNotEmpty())
        RoomBaseline.CREATE_TABLES.forEach { (table, ddl) ->
            val exported = exportedCreateSql(table)
            assertTrue("导出的 schema 里没有表 $table", exported != null)
            // 导出文件里表名是 `${TABLE_NAME}` 占位符（**不带反引号**），其余必须逐字相同
            // （含默认值、notNull、外键）。
            val placeholder = exported!!.replace("\${TABLE_NAME}", table)
            assertEquals(
                "$table 的规范 DDL 与导出的 schema 不一致：改实体后要重新跑 " +
                    "`python tools/gen_room_baseline.py --write`",
                placeholder.replaceFirst("CREATE TABLE IF NOT EXISTS", "CREATE TABLE"),
                ddl
            )
        }
    }

    @Test
    fun everyRebuiltTableGetsItsIndicesBack() {
        // 旧表 DROP 时索引一起没了，重建后必须补回来，否则下一次启动的 TableInfo
        // 比对会因为「缺索引」再炸一次。
        RoomBaseline.CREATE_TABLES.keys.forEach { table ->
            val indices = RoomBaseline.CREATE_INDICES[table]
            assertTrue("$table 没有索引清单（哪怕是空表也要显式 emptyList）", indices != null)
            indices.orEmpty().forEach { sql ->
                // 索引语句在导出文件里同样用占位符（**带反引号**：`${TABLE_NAME}`），
                // 换回去再逐字比对。
                val normalized = sql.replace("`$table`", "`\${TABLE_NAME}`")
                assertTrue(
                    "$table 的索引与导出的 schema 不一致：$sql",
                    schemaText.contains(normalized)
                )
            }
        }
    }

    @Test
    fun migrationUsesTheBaselineInsteadOfHandWrittenDdl() {
        val code = SourceScan.code(migrationSource.readText())
        assertTrue(
            "2→3 迁移必须按 RoomBaseline 重建，否则手写 DDL 会再次与实体漂移",
            code.contains("RoomBaseline.CREATE_TABLES.keys.forEach")
        )
        assertTrue(
            "索引必须从基线上补回来",
            code.contains("RoomBaseline.CREATE_INDICES")
        )
        assertTrue(
            "重建前要备份自增游标，否则删过的 id 会被回收",
            code.contains("backupAutoincrementCounters")
        )
        assertTrue(
            "重建后要恢复自增游标",
            code.contains("restoreAutoincrementCounters")
        )
        // 反向守卫：不许再出现手写的 credit_card_statements 建表语句。
        assertTrue(
            "迁移里不该再手写 credit_card_statements 的 DDL",
            !code.contains("CREATE TABLE IF NOT EXISTS `credit_card_statements_new`")
        )
    }
}
