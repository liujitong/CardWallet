package xyz.mlxkj.cradwallet.ui.settings

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import xyz.mlxkj.cradwallet.data.currency.FxSettings
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 汇率 API 设置。1.3 起汇率**不落库**，页面只剩四块：
 * 换算开关、可选 API Key、接口地址、测试连接。
 *
 * 实时汇率与近 7/30 日走势在「汇率走势」页——那一页自己拉、自己展示，
 * 这里不再有「本地缓存」与「立即更新」：缓存表已经不存在了。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FxSettingsScreen(
    onNavigateBack: () -> Unit = {},
    viewModel: FxSettingsViewModel = hiltViewModel()
) {
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val status by viewModel.status.collectAsStateWithLifecycle()
    val testing by viewModel.testing.collectAsStateWithLifecycle()
    val testResult by viewModel.testResult.collectAsStateWithLifecycle()

    var apiKeyVisible by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("汇率 API 设置") },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                }
            )
        }
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // ─── 总开关 ───
            ListItem(
                headlineContent = { Text("启用汇率换算") },
                supportingContent = {
                    Text(
                        if (settings.enabled) "外币账户会按实时汇率折算成本位币展示"
                        else "已关闭：不发起任何网络请求，外币按原币种独立统计"
                    )
                },
                trailingContent = {
                    Switch(
                        checked = settings.enabled,
                        onCheckedChange = viewModel::setEnabled
                    )
                }
            )

            // ─── API Key ───
            OutlinedTextField(
                value = settings.apiKey,
                onValueChange = viewModel::setApiKey,
                modifier = Modifier.fillMaxWidth(),
                label = { Text("API Key（可选）") },
                singleLine = true,
                enabled = settings.enabled,
                placeholder = { Text("留空使用匿名额度") },
                visualTransformation = if (apiKeyVisible) VisualTransformation.None
                else PasswordVisualTransformation(),
                trailingIcon = {
                    IconButton(onClick = { apiKeyVisible = !apiKeyVisible }) {
                        Icon(
                            if (apiKeyVisible) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                            contentDescription = if (apiKeyVisible) "隐藏 API Key" else "显示 API Key"
                        )
                    }
                },
                supportingText = { Text("留空即用匿名额度；只保存在本机。") }
            )

            // ─── 接口地址 ───
            OutlinedTextField(
                value = settings.baseUrl,
                onValueChange = viewModel::setBaseUrl,
                modifier = Modifier.fillMaxWidth(),
                label = { Text("接口地址") },
                singleLine = true,
                enabled = settings.enabled,
                placeholder = { Text(FxSettings.DEFAULT_BASE_URL) },
                supportingText = { Text("可改为自建代理。") }
            )
            if (settings.baseUrl != FxSettings.DEFAULT_BASE_URL) {
                TextButton(onClick = viewModel::resetBaseUrl) {
                    Icon(Icons.Filled.Refresh, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("恢复默认地址")
                }
            }

            // ─── 最近一次请求 ───
            // 1.3 起不再有缓存统计，这里只如实说「上一次请求怎么样」：
            // 成功、失败、以及失败的原因。成功时**不写**「连接正常」这种结论——
            // 有没有换出报价由调用方各自判断。
            Text(
                when {
                    !status.hasResult -> "尚未发起过汇率请求。"
                    status.isError -> "最近一次请求失败：${status.lastMessage}"
                    else -> "最近一次请求成功${formatTime(status.lastSuccessAt)}" +
                        (status.rateLimitRemaining?.let { " · 剩余额度 $it 次" } ?: "")
                },
                style = MaterialTheme.typography.bodySmall,
                color = if (status.isError) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurfaceVariant
            )

            // ─── 测试连接 ───
            Button(
                onClick = viewModel::testConnection,
                enabled = settings.enabled && !testing,
                modifier = Modifier.fillMaxWidth()
            ) {
                if (testing) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary
                    )
                    Spacer(Modifier.width(8.dp))
                }
                Text(if (testing) "正在测试…" else "测试连接")
            }
            testResult?.let { result ->
                Text(
                    result,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (result.startsWith("连接正常")) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.error
                )
            }

            Text(
                "数据源 exchangerate.dev · 指示性汇率，仅供记账参考，不用于结算；" +
                    "汇率实时获取、不写入数据库，拿不到时显示「未知」，不会按 1:1 估算，" +
                    "也不参与金额写入。实时牌价与走势见「汇率走势」。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(Modifier.height(16.dp))
        }
    }
}

private fun formatTime(millis: Long): String {
    if (millis <= 0L) return ""
    return "（" + SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(millis)) + "）"
}
