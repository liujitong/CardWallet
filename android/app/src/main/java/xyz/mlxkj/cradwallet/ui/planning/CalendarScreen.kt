package xyz.mlxkj.cradwallet.ui.planning

import xyz.mlxkj.cradwallet.data.amount.Amount
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import xyz.mlxkj.cradwallet.ui.component.DialogAvoidKeyboard
import xyz.mlxkj.cradwallet.ui.component.DialogFormMaxHeight
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CalendarToday
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.CreditCard
import androidx.compose.material.icons.filled.CurrencyExchange
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.EventAvailable
import androidx.compose.material.icons.filled.EventNote
import androidx.compose.material.icons.filled.ReceiptLong
import androidx.compose.material.icons.filled.TrendingUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import xyz.mlxkj.cradwallet.data.currency.CurrencyCatalog
import xyz.mlxkj.cradwallet.data.entity.FinancialEvent
import xyz.mlxkj.cradwallet.data.planning.CalendarEntry
import xyz.mlxkj.cradwallet.data.planning.CalendarKind
import xyz.mlxkj.cradwallet.data.planning.PlanningTarget
import xyz.mlxkj.cradwallet.data.planning.dayGroupLabel
import java.math.BigDecimal
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * 财务日历（2.7）。
 *
 * 把「未来 7 天」「本月」两条时间轴上的资金事项放在一起看：账单日、还款日（带待还金额）、
 * 贷款到期、投资到期赎回、汇率较优提醒，以及用户自己记的资金事项。
 *
 * 与待办页同源（都由 [PlanningViewModel] 推导），区别只在排序口径：待办按紧急度，日历按日期。
 * 点击任意事项都会跳到对应详情页，形成「日历发现问题 → 直接去处理」的闭环。
 * 这里只出**内容**：外层标题栏与视图切换交给 [PlanningScreen]，
 * 待办与日历是同一份数据的两种看法，不该让用户以为是两个互相重叠的功能。
 */
@Composable
fun CalendarContent(
    onNavigate: (PlanningTarget) -> Unit,
    viewModel: PlanningViewModel = hiltViewModel(),
    modifier: Modifier = Modifier
) {
    val range by viewModel.range.collectAsStateWithLifecycle()
    val entries by viewModel.calendarEntries.collectAsStateWithLifecycle()
    val events by viewModel.events.collectAsStateWithLifecycle()

    var editingEvent by remember { mutableStateOf<FinancialEvent?>(null) }
    var showEventEditor by remember { mutableStateOf(false) }

    val grouped = entries.groupBy { it.dateMillis }

    Column(modifier.fillMaxSize()) {
            SingleChoiceSegmentedButtonRow(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 6.dp)
            ) {
                CalendarRange.entries.forEachIndexed { index, item ->
                    SegmentedButton(
                        selected = range == item,
                        onClick = { viewModel.range.value = item },
                        shape = SegmentedButtonDefaults.itemShape(index, CalendarRange.entries.size)
                    ) { Text(item.label) }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp),
                horizontalArrangement = Arrangement.End
            ) {
                TextButton(
                    onClick = { editingEvent = null; showEventEditor = true },
                    contentPadding = PaddingValues(horizontal = 12.dp)
                ) {
                    Icon(Icons.Filled.Add, "添加资金事项", modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("添加资金事项", maxLines = 1, softWrap = false)
                }
            }
            if (entries.isEmpty()) {
                CalendarEmpty(range)
                return@Column
            }

            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 18.dp, end = 18.dp, top = 4.dp, bottom = 40.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                grouped.forEach { (dateMillis, dayEntries) ->
                    // 当天全部事项都完成时，这一天就不该再被标成「已逾期」。
                    item(key = "header-$dateMillis") {
                        DayHeader(dateMillis, dayEntries.size, dayEntries.all { it.completed })
                    }
                    items(dayEntries, key = { it.id }) { entry ->
                        val custom = entry.customEvent(events)
                        CalendarRow(
                            entry = entry,
                            onClick = { onNavigate(entry.target) },
                            onEdit = custom?.let { event -> { editingEvent = event; showEventEditor = true } },
                            onDelete = custom?.let { event -> { viewModel.deleteEvent(event.id) } }
                        )
                    }
                }
            }
    }

    if (showEventEditor) {
        EventEditor(
            existing = editingEvent,
            onDismiss = { showEventEditor = false },
            onSave = { title, date, amount, currency, notes, completed, report ->
                viewModel.saveEvent(editingEvent, title, date, amount, currency, notes, completed, report)
            }
        )
    }
}

