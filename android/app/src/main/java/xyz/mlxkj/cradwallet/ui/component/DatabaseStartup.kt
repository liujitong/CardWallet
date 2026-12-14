package xyz.mlxkj.cradwallet.ui.component

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import xyz.mlxkj.cradwallet.data.backup.DatabaseCompatibility
import xyz.mlxkj.cradwallet.data.database.AppDatabase
import xyz.mlxkj.cradwallet.data.database.DatabaseAccessGate
import xyz.mlxkj.cradwallet.ui.startup.DatabaseRecoveryScreen

/**
 * 数据库就绪之前不创建业务 ViewModel，防止迁移和业务查询竞争。
 *
 * **任何放行动作之前都先做一次兼容性预检**：版本或结构不符时，Room 会在打开库时
 * 直接抛异常，而那会儿界面还没起来——过去的表现就是打开即崩、重启再崩的循环，
 * 用户连导出的机会都没有。这里先把库的情况查清楚：
 *
 * - [DatabaseCompatibility.State.Mismatch] → 交给恢复页处理（导出 / 清除重建）；
 * - [DatabaseCompatibility.State.Upgradable] → 正常打开，Room 负责同代迁移；
 * - [DatabaseCompatibility.State.Unreadable] → 按原失败页显示并给出原因；
 * - 其余（全新安装 / 版本相符）→ 照原路径打开。
 */
@Composable
fun DatabaseStartup(database: AppDatabase, content: @Composable (Boolean) -> Unit) {
    val context = LocalContext.current
    val dbFile = remember { context.getDatabasePath(AppDatabase.DATABASE_NAME) }
    var attempt by remember { mutableIntStateOf(0) }
    var ready by remember { mutableStateOf(false) }
    var changes by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var failureDetail by remember { mutableStateOf<String?>(null) }
    var mismatch by remember { mutableStateOf<DatabaseCompatibility.Incompatible?>(null) }

    LaunchedEffect(attempt) {
        failed = false
        failureDetail = null
        mismatch = null
        try {
            // 预检只读文件头与 room_master_table，**不碰 Room**——
            // 一碰 writableDatabase，版本不符的库当场抛异常。
            when (val state = withContext(Dispatchers.IO) { DatabaseCompatibility.inspect(dbFile) }) {
                is DatabaseCompatibility.State.Mismatch -> {
                    mismatch = state.info
                    return@LaunchedEffect
                }
                is DatabaseCompatibility.State.Unreadable -> {
                    failed = true
                    failureDetail = state.detail
                    return@LaunchedEffect
                }
                DatabaseCompatibility.State.Compatible,
                DatabaseCompatibility.State.Fresh -> Unit
                // 同代旧版本：结构哈希已经校验过，交给 Room 在开库时跑迁移。
                // 把这类库挡到恢复页上，等于让每个升级上来的用户都以为数据丢了。
                is DatabaseCompatibility.State.Upgradable -> Unit
            }
            changes = withContext(Dispatchers.IO) {
                val existing = dbFile.exists()
                database.openHelper.writableDatabase
                // 到这里为止 Room 已经成功打开：放行那些比界面更早的后台任务
                // （见 DatabaseAccessGate）。版本不符时永远走不到这一行，它们就
                // 一直挂着，不会去碰一个注定崩溃的库。
                DatabaseAccessGate.allow()
                val prefs = context.getSharedPreferences("card_wallet_prefs", 0)
                val current = context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode
                val previous = prefs.getLong("last_normal_version_code", 0L)
                check(previous <= current) { "不支持降级" }
                val edit = prefs.edit()
                if (previous < current) {
                    if (existing || prefs.contains("last_app_version")) {
                        edit.putBoolean("changelog_pending", true)
                    } else {
                        edit.putLong("changelog_read_version_code", current)
                    }
                    edit.putLong("last_normal_version_code", current)
                }
                check(edit.commit()) { "无法保存启动状态" }
                prefs.getBoolean("changelog_pending", false)
            }
            ready = true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failed = true
            failureDetail = e.message ?: "打开数据库失败。"
        }
    }

    val mismatchInfo = mismatch
    if (mismatchInfo != null) {
        DatabaseRecoveryScreen(mismatchInfo)
        return
    }
    if (ready) content(changes)
    else Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center) {
        if (failed) {
            Text("无法完成数据升级", style = MaterialTheme.typography.titleLarge)
            Text(failureDetail ?: "原数据已保留。请检查存储空间后重试。")
            Text("这些情况下请勿卸载或清除数据：本地数据没有被改动，联系开发者后仍有取回的可能。",
                color = MaterialTheme.colorScheme.error)
            TextButton(onClick = { attempt++ }) { Text("重试") }
        } else {
            CircularProgressIndicator()
            Text("正在检查和升级本地数据，请稍候…")
        }
    }
}
