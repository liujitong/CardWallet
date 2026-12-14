package xyz.mlxkj.cradwallet.ui.loan

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Assignment
import androidx.compose.material.icons.filled.CalendarToday
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.outlined.AssignmentLate
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import xyz.mlxkj.cradwallet.data.currency.CurrencyCatalog
import xyz.mlxkj.cradwallet.data.entity.Bank
import xyz.mlxkj.cradwallet.data.entity.Loan
import xyz.mlxkj.cradwallet.ui.component.AddActionButton
import xyz.mlxkj.cradwallet.ui.component.BankLogoLockup
import java.math.BigDecimal
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 贷款 Tab：列表页。
 *
 * 与资产页保持一致风格：顶部小标题 + 卡片单元；新增入口在右上角的圆角加号按钮。
 *
 * 「按银行分组」聚合汇总本版本不做——用户已经在资产页看到按银行的欠款汇总，
 * 贷款 Tab 仅作为「逐条管理」入口：到期优先、最近新建次之。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LoanScreen(
    onAddLoan: () -> Unit,
    onEditLoan: (Long) -> Unit,
    viewModel: LoanViewModel = hiltViewModel()
) {
    val loans by viewModel.loans.collectAsStateWithLifecycle()
    val banks by viewModel.banks.collectAsStateWithLifecycle()
    val bankMap = remember(banks) { banks.associateBy { it.code } }

    val active = loans.filter { !it.settled }
    val settled = loans.filter { it.settled }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("贷款", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                        Text(
                            "${active.size} 项在贷 · ${settled.size} 项已结清",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                actions = {
                    AddActionButton(
                        contentDescription = "新增贷款",
                        onClick = onAddLoan,
                        modifier = Modifier.padding(end = 8.dp)
                    )
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                )
            )
        }
    ) { padding ->
        if (loans.isEmpty()) {
            LoanEmpty()
            return@Scaffold
        }
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(start = 18.dp, end = 18.dp, top = 8.dp, bottom = 110.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                Text(
                    "按到期日排序，未指定到期日的按创建时间。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            items(active, key = { "loan-${it.id}" }) { loan ->
                LoanCard(
                    loan = loan,
                    bank = bankMap[loan.bankCode],
                    onClick = { onEditLoan(loan.id) }
                )
            }
            if (settled.isNotEmpty()) {
                item {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "已结清",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(top = 4.dp, bottom = 2.dp)
                    )
                }
                items(settled, key = { "loan-settled-${it.id}" }) { loan ->
                    LoanCard(
                        loan = loan,
                        bank = bankMap[loan.bankCode],
                        onClick = { onEditLoan(loan.id) }
                    )
                }
            }
        }
    }
}

@Composable
private fun LoanCard(loan: Loan, bank: Bank?, onClick: () -> Unit) {
    val amountColor = if (loan.settled) MaterialTheme.colorScheme.onSurfaceVariant
                      else MaterialTheme.colorScheme.error
    Card(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (bank != null) {
                    BankLogoLockup(bank = bank, modifier = Modifier.weight(1f, fill = false))
                } else {
                    androidx.compose.material3.Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.primaryContainer,
                        modifier = Modifier.weight(1f, fill = false)
                    ) {
                        Text(
                            loan.bankName.ifBlank { "未关联" },
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            style = MaterialTheme.typography.titleSmall
                        )
                    }
                }
                Spacer(Modifier.weight(1f))
                Icon(Icons.Filled.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Row(verticalAlignment = Alignment.Bottom) {
                Column(Modifier.weight(1f)) {
                    Text(
                        // 未结清贷款是当前负债，按负数展示（与资产页负债口径一致）；
                        // 已结清的不再计入负债汇总，仅作历史记录，保留原值。
                        "${if (loan.settled) "" else "-"}${formatMoney(loan.principal, loan.currency)} ${loan.currency}",
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold,
                        color = amountColor
                    )
                    Text(
                        CurrencyCatalog.label(loan.currency),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (loan.settled) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            Icons.Filled.CheckCircle, null,
                            modifier = Modifier.size(16.dp),
                            tint = MaterialTheme.colorScheme.tertiary
                        )
                        Spacer(Modifier.size(4.dp))
                        Text(
                            "已结清",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.tertiary
                        )
                    }
                } else {
                    DueDateBadge(loan.dueDate)
                }
            }
            if (loan.purpose.isNotBlank()) {
                Text(
                    "目的：${loan.purpose}",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium
                )
            }
            if (loan.notes.isNotBlank()) {
                Text(
                    loan.notes,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun DueDateBadge(dueDate: Long?) {
    if (dueDate == null) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.AssignmentLate, null, modifier = Modifier.size(16.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.size(4.dp))
            Text("无到期日", style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        return
    }
    val today = remember { System.currentTimeMillis() }
    val daysLeft = ((dueDate - today) / (1000L * 60 * 60 * 24)).toInt()
    val color = when {
        daysLeft < 0 -> MaterialTheme.colorScheme.error
        daysLeft <= 30 -> MaterialTheme.colorScheme.error
        daysLeft <= 90 -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val label = when {
        daysLeft < 0 -> "已逾期 ${-daysLeft} 天"
        daysLeft == 0 -> "今天到期"
        daysLeft <= 365 -> "还剩 $daysLeft 天"
        else -> "到期 ${formatDate(dueDate)}"
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Filled.CalendarToday, null, modifier = Modifier.size(16.dp), tint = color)
        Spacer(Modifier.size(4.dp))
        Text(label, style = MaterialTheme.typography.labelMedium, color = color)
    }
}

@Composable
private fun LoanEmpty() {
    Column(
        modifier = Modifier.fillMaxSize().padding(36.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(
            Icons.AutoMirrored.Filled.Assignment, null,
            modifier = Modifier.size(56.dp),
            tint = MaterialTheme.colorScheme.primary
        )
        Spacer(Modifier.height(14.dp))
        Text("暂无贷款", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(6.dp))
        Text(
            "点击右上角 + 记录第一笔房贷、车贷、消费贷等大负债。",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

// ─── 小工具 ───

private fun formatMoney(amount: Double, currency: String): String {
    val decimals = CurrencyCatalog.MAJOR.find { it.code == currency }?.decimals ?: 2
    val bd = BigDecimal.valueOf(amount).setScale(decimals, java.math.RoundingMode.HALF_UP).toPlainString()
    return bd
}

private fun formatDate(epochMillis: Long): String =
    SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date(epochMillis))

// ─── 本地未导出的 Surface 别名，避免每次手写 ───

@Composable
private fun Surface(
    shape: androidx.compose.ui.graphics.Shape,
    modifier: Modifier = Modifier,
    color: androidx.compose.ui.graphics.Color = MaterialTheme.colorScheme.surface,
    content: @Composable () -> Unit
) = androidx.compose.material3.Surface(
    shape = shape, modifier = modifier, color = color, content = { content() }
)