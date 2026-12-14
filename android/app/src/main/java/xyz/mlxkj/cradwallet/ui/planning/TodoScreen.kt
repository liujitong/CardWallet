package xyz.mlxkj.cradwallet.ui.planning

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CalendarToday
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.CreditCard
import androidx.compose.material.icons.filled.CurrencyExchange
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.EventAvailable
import androidx.compose.material.icons.filled.PriceChange
import androidx.compose.material.icons.filled.ReceiptLong
import androidx.compose.material.icons.filled.TrendingUp
import androidx.compose.material.icons.outlined.EventNote
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import xyz.mlxkj.cradwallet.data.planning.PlanningTarget
import xyz.mlxkj.cradwallet.data.planning.TodoItem
import xyz.mlxkj.cradwallet.data.planning.TodoKind
import xyz.mlxkj.cradwallet.data.planning.TodoPriority

/**
 * 待办清单（2.7）。
 *
 * 页面本身**不保存任何状态**：清单完全由 [PlanningViewModel] 从卡片、账单、贷款、投资
 * 与汇率状态推导。用户去把账单录了、把还款记了、把卡片的日期补了，回来这一条自然就没了，
 * 不需要「完成」按钮，也不会出现「点了完成但数据还是错的」这种偏差。
 *
 * 这里只出**内容**：外层标题栏与视图切换交给 [PlanningScreen]。
 * 待办与日历本来就是同一份数据的两种看法，各自带一套 Scaffold 会让用户以为是两个功能。
 */
@Composable
fun TodoContent(
    onNavigate: (PlanningTarget) -> Unit,
    viewModel: PlanningViewModel = hiltViewModel(),
    modifier: Modifier = Modifier
) {
    val todos by viewModel.todos.collectAsStateWithLifecycle()
    val summary by viewModel.todoSummary.collectAsStateWithLifecycle()

    val urgent = todos.filter { it.priority == TodoPriority.OVERDUE || it.priority == TodoPriority.URGENT }
    val soon = todos.filter { it.priority == TodoPriority.SOON }
    val info = todos.filter { it.priority == TodoPriority.INFO }

    if (todos.isEmpty()) {
        Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) { TodoEmpty() }
        return
    }
    LazyColumn(
        modifier = modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 18.dp, end = 18.dp, top = 8.dp, bottom = 40.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (urgent.isNotEmpty()) {
                item { SectionHeader("需要马上处理", urgent.size, MaterialTheme.colorScheme.error) }
                items(urgent, key = { it.id }) { todo -> TodoRow(todo, onNavigate) }
            }
            if (soon.isNotEmpty()) {
                item { SectionHeader("近期", soon.size, MaterialTheme.colorScheme.tertiary) }
                items(soon, key = { it.id }) { todo -> TodoRow(todo, onNavigate) }
            }
            if (info.isNotEmpty()) {
                item { SectionHeader("资料与服务", info.size, MaterialTheme.colorScheme.onSurfaceVariant) }
                items(info, key = { it.id }) { todo -> TodoRow(todo, onNavigate) }
            }
        }
}

@Composable
private fun SectionHeader(title: String, count: Int, color: Color) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.width(8.dp))
        Surface(shape = RoundedCornerShape(8.dp), color = color.copy(alpha = 0.14f)) {
            Text(
                "$count",
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                style = MaterialTheme.typography.labelMedium,
                color = color,
                fontWeight = FontWeight.Bold
            )
        }
    }
}

@Composable
private fun TodoRow(todo: TodoItem, onNavigate: (PlanningTarget) -> Unit) {
    val accent = when (todo.priority) {
        TodoPriority.OVERDUE -> MaterialTheme.colorScheme.error
        TodoPriority.URGENT -> MaterialTheme.colorScheme.error
        TodoPriority.SOON -> MaterialTheme.colorScheme.tertiary
        TodoPriority.INFO -> MaterialTheme.colorScheme.primary
    }
    Card(
        onClick = { onNavigate(todo.target) },
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Row(
            modifier = Modifier.padding(14.dp).fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(shape = RoundedCornerShape(12.dp), color = accent.copy(alpha = 0.12f)) {
                Icon(
                    imageVector = iconOf(todo.kind),
                    contentDescription = null,
                    modifier = Modifier.padding(9.dp).size(20.dp),
                    tint = accent
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(todo.title, fontWeight = FontWeight.SemiBold)
                if (todo.detail.isNotBlank()) {
                    Text(
                        todo.detail,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            if (todo.target != PlanningTarget.None) {
                Icon(Icons.Filled.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

private fun iconOf(kind: TodoKind): ImageVector = when (kind) {
    TodoKind.MISSING_CURRENT_STATEMENT -> Icons.Filled.ReceiptLong
    TodoKind.UPCOMING_REPAYMENT -> Icons.Filled.EventAvailable
    TodoKind.OVERDUE_STATEMENT -> Icons.Filled.ErrorOutline
    TodoKind.MISSING_CARD_DATES -> Icons.Filled.CreditCard
    TodoKind.LOAN_DUE -> Icons.Filled.CalendarToday
    TodoKind.INVESTMENT_MATURITY -> Icons.Filled.TrendingUp
    // 汇率两条（未配置 / 从未取到数据）共用同一个图标，点进去都去汇率设置页。
    TodoKind.FX_NOT_CONFIGURED, TodoKind.FX_SYNC_FAILED -> Icons.Filled.CurrencyExchange
    // 中国银行官方牌价：与通用汇率不是一回事，单独一个图标，点进去去外币还款助手。
    TodoKind.BOC_QUOTE_STALE -> Icons.Filled.PriceChange
}

@Composable
private fun TodoEmpty() {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.padding(36.dp)
        ) {
            Icon(
                Icons.Filled.CheckCircle, null,
                modifier = Modifier.size(56.dp),
                tint = MaterialTheme.colorScheme.tertiary
            )
            Text("暂无待办", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            Text(
                "账单、还款、贷款到期与汇率状态都在正常范围内。\n有新的情况时会自动出现在这里。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.EventNote, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.width(6.dp))
                Text(
                    "待办由数据自动推导，处理完即消失。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