/** 自定义事项才可编辑；系统推导出来的条目没有「编辑」入口。 */
private fun CalendarEntry.customEvent(events: List<FinancialEvent>): FinancialEvent? {
    if (kind != CalendarKind.CUSTOM) return null
    return events.firstOrNull { "event-${it.id}" == id }
}

@Composable
private fun DayHeader(dateMillis: Long, count: Int, allCompleted: Boolean) {
    val today = remember { startOfToday() }
    val label = remember(dateMillis, today, allCompleted) {
        dayGroupLabel(dateMillis, today, allCompleted)
    }
    val color = when {
        // 只有当这一天还留着未完成事项时，过去的日期才该用告警色。
        dateMillis < today && !allCompleted -> MaterialTheme.colorScheme.error
        dateMillis == today -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = color)
        Spacer(Modifier.width(8.dp))
        Text(
            "${fullDate(dateMillis)} · $count 项",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun CalendarRow(
    entry: CalendarEntry,
    onClick: () -> Unit,
    onEdit: (() -> Unit)?,
    onDelete: (() -> Unit)?
) {
    val accent = accentOf(entry.kind, entry.completed)
    Card(
        onClick = onClick,
        enabled = entry.target != PlanningTarget.None || onEdit != null,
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
                    imageVector = iconOf(entry.kind),
                    contentDescription = null,
                    modifier = Modifier.padding(9.dp).size(20.dp),
                    tint = accent
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    entry.title,
                    fontWeight = FontWeight.SemiBold,
                    textDecoration = if (entry.completed) TextDecoration.LineThrough else null,
                    color = if (entry.completed) MaterialTheme.colorScheme.onSurfaceVariant
                    else MaterialTheme.colorScheme.onSurface
                )
                if (entry.subtitle.isNotBlank()) {
                    Text(
                        entry.subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (entry.amountMinor != null && entry.currency != null) {
                    Text(
                        planningMoney(entry.amountMinor!!, entry.currency),
                        style = MaterialTheme.typography.bodySmall,
                        color = accent,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
            if (onEdit != null) {
                IconButton(onClick = onEdit) { Icon(Icons.Filled.Edit, "编辑", tint = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
            if (onDelete != null) {
                IconButton(onClick = onDelete) { Icon(Icons.Filled.Delete, "删除", tint = MaterialTheme.colorScheme.error) }
            }
            if (entry.target != PlanningTarget.None && onEdit == null) {
                Icon(Icons.Filled.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun CalendarEmpty(range: CalendarRange) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.padding(36.dp)
        ) {
            Icon(
                Icons.Filled.EventNote, null,
                modifier = Modifier.size(56.dp),
                tint = MaterialTheme.colorScheme.primary
            )
            Text("${range.label}暂无事项", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            Text(
                "账单日、还款日、贷款与投资到期都会自动出现在这里。\n你也可以点右上角「+」自己记一笔资金安排。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun EventEditor(
    existing: FinancialEvent?,
    onDismiss: () -> Unit,
    onSave: (String, Long, Long?, String, String, Boolean, (String?) -> Unit) -> Unit
) {    var title by remember(existing) { mutableStateOf(existing?.title ?: "") }
    var dateMillis by remember(existing) { mutableStateOf(existing?.eventDate ?: startOfToday()) }
    var currency by remember(existing) { mutableStateOf(existing?.currency ?: "CNY") }
    var amount by remember(existing) {
        mutableStateOf(Amount.toPlainString(existing?.amountMinor, currency))
    }
    var notes by remember(existing) { mutableStateOf(existing?.notes ?: "") }
    var completed by remember(existing) { mutableStateOf(existing?.completed ?: false) }
    var showPicker by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (existing == null) "添加资金事项" else "编辑资金事项") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Column(
                    Modifier.heightIn(max = DialogFormMaxHeight).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    DialogAvoidKeyboard()
                    OutlinedTextField(
                        title, { title = it.take(40) },
                        label = { Text("事项名称") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedButton(onClick = { showPicker = true }, modifier = Modifier.fillMaxWidth()) {
                        Text("日期：${fullDate(dateMillis)}")
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            amount, { input -> amount = input.filter { it.isDigit() || it == '.' } },
                            label = { Text("金额（可选）") },
                            singleLine = true,
                            modifier = Modifier.weight(1.6f)
                        )
                        OutlinedTextField(
                            currency, { input -> currency = CurrencyCatalog.normalize(input).take(3) },
                            label = { Text("币种") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    OutlinedTextField(
                        notes, { notes = it.take(200) },
                        label = { Text("备注（可选）") },
                        minLines = 2,
                        modifier = Modifier.fillMaxWidth()
                    )
                    FilterChip(
                        selected = completed,
                        onClick = { completed = !completed },
                        label = { Text(if (completed) "已处理" else "待处理") }
                    )
                }
                // 钉在滚动区外面：表单滚到哪，失败原因都停在按钮上方（同账单弹窗）。
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val value = amount.trim()
                when {
                    title.trim().isEmpty() -> error = "请填写事项名称"
                    value.isNotEmpty() && Amount.parse(value, currency) == null ->
                        error = "金额格式不正确"
                    !CurrencyCatalog.isCodeShaped(currency) -> error = "请输入三位币种代码"
                    else -> onSave(
                        title,
                        dateMillis,
                        Amount.parse(value, currency),
                        CurrencyCatalog.normalize(currency).ifEmpty { "CNY" },
                        notes,
                        completed
                    ) { result -> error = result }
                }
            }) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )

    if (showPicker) {
        val state = rememberDatePickerState(initialSelectedDateMillis = dateMillis)
        DatePickerDialog(
            onDismissRequest = { showPicker = false },
            confirmButton = {
                TextButton(onClick = {
                    state.selectedDateMillis?.let { dateMillis = it }
                    showPicker = false
                }) { Text("确定") }
            },
            dismissButton = { TextButton(onClick = { showPicker = false }) { Text("取消") } }
        ) { DatePicker(state = state) }
    }
}

/** 日历条目 → 图标，与待办页保持同一套视觉语言。 */
private fun iconOf(kind: CalendarKind): ImageVector = when (kind) {
    CalendarKind.STATEMENT_DAY -> Icons.Filled.CreditCard
    CalendarKind.REPAYMENT_DUE -> Icons.Filled.EventAvailable
    CalendarKind.LOAN_DUE -> Icons.Filled.ReceiptLong
    CalendarKind.INVESTMENT_MATURITY -> Icons.Filled.TrendingUp
    CalendarKind.FX_HINT -> Icons.Filled.CurrencyExchange
    CalendarKind.CUSTOM -> Icons.Filled.EventNote
}

/** 已完成的事项统一降饱和，避免和待处理的事项抢注意力。 */
@Composable
private fun accentOf(kind: CalendarKind, completed: Boolean): Color {
    if (completed) return MaterialTheme.colorScheme.onSurfaceVariant
    return when (kind) {
        CalendarKind.REPAYMENT_DUE, CalendarKind.LOAN_DUE -> MaterialTheme.colorScheme.error
        CalendarKind.STATEMENT_DAY -> MaterialTheme.colorScheme.primary
        CalendarKind.INVESTMENT_MATURITY -> MaterialTheme.colorScheme.tertiary
        CalendarKind.FX_HINT -> MaterialTheme.colorScheme.primary
        CalendarKind.CUSTOM -> MaterialTheme.colorScheme.tertiary
    }
}

private fun startOfToday(): Long = Calendar.getInstance().apply {
    set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
    set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
}.timeInMillis

/** 「今天 / 明天 / 昨天」这类相对说法，超过 3 天就退回具体日期；口径见 [dayGroupLabel]。 */

private fun fullDate(millis: Long): String =
    SimpleDateFormat("M月d日 EEEE", Locale.CHINA).format(Date(millis))
