package xyz.mlxkj.cradwallet.ui.bank

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import xyz.mlxkj.cradwallet.data.amount.Amount
import xyz.mlxkj.cradwallet.data.currency.CurrencyCatalog
import xyz.mlxkj.cradwallet.ui.component.CurrencyPickerField
import xyz.mlxkj.cradwallet.data.entity.AccountPosition

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 信用卡统一账户详情页。
 *
 * 一个账户的全部事实集中在这里：名称与所属银行、共享额度、统一账单日与还款日、
 * 各币种当前欠款、本期账单待还、当前成员卡、历史注销成员，以及进入账单页的入口。
 *
 * 页面本身**不重复统计**：成员卡只列名称，欠款只在账户这一层出现。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CreditAccountDetailScreen(
    accountId: Long,
    onNavigateBack: () -> Unit,
    onOpenStatements: () -> Unit,
    onOpenCard: (Long) -> Unit,
    viewModel: CreditAccountViewModel = hiltViewModel(),
) {
    LaunchedEffect(accountId) { viewModel.loadAccount(accountId) }

    val account by viewModel.account.collectAsStateWithLifecycle()
    val balances by viewModel.balances.collectAsStateWithLifecycle()
    val members by viewModel.activeMembers.collectAsStateWithLifecycle()
    val historic by viewModel.historicMembers.collectAsStateWithLifecycle()
    val statements by viewModel.statements.collectAsStateWithLifecycle()
    val limits by viewModel.limits.collectAsStateWithLifecycle()
    val points by viewModel.points.collectAsStateWithLifecycle()
    val faces by viewModel.faces.collectAsStateWithLifecycle()

    val busy by viewModel.busy.collectAsStateWithLifecycle()
    val message by viewModel.message.collectAsStateWithLifecycle()
    var showEdit by remember { mutableStateOf(false) }
    /** 正在修改金额的欠款行；`RU` 态 `addingDebt` 表示新增一个币种。 */
    var editingDebt by remember { mutableStateOf<AccountPosition?>(null) }
    var addingDebt by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(account?.name ?: "信用卡账户") },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    // 账户的账单日/还款日只能在这里改——实体卡上那份日期已被账户接管。
                    TextButton(onClick = { showEdit = true }) {
                        Text("编辑", maxLines = 1, softWrap = false)
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            val current = account
            if (current == null) {
                Text("账户不存在或已被删除。", style = MaterialTheme.typography.bodyMedium)
                return@Column
            }

            SectionCard("账户") {
                InfoRow("所属银行", current.institutionName)
                InfoRow("账户名称", current.name)
                InfoRow("统一账单日", current.billingDay?.let { "$it 日" } ?: "未设置")
                InfoRow("统一还款日", current.repaymentDay?.let { "$it 日" } ?: "未设置")
                InfoRow("状态", if (current.isActive) "使用中" else "已停用（历史保留）")
            }

            SectionCard("共享信用额度") {
                if (limits.isEmpty()) {
                    Text("未设置银行信用额度。", style = MaterialTheme.typography.bodyMedium)
                } else {
                    // 额度是账户共享的，账户内所有卡显示同一额度——这里只列一次。
                    limits.forEach { limit ->
                        InfoRow(limit.currency, "%.2f".format(limit.amount))
                    }
                }
            }

            // 欠款是账户一级的事实：这里列的是「账户欠了多少」，
            // 成员卡自己的资产账户行在开启统一账户时已经墓碑化，不会重复计进来。
            SectionCard("当前欠款") {
                if (balances.isEmpty()) {
                    Text(
                        "还没有登记这个账户的欠款。可以补录金额；" +
                            "金额一时查不到就留空，标记为「金额未知」——未知不会被当作 0。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    balances.forEach { balance ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(balance.currency, style = MaterialTheme.typography.titleSmall,
                                modifier = Modifier.width(56.dp))
                            Text(
                                balance.amount?.let { "%.2f".format(it) } ?: "待配置（金额未知）",
                                style = MaterialTheme.typography.titleMedium,
                                color = if (balance.amount == null) MaterialTheme.colorScheme.tertiary
                                else MaterialTheme.colorScheme.error,
                                textAlign = TextAlign.End,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(
                                onClick = { editingDebt = balance },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                            ) { Text("修改", maxLines = 1, softWrap = false) }
                        }
                    }
                }
                TextButton(onClick = { editingDebt = null; addingDebt = true }) {
                    Text(if (balances.isEmpty()) "登记欠款" else "登记其它币种欠款")
                }
            }

            val unpaid = statements.filter { !it.isSettled }
            SectionCard("本期账单待还") {
                if (unpaid.isEmpty()) {
                    Text("没有未结清的账单。", style = MaterialTheme.typography.bodyMedium)
                } else {
                    unpaid.sortedBy { it.dueDate }.take(6).forEach { bill ->
                        InfoRow(
                            "${bill.billingMonth} ${bill.currency}",
                            // remaining 是最小单位：直接 %.2f 会把 ¥520.00 显示成 ¥52000.00。
                            "待还 %s · 到期 %s".format(
                                moneyOf(bill.remaining, bill.currency),
                                dueDayText(bill.dueDate)
                            )
                        )
                    }
                }
                TextButton(onClick = onOpenStatements) { Text("前往账单与还款") }
            }

            SectionCard("当前成员卡") {
                if (members.isEmpty()) {
                    Text("该账户暂无在用信用卡（历史仍保留）。", style = MaterialTheme.typography.bodyMedium)
                } else {
                    // 成员卡整行可点 → 卡片详情页。卡面、年费、备注都在那边；
                    // 账户页只说「这张卡归这个账户」，不把卡片信息重复一遍。
                    members.forEach { card ->
                        val face = faces[card.id]?.firstOrNull()
                        val displayName = face?.cardName?.takeIf { it.isNotBlank() } ?: card.institution
                        val tail = face?.tailNumber?.takeIf { it.isNotBlank() } ?: ""
                        InfoRow(
                            label = displayName,
                            value = if (tail.isNotBlank()) "尾号$tail ›" else "查看卡片 ›",
                            onClick = { onOpenCard(card.id) }
                        )
                    }
                }
            }

            if (historic.isNotEmpty()) {
                SectionCard("历史注销成员") {
                    historic.forEach { card ->
                        val face = faces[card.id]?.firstOrNull()
                        val displayName = face?.cardName?.takeIf { it.isNotBlank() } ?: card.institution
                        val tail = face?.tailNumber?.takeIf { it.isNotBlank() } ?: ""
                        InfoRow(displayName, if (tail.isNotBlank()) "尾号$tail（已注销）" else "（已注销）")
                    }
                }
            }

            if (points.isNotEmpty()) {
                SectionCard("银行积分") {
                    // 积分属于银行级：与本账户开关无关，这里只是顺带展示。
                    points.forEach { point -> InfoRow(point.name, point.amount.toString()) }
                }
            }

            message?.let {
                Text(it, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary)
            }

            if (showEdit) {
                AccountEditDialog(
                    account = current,
                    busy = busy,
                    onSave = { name, billing, repayment ->
                        viewModel.saveAccount(current.id, name, billing, repayment)
                        showEdit = false
                    },
                    onDismiss = { showEdit = false }
                )
            }
            if (addingDebt || editingDebt != null) {
                DebtEditDialog(
                    initialCurrency = editingDebt?.currency,
                    initialAmount = editingDebt?.amount,
                    busy = busy,
                    onSave = { currency, amountText ->
                        viewModel.setDebt(current.id, currency, amountText)
                        addingDebt = false
                        editingDebt = null
                    },
                    onDismiss = { addingDebt = false; editingDebt = null }
                )
            }
        }
    }
}

