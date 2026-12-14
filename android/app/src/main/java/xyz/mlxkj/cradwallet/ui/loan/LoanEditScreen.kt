package xyz.mlxkj.cradwallet.ui.loan

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CalendarToday
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import xyz.mlxkj.cradwallet.data.currency.CurrencyCatalog
import xyz.mlxkj.cradwallet.ui.component.BankPickerSheet
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 贷款编辑页（新增 / 修改通用）。
 *
 * 字段顺序按用户指定的优先级：「银行 → 金额 → 目的 → 备注 → 还款到期日 → 已结清」。
 * 校验统一在 ViewModel `save()` 完成，UI 只展示错误提示。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LoanEditScreen(
    onNavigateBack: () -> Unit,
    viewModel: LoanViewModel = hiltViewModel()
) {
    val state by viewModel.formState.collectAsStateWithLifecycle()
    val banks by viewModel.banks.collectAsStateWithLifecycle()
    val scrollState = rememberScrollState()

    var showBankPicker by remember { mutableStateOf(false) }
    var showCurrencyPicker by remember { mutableStateOf(false) }
    var showDatePicker by remember { mutableStateOf(false) }
    var showDeleteDialog by remember { mutableStateOf(false) }
    var datePickerMillis by remember { mutableStateOf(state.dueDateMillis ?: System.currentTimeMillis()) }

    LaunchedEffect(state.saveSuccess) {
        if (state.saveSuccess) onNavigateBack()
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text(if (state.isEditMode) "编辑贷款" else "新增贷款") },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回")
                    }
                },
                actions = {
                    if (state.isEditMode) {
                        IconButton(onClick = { showDeleteDialog = true }) {
                            Icon(Icons.Filled.Delete, "删除",
                                tint = MaterialTheme.colorScheme.error)
                        }
                    }
                    TextButton(
                        onClick = { viewModel.save() },
                        enabled = !state.isSaving
                    ) {
                        Text(if (state.isSaving) "保存中..." else "保存",
                            color = MaterialTheme.colorScheme.primary)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                )
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(scrollState)
                .padding(horizontal = 18.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // 错误提示
            state.errorMessage?.let { err ->
                ErrorBanner(message = err) { viewModel.clearError() }
            }

            // ── 银行 ──
            SectionLabel("银行")
            BankField(
                bankName = state.bankName,
                onClick = { showBankPicker = true }
            )

            // ── 金额 + 币种 ──
            SectionLabel("金额")
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedTextField(
                    value = state.principal,
                    onValueChange = viewModel::updatePrincipal,
                    label = { Text("本金") },
                    singleLine = true,
                    modifier = Modifier.weight(2f),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    shape = RoundedCornerShape(12.dp)
                )
                CurrencyDropdown(
                    currency = state.currency,
                    onPick = viewModel::updateCurrency,
                    onExpand = { showCurrencyPicker = true },
                    expanded = showCurrencyPicker,
                    onDismiss = { showCurrencyPicker = false },
                    modifier = Modifier.weight(1f)
                )
            }

            // ── 目的 ──
            SectionLabel("贷款目的")
            OutlinedTextField(
                value = state.purpose,
                onValueChange = viewModel::updatePurpose,
                label = { Text("如「房贷 / 车贷 / 装修」") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp)
            )

            // ── 备注 ──
            SectionLabel("备注")
            OutlinedTextField(
                value = state.notes,
                onValueChange = viewModel::updateNotes,
                label = { Text("合同号、平台、补充信息（可选）") },
                modifier = Modifier.fillMaxWidth(),
                minLines = 3,
                maxLines = 6,
                shape = RoundedCornerShape(12.dp)
            )

            // ── 还款到期日 ──
            SectionLabel("还款到期日")
            DueDateField(
                dueDateMillis = state.dueDateMillis,
                onPickDate = {
                    datePickerMillis = state.dueDateMillis ?: System.currentTimeMillis()
                    showDatePicker = true
                },
                onClearDate = { viewModel.updateDueDate(null) }
            )

            // ── 已结清 ──
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Checkbox(
                    checked = state.settled,
                    onCheckedChange = viewModel::updateSettled
                )
                Column {
                    Text("已结清", fontWeight = FontWeight.Medium)
                    Text(
                        "勾选后默认折叠展示，仍保留在历史中",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Spacer(Modifier.height(40.dp))
        }
    }

    // ─── 银行选择器 ───
    if (showBankPicker) {
        BankPickerSheet(
            banks = banks,
            selected = state.bankCode,
            allowNone = false,
            onPick = { bank ->
                showBankPicker = false
                if (bank != null) viewModel.updateBank(bank)
            },
            onDismiss = { showBankPicker = false }
        )
    }

    // ─── 日期选择器（轻量版，仅作功能兜底；如未来引入官方 DatePicker 可替换） ───
    if (showDatePicker) {
        SimpleDateChooserDialog(
            initialMillis = datePickerMillis,
            onConfirm = {
                viewModel.updateDueDate(it)
                showDatePicker = false
            },
            onDismiss = { showDatePicker = false }
        )
    }

    // ─── 删除确认 ───
    if (showDeleteDialog) {
        AlertDialog(
            onDismissRequest = { showDeleteDialog = false },
            title = { Text("删除贷款？") },
            text = { Text("该记录将从资产汇总中移除，删除后不可恢复。") },
            confirmButton = {
                TextButton(onClick = {
                    showDeleteDialog = false
                    viewModel.deleteCurrent(onNavigateBack)
                }) {
                    Text("删除", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteDialog = false }) {
                    Text("取消")
                }
            }
        )
    }
}

