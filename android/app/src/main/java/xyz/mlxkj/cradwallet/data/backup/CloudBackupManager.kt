package xyz.mlxkj.cradwallet.data.backup

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

sealed interface CloudBackupOutcome {
    data class Success(val message: String) : CloudBackupOutcome
    data class Listed(val backups: List<RemoteBackup>) : CloudBackupOutcome
    data class Imported(val sourceVersion: Int) : CloudBackupOutcome
    data class Failed(val reason: String) : CloudBackupOutcome
}

/** [CloudBackupManager.inspect] 的结果：云端快照的库版本 + 解密后的明文库。 */
sealed interface InspectOutcome {
    /** 读成功。[plain] 由调用方负责删除。 */
    data class Read(val version: Int, val plain: File) : InspectOutcome
    data class Failed(val reason: String) : InspectOutcome
}

@Singleton
class CloudBackupManager @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val backup: DatabaseBackup,
    private val client: WebDavBackupClient
) {
    suspend fun test(settings: WebDavSettings) = io { client.test(settings); CloudBackupOutcome.Success("连接成功") }

    /**
     * 远端备份文件名。
     *
     * 格式与 PC 端 `CloudBackupManager.backup_name()` **完全一致**
     * （`CardWallet-yyyyMMdd-HHmmss.cwbackup`），两端共用同一个坚果云目录时
     * 名字风格统一，排查问题时一眼能看出是谁写的。
     * 注意这里刻意**不带客户端版本号**：文件名参与"云端是否变化"的判定，
     * 让版本号进去会导致升级 App 后被误判成"云端变了"。
     */
    fun backupName(now: Date = Date()): String =
        "CardWallet-${SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(now)}.cwbackup"

    suspend fun upload(settings: WebDavSettings): CloudBackupOutcome = withContext(Dispatchers.IO) {
        if (!settings.configured) return@withContext CloudBackupOutcome.Failed("请完整填写 WebDAV 与备份密码")
        val database = File(context.cacheDir, "cloud_snapshot.db")
        try {
            when (val snapshot = backup.createSnapshot(database)) {
                is BackupOutcome.Rejected -> return@withContext CloudBackupOutcome.Failed(snapshot.reason)
                else -> Unit
            }
            uploadPreparedLocked(settings, database).let {
                // 界面要的是"已上传 xxx"这种可直接展示的句子，这里补上；
                // uploadPreparedLocked 只返回裸文件名，因为它还要给自动同步用。
                if (it is CloudBackupOutcome.Success) {
                    CloudBackupOutcome.Success("已上传 ${it.message}")
                } else {
                    it
                }
            }
        } catch (e: Exception) {
            CloudBackupOutcome.Failed(e.message ?: "上传失败")
        } finally { database.delete() }
    }

    /**
     * 把**已经准备好的**数据库快照加密上传。
     *
     * 自动同步用它而不是 [upload]：后者会在内部再复制一份快照，
     * 那样"用来算哈希的字节"和"真正上传的字节"会来自两次不同的复制。
     * 本方法让调用方先做一份快照，哈希与上传共用同一份字节。
     */
    suspend fun uploadPrepared(settings: WebDavSettings, databaseFile: File): CloudBackupOutcome =
        withContext(Dispatchers.IO) {
            if (!settings.configured) return@withContext CloudBackupOutcome.Failed("请完整填写 WebDAV 与备份密码")
            try {
                uploadPreparedLocked(settings, databaseFile)
            } catch (e: Exception) {
                CloudBackupOutcome.Failed(e.message ?: "上传失败")
            }
        }

    private fun uploadPreparedLocked(settings: WebDavSettings, databaseFile: File): CloudBackupOutcome {
        val encrypted = File(context.cacheDir, "cloud_upload_${System.nanoTime()}.cwbackup")
        try {
            withPassword(settings.backupPassword) { BackupCrypto.encrypt(databaseFile, encrypted, it) }
            val name = backupName()
            client.upload(settings, encrypted, name)
            return CloudBackupOutcome.Success(name)
        } finally { encrypted.delete() }
    }

    /**
     * 下载并解密远端备份，读出它的 `user_version`。
     *
     * 这是判定版本规则第 1 条（云端版本更高 → 禁止同步）唯一可靠的办法：
     * 远端只存加密快照，除了下下来解开看，没有别的渠道能知道它的库版本。
     *
     * 调用方拿到 [InspectOutcome.Read] 后**必须删除** `plain`。
     */
    suspend fun inspect(settings: WebDavSettings, name: String): InspectOutcome =
        withContext(Dispatchers.IO) {
            if (!settings.configured) return@withContext InspectOutcome.Failed("请完整填写 WebDAV 与备份密码")
            val stamp = System.nanoTime()
            val encrypted = File(context.cacheDir, "cloud_inspect_$stamp.cwbackup")
            val plain = File(context.cacheDir, "cloud_inspect_$stamp.db")
            try {
                // 解密后要同时留住密文和明文，所以按最大包体留 2 倍余量。
                // 真正的体积闸门在 client.download 里（超过 512MB 直接中止）。
                val required = MAX_BACKUP_BYTES * 2
                if (context.cacheDir.usableSpace < required) {
                    return@withContext InspectOutcome.Failed("可用空间不足，已取消读取云端备份")
                }
                client.download(settings, name, encrypted)
                withPassword(settings.backupPassword) { BackupCrypto.decrypt(encrypted, plain, it) }
                if (!plain.exists() || plain.length() < SqliteFileHeader.MIN_HEADER_BYTES) {
                    return@withContext InspectOutcome.Failed("云端备份解密后不是 SQLite 文件")
                }
                val header = ByteArray(SqliteFileHeader.MIN_HEADER_BYTES)
                plain.inputStream().use { input ->
                    var read = 0
                    while (read < header.size) {
                        val n = input.read(header, read, header.size - read)
                        if (n <= 0) break
                        read += n
                    }
                }
                val version = SqliteFileHeader.readUserVersion(header)
                    ?: return@withContext InspectOutcome.Failed("无法识别云端备份的数据库版本")
                InspectOutcome.Read(version, plain)
            } catch (e: Exception) {
                InspectOutcome.Failed(e.message ?: "读取云端备份失败")
            } finally {
                encrypted.delete()
            }
        }

    suspend fun list(settings: WebDavSettings) = io { CloudBackupOutcome.Listed(client.list(settings)) }

    suspend fun restore(settings: WebDavSettings, remote: RemoteBackup): CloudBackupOutcome = withContext(Dispatchers.IO) {
        val encrypted = File(context.cacheDir, "cloud_download.cwbackup")
        val database = File(context.cacheDir, "cloud_download.db")
        try {
            if (remote.bytes > MAX_BACKUP_BYTES) {
                return@withContext CloudBackupOutcome.Failed("云端备份超过512 MB，已取消恢复")
            }
            val required = (remote.bytes.coerceAtLeast(1L) * 2L) + 16L * 1024L * 1024L
            if (context.cacheDir.usableSpace < required) {
                return@withContext CloudBackupOutcome.Failed("可用空间不足，请清理存储后重试")
            }
            client.download(settings, remote.name, encrypted)
            withPassword(settings.backupPassword) { BackupCrypto.decrypt(encrypted, database, it) }
            when (val result = backup.importFromFile(database)) {
                is BackupOutcome.Imported -> CloudBackupOutcome.Imported(result.sourceVersion)
                is BackupOutcome.Rejected -> CloudBackupOutcome.Failed(result.reason)
                else -> CloudBackupOutcome.Failed("恢复结果异常")
            }
        } catch (e: Exception) {
            CloudBackupOutcome.Failed(e.message ?: "恢复失败")
        } finally { encrypted.delete(); database.delete() }
    }

    private suspend fun io(block: () -> CloudBackupOutcome): CloudBackupOutcome = withContext(Dispatchers.IO) {
        try { block() } catch (e: Exception) { CloudBackupOutcome.Failed(e.message ?: "操作失败") }
    }

    private inline fun <T> withPassword(value: String, block: (CharArray) -> T): T {
        val chars = value.toCharArray()
        return try { block(chars) } finally { chars.fill('\u0000') }
    }

    companion object { private const val MAX_BACKUP_BYTES = 512L * 1024L * 1024L }
}
