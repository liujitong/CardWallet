package xyz.mlxkj.cradwallet.ui.profile

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import xyz.mlxkj.cradwallet.util.AppVersion
import xyz.mlxkj.cradwallet.data.backup.RemoteBackup
import xyz.mlxkj.cradwallet.data.backup.WebDavSettings
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 数据备份页（我的 → 数据备份）。
 *
 * 把「导出」与「导入」这两个方向相反、风险也完全不同的操作拆成两张卡片分别说清楚：
 * 导出是只读的、随时可做；导入会**整库替换**，所以把「会覆盖什么」「自动存档」「什么情况下会被拒绝」
 * 全部写在按钮上方，而不是塞进一个确认弹窗里让用户来不及看。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BackupScreen(
    onNavigateBack: () -> Unit = {},
    viewModel: BackupViewModel = hiltViewModel()
) {
    val context = LocalContext.current
    val busy by viewModel.busy.collectAsStateWithLifecycle()
    val message by viewModel.message.collectAsStateWithLifecycle()
    val savedSettings by viewModel.settings.collectAsStateWithLifecycle()
    val remoteBackups by viewModel.remoteBackups.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    var showImportConfirm by remember { mutableStateOf(false) }
    var remoteToRestore by remember { mutableStateOf<RemoteBackup?>(null) }
    var draft by remember(savedSettings) { mutableStateOf(savedSettings) }
    var showAppPassword by remember { mutableStateOf(false) }
    var showBackupPassword by remember { mutableStateOf(false) }

    // 导出：让用户自己挑保存位置（SAF，不需要任何存储权限）
    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri -> uri?.let(viewModel::export) }

    // 导入：.db 没有标准 MIME，所以放开成任意文件；是不是合法备份由数据库层按文件头判断
    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> uri?.let(viewModel::import) }

    LaunchedEffect(message) {
        message?.let {
            snackbarHostState.showSnackbar(it)
            viewModel.clearMessage()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("数据备份") },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                }
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 18.dp, vertical = 12.dp)
        ) {
            Text(
                "备份文件就是数据库本身（.db），可以直接用 SQLite 工具打开查看。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(4.dp))
            Text(
                "它包含卡片、资产、授信、贷款、投资与汇率缓存；" +
                    "汇率 API 设置这类偏好不在这里面，换机后需要重新填一次。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(Modifier.height(18.dp))

            BackupActionCard(
                icon = Icons.Filled.Save,
                title = "导出数据",
                description = "把当前数据库完整写成一个 .db 文件，可自行留存、拷到新手机。",
                notes = listOf("只读操作，不会改动任何现有数据。"),
                actionLabel = "选择保存位置并导出",
                enabled = !busy,
                onClick = {
                    val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.getDefault()).format(Date())
                    exportLauncher.launch("CardWallet-${AppVersion.name(context) ?: "backup"}-$stamp.db")
                }
            )

            Spacer(Modifier.height(14.dp))

            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
            ) {
                Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Filled.CloudUpload, null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.width(10.dp))
                        Text("坚果云 WebDAV", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    }
                    Text(
                        "使用坚果云账号和第三方应用密码。云端文件会以独立备份密码加密。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = draft.serverUrl, onValueChange = { draft = draft.copy(serverUrl = it) },
                        label = { Text("服务器地址") }, singleLine = true, modifier = Modifier.fillMaxWidth(), enabled = !busy
                    )
                    OutlinedTextField(
                        value = draft.username, onValueChange = { draft = draft.copy(username = it) },
                        label = { Text("坚果云账号") }, singleLine = true, modifier = Modifier.fillMaxWidth(), enabled = !busy
                    )
                    SecretField("第三方应用密码", draft.appPassword, showAppPassword, !busy,
                        { draft = draft.copy(appPassword = it) }, { showAppPassword = !showAppPassword })
                    SecretField("备份加密密码（至少8位）", draft.backupPassword, showBackupPassword, !busy,
                        { draft = draft.copy(backupPassword = it) }, { showBackupPassword = !showBackupPassword })
                    OutlinedTextField(
                        value = draft.remoteFolder, onValueChange = { draft = draft.copy(remoteFolder = it) },
                        label = { Text("远端目录") }, singleLine = true, modifier = Modifier.fillMaxWidth(), enabled = !busy
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { viewModel.saveWebDav(draft) }, enabled = !busy, modifier = Modifier.weight(1f)) {
                            Text("保存")
                        }
                        OutlinedButton(onClick = { viewModel.testWebDav(draft) }, enabled = !busy, modifier = Modifier.weight(1f)) {
                            Text("测试连接")
                        }
                    }
                    Button(onClick = { viewModel.uploadWebDav(draft) }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                        Text("加密并上传当前数据")
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("云端备份", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                        IconButton(onClick = { viewModel.refreshWebDav(draft) }, enabled = !busy) {
                            Icon(Icons.Filled.Refresh, contentDescription = "刷新云端备份")
                        }
                    }
                    if (remoteBackups.isEmpty()) {
                        Text("尚未加载云端备份", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else remoteBackups.forEach { remote ->
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(remote.name, style = MaterialTheme.typography.bodyMedium, maxLines = 1)
                                Text(readableRemote(remote), style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            TextButton(onClick = { remoteToRestore = remote }, enabled = !busy) { Text("恢复") }
                        }
                    }
                }
            }

            Spacer(Modifier.height(14.dp))

            BackupActionCard(
                icon = Icons.Filled.Restore,
                title = "导入数据",
                description = "用一个 .db 文件替换当前的数据库。",
                notes = listOf(
                    "卡片、资产、贷款、投资等数据库内容都会被覆盖。",
                    "替换之前会自动把当前数据另存一份，出问题可以拿回来。",
                    "来源不是数据库、或版本比本机新，会在替换之前就被拒绝，现有数据不受影响。",
                    "导入成功后应用会自动重启。"
                ),
                actionLabel = "选择 .db 文件导入",
                enabled = !busy,
                danger = true,
                onClick = { showImportConfirm = true }
            )

            Spacer(Modifier.height(24.dp))
        }
    }

    if (showImportConfirm) {
        AlertDialog(
            onDismissRequest = { showImportConfirm = false },
            title = { Text("导入数据？") },
            text = {
                Text("接下来会让你选择一个 .db 文件，替换当前数据库。这个操作会覆盖现有数据，确定继续吗？")
            },
            confirmButton = {
                TextButton(onClick = {
                    showImportConfirm = false
                    importLauncher.launch(arrayOf("*/*"))
                }) { Text("选择文件", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { showImportConfirm = false }) { Text("取消") }
            }
        )
    }

    remoteToRestore?.let { remote ->
        AlertDialog(
            onDismissRequest = { remoteToRestore = null },
            title = { Text("恢复云端备份？") },
            text = { Text("${remote.name} 将替换当前数据库。恢复前会自动保存当前数据库，成功后应用会重启。") },
            confirmButton = {
                TextButton(onClick = {
                    remoteToRestore = null
                    viewModel.restoreWebDav(draft, remote)
                }) { Text("恢复", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { remoteToRestore = null }) { Text("取消") } }
        )
    }
}

@Composable
private fun SecretField(
    label: String,
    value: String,
    visible: Boolean,
    enabled: Boolean,
    onValueChange: (String) -> Unit,
    onToggle: () -> Unit
) {
    OutlinedTextField(
        value = value, onValueChange = onValueChange, label = { Text(label) }, singleLine = true,
        enabled = enabled, modifier = Modifier.fillMaxWidth(),
        visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
        trailingIcon = {
            IconButton(onClick = onToggle) {
                Icon(if (visible) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                    contentDescription = if (visible) "隐藏密码" else "显示密码")
            }
        }
    )
}

private fun readableRemote(remote: RemoteBackup): String {
    val size = when {
        remote.bytes >= 1024L * 1024L -> "%.1f MB".format(remote.bytes / 1024.0 / 1024.0)
        remote.bytes >= 1024L -> "%.1f KB".format(remote.bytes / 1024.0)
        else -> "${remote.bytes} B"
    }
    val date = if (remote.modifiedAt > 0) SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(remote.modifiedAt)) else "时间未知"
    return "$date · $size"
}

/** 一张「操作卡片」：图标 + 标题 + 说明 + 注意事项 + 一个按钮。 */
@Composable
private fun BackupActionCard(
    icon: ImageVector,
    title: String,
    description: String,
    notes: List<String>,
    actionLabel: String,
    enabled: Boolean,
    danger: Boolean = false,
    onClick: () -> Unit
) {
    val accent = if (danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(icon, contentDescription = null, modifier = Modifier.size(22.dp), tint = accent)
                Spacer(Modifier.width(10.dp))
                Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            }

            Text(
                description,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            notes.forEach { note ->
                Row(verticalAlignment = Alignment.Top) {
                    Text("·", style = MaterialTheme.typography.bodySmall, color = accent)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        note,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Button(
                onClick = onClick,
                enabled = enabled,
                modifier = Modifier.fillMaxWidth(),
                colors = if (danger) ButtonDefaults.buttonColors(containerColor = accent)
                else ButtonDefaults.buttonColors()
            ) {
                Text(actionLabel)
            }
        }
    }
}
