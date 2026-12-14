package xyz.mlxkj.cradwallet.ui.statement

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StatementReminderSettingsScreen(
    onNavigateBack: () -> Unit,
    onEditCard: (Long) -> Unit,
    viewModel: CreditCardStatementViewModel = hiltViewModel()
) {
    val cards by viewModel.creditCards.collectAsStateWithLifecycle()
    val enabled by viewModel.remindersEnabled.collectAsStateWithLifecycle()
    // 卡 id → 展示名：从卡面取，拿不到时退回机构；用于成员卡列表。
    val cardNameMap by viewModel.cardNames.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val requestNotification = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) viewModel.setRemindersEnabled(true)
    }
    val incomplete = cards.filter { it.billingDay == null || it.repaymentDay == null }
    // 通知权限是「发得出去」的前提：关掉时提醒仍会排期，但用户看不到通知，页面要说明白。
    val notificationsAllowed = remember(context) {
        androidx.core.app.NotificationManagerCompat.from(context).areNotificationsEnabled()
    }

    Scaffold(topBar = {
        TopAppBar(title = { Text("账单与还款提醒") }, navigationIcon = {
            IconButton(onClick = onNavigateBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回") }
        })
    }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            ElevatedCard(Modifier.fillMaxWidth()) {
                Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("启用提醒服务", fontWeight = FontWeight.SemiBold)
                        Text("每天中午检查账单日和到期还款日；本月已录入或账单已还清时不重复提醒。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(enabled, onCheckedChange = { value ->
                        if (value) requestNotification.launch(Manifest.permission.POST_NOTIFICATIONS)
                        else viewModel.setRemindersEnabled(false)
                    })
                }
            }
            if (enabled && !viewModel.reminderScheduler.canScheduleExactly()) {
                ElevatedCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp)) {
                        Text("提醒时间可能有少量延迟", fontWeight = FontWeight.SemiBold)
                        Text("允许精确闹钟后，系统可在中午 12:00 更准时地发送提醒。", style = MaterialTheme.typography.bodySmall)
                        TextButton(onClick = { context.startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:${context.packageName}"))) }) { Text("前往系统授权") }
                    }
                }
            }
            // 通知权限被用户在系统设置里关掉时，提醒「排上了但发不出来」，必须说清楚怎么恢复，
            // 而不是让用户以为提醒坏了。降级策略：不再发送通知，其余功能一切照常。
            if (enabled && !notificationsAllowed) {
                ElevatedCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("通知权限已关闭，提醒无法送达", fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.error)
                        Text("应用仍会按计划检查账单，但系统不会显示通知；在系统设置里打开通知权限即可恢复。", style = MaterialTheme.typography.bodySmall)
                        TextButton(onClick = {
                            val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                            context.startActivity(intent)
                        }) { Text("前往系统通知设置") }
                    }
                }
            }
            if (enabled) {
                val next = remember { viewModel.reminderScheduler.nextTriggerMillis() }
                Text(
                    "下次检查：${formatNextTrigger(next)}　·　开机、改时间或改时区后会自动重新排期。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Text("信用卡日期配置", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            if (cards.isEmpty()) Text("当前没有信用卡，请先在卡包中添加。", color = MaterialTheme.colorScheme.onSurfaceVariant)
            else if (incomplete.isEmpty()) Text("所有信用卡均已配置账单日和还款日。", color = MaterialTheme.colorScheme.onSurfaceVariant)
            else incomplete.forEach { card ->
                ListItem(
                    headlineContent = { Text("${card.institution} · ${cardNameMap[card.id] ?: card.institution}") },
                    supportingContent = { Text("${if (card.billingDay == null) "缺少账单日" else "账单日 ${card.billingDay} 日"} · ${if (card.repaymentDay == null) "缺少还款日" else "还款日 ${card.repaymentDay} 日"}") },
                    trailingContent = { TextButton(onClick = { onEditCard(card.id) }) { Text("去配置") } }
                )
            }
        }
    }
}

/** 设置页展示「下次检查」的时间，精确到分钟。 */
private fun formatNextTrigger(millis: Long): String =
    SimpleDateFormat("M月d日 HH:mm", Locale.CHINA).format(Date(millis))