/** 改账户名与统一账单日/还款日。日期留空表示不改。 */
@Composable
private fun AccountEditDialog(
    account: xyz.mlxkj.cradwallet.data.entity.FinancialAccount,
    busy: Boolean,
    onSave: (String, Int?, Int?) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by remember { mutableStateOf(account.name) }
    var billing by remember { mutableStateOf(account.billingDay?.toString() ?: "") }
    var repayment by remember { mutableStateOf(account.repaymentDay?.toString() ?: "") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("编辑统一账户") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("账户名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = billing,
                        onValueChange = { input -> billing = input.filter { it.isDigit() }.take(2) },
                        label = { Text("账单日") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = repayment,
                        onValueChange = { input -> repayment = input.filter { it.isDigit() }.take(2) },
                        label = { Text("还款日") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                }
                Text("账单日与还款日填 1–31；改名只影响显示，不影响银行归属与自动加入。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.outline)
            }
        },
        confirmButton = {
            TextButton(
                enabled = !busy,
                onClick = {
                    onSave(
                        name.trim(),
                        billing.toIntOrNull()?.takeIf { it in 1..31 },
                        repayment.toIntOrNull()?.takeIf { it in 1..31 }
                    )
                }
            ) { Text("保存", maxLines = 1, softWrap = false) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消", maxLines = 1, softWrap = false) }
        }
    )
}

/**
 * 登记 / 修改账户某个币种的当前欠款。
 *
 * 金额**允许留空**：留空表示「金额未知」，这是与 0 不同的事实，
 * 显示上会写成「待配置（金额未知）」，任何求和都会跳过它。
 */
@Composable
private fun DebtEditDialog(
    initialCurrency: String?,
    initialAmount: Double?,
    busy: Boolean,
    onSave: (String, String) -> Unit,
    onDismiss: () -> Unit,
) {
    var currency by remember { mutableStateOf(initialCurrency ?: "CNY") }
    var amount by remember {
        mutableStateOf(initialAmount?.let { "%.2f".format(it) } ?: "")
    }
    var error by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initialCurrency == null) "登记欠款" else "修改欠款") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                // 币种复用全局那个选择器（主流币种带中文名、可搜索、未收录的也能手输）：
                // 早先这里是一个只接受三位代码的裸输入框，登记外币欠款时用户只能靠记忆敲。
                CurrencyPickerField(
                    value = currency,
                    onValueChange = { currency = it },
                    label = "币种",
                    placeholder = "CNY"
                )
                OutlinedTextField(
                    value = amount,
                    onValueChange = { amount = it.filter { ch -> ch.isDigit() || ch == '.' } },
                    label = { Text("欠款金额") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    "欠款按正数录入（界面上显示负数）。金额留空表示「金额未知」，不会被当作 0。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.outline
                )
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = {
            TextButton(enabled = !busy, onClick = {
                val value = amount.trim()
                when {
                    currency.trim().length != 3 -> error = "请输入三位币种代码"
                    value.isEmpty() -> onSave(currency.trim(), "")
                    value.toDoubleOrNull()?.let { it >= 0 } != true -> error = "请输入不小于 0 的金额，或留空"
                    else -> onSave(currency.trim(), value)
                }
            }) { Text("保存", maxLines = 1, softWrap = false) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消", maxLines = 1, softWrap = false) } }
    )
}

@Composable
private fun SectionCard(title: String, content: @Composable () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            content()
        }
    }
}

