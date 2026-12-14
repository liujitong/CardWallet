package xyz.mlxkj.cradwallet.ui.profile

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.AccountBalance
import androidx.compose.material.icons.filled.Checklist
import androidx.compose.material.icons.filled.CurrencyExchange
import androidx.compose.material.icons.filled.EventNote
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.ShowChart
import androidx.compose.material.icons.filled.ReceiptLong
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.request.ImageRequest

@Composable
fun ProfileScreen(
    onReferenceServices: () -> Unit = {},
    onSystemSettings: () -> Unit = {},
    onCreditCardStatements: () -> Unit = {},
    onFxRepayment: () -> Unit = {},
    onBalanceImport: () -> Unit = {},
    onPlanning: () -> Unit = {},
    onInactiveCards: () -> Unit = {},
    onFxRatesTrend: () -> Unit = {},
    onFxSettings: () -> Unit = {},
) {
    val context = LocalContext.current
    val appLogoBytes = remember {
        context.assets.open("app_logo.png").use { it.readBytes() }
    }

    Scaffold { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .verticalScroll(rememberScrollState())
        ) {
            // 顶部用户区域
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 32.dp),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    AsyncImage(
                        model = ImageRequest.Builder(context)
                            .data(appLogoBytes)
                            .build(),
                        contentDescription = "App Logo",
                        modifier = Modifier
                            .size(56.dp)
                            .clip(CircleShape),
                        contentScale = ContentScale.Fit
                    )
                    Text(
                        text = "Card·Wallet",
                        style = MaterialTheme.typography.titleLarge
                    )
                }
            }

            HorizontalDivider()

            // 功能列表
            // 待办与日历是同一份数据的两种看法，只在「我的」里留一个入口。
            MenuEntry("财务日程", "待办事项与未来的资金安排", Icons.Filled.EventNote, onClick = onPlanning)
            MenuEntry("信用卡账单管理", "按月记录各卡最终账单，支持外币", Icons.Default.ReceiptLong, onClick = onCreditCardStatements)
            // 外币还款助手原来挂在账单管理页里，但它管的是「外币什么时候买汇最划算」，
            // 与「按月记最终账单」是两件事；放在这里，账单页回到单一职责。
            MenuEntry("外币还款助手", "估算购汇成本，规划购汇", Icons.Filled.CurrencyExchange, onClick = onFxRepayment)
            // 1.3 起汇率不再缓存，「汇率走势」因此是个独立的一级入口：看价与买汇是
            // 两件事，后者在助手页，前者在这里。设置跟着放在上一行——
            // 看不到走势的人第一反应就是「数据源是不是没配」。
            MenuEntry("汇率走势", "实时汇率与近 7/30 日走势", Icons.Filled.ShowChart, onClick = onFxRatesTrend)
            MenuEntry("汇率 API 设置", "数据源、API Key 与换算开关", Icons.Filled.Tune, onClick = onFxSettings)
            MenuEntry("截图识别与更新", "识别银行卡余额、欠款和理财", Icons.Filled.Image, onClick = onBalanceImport)
            MenuEntry("历史卡片", "暂停、冻结与已注销卡片归档", Icons.Filled.History, onClick = onInactiveCards)

            HorizontalDivider(Modifier.padding(vertical = 8.dp))

            // 汇率 API 设置 1.3 起提到了上面（与「汇率走势」相邻），这里只剩卡片与账户归属。
            MenuEntry("基础资料与服务", "卡组织、银行与卡片账户归属", Icons.Default.AccountBalance, onClick = onReferenceServices)
            MenuEntry("系统设置", "提醒、数据备份、版本与关于", Icons.Default.Settings, onClick = onSystemSettings)
            Spacer(Modifier.height(24.dp))
        }
    }
}

/** 「我的」页统一的一行入口，避免每加一项就抄一遍 ListItem 的样板。 */
@Composable
private fun MenuEntry(
    title: String,
    subtitle: String,
    leading: ImageVector,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    ListItem(
        // 标题与备注都**严格单行**：备注一换行，每行就变成三行高，
        // 整个「我的」页要滚很久才能到底（2026-09-26 用户反馈：两行显示的改一行）。
        // 超长用省略号收掉，不靠界面自动换行。
        headlineContent = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        supportingContent = {
            Text(subtitle, maxLines = 1, overflow = TextOverflow.Ellipsis, softWrap = false)
        },
        leadingContent = {
            Icon(
                leading,
                contentDescription = null,
                tint = if (enabled) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.outline
            )
        },
        trailingContent = {
            Icon(
                Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = if (enabled) MaterialTheme.colorScheme.onSurfaceVariant
                else MaterialTheme.colorScheme.outline
            )
        },
        modifier = Modifier.clickable(enabled = enabled, onClick = onClick)
    )
}