// ───────────────────── 小组件 ─────────────────────

@Composable
private fun SectionLabel(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelLarge,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = 4.dp)
    )
}

@Composable
private fun BankField(bankName: String, onClick: () -> Unit) {
    val code = bankName.ifBlank { "点击选择银行" }
    Card(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainer
        )
    ) {
        Row(
            modifier = Modifier.padding(14.dp).fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (bankName.isNotBlank()) {
                // 简化展示：只显示名称，详细 Logo 在选择器里
                Text(
                    bankName,
                    modifier = Modifier.weight(1f),
                    fontWeight = FontWeight.Medium
                )
            } else {
                Text(
                    "点击选择银行",
                    modifier = Modifier.weight(1f),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Icon(Icons.Filled.ExpandMore, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun CurrencyDropdown(
    currency: String,
    onPick: (String) -> Unit,
    onExpand: () -> Unit,
    expanded: Boolean,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        onClick = onExpand
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text(currency, fontWeight = FontWeight.Medium)
                Text(
                    CurrencyCatalog.label(currency),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Icon(Icons.Filled.ExpandMore, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
        CurrencyCatalog.MAJOR.forEach { info ->
            DropdownMenuItem(
                text = {
                    Row {
                        Text(info.code, fontWeight = FontWeight.Medium)
                        Spacer(Modifier.width(6.dp))
                        Text(info.chineseName, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                },
                onClick = { onPick(info.code); onDismiss() }
            )
        }
    }
}

@Composable
private fun DueDateField(
    dueDateMillis: Long?,
    onPickDate: () -> Unit,
    onClearDate: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
    ) {
        Row(
            modifier = Modifier.padding(14.dp).fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                Icons.Filled.CalendarToday, null,
                tint = MaterialTheme.colorScheme.primary
            )
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                val text = if (dueDateMillis != null)
                    SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date(dueDateMillis))
                else
                    "未指定"
                Text(text, fontWeight = FontWeight.Medium)
                Text(
                    if (dueDateMillis != null) "点击修改" else "点击设置到期日",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (dueDateMillis != null) {
                TextButton(onClick = onClearDate) { Text("清除") }
            }
            TextButton(onClick = onPickDate) {
                Text(if (dueDateMillis != null) "修改" else "选择")
            }
        }
    }
}

@Composable
private fun ErrorBanner(message: String, onDismiss: () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.errorContainer
    ) {
        Row(
            modifier = Modifier.padding(14.dp).fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                message,
                modifier = Modifier.weight(1f),
                color = MaterialTheme.colorScheme.onErrorContainer,
                fontWeight = FontWeight.Medium
            )
            TextButton(onClick = onDismiss) { Text("关闭") }
        }
    }
}

/**
 * 轻量日期选择：用 [androidx.compose.material3.DatePickerDialog] 已超出本任务范围；
 * 这里给一个最简可用版本：手动输入 yyyy-MM-dd。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SimpleDateChooserDialog(
    initialMillis: Long,
    onConfirm: (Long) -> Unit,
    onDismiss: () -> Unit,
) {
    val initial = remember(initialMillis) {
        SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date(initialMillis))
    }
    var input by remember { mutableStateOf(initial) }
    var error by remember { mutableStateOf<String?>(null) }
    val sdf = remember { SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("选择到期日") },
        text = {
            Column {
                Text(
                    "按 YYYY-MM-DD 格式输入，例如 2030-12-31。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it; error = null },
                    label = { Text("到期日") },
                    singleLine = true,
                    isError = error != null,
                    supportingText = { error?.let { Text(it) } }
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                // SimpleDateFormat.parse 在无法解析时会抛 ParseException，但也可能返回 null
                // （例如输入为空串）。这里统一按「解析失败」处理，避免对 null 取 .time 崩溃。
                val parsed = runCatching { sdf.parse(input) }.getOrNull()
                if (parsed == null) {
                    error = "日期格式不正确，应为 yyyy-MM-dd"
                } else {
                    onConfirm(parsed.time)
                }
            }) { Text("确定") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}
