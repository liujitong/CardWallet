package xyz.mlxkj.cradwallet.ui.statement

import xyz.mlxkj.cradwallet.data.amount.Amount
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.dp
import xyz.mlxkj.cradwallet.ui.component.DialogFormMaxHeight
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import xyz.mlxkj.cradwallet.data.currency.CurrencyCatalog
import xyz.mlxkj.cradwallet.data.entity.Card
import xyz.mlxkj.cradwallet.data.entity.CreditCardStatement
import xyz.mlxkj.cradwallet.data.entity.StatementPayment
import xyz.mlxkj.cradwallet.data.statement.PaymentLedger
import xyz.mlxkj.cradwallet.ui.component.CurrencyPickerField
import xyz.mlxkj.cradwallet.data.statement.StatementDates
import xyz.mlxkj.cradwallet.ui.component.BankSmallLogo
import xyz.mlxkj.cradwallet.ui.component.DialogAvoidKeyboard
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.SimpleDateFormat
import java.util.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CreditCardStatementScreen(onNavigateBack: () -> Unit, onEditCard: (Long) -> Unit, viewModel: CreditCardStatementViewModel = hiltViewModel()) {
    val statements by viewModel.statements.collectAsStateWithLifecycle()
    val cards by viewModel.creditCards.collectAsStateWithLifecycle()
    // accountId → 账户名；统一账户的账单显示账户而不是某张卡
    val accountNames by viewModel.unifiedAccountNames.collectAsStateWithLifecycle()
    // 账单主体：统一账户 + 仍按卡管理的信用卡，卡片已并入账户的不重复出现。
    val subjects by viewModel.billingSubjects.collectAsStateWithLifecycle()
    val banks by viewModel.banks.collectAsStateWithLifecycle()
    val payments by viewModel.payments.collectAsStateWithLifecycle()
    val bankMap = remember(banks) { banks.associateBy { it.displayName } }
    // 卡 id → 展示名：从卡面取（[CreditCardStatementViewModel.cardNames]，内部用 observeFacesOfMany 一次查齐），
    // 拿不到卡面时退回发卡机构。展示账单一律优先用 credit_card_statements 上的历史快照，
    // 这里只作卡面缺失时的兜底，详见 statementOwnerLabel。
    val cardNames by viewModel.cardNames.collectAsStateWithLifecycle()
    var selectedYear by remember { mutableStateOf<String?>(null) }
    var selectedMonthFilter by remember { mutableStateOf<String?>(null) }
    var yearMenu by remember { mutableStateOf(false) }
    var monthMenu by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<CreditCardStatement?>(null) }
    var showEditor by remember { mutableStateOf(false) }
    var paying by remember { mutableStateOf<CreditCardStatement?>(null) }
    var paymentError by remember { mutableStateOf<String?>(null) }
    /** 正在查看还款流水的账单。 */
    var historyFor by remember { mutableStateOf<CreditCardStatement?>(null) }
    /** 正在撤销的流水；非空即弹出撤销确认框。 */
    var reversing by remember { mutableStateOf<StatementPayment?>(null) }
    var reverseError by remember { mutableStateOf<String?>(null) }
    // 关闭还款记录时顺手清掉报错，免得下一次打开还挂着上一次的失败提示。
    fun closeHistory() { historyFor = null; reverseError = null }
    Scaffold(
        topBar = { TopAppBar(title = { Text("信用卡账单管理") }, navigationIcon = { IconButton(onClick = onNavigateBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回") } }, actions = { IconButton(onClick = { editing = null; showEditor = true }) { Icon(Icons.Filled.Add, "新增账单") } }) }
    ) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            // 外币还款助手原先在这里有一张入口卡、顶栏有一个图标。
            // 它是「外币账单的购汇规划」，跟「按月记最终账单」是两件事，
            // 混在这一页会让账单页同时承担两种职责；现在挪到「我的」与资产页，各自独立。
            item {
                // 账单日/还款日要按「账单主体」判缺，不能只扫实体卡：
                // 统一账户的成员卡自己的日期已被账户接管，拿卡去判会天天催用户填一个改不了的地方。
                val incomplete = subjects.filter { it.billingDay == null || it.repaymentDay == null }
                ElevatedCard(Modifier.fillMaxWidth()) { Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("账单与还款提醒", fontWeight = FontWeight.SemiBold)
                    if (incomplete.isEmpty()) {
                        Text("所有账单主体均已配置账单日和还款日。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else {
                        Text("${incomplete.joinToString("、") { it.title }}尚未完整配置账单日或还款日。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                    incomplete.forEach { s ->
                        if (!s.isAccount) {
                            s.cardId?.let { cardId ->
                                TextButton(onClick = { onEditCard(cardId) }) { Text("配置 ${s.title}") }
                            }
                        } else {
                            Text(
                                "统一账户的日期请在「银行管理 → 该行 → 统一账户」里设置。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                } }
            }
            if (statements.isEmpty()) item {
                Text(if (subjects.isEmpty()) "请先在卡包中添加信用卡，或把该行的卡片统一成一个账户，再记录每月最终账单。" else "暂无账单。点击右上角 + 记录信用卡出账日的最终金额。", modifier = Modifier.padding(vertical = 28.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (statements.isNotEmpty()) item {
                val years = statements.map { it.billingMonth.take(4) }.distinct().sortedDescending()
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box {
                        OutlinedButton(onClick = { yearMenu = true }) { Text(selectedYear?.let { "${it}年" } ?: "定位年份") }
                        DropdownMenu(yearMenu, { yearMenu = false }) {
                            DropdownMenuItem(text = { Text("全部年份") }, onClick = { selectedYear = null; selectedMonthFilter = null; yearMenu = false })
                            years.forEach { year -> DropdownMenuItem(text = { Text("${year}年") }, onClick = { selectedYear = year; selectedMonthFilter = null; yearMenu = false }) }
                        }
                    }
                    Box {
                        OutlinedButton(enabled = selectedYear != null, onClick = { monthMenu = true }) { Text(selectedMonthFilter?.substringAfter('-')?.toIntOrNull()?.let { "${it}月" } ?: "定位月份") }
                        DropdownMenu(monthMenu, { monthMenu = false }) {
                            DropdownMenuItem(text = { Text("全年") }, onClick = { selectedMonthFilter = null; monthMenu = false })
                            statements.map { it.billingMonth }.filter { it.startsWith(selectedYear.orEmpty()) }.distinct().sortedDescending().forEach { month ->
                                DropdownMenuItem(text = { Text("${month.substringAfter('-').toInt()}月") }, onClick = { selectedMonthFilter = month; monthMenu = false })
                            }
                        }
                    }
                }
            }
            val visibleStatements = statements.filter { bill ->
                (selectedYear == null || bill.billingMonth.startsWith(selectedYear!!)) &&
                    (selectedMonthFilter == null || bill.billingMonth == selectedMonthFilter)
            }
            visibleStatements.groupBy { it.billingMonth.take(4) }.toSortedMap(reverseOrder()).forEach { (year, yearItems) ->
                item(key = "year-$year") {
                    // 该年份只有一个月时，年份总额与紧随其后的月份总额是同一个数字，不再重复展示。
                    val monthCount = yearItems.map { it.billingMonth }.distinct().size
                    Surface(
                        onClick = { selectedYear = year; selectedMonthFilter = null },
                        color = MaterialTheme.colorScheme.primaryContainer,
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                "${year}年",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                            if (monthCount > 1) {
                                Text(
                                    "全年 ${totalsText(yearItems)}",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    textAlign = TextAlign.End,
                                    modifier = Modifier.padding(start = 10.dp)
                                )
                            }
                        }
                    }
                }
                yearItems.groupBy { it.billingMonth }.toSortedMap(reverseOrder()).forEach { (month, monthItems) ->
                    item(key = "month-$month") {
                        Surface(onClick = { selectedYear = year; selectedMonthFilter = month }, color = MaterialTheme.colorScheme.surfaceContainer, shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth()) {
                            Row(
                                Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text("${month.substringAfter('-').toInt()}月", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                                Text(
                                    "总额 ${totalsText(monthItems)}",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.primary,
                                    textAlign = TextAlign.End,
                                    modifier = Modifier.padding(start = 10.dp)
                                )
                            }
                        }
                    }
                    items(monthItems.sortedByDescending { it.statementDate }, key = { it.id }) { statement ->
                    ElevatedCard(Modifier.fillMaxWidth().clickable { editing = statement; showEditor = true }) {
                        // 版式（依据用户给的草图）：
                        //   ── 统一账户：xxx/卡种名称 ──   ①顶部归属条
                        //   银行logo 银行名称   |  ￥人民币 ②左信息 / 右金额，日期在左列
                        //   账单日    |  已还清
                        //   还款日    |  已还 / 待还
                        //   N 笔还款记录                   ③只显示条数，点进详情看
                        //   备注                           ④独立成块，整宽铺底
                        Column {
                            statementOwnerLabel(statement, accountNames, cardNames)?.let { owner ->
                                // 归属条单独成行：统一账户的账单主体只有账户，
                                // 不再跟成员卡的卡种名（见 statementOwnerLabel 的说明）。
                                Surface(
                                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                                    shape = MaterialTheme.shapes.small,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(
                                        owner,
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp)
                                    )
                                }
                            }
                            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    BankSmallLogo(bankMap[statement.institutionSnapshot], compact = false)
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                        Text(statement.institutionSnapshot, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        // 卡名/尾号只在**按卡管理**的账单上出现：那种账单的主体就是这张卡。
                                        // 账户级账单的主体是账户，把某张成员卡的名字摆在账户名下面，
                                        // 会被读成「这笔账属于这张卡」——用户注销这张卡时就以为整段历史都失效了。
                                        if (!statement.isAccountLevel && statement.cardNameSnapshot.isNotBlank()) Text(
                                            statement.cardNameSnapshot + if (statement.cardTailSnapshot.isNotBlank()) " · 尾号${statement.cardTailSnapshot}" else "",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text("账单日：${formatDate(statement.statementDate)}", style = MaterialTheme.typography.bodySmall)
                                        Text(if (statement.dueDate > 0) "还款日：${formatDate(statement.dueDate)}" else "还款日：待配置", style = MaterialTheme.typography.bodySmall, color = if (statement.dueDate > 0) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error)
                                        statement.minimumPaymentMinor?.let { minimum ->
                                            Text("最低还款额 ${amountOnly(minimum, statement.currency)}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                    }
                                    Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                        // 币种跟在金额后面，整行只出现一次；下面的「已还 / 待还」就只带符号。
                                        Text(money(statement.amountMinor, statement.currency), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary, textAlign = TextAlign.End)
                                        if (statement.isSettled) {
                                            Text("已还清", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.tertiary)
                                            // 已还清之后「已还」等于「总额」，两个数字并排是噪音，只留待还 0。
                                            Text("已还 ${amountOnly(statement.paidAmountMinor, statement.currency)}", style = MaterialTheme.typography.labelMedium)
                                        } else {
                                            Text("待还 ${amountOnly(statement.remaining, statement.currency)}", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                                        }
                                        // 只有**按卡管理**的账单才把「卡不在了」当成提示：
                                        // 那种账单的主体就是这张卡。账户级账单的主体是账户，
                                        // 出账卡注销 / 解绑 / 删除与它无关，不再打这个错误标记。
                                        if (!statement.isAccountLevel && cards.none { it.id == statement.cardId }) Text("出账卡已注销", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        else if (!statement.isSettled) TextButton(onClick = { paying = statement }, contentPadding = PaddingValues(0.dp)) { Text("记录还款") }
                                    }
                                }
                                // 还款流水：卡片上只报笔数，笔数本身就是入口——点开是完整明细
                                // （哪一天、还了多少、冲正了几笔、撤销）。撤销仍然只在这个弹窗里做，
                                // 卡片上不出现第二类动作。
                                val statementPayments = payments.filter { it.statementId == statement.id }
                                // 冲正行（金额为负、备注里带原流水 id）不计入「几笔还款」，它只是撤销留下的痕迹。
                                val realPaymentCount = statementPayments.count { PaymentLedger.reversalOf(it.notes) == null }
                                if (statementPayments.isNotEmpty()) TextButton(
                                    onClick = { historyFor = statement },
                                    contentPadding = PaddingValues(0.dp)
                                ) {
                                    Text(
                                        "${realPaymentCount} 笔还款记录" + if (statementPayments.size > realPaymentCount) " · ${statementPayments.size - realPaymentCount} 笔冲正" else "",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                    Text(" ›", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                                }
                                // 备注要单独成块：统一账户迁移写进来的「由 N 张卡片账单合并：…」
                                // 是长流水账，放在卡片最底部、占满整宽，不再参与上面的对齐。
                                if (statement.notes.isNotBlank()) NoteBlock(statement.notes)
                            }
                        }
                    }
                }
                }
            }
        }
    }
    if (showEditor) StatementEditor(subjects, editing, accountNames, onDismiss = { showEditor = false }, onDelete = { editing?.let { viewModel.delete(it.id) }; showEditor = false }, onSave = { subject, date, month, currency, amount, notes, minimum, result -> viewModel.save(subject, editing, date, month, currency, amount, notes, minimum, result) })
    paying?.let { bill ->
        var paymentAmount by remember(bill.id) { mutableStateOf(Amount.toPlainString(bill.remaining, bill.currency)) }
        val paymentValue = Amount.parse(paymentAmount, bill.currency)
        AlertDialog(onDismissRequest = { paying = null }, title = { Text("记录信用卡还款") }, text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("本期账单 ${money(bill.amountMinor, bill.currency)}，已还 ${money(bill.paidAmountMinor, bill.currency)}，剩余 ${money(bill.remaining, bill.currency)}。")
            OutlinedTextField(paymentAmount, { paymentAmount = it.filter { ch -> ch.isDigit() || ch == '.' } }, label = { Text("本次还款金额") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), singleLine = true)
            Text(if (bill.isAccountLevel) "同时减少该账户相同币种的当前负债" else "同时减少该卡相同币种的当前负债", style = MaterialTheme.typography.bodySmall)
            // 卡注销与否不影响能不能还款，这里不再解释机制；「出账卡已注销」已经在卡片上标过。
            paymentError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        } }, confirmButton = { TextButton(enabled = paymentValue != null && paymentValue > 0L, onClick = { paymentValue?.let { viewModel.recordPayment(bill.id, it, true) { err -> if (err == null) paying = null else paymentError = err } } }) { Text("还款并减少负债") } }, dismissButton = { Row { TextButton(enabled = paymentValue != null, onClick = { paymentValue?.let { viewModel.recordPayment(bill.id, it, false) { err -> if (err == null) paying = null else paymentError = err } } }) { Text("仅记录还款") }; TextButton(onClick = { paying = null }) { Text("取消") } } })
    }

    // ─── 还款流水：查看 + 撤销（冲正） ───
    historyFor?.let { bill ->
        val rows = payments.filter { it.statementId == bill.id }.sortedByDescending { it.paidAt }
        val reversedIds = PaymentLedger.reversedIds(rows.map { it.id to it.notes })
        AlertDialog(
            onDismissRequest = { closeHistory() },
            title = { Text("还款记录") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    // 卡片里只报笔数、不做动作，真正的账目在这里一次说清：
                    // 本期账单 / 已还 / 剩余，三行都对得上卡片上的数字。
                    // 归属条与账单卡同款，便于确认「我点开的是哪一张账单」。
                    statementOwnerLabel(bill, accountNames, cardNames)?.let { owner ->
                        Text(owner, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                    }
                    Surface(color = MaterialTheme.colorScheme.surfaceContainerLow, shape = MaterialTheme.shapes.small, modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text("本期账单 ${money(bill.amountMinor, bill.currency)}", style = MaterialTheme.typography.bodyMedium)
                            Text("已还 ${money(bill.paidAmountMinor, bill.currency)}", style = MaterialTheme.typography.bodyMedium)
                            Text("剩余 ${money(bill.remaining, bill.currency)}", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold)
                        }
                    }
                    rows.forEach { row ->
                        val reversalOf = PaymentLedger.reversalOf(row.notes)
                        val isReversed = row.id in reversedIds
                        Surface(color = MaterialTheme.colorScheme.surfaceContainerLow, shape = MaterialTheme.shapes.small, modifier = Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text(
                                        if (reversalOf != null) "冲正 #$reversalOf" else "还款 #${row.id}",
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    Text(
                                        "${if (row.amountMinor < 0) "-" else ""}${amountOnly(kotlin.math.abs(row.amountMinor), row.currency)}",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = if (row.amountMinor < 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                                    )
                                }
                                Text(formatDateTime(row.paidAt), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                if (row.adjustedDebt) Text(
                                    if (row.adjustedAmountMinor >= 0) "同步减少负债 ${amountOnly(row.adjustedAmountMinor, row.currency)}"
                                    else "恢复负债 ${amountOnly(kotlin.math.abs(row.adjustedAmountMinor), row.currency)}",
                                    style = MaterialTheme.typography.bodySmall
                                ) else Text("未调整负债", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                val reversalReason = PaymentLedger.reversalReason(row.notes)
                                if (reversalReason.isNotBlank()) Text("原因：$reversalReason", style = MaterialTheme.typography.bodySmall)
                                if (row.notes.isNotBlank() && reversalOf == null) Text(row.notes, style = MaterialTheme.typography.bodySmall)
                                if (isReversed) Text("该笔已撤销", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                                if (reversalOf == null && !isReversed) TextButton(
                                    onClick = { reverseError = null; reversing = row },
                                    contentPadding = PaddingValues(0.dp)
                                ) { Text("撤销这笔还款") }
                            }
                        }
                    }
                    reverseError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                }
            },
            confirmButton = { TextButton(onClick = { closeHistory() }) { Text("关闭") } }
        )
    }

    reversing?.let { row ->
        var reason by remember(row.id) { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { reversing = null },
            title = { Text("撤销这笔还款？") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("金额 ${money(row.amountMinor, row.currency)}（${formatDateTime(row.paidAt)}）。")
                    Text(
                        "撤销后会：账单累计已还不含这一笔" +
                            (if (row.adjustedDebt && row.adjustedAmountMinor > 0L) "；同一币种负债加回 ${money(row.adjustedAmountMinor, row.currency)}" else "") +
                            "。原始记录不会被删除，会留下一条金额为负的冲正记录，方便日后对账。",
                        style = MaterialTheme.typography.bodySmall
                    )
                    OutlinedTextField(
                        reason,
                        { reason = it },
                        label = { Text("撤销原因（可选，建议填写）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    reverseError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.reversePayment(row.id, reason) { err ->
                        if (err == null) { reversing = null; reverseError = null } else reverseError = err
                    }
                }) { Text("确认撤销") }
            },
            dismissButton = { TextButton(onClick = { reversing = null }) { Text("取消") } }
        )
    }
}

@Composable
private fun StatementEditor(
    subjects: List<BillingSubject>,
    existing: CreditCardStatement?,
    accountNames: Map<Long, String>,
    onDismiss: () -> Unit,
    onDelete: () -> Unit,
    onSave: (BillingSubject, Long, String, String, Long, String, Long?, (String?) -> Unit) -> Unit
) {
    // 编辑既有账单时回到它当前的主体：先看账户（accountId 是新的归属口径），
    // 再退回卡片——老账单迁移前后都能定位到同一个选项，不会被静默改成另一张卡。
    var subject by remember(existing, subjects) {
        mutableStateOf(
            existing?.let { old ->
                subjects.firstOrNull { it.accountId != null && it.accountId == old.accountId }
                    ?: subjects.firstOrNull { it.cardId == old.cardId }
            } ?: subjects.firstOrNull()
        )
    }
    var initialCalendar = remember(existing) { Calendar.getInstance().apply { existing?.let { timeInMillis = it.statementDate } } }
    var selectedYear by remember(existing) { mutableIntStateOf(initialCalendar.get(Calendar.YEAR)) }
    var selectedMonth by remember(existing) { mutableIntStateOf(initialCalendar.get(Calendar.MONTH) + 1) }
    var currency by remember(existing, subject) { mutableStateOf(existing?.currency ?: subject?.currency ?: "CNY") }
    var amount by remember(existing) { mutableStateOf(existing?.amount?.let { BigDecimal.valueOf(it).stripTrailingZeros().toPlainString() } ?: "") }
    var minimum by remember(existing) { mutableStateOf(existing?.minimumPayment?.let { BigDecimal.valueOf(it).stripTrailingZeros().toPlainString() } ?: "") }
    var notes by remember(existing) { mutableStateOf(existing?.notes ?: "") }
    var error by remember { mutableStateOf<String?>(null) }
    // 表单滚到底、末行被折叠时，报错文字会一起被藏起来——
    // 用户点「保存」什么都没看见，就以为「创建不了新账单」（2026-09-26 AVD 复现）。
    // 所以报错要**钉在滚动区之外**，永远看得见。
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (existing == null) "记录月度账单" else "编辑月度账单") }, text = {
            // 别超过 [DialogFormMaxHeight]：键盘弹出后弹窗要整体留在输入法上方，
            // 再高「保存」就被吃掉——内容自己滚动。
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Column(
                Modifier.heightIn(max = DialogFormMaxHeight).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                DialogAvoidKeyboard()
                Text("账单主体", style = MaterialTheme.typography.labelMedium)
                when {
                    existing != null -> RecordedOwner(existing, accountNames)
                    subjects.isEmpty() -> Text("还没有可记账的信用卡或统一账户。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    else -> SubjectPicker(subjects, subject) { subject = it; currency = it.currency }
                }
                MonthYearPicker(selectedYear, selectedMonth, subject?.billingDay, { selectedYear = it }, { selectedMonth = it })
                CurrencyPickerField(currency, { currency = it }, "账单币种", "CNY", modifier = Modifier.fillMaxWidth())
                OutlinedTextField(amount, { amount = it.filter { ch -> ch.isDigit() || ch == '.' } }, label = { Text("最终账单金额") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(minimum, { minimum = it.filter { ch -> ch.isDigit() || ch == '.' } }, label = { Text("最低还款额（可选）") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), singleLine = true, modifier = Modifier.fillMaxWidth())
                Text("最低还款额只作记录与提示，不参与还款计算，也不影响账单是否还清。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedTextField(notes, { notes = it.take(500) }, label = { Text("备注（可选）") }, modifier = Modifier.fillMaxWidth(), minLines = 2)
            }
            // 钉在滚动区下面：无论表单滚到哪，失败原因都在按钮上方一行。
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        }
    }, confirmButton = { TextButton(onClick = {
        val selected = subject
        if (selected == null) error = "请先选择账单主体（统一账户或信用卡）" else {
            val statementDate = StatementDates.statementDate(selectedYear, selectedMonth, selected.billingDay)
            val value = Amount.parse(amount, currency)
            val minimumValue = minimum.trim().takeIf { it.isNotEmpty() }
                ?.let { Amount.parse(it, currency) }?.takeIf { it >= 0L }
            when {
                statementDate == 0L -> error = if (selected.isAccount) "该统一账户尚未配置账单日，请到账户详情里补充" else "该信用卡尚未配置账单日，请先完善卡片资料"
                minimum.trim().isNotEmpty() && minimumValue == null -> error = "最低还款额需为不小于 0 的数字，或留空"
                value == null || value < 0L -> error = "请输入不小于 0 的账单金额"
                !CurrencyCatalog.isCodeShaped(currency) -> error = "请输入三位币种代码"
                else -> onSave(selected, statementDate, "%04d-%02d".format(Locale.US, selectedYear, selectedMonth), CurrencyCatalog.normalize(currency), value, notes, minimumValue) { result -> if (result == null) onDismiss() else error = result }
            }
        }
    }) { Text("保存") } }, dismissButton = { Row { if (existing != null) IconButton(onClick = onDelete) { Icon(Icons.Filled.Delete, "删除", tint = MaterialTheme.colorScheme.error) }; TextButton(onClick = onDismiss) { Text("取消") } } })
}

/**
 * 已记录账单的主体：**只读**。
 *
 * 编辑既有账单不给「改选主体」的余地。账单归属是写入瞬间的快照，
 * 放行一个可改选的下拉，用户从另一个统一账户打开这张卡的账单、随手保存一下，
 * 这笔账就改姓了——长城万事达金卡数字版的账单被记到「中国银行个人消费账户」
 * 名下就是这么来的（2026-09-27 实测复现）。
 */
@Composable
private fun RecordedOwner(existing: CreditCardStatement, accountNames: Map<Long, String>) {
    val owner = if (existing.isAccountLevel) {
        "统一账户：" + (accountNames[existing.accountId]?.takeIf { it.isNotBlank() }
            ?: existing.institutionSnapshot.ifBlank { "原统一账户" })
    } else buildString {
        if (existing.institutionSnapshot.isNotBlank()) append(existing.institutionSnapshot).append(' ')
        append(existing.cardNameSnapshot.ifBlank { "未命名卡" })
        if (existing.cardTailSnapshot.isNotBlank()) append(" · 尾号").append(existing.cardTailSnapshot)
    }
    // 只写「这笔账记在谁名下」，不解释实现：账单归属是写入时的快照这件事，
    // 用户不需要在录入界面读一遍。
    Text(owner, style = MaterialTheme.typography.bodyMedium)
}

/** 新建账单时的主体选择器：统一账户在前，其余按卡管理的信用卡在后。 */
@Composable
private fun SubjectPicker(
    subjects: List<BillingSubject>,
    subject: BillingSubject?,
    onPick: (BillingSubject) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Box {
            OutlinedButton(enabled = subjects.isNotEmpty(), onClick = { expanded = true }, modifier = Modifier.fillMaxWidth()) {
                Column(horizontalAlignment = Alignment.Start) {
                    Text(subject?.title ?: "没有可选主体", style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    subject?.let { Text(it.subtitle, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                }
            }
            DropdownMenu(expanded, { expanded = false }) {
                val accounts = subjects.filter { it.isAccount }
                val cardsOnly = subjects.filter { !it.isAccount }
                if (accounts.isNotEmpty()) {
                    DropdownMenuItem(text = { Text("统一账户", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary) }, onClick = { /* 分组标题 */ expanded = expanded })
                    accounts.forEach { s ->
                        DropdownMenuItem(text = {
                            Column {
                                Text(s.title, style = MaterialTheme.typography.bodyMedium)
                                Text(s.subtitle, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }, onClick = { onPick(s); expanded = false })
                    }
                    if (cardsOnly.isNotEmpty()) HorizontalDivider()
                }
                cardsOnly.forEach { s ->
                    DropdownMenuItem(text = {
                        Column {
                            Text(s.title, style = MaterialTheme.typography.bodyMedium)
                            Text(s.subtitle, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }, onClick = { onPick(s); expanded = false })
                }
            }
        }
        subject?.takeIf { it.isAccount }?.let { s ->
            Text(
                "这笔账单记到「${s.title}」名下，按账户的统一账单日出账；" +
                    "该账户下的还款提醒也只有一条。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary
            )
        }
    }
}

/**
 * 账单备注块。
 *
 * 迁移 / 合并产生的备注可能很长（「由 N 张卡片账单合并：xxx 尾号1234、yyy 尾号5678；原备注：…」），
 * 直接一行甩在卡片里会把金额、日期全部挤变形。这里做成有底色的独立块 + 两行折叠，
 * 需要时再展开看全文。
 */
@Composable
private fun NoteBlock(note: String) {
    var expanded by remember { mutableStateOf(false) }
    var overflowing by remember { mutableStateOf(false) }
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = MaterialTheme.shapes.small,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text("备注", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline)
            Text(
                note.trim(),
                style = MaterialTheme.typography.bodySmall,
                maxLines = if (expanded) Int.MAX_VALUE else 2,
                overflow = TextOverflow.Ellipsis,
                onTextLayout = { overflowing = it.hasVisualOverflow }
            )
            if (overflowing || expanded) {
                TextButton(
                    onClick = { expanded = !expanded },
                    contentPadding = PaddingValues(0.dp)
                ) {
                    Text(
                        if (expanded) "收起" else "展开全文",
                        style = MaterialTheme.typography.labelSmall
                    )
                }
            }
        }
    }
}

@Composable
private fun MonthYearPicker(year: Int, month: Int, billingDay: Int?, onYear: (Int) -> Unit, onMonth: (Int) -> Unit) {
    var yearMenu by remember { mutableStateOf(false) }
    var monthMenu by remember { mutableStateOf(false) }
    val currentYear = remember { Calendar.getInstance().get(Calendar.YEAR) }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("账单月份", style = MaterialTheme.typography.labelMedium)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.weight(1f)) {
                OutlinedButton(onClick = { yearMenu = true }, modifier = Modifier.fillMaxWidth()) { Text("${year}年") }
                DropdownMenu(yearMenu, { yearMenu = false }) {
                    (currentYear + 1 downTo currentYear - 10).forEach { value -> DropdownMenuItem(text = { Text("${value}年") }, onClick = { onYear(value); yearMenu = false }) }
                }
            }
            Box(Modifier.weight(1f)) {
                OutlinedButton(onClick = { monthMenu = true }, modifier = Modifier.fillMaxWidth()) { Text("${month}月") }
                DropdownMenu(monthMenu, { monthMenu = false }) {
                    (1..12).forEach { value -> DropdownMenuItem(text = { Text("${value}月") }, onClick = { onMonth(value); monthMenu = false }) }
                }
            }
        }
        val resolved = StatementDates.statementDate(year, month, billingDay)
        Text(if (resolved == 0L) "该卡尚未配置账单日" else "账单日固定为每月${billingDay}日，本次记录日期：${formatDate(resolved)}", style = MaterialTheme.typography.bodySmall, color = if (resolved == 0L) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private fun formatDate(value: Long) = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(value))

/**
 * 账单卡与还款记录卡顶部的归属条文案。
 *
 * **判据只有一个：`statement.subjectType`。**
 *
 * * 账户级账单 → 「统一账户：账户名」。成员卡注销、解绑、全部移出都不影响这里；
 *   账户本身也查不到（已停用/删除）时退回机构名，**绝不显示卡名，也绝不显示「卡片已注销」**。
 * * 按卡管理的账单 → 「卡名 · 尾号xxxx」。这种账单的主体本来就是那张卡。
 *
 * 1.4 之前这里靠「账户是否算统一账户」推断，界面另有一处用「卡是否还在」判账单有效性，
 * 于是招商银行那张注销卡的整段账户历史都被标成「卡片已注销」。
 */
private fun statementOwnerLabel(
    statement: CreditCardStatement,
    accountNames: Map<Long, String>,
    cardNames: Map<Long, String>
): String? {
    if (statement.isAccountLevel) {
        val accountName = accountNames[statement.accountId]?.takeIf { it.isNotBlank() }
        if (accountName != null) return "统一账户：$accountName"
        // 账户查不到时只退回**机构名**，不退回卡名：账户级账单的卡名只是写入时的
        // 留痕，摆在「统一账户：」后面会让用户以为这张卡才是账单主体。
        return "统一账户：" + (statement.institutionSnapshot.takeIf { it.isNotBlank() } ?: "原账户")
    }
    return snapshotLabel(statement, cardNames)
}

/**
 * 按卡账单的归属文案：「卡名 · 尾号xxxx」。
 *
 * 卡面查不到时退回写入时的卡名快照，再不行退回机构名——**不能返回空**：
 * 按卡账单没有归属条就等于不知道自己记在谁名下。
 */
private fun snapshotLabel(
    statement: CreditCardStatement,
    cardNames: Map<Long, String>
): String? {
    val productName = statement.cardNameSnapshot.takeIf { it.isNotBlank() }
        ?: statement.cardId?.let { cardNames[it] }
        ?: ""
    return if (productName.isNotBlank()) {
        "$productName · 尾号${statement.cardTailSnapshot}"
    } else if (statement.institutionSnapshot.isNotBlank()) {
        statement.institutionSnapshot
    } else null
}

/** 还款流水要精确到分钟：同一天可能还两笔，只显示日期会分不清先后。 */
private fun formatDateTime(value: Long) = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(value))
private fun money(minor: Long, currency: String): String { val info = CurrencyCatalog.find(currency); return "${info?.symbol ?: "$currency "}${Amount.toMajor(minor, currency).toPlainString()} ${CurrencyCatalog.label(currency)}" }

/**
 * 只带币种符号的紧凑金额，用于同一行并排展示「已还 / 待还」。
 *
 * 带币种全称的 [money] 在手机窄屏上放不下两个数字，会折行并把分隔符甩到行首；
 * 同一张卡片右侧已经标明了币种，这里省略名称即可。
 */
private fun amountOnly(minor: Long, currency: String): String {
    val info = CurrencyCatalog.find(currency)
    return "${info?.symbol ?: "$currency "}${Amount.toMajor(minor, currency).toPlainString()}"
}
private fun totalsText(items: List<CreditCardStatement>): String =
    items.groupBy { it.currency }.entries.joinToString(" · ") { (currency, bills) -> money(bills.sumOf { it.amountMinor }, currency) }
