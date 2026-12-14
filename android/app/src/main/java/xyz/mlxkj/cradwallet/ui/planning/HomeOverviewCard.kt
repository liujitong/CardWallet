package xyz.mlxkj.cradwallet.ui.planning

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.CreditCard
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.EventAvailable
import androidx.compose.material.icons.filled.Savings
import androidx.compose.material.icons.filled.TaskAlt
import androidx.compose.material.icons.filled.TrendingUp
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import xyz.mlxkj.cradwallet.data.planning.PlanningTarget
import xyz.mlxkj.cradwallet.data.planning.TodoPriority

/**
 * 首页概览（2.7）。
 *
 * 资产页原来的第一屏只有「净资产 + 各银行明细」，用户得自己把几个页面翻一遍才知道
 * 「这周要还多少、还了没有」。这张卡片把最常被追问的几个数字摆到最上面，
 * 顺手带上最紧要的三项待办——点数字直接进对应页面，不用先想「这个在哪儿」。
 *
 * 金额一律分币种展示、不做折算：概览卡上的数字不应该藏着一个汇率假设。
 */
@Composable
fun HomeOverviewCard(
    metrics: HomeMetrics,
    onNavigate: (PlanningTarget) -> Unit,
    onOpenTodoCenter: () -> Unit,
    onOpenCalendar: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("资金总览", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.weight(1f))
                TextButton(onClick = onOpenCalendar) { Text("财务日历") }
            }

            MetricRow(
                icon = Icons.Filled.CreditCard,
                label = "信用卡待还",
                value = metrics.creditDue,
                color = MaterialTheme.colorScheme.error,
                emptyText = "本期账单已全部还清",
                onClick = { onNavigate(PlanningTarget.Statements) }
            )
            MetricRow(
                icon = Icons.Filled.EventAvailable,
                label = "未来 7 天需还",
                value = metrics.dueNext7Days,
                color = MaterialTheme.colorScheme.error,
                emptyText = "未来 7 天没有到期账单",
                onClick = onOpenCalendar
            )
            MetricRow(
                icon = Icons.Filled.CheckCircle,
                label = "本月已还",
                value = metrics.paidThisMonth,
                color = MaterialTheme.colorScheme.tertiary,
                emptyText = "本月还没有还款记录",
                onClick = { onNavigate(PlanningTarget.Statements) }
            )
            MetricRow(
                icon = Icons.Filled.Savings,
                label = "贷款余额",
                value = metrics.loanBalance,
                color = MaterialTheme.colorScheme.error,
                emptyText = "没有未结清贷款",
                onClick = { onNavigate(PlanningTarget.Loan(0L)) }
            )
            MetricRow(
                icon = Icons.Filled.TrendingUp,
                label = "投资金额",
                value = metrics.investmentTotal,
                color = MaterialTheme.colorScheme.tertiary,
                emptyText = "没有持有中的投资",
                onClick = { onNavigate(PlanningTarget.Investment(0L)) }
            )

            HorizontalDivider(Modifier.padding(vertical = 10.dp))

            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.Filled.TaskAlt, null,
                    modifier = Modifier.size(17.dp),
                    tint = MaterialTheme.colorScheme.primary
                )
                Spacer(Modifier.width(7.dp))
                Text("最近需要处理", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.weight(1f))
                TextButton(onClick = onOpenTodoCenter) { Text("全部待办") }
            }

            if (metrics.topTodos.isEmpty()) {
                Text(
                    "暂无待办，账单与到期日都在正常范围内。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 2.dp, bottom = 4.dp)
                )
            } else {
                metrics.topTodos.forEach { todo ->
                    Surface(
                        onClick = { onNavigate(todo.target) },
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.background,
                        modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp)
                    ) {
                        Row(
                            Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            val accent = when (todo.priority) {
                                TodoPriority.OVERDUE, TodoPriority.URGENT -> MaterialTheme.colorScheme.error
                                TodoPriority.SOON -> MaterialTheme.colorScheme.tertiary
                                TodoPriority.INFO -> MaterialTheme.colorScheme.primary
                            }
                            Icon(
                                Icons.Filled.ErrorOutline, null,
                                modifier = Modifier.size(16.dp),
                                tint = accent
                            )
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text(todo.title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                                if (todo.detail.isNotBlank()) {
                                    Text(
                                        todo.detail,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1
                                    )
                                }
                            }
                            if (todo.target != PlanningTarget.None) {
                                Icon(Icons.Filled.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MetricRow(
    icon: ImageVector,
    label: String,
    value: List<CurrencyFigure>,
    color: Color,
    emptyText: String,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(14.dp),
        color = Color.Transparent,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            Modifier.padding(horizontal = 4.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(shape = RoundedCornerShape(10.dp), color = color.copy(alpha = 0.12f)) {
                Icon(icon, null, Modifier.padding(7.dp).size(16.dp), tint = color)
            }
            Spacer(Modifier.width(11.dp))
            Text(label, style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.weight(1f))
            Text(
                if (value.isEmpty()) emptyText else figuresText(value),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (value.isEmpty()) FontWeight.Normal else FontWeight.SemiBold,
                color = if (value.isEmpty()) MaterialTheme.colorScheme.onSurfaceVariant else color
            )
            Icon(
                Icons.Filled.ChevronRight, null,
                modifier = Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
