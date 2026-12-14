package xyz.mlxkj.cradwallet.data.backup

import android.content.Context
import android.net.Uri
import dagger.hilt.android.qualifiers.ApplicationContext
import android.database.sqlite.SQLiteDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import xyz.mlxkj.cradwallet.data.database.APP_DATABASE_VERSION
import xyz.mlxkj.cradwallet.data.database.AppDatabase
import xyz.mlxkj.cradwallet.data.database.MIN_DATABASE_VERSION
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 本端目标 schema 版本。导入时**高于它的一律拒绝**，同代旧版本（≥ [MIN_DATABASE_VERSION]）
 * 放行并交给 Room 迁移——1.3 导出的 v2 备份必须还能导进 1.4。
 *
 * 1 代的库（v30）必须先用一次性转换工具转成 CardWallet 的库再导入：
 * 它在数字上「更高」，但结构完全是另一套，任何按当前结构读它的尝试都是错的。
 */
const val EXACT_IMPORTABLE_VERSION = APP_DATABASE_VERSION

/**
 * 房间（Room）校验用的身份哈希；库里的 `room_master_table.identity_hash` 必须等于它。
 *
 * **只有一个来源**：KSP 导出的 `app/schemas/.../` 下**当前版本**的那一份
 * （`APP_DATABASE_VERSION = 2` 时是 `2.json`）。改了 schema 而忘了同步这个值，
 * `IdentityHashGuardTest` 会红。别手抄——手抄迟早对不上，而对不上的后果是
 * 「导入成功、重启即崩」。
 */
const val EXPECTED_IDENTITY_HASH = "ee416268651f5aa8a917775aaf9277af"

/** 导入 / 导出的结果。 */
sealed interface BackupOutcome {

    /** 导出成功。[bytes] 是写出的字节数。 */
    data class Exported(val fileName: String, val bytes: Long) : BackupOutcome

    /**
     * 导入成功：数据库文件已被替换，**但 Room 还持有旧库的句柄**，
     * 调用方必须在拿到这个结果后尽快重启进程（见 `restartToMain`）。
     *
     * [sourceVersion] 是导入文件自带的 schema 版本；
     * [safetyCopy] 是替换前自动留下的旧库副本，想回退时可以直接用它覆盖回去。
     */
    data class Imported(val sourceVersion: Int, val safetyCopy: File) : BackupOutcome

    /** 被拒绝或失败，**原有数据未被替换**。[reason] 可直接展示给用户。 */
    data class Rejected(val reason: String) : BackupOutcome
}

/**
 * 数据库整库的导出与导入。
 *
 * 导出的就是 Room 自己那个 `card_wallet.db`，导入则是把它整个换掉——
 * 这是最彻底也最容易理解的口径：用户拿到的是一份可直接用 SQLite 工具打开的库，
 * 恢复时也不再经过任何业务层转换，**不会出现「导入后金额被改写」这种事**。
 *
 * 安全约定：
 * - 导出前先 `wal_checkpoint(FULL)`，否则最近的改动还留在 `-wal` 里，导出的库会「缺最新数据」；
 * - 导入前先校验文件头与 schema 版本，**高于本机版本的备份一律拒绝**（Room 不会为降级跑迁移）；
 * - 替换前把现有库完整复制一份到 [lastImportBackup]，替换失败会用它回滚；
 * - 换库时同步删掉 `-wal` / `-shm`，避免残留的 WAL 与新库不匹配。
 */
