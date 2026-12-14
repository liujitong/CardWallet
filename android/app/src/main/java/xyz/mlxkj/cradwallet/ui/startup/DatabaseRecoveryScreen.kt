package xyz.mlxkj.cradwallet.ui.startup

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
import androidx.compose.material.icons.filled.Report
import androidx.compose.material.icons.filled.Save
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import xyz.mlxkj.cradwallet.data.backup.DatabaseCompatibility
import xyz.mlxkj.cradwallet.data.backup.EXACT_IMPORTABLE_VERSION
import xyz.mlxkj.cradwallet.data.database.AppDatabase
import xyz.mlxkj.cradwallet.util.restartToMain
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 数据库版本不符时的恢复页。
 *
 * ## 它取代了什么
 *
 * 以前这个情况表现为**启动闪退**：Room 在 `openHelper.writableDatabase` 上抛
 * `IllegalStateException`，而那时界面还没起来，用户点不到任何东西，只能反复重启
 * ——「崩 → 重启 → 崩」的循环，且旧库没人敢删。
 *
 * ## 为什么不做自动改写
 *
 * CardWallet 没有迁移链：1 代的库（v30）与本代的 v1 **不是同一套 schema**，
 * 在手机里就地升级既没有测试覆盖，失败时还会把用户唯一的账本留在半改写状态。
 * 所以它只给两条路，且两条都由用户自己按：
 *
 * 1. **导出这份库**，拿到电脑上用 `cardwallet_db.py convert` 转成匹配版本，
 *    再回应用「我的 → 数据备份」导入；
 * 2. **不要这份数据了**，清掉重建。这一步不可逆，必须二次确认。
 */
@Composable
fun DatabaseRecoveryScreen(info: DatabaseCompatibility.Incompatible) {
    val context = LocalContext.current
    val file = remember { context.getDatabasePath(AppDatabase.DATABASE_NAME) }
    val scope = rememberCoroutineScope()
    var note by remember { mutableStateOf<String?>(null) }
    var confirmClear by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            busy = true
            val ok = withContext(Dispatchers.IO) {
                DatabaseCompatibility.export(file, context.contentResolver, uri)
            }
            busy = false
            note = if (ok) "已导出。请在电脑上转换成 CardWallet 数据库后再回来导入。"
            else "导出失败，请换个保存位置重试。原数据未受影响。"
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 28.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Filled.Report, null, tint = MaterialTheme.colorScheme.error)
            Spacer(Modifier.width(10.dp))
            Text("数据库版本不符", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        }
        Text(
            explain(info),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface
        )

        FactCard(info)

        note?.let {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.secondaryContainer
            ) {
                Text(
                    it,
                    modifier = Modifier.padding(12.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSecondaryContainer
                )
            }
        }

        OutlinedButton(
            onClick = {
                val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.getDefault()).format(Date())
                exportLauncher.launch("CardWallet-mismatch-$stamp.db")
            },
            enabled = !busy,
            modifier = Modifier.fillMaxWidth()
        ) {
            Icon(Icons.Filled.Save, null, Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("导出这个数据库")
        }
        Text(
            "导出的就是库文件本身（可以用 SQLite 工具打开查看）。在电脑上转换的命令：\n"
                + "python pc/tools/cardwallet_db.py convert <导出的库.db> -o <新库.db>\n"
                + "转换完成后，在本应用「我的 → 数据备份」里导入新生成的那份。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Column {
            Button(
                onClick = { confirmClear = true },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
            ) { Text("清除这份数据并重新建立") }
            Text(
                "会永久删除当前的数据库文件，里面的卡片、账单与资产记录随之消失，"
                    + "此操作无法撤销。确定不需要这份数据时再使用。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
        }
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("确认清除？") },
            text = {
                Text(
                    "当前的数据库文件（${readableSize(info.bytes)}，版本 ${info.version}）将被永久删除，"
                        + "之后重新建立空库。这一步无法撤销。\n\n"
                        + "还没导出过的话，请先返回导出一份。"
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmClear = false
                    busy = true
                    scope.launch {
                        withContext(Dispatchers.IO) { DatabaseCompatibility.discard(file) }
                        // 关库换文件之后必须让进程重新走一遍启动流程，否则 Room 可能还
                        // 攥着已经不存在的文件句柄。
                        restartToMain(context)
                    }
                }) { Text("确认删除并重建", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("取消") } }
        )
    }
}

private fun explain(info: DatabaseCompatibility.Incompatible): String = buildString {
    append("本机打开数据库需要版本 $EXACT_IMPORTABLE_VERSION，这份文件的版本是 ${info.version}。")
    append(if (info.fromNewerVersion) "它来自更新版本的应用（或更早结构的库），不能被降级打开。"
    else "它不是当前版本的完整数据库。")
    append("为了保证你的数据不被写坏，它不会被自动改写——请选下面其中一种处理方式。")
}

@Composable
private fun FactCard(info: DatabaseCompatibility.Incompatible) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            FactLine("文件", AppDatabase.DATABASE_NAME)
            FactLine("大小", readableSize(info.bytes))
            FactLine("库版本", info.version?.toString() ?: "读不出来")
            FactLine("本应用要求", EXACT_IMPORTABLE_VERSION.toString())
            if (info.identityHash == null) {
                Text(
                    "这份文件里没有 Room 的身份记录，说明它不是本应用产生的数据库。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
        }
    }
}

@Composable
private fun FactLine(label: String, value: String) {
    Row(Modifier.fillMaxWidth()) {
        Text(
            label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f)
        )
        Text(value, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
    }
}

private fun readableSize(bytes: Long): String = when {
    bytes >= 1024L * 1024L -> "%.1f MB".format(bytes / 1024.0 / 1024.0)
    bytes >= 1024L -> "%.1f KB".format(bytes / 1024.0)
    else -> "$bytes B"
}
