package xyz.mlxkj.cradwallet.ui.profile

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import xyz.mlxkj.cradwallet.data.backup.BackupOutcome
import xyz.mlxkj.cradwallet.data.backup.CloudBackupManager
import xyz.mlxkj.cradwallet.data.backup.CloudBackupOutcome
import xyz.mlxkj.cradwallet.data.backup.DatabaseBackup
import xyz.mlxkj.cradwallet.data.backup.RemoteBackup
import xyz.mlxkj.cradwallet.data.backup.WebDavSettings
import xyz.mlxkj.cradwallet.data.backup.WebDavSettingsStore
import xyz.mlxkj.cradwallet.util.restartToMain
import javax.inject.Inject

/**
 * 「我的 → 数据备份」的 ViewModel。
 *
 * 只负责调用 [DatabaseBackup] / [CloudBackupManager] 并把结果翻成一句能直接展示的
 * 文案；真正的文件读写、校验、替换都在数据层，界面层不做任何 IO。
 *
 * 4.0 起这里只剩两条路径：**加密整库备份的导出/导入**，以及**坚果云上的备份上传/下载**。
 * 增量同步（协调器、冲突队列、自动触发）随跨端同步一起删除——手机是唯一能写数据的端，
 * 备份只是灾备与「给 PC 端看」的载体。
 */
@HiltViewModel
class BackupViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val backup: DatabaseBackup,
    private val cloud: CloudBackupManager,
    private val webDavSettings: WebDavSettingsStore
) : ViewModel() {

    /** 有正在进行的导入/导出，界面据此禁用入口，避免并发换库。 */
    val busy = MutableStateFlow(false)

    /** 一次性提示，界面消费后调用 [clearMessage]。 */
    val message = MutableStateFlow<String?>(null)
    val settings = webDavSettings.settings
    val remoteBackups = MutableStateFlow<List<RemoteBackup>>(emptyList())

    fun clearMessage() {
        message.value = null
    }

    // ------------------------------------------------------------ 本地文件

    fun export(uri: Uri) = run { backup.exportTo(uri) }

    fun import(uri: Uri) = run { backup.importFrom(uri) }

    // ------------------------------------------------------------ 坚果云 WebDAV

    fun saveWebDav(settings: WebDavSettings) {
        if (!settings.serverUrl.trim().startsWith("https://")) {
            message.value = "WebDAV 地址必须使用 HTTPS"
            return
        }
        if (settings.backupPassword.length < 8) {
            message.value = "备份密码至少需要8位"
            return
        }
        runCatching { webDavSettings.save(settings) }
            .onSuccess { message.value = "WebDAV 配置已保存" }
            .onFailure { message.value = it.message ?: "WebDAV 配置保存失败" }
    }

    fun testWebDav(settings: WebDavSettings) = runCloud(settings, cloud::test)
    fun uploadWebDav(settings: WebDavSettings) = runCloud(settings, cloud::upload, refreshAfter = true)
    fun refreshWebDav(settings: WebDavSettings) = runCloud(settings, cloud::list)
    fun restoreWebDav(settings: WebDavSettings, backup: RemoteBackup) = runCloud(settings, { cloud.restore(it, backup) })

    // ------------------------------------------------------------ 内部

    private fun run(block: suspend () -> BackupOutcome) {
        if (busy.value) return
        busy.value = true
        message.value = null
        viewModelScope.launch {
            when (val outcome = block()) {
                is BackupOutcome.Exported ->
                    message.value = "已导出 ${outcome.fileName}（${readableSize(outcome.bytes)}）"

                is BackupOutcome.Rejected -> message.value = outcome.reason

                is BackupOutcome.Imported -> {
                    message.value = "导入成功（数据库版本 ${outcome.sourceVersion}），正在重新载入…"
                    // 让提示有机会显示出来，再重启进程打开替换后的数据库
                    delay(900)
                    restartToMain(context)
                }
            }
            busy.value = false
        }
    }

    private fun runCloud(
        draft: WebDavSettings,
        block: suspend (WebDavSettings) -> CloudBackupOutcome,
        refreshAfter: Boolean = false
    ) {
        if (busy.value) return
        if (!draft.configured) { message.value = "请先填写账号、应用密码和至少8位备份密码"; return }
        runCatching { webDavSettings.save(draft) }.onFailure {
            message.value = it.message ?: "WebDAV 配置保存失败"
            return
        }
        busy.value = true
        message.value = null
        viewModelScope.launch {
            when (val outcome = block(webDavSettings.current)) {
                is CloudBackupOutcome.Success -> {
                    message.value = outcome.message
                    if (refreshAfter) when (val listed = cloud.list(webDavSettings.current)) {
                        is CloudBackupOutcome.Listed -> remoteBackups.value = listed.backups
                        else -> Unit
                    }
                }
                is CloudBackupOutcome.Listed -> remoteBackups.value = outcome.backups
                is CloudBackupOutcome.Failed -> message.value = outcome.reason
                is CloudBackupOutcome.Imported -> {
                    message.value = "云端备份恢复成功（数据库 ${outcome.sourceVersion}），正在重新载入…"
                    delay(900); restartToMain(context)
                }
            }
            busy.value = false
        }
    }
}

private fun readableSize(bytes: Long): String = when {
    bytes >= 1024L * 1024L -> "%.1f MB".format(bytes / 1024.0 / 1024.0)
    bytes >= 1024L -> "%.1f KB".format(bytes / 1024.0)
    else -> "$bytes B"
}