/**
 * 标签在左、值在右。
 *
 * 两侧都用宽度并按比例分配：只给标签 `weight(1f)` 时，值会被无限宽度测量，
 * 中文长值（「待配置（金额未知）」这类）要么顶出卡片、要么贴着标签挤成一团。
 */
/** 还款日要写成人能读的日期，不要直接把 epoch millis 甩到界面上。 */
private fun dueDayText(value: Long): String =
    if (value <= 0L) "待配置"
    else SimpleDateFormat("M月d日", Locale.CHINA).format(Date(value))

/**
 * 最小单位金额 → 带币种符号的文本。
 *
 * **必须先过 [Amount.toMajor]**：账单上的 `remaining` / `amountMinor` 都是最小单位，
 * 直接 `%.2f` 会把 ¥520.00 显示成 ¥52000.00（外币还款助手踩过同一个坑）。
 */
private fun moneyOf(minor: Long, currency: String): String {
    val symbol = CurrencyCatalog.find(currency)?.symbol ?: "$currency "
    return "$symbol${Amount.toMajor(minor, currency).toPlainString()}"
}

@Composable
private fun InfoRow(
    label: String,
    value: String,
    /** 可点的 InfoRow 用来当跳转入口（成员卡 → 卡片详情页），不点时就只是普通信息行。 */
    onClick: (() -> Unit)? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .let { if (onClick != null) it.clickable(onClick = onClick) else it },
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.Top
    ) {
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.outline,
            modifier = Modifier.weight(0.42f)
        )
        Text(
            value,
            style = MaterialTheme.typography.bodyMedium,
            color = if (onClick != null) MaterialTheme.colorScheme.primary
            else MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.End,
            modifier = Modifier.weight(0.58f)
        )
    }
}