@Singleton
class DatabaseBackup @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val database: AppDatabase
) {

    private val dbFile: File get() = context.getDatabasePath(AppDatabase.DATABASE_NAME)

    /** 上一次导入前自动留下的旧库副本；没有导入过就不存在。 */
    val lastImportBackup: File get() = File(context.filesDir, "backup/card_wallet_before_import.db")

    /** 导出整库到 [uri]（由系统文件选择器返回的写入位置）。 */
    suspend fun exportTo(uri: Uri): BackupOutcome = withContext(Dispatchers.IO) {
        try {
            checkpoint()
            val bytes = dbFile.length()
            val output = context.contentResolver.openOutputStream(uri, "wt")
                ?: return@withContext BackupOutcome.Rejected("无法写入所选位置，请换一个目录后重试。")
            output.use { out -> dbFile.inputStream().use { it.copyTo(out) } }
            BackupOutcome.Exported(dbFile.name, bytes)
        } catch (e: Exception) {
            BackupOutcome.Rejected("导出失败：${e.message ?: "未知错误"}。当前数据未受影响。")
        }
    }

    /** 为 WebDAV 生成一致的临时快照；调用方用完后必须删除。 */
    suspend fun createSnapshot(file: File): BackupOutcome = withContext(Dispatchers.IO) {
        try {
            checkpoint()
            file.parentFile?.mkdirs()
            dbFile.copyTo(file, overwrite = true)
            BackupOutcome.Exported(file.name, file.length())
        } catch (e: Exception) {
            BackupOutcome.Rejected("创建备份失败：${e.message ?: "未知错误"}。当前数据未受影响。")
        }
    }

    /** 从 [uri] 导入整库。成功后**必须重启进程**。 */
    suspend fun importFrom(uri: Uri): BackupOutcome = withContext(Dispatchers.IO) {
        val staging = File(context.cacheDir, "import_staging.db")
        try {
            val input = context.contentResolver.openInputStream(uri)
                ?: return@withContext BackupOutcome.Rejected("无法读取所选文件，请重试。")
            input.use { source -> staging.outputStream().use { source.copyTo(it) } }

            validateAndReplace(staging)
        } catch (e: Exception) {
            BackupOutcome.Rejected("导入失败：${e.message ?: "未知错误"}。原有数据未被替换。")
        } finally {
            if (staging.exists()) staging.delete()
        }
    }

    /** 导入已经下载并解密到本机的数据库，校验与系统文件选择器路径完全相同。 */
    suspend fun importFromFile(source: File): BackupOutcome = withContext(Dispatchers.IO) {
        val staging = File(context.cacheDir, "cloud_import_staging.db")
        try {
            source.copyTo(staging, overwrite = true)
            validateAndReplace(staging)
        } catch (e: Exception) {
            BackupOutcome.Rejected("导入失败：${e.message ?: "未知错误"}。原有数据未被替换。")
        } finally {
            if (staging.exists()) staging.delete()
        }
    }

    /**
     * **先校验、后替换**，顺序不能反：一上来就覆盖库，校验失败时用户的账本已经没了。
     *
     * 校验两件事：
     * 1. `user_version` 必须是本端认识的版本（[MIN_DATABASE_VERSION] ~ 目标版本）；
     * 2. `room_master_table.identity_hash` 必须等于**那个版本**的期望值——
     *    否则库能被 SQLite 打开，但应用一启动就撞 Room 的结构校验，等于变砖。
     *    旧版本放行后由 Room 在下次启动时跑迁移，这与「升级应用」走的是同一条路。
     */
    private fun validateAndReplace(staging: File): BackupOutcome {
        // 与启动时预检 DatabaseCompatibility.classify 同一套规则：
        // 读函数也共用，避免「导入放行了一个启动会上 characters 禁止打开的库」。
        val version = DatabaseCompatibility.readSchemaVersion(staging)
            ?: return BackupOutcome.Rejected("这个文件不是 SQLite 数据库，当前数据未受影响。")
        val expectedHash = DatabaseCompatibility.IDENTITY_HASHES[version]
        if (version > EXACT_IMPORTABLE_VERSION) {
            return BackupOutcome.Rejected(
                "这是更早版本留下的旧数据库（版本 $version），或者来自更新版本的应用。" +
                    "它不会被自动改写，请先把应用升级到对应版本，或用电脑上的转换工具生成 " +
                    "CardWallet 数据库再导入。当前数据未受影响。"
            )
        }
        if (version < MIN_DATABASE_VERSION || expectedHash == null) {
            return BackupOutcome.Rejected(
                "数据库版本为 $version，本应用无法识别（支持 $MIN_DATABASE_VERSION ~ " +
                    "$EXACT_IMPORTABLE_VERSION），已取消导入。当前数据未受影响。"
            )
        }
        val hash = DatabaseCompatibility.readIdentityHash(staging)
        if (hash == null || hash != expectedHash) {
            return BackupOutcome.Rejected(
                "这个数据库的结构与本应用不一致（身份校验未通过），已取消导入。" +
                    "请用与本机版本配套的 CardWallet 数据库。当前数据未受影响。"
            )
        }
        replaceDatabase(staging)
        return BackupOutcome.Imported(version, lastImportBackup)
    }

    /**
     * Room 默认用 WAL：最近的写入可能还在 `-wal` 里。不做 checkpoint 就复制 `.db`，
     * 导出的库会缺掉最近的改动——这是最容易踩、又最难发现的坑。
     */
    private fun checkpoint() {
        database.openHelper.writableDatabase
            .query("PRAGMA wal_checkpoint(FULL)")
            .use { it.moveToFirst() }
    }

    /**
     * 用 [staging] 替换现有数据库。
     *
     * 顺序是「先备份 → 再关库 → 删副作用文件 → 替换 → 失败则回滚」。
     * 关库之后 Room 就不能再用了，所以 [importFrom] 的调用方拿到成功结果后要立刻重启。
     */
    private fun replaceDatabase(staging: File) {
        checkpoint()
        lastImportBackup.parentFile?.mkdirs()
        dbFile.copyTo(lastImportBackup, overwrite = true)

        database.close()
        File(dbFile.path + "-wal").delete()
        File(dbFile.path + "-shm").delete()

        try {
            staging.copyTo(dbFile, overwrite = true)
        } catch (e: Exception) {
            // 多半是空间不足。把刚备份的库放回去，保证用户至少回到导入前的状态。
            runCatching { lastImportBackup.copyTo(dbFile, overwrite = true) }
            throw e
        }
    }
}
