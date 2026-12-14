package xyz.mlxkj.cradwallet.ui.fxrepayment

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CurrencyExchange
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import xyz.mlxkj.cradwallet.data.amount.Amount
import xyz.mlxkj.cradwallet.data.currency.CurrencyCatalog
import xyz.mlxkj.cradwallet.data.entity.*
import xyz.mlxkj.cradwallet.data.fxrepayment.decimal
import xyz.mlxkj.cradwallet.ui.component.BankPickerSheet
import xyz.mlxkj.cradwallet.ui.component.BankSmallLogo
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.SimpleDateFormat
import java.util.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FxRepaymentScreen(onBack: () -> Unit, onOpenStatements: () -> Unit, viewModel: FxRepaymentViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    var configuring by remember { mutableStateOf<FxAssistantRow?>(null) }
    var quoting by remember { mutableStateOf<FxAssistantRow?>(null) }
    var purchasing by remember { mutableStateOf<FxAssistantRow?>(null) }
    var alerting by remember { mutableStateOf<FxAssistantRow?>(null) }
    var expanded by remember { mutableStateOf<Long?>(null) }
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("fx_repayment_assistant", 0) }
    var showIntro by remember { mutableStateOf(!prefs.getBoolean("intro_seen_2_8", false)) }
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(state.message) { state.message?.let { snackbar.showSnackbar(it); viewModel.clearMessage() } }
    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = { TopAppBar(title = { Text("外币还款助手") }, navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回") } }) }
    ) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                ElevatedCard(colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("按实际购汇成本安排还款", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Text(
                            "今日指导价来自中国银行官方外汇牌价（现汇卖出价，每 100 外币报价已折算为 1 单位）；" +
                                "近 7 / 30 日的相对高低由通用汇率走势判断——两者口径不同，界面分开标注。" +
                                "银行牌价仅供估算，最终以实际成交为准。",
                            style = MaterialTheme.typography.bodySmall
                        )
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    state.officialUpdatedAt?.let {
                                        "中国银行官方牌价 · ${SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(Date(it))}" +
                                            if (state.officialCurrencies > 0) " · ${state.officialCurrencies} 个币种" else ""
                                    } ?: "尚未获取中国银行官方牌价",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                            TextButton(onClick = viewModel::refreshOfficial, enabled = !state.refreshingOfficial) {
                                Text(if (state.refreshingOfficial) "更新中…" else "刷新牌价")
                            }
                        }
                        state.officialNote?.let {
                            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onPrimaryContainer)
                        }
                        if (state.pendingProfiles > 0) Text("${state.pendingProfiles} 张卡尚未选择购汇方式", color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
            if (state.rows.isEmpty()) item {
                Column(Modifier.fillMaxWidth().padding(vertical = 40.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("目前没有待还的外币信用卡账单。", style = MaterialTheme.typography.titleMedium)
                    OutlinedButton(onClick = onOpenStatements) { Text("前往信用卡账单管理") }
                }
            }
            items(state.rows, key = { it.statement.id }) { row ->
                FxBillCard(
                    row = row,
                    expanded = expanded == row.statement.id,
                    onExpand = { expanded = if (expanded == row.statement.id) null else row.statement.id },
                    onConfigure = { configuring = row },
                    onQuote = { quoting = row },
                    onPurchase = { purchasing = row },
                    onAlerts = { alerting = row },
                    onUsed = viewModel::setUsed,
                    onReverse = { viewModel.reverse(it, "用户在外币还款助手中撤销") }
                )
            }
        }
    }
    configuring?.let { row -> ProfileDialog(row, state.banks, { configuring = null }) { mode, bank, fixed, rate, discount ->
        val resolvedBank = if (mode == RepaymentFxMode.ISSUER_AUTO) state.banks.firstOrNull { it.displayName == row.statement.institutionSnapshot }?.code else bank
        // 还款方式档案挂在卡片上；账户级账单没有出账卡时无处可挂，按未配置处理。
        row.statement.cardId?.let { viewModel.saveProfile(it, mode, resolvedBank, fixed, rate, discount) }
        configuring = null
    } }
    quoting?.let { row -> QuoteDialog(row, { quoting = null }) { raw, unit -> row.bank?.code?.let { viewModel.addQuote(it, row.statement.currency, raw, unit) }; quoting = null } }
    purchasing?.let { row -> PurchaseDialog(row, { purchasing = null }) { foreign, cny, fee, discount, notes -> viewModel.addPurchase(row, foreign, cny, fee, discount, notes); purchasing = null } }
    alerting?.let { row -> AlertRulesDialog(row, { alerting = null }) { target, seven, thirty, urgent, overdue -> viewModel.saveAlerts(row.statement.id, target, seven, thirty, urgent, overdue); alerting = null } }
    if (showIntro && state.rows.isNotEmpty()) AlertDialog(
        onDismissRequest = { prefs.edit().putBoolean("intro_seen_2_8", true).apply(); showIntro = false },
        title = { Text("先选择外币还款方式") },
        text = { Text("2.8不会替你假定购汇银行。配置后才能用银行现汇卖出价计算预计人民币成本；也可以选择使用已有外币，或稍后处理。") },
        confirmButton = { TextButton(onClick = { prefs.edit().putBoolean("intro_seen_2_8", true).apply(); showIntro = false; configuring = state.rows.firstOrNull { it.profile == null || it.profile.mode == RepaymentFxMode.PENDING } }) { Text("现在配置") } },
        dismissButton = { TextButton(onClick = { prefs.edit().putBoolean("intro_seen_2_8", true).apply(); showIntro = false }) { Text("稍后") } }
    )
}

@Composable
private fun FxBillCard(row: FxAssistantRow, expanded: Boolean, onExpand: () -> Unit, onConfigure: () -> Unit, onQuote: () -> Unit, onPurchase: () -> Unit, onAlerts: () -> Unit, onUsed: (Long, Boolean) -> Unit, onReverse: (Long) -> Unit) {
    val s = row.statement
    ElevatedCard(onClick = onExpand, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(15.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                BankSmallLogo(row.issuerBank, compact = true)
                Text("${s.institutionSnapshot} · ${s.cardNameSnapshot}", maxLines = 1, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
            }
            Text("尾号 ${s.cardTailSnapshot} · ${s.billingMonth}账单", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Column { Text("剩余待还", style = MaterialTheme.typography.labelMedium); Text(foreignMoney(Amount.toMajor(s.remaining, s.currency), s.currency), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold) }
                Column { Text("预计人民币成本", style = MaterialTheme.typography.labelMedium); Text(row.cost?.let { "¥${it.cnyCost}" } ?: "待报价", style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold) }
            }
            // 今日指导价的来源必须自报家门：官方牌价 / 手动录入 / 只剩估值参考，三种可信度完全不同。
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(row.quoteSourceLabel, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                row.officialRate?.let {
                    Text(
                        "中行 ${it.setScale(4, RoundingMode.HALF_UP)}",
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
            if (row.profile == null || row.profile.mode == RepaymentFxMode.PENDING) {
                Text("尚未配置购汇渠道，以上为按官方牌价的估算。", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            row.cost?.let { Text("已有外币 ${foreignMoney(row.existingForeign, s.currency)} · 已购未核销 ${foreignMoney(row.reservedForeign, s.currency)} · 仍需购汇 ${foreignMoney(it.purchaseForeign, s.currency)}", style = MaterialTheme.typography.bodySmall) }
            Text(row.advice, color = if (row.daysToDue <= 3) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
            // 用 FlowRow 而不是 Row：320dp 的小屏放不下四个操作，
            // 普通 Row 会把最后一个按钮挤成 0 宽（文字直接消失），用户根本点不到「记录购汇」。
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = onConfigure) { Text("购汇方式") }
                TextButton(enabled = row.bank != null, onClick = onQuote) { Text("录入牌价") }
                TextButton(onClick = onAlerts) { Text("提醒") }
                Button(enabled = row.bank != null, onClick = onPurchase) { Icon(Icons.Filled.Add, null, Modifier.size(16.dp)); Text("记录购汇") }
            }
            if (expanded) {
                HorizontalDivider()
                Text("区间位置来自通用汇率走势（中间价），与银行卖出价不是一个口径，只看相对高低。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                AnalysisBlock("近7日", row.seven)
                AnalysisBlock("近30日", row.thirty)
                val points = row.purchases.filter { it.reversalOfId == null }.map { decimal(it.executedRate) }
                if (points.isNotEmpty()) RateLine(points)
                val net = row.purchases.fold(BigDecimal.ZERO) { a, p -> a + decimal(p.foreignAmount) }
                val netCost = row.purchases.fold(BigDecimal.ZERO) { a, p -> a + decimal(p.cnyPaid) }
                if (row.purchases.isNotEmpty()) Text("购汇净额 ${foreignMoney(net, s.currency)} · 累计成本 ¥${netCost.setScale(2, RoundingMode.HALF_UP)}", fontWeight = FontWeight.SemiBold)
                row.purchases.forEach { p ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Column(Modifier.weight(1f)) { Text("${if (p.reversalOfId == null) "成交" else "冲正"} ${foreignMoney(decimal(p.foreignAmount), p.foreignCurrency)} · ¥${p.cnyPaid}"); Text(SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA).format(Date(p.purchasedAt)), style = MaterialTheme.typography.bodySmall) }
                        if (p.reversalOfId == null && row.purchases.none { it.reversalOfId == p.id }) {
                            Column { TextButton(onClick = { onUsed(p.id, !p.usedForRepayment) }) { Text(if (p.usedForRepayment) "取消核销" else "标为已还") }; TextButton(onClick = { onReverse(p.id) }) { Text("冲正", color = MaterialTheme.colorScheme.error) } }
                        }
                    }
                }
            }
        }
    }
}

@Composable private fun AnalysisBlock(title: String, value: xyz.mlxkj.cradwallet.data.fxrepayment.RateAnalysis?) {
    if (value == null || !value.sufficient) Text("$title：历史数据不足", style = MaterialTheme.typography.bodySmall)
    else Text("$title：${value.label} · 排名 ${value.percentile}% · 最低 ${value.minimum.stripTrailingZeros()} · 均价 ${value.average.setScale(4, RoundingMode.HALF_UP)} · 相比均价${if (value.savingAgainstAverage.signum() >= 0) "少支出" else "多支出"} ¥${value.savingAgainstAverage.abs()}", style = MaterialTheme.typography.bodySmall)
}

@Composable private fun RateLine(points: List<BigDecimal>) {
    val values = points.map { it.toFloat() }; val min = values.minOrNull() ?: 0f; val max = values.maxOrNull() ?: min
    Text("实际成交走势", style = MaterialTheme.typography.labelLarge)
    Canvas(Modifier.fillMaxWidth().height(90.dp)) {
        if (values.size == 1) drawCircle(Color(0xFF3F51B5), 6f, Offset(size.width / 2, size.height / 2)) else {
            val span = (max - min).takeIf { it > 0f } ?: 1f
            values.zipWithNext().forEachIndexed { i, (a, b) ->
                fun point(index: Int, v: Float) = Offset(size.width * index / (values.size - 1), size.height - ((v - min) / span) * size.height)
                drawLine(Color(0xFF3F51B5), point(i, a), point(i + 1, b), 4f)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun ProfileDialog(row: FxAssistantRow, banks: List<Bank>, dismiss: () -> Unit, save: (String, String?, String, String, String) -> Unit) {
    var mode by remember { mutableStateOf(row.profile?.mode ?: RepaymentFxMode.PENDING) }; var bank by remember { mutableStateOf(row.profile?.bankCode) }; var picker by remember { mutableStateOf(false) }
    var fixed by remember { mutableStateOf(row.profile?.fixedFeeCny ?: "0") }; var rate by remember { mutableStateOf(row.profile?.feeRate?.let { (decimal(it) * BigDecimal(100)).stripTrailingZeros().toPlainString() } ?: "0") }; var discount by remember { mutableStateOf(row.profile?.discountCny ?: "0") }
    AlertDialog(onDismissRequest = dismiss, title = { Text("配置购汇方式") }, text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(RepaymentFxMode.ISSUER_AUTO to "发卡银行自动购汇", RepaymentFxMode.OTHER_BANK to "指定其他银行购汇", RepaymentFxMode.EXISTING_BALANCE to "使用已有外币余额", RepaymentFxMode.PENDING to "暂未配置").forEach { (v, label) -> Row { RadioButton(mode == v, { mode = v }); Text(label, Modifier.padding(top = 12.dp)) } }
        if (mode in setOf(RepaymentFxMode.ISSUER_AUTO, RepaymentFxMode.OTHER_BANK)) OutlinedButton(onClick = { picker = true }, modifier = Modifier.fillMaxWidth()) { Text(banks.firstOrNull { it.code == bank }?.displayName ?: "选择购汇银行") }
        NumberField(fixed, { fixed = it }, "固定手续费（人民币）"); NumberField(rate, { rate = it }, "比例手续费（%）"); NumberField(discount, { discount = it }, "优惠金额（人民币）")
    } }, confirmButton = { TextButton(onClick = { save(mode, bank, fixed, rate, discount) }) { Text("保存") } }, dismissButton = { TextButton(onClick = dismiss) { Text("取消") } })
    if (picker) BankPickerSheet(banks, bank, false, { bank = it?.code; picker = false }, { picker = false })
}

@Composable private fun QuoteDialog(row: FxAssistantRow, dismiss: () -> Unit, save: (String, Int) -> Unit) {
    var raw by remember { mutableStateOf("") }; var unit by remember { mutableIntStateOf(if (row.statement.currency == "JPY") 100 else 1) }
    AlertDialog(onDismissRequest = dismiss, title = { Text("记录现汇卖出价") }, text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { Text("${row.bank?.displayName} · ${CurrencyCatalog.label(row.statement.currency)}"); NumberField(raw, { raw = it }, "银行原始报价"); Row { FilterChip(unit == 1, { unit = 1 }, { Text("每1外币") }); Spacer(Modifier.width(8.dp)); FilterChip(unit == 100, { unit = 100 }, { Text("每100外币") }) }; raw.toBigDecimalOrNull()?.let { Text("标准化：1 ${row.statement.currency} = ¥${it.divide(BigDecimal(unit), 8, RoundingMode.HALF_UP).stripTrailingZeros()}") }; Text("请从银行官方渠道核对现汇卖出价；实际成交可能与挂牌价不同。", style = MaterialTheme.typography.bodySmall) } }, confirmButton = { TextButton(enabled = raw.toBigDecimalOrNull()?.signum() == 1, onClick = { save(raw, unit) }) { Text("保存") } }, dismissButton = { TextButton(onClick = dismiss) { Text("取消") } })
}

@Composable private fun PurchaseDialog(row: FxAssistantRow, dismiss: () -> Unit, save: (String, String, String, String, String) -> Unit) {
    val suggested = row.cost?.purchaseForeign?.toPlainString() ?: Amount.toMajor(row.statement.remaining, row.statement.currency).toPlainString(); var foreign by remember { mutableStateOf(suggested) }; var cny by remember { mutableStateOf("") }; var fee by remember { mutableStateOf("0") }; var discount by remember { mutableStateOf("0") }; var notes by remember { mutableStateOf("") }
    AlertDialog(onDismissRequest = dismiss, title = { Text("记录实际购汇") }, text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) { listOf("25%" to "0.25", "50%" to "0.5", "全部" to "1").forEach { (label, factor) -> AssistChip({ foreign = decimal(suggested).multiply(decimal(factor)).stripTrailingZeros().toPlainString() }, { Text(label) }) } }
        NumberField(foreign, { foreign = it }, "获得外币金额"); NumberField(cny, { cny = it }, "实际支付人民币"); NumberField(fee, { fee = it }, "手续费"); NumberField(discount, { discount = it }, "优惠金额"); OutlinedTextField(notes, { notes = it.take(300) }, label = { Text("备注") }, modifier = Modifier.fillMaxWidth()); Text("记录购汇不会把账单标记为已还，请在资金实际用于还款后再处理账单。", style = MaterialTheme.typography.bodySmall)
    } }, confirmButton = { TextButton(enabled = foreign.toBigDecimalOrNull()?.signum() == 1 && cny.toBigDecimalOrNull()?.signum() != -1, onClick = { save(foreign, cny, fee, discount, notes) }) { Text("保存") } }, dismissButton = { TextButton(onClick = dismiss) { Text("取消") } })
}

@Composable private fun AlertRulesDialog(row: FxAssistantRow, dismiss: () -> Unit, save: (String?, Boolean, Boolean, Boolean, Boolean) -> Unit) {
    fun enabled(type: String) = row.alerts.firstOrNull { it.ruleType == type }?.enabled == true
    var target by remember { mutableStateOf(row.alerts.firstOrNull { it.ruleType == "TARGET" }?.targetRate.orEmpty()) }
    var seven by remember { mutableStateOf(enabled("SEVEN_GOOD")) }; var thirty by remember { mutableStateOf(enabled("THIRTY_GOOD")) }; var urgent by remember { mutableStateOf(enabled("DUE_3")) }; var overdue by remember { mutableStateOf(enabled("OVERDUE")) }
    AlertDialog(onDismissRequest = dismiss, title = { Text("购汇与还款提醒") }, text = { Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        NumberField(target, { target = it }, "目标现汇卖出价（留空关闭）")
        Toggle("进入近7日较优区间", seven) { seven = it }; Toggle("进入近30日较优区间", thirty) { thirty = it }; Toggle("距还款日3天仍未购汇", urgent) { urgent = it }; Toggle("到期仍未还清", overdue) { overdue = it }
        Text("同一账单、同一条件、同一天最多提醒一次。", style = MaterialTheme.typography.bodySmall)
    } }, confirmButton = { TextButton(onClick = { save(target.takeIf { it.isNotBlank() }, seven, thirty, urgent, overdue) }) { Text("保存") } }, dismissButton = { TextButton(onClick = dismiss) { Text("取消") } })
}

@Composable private fun Toggle(label: String, checked: Boolean, change: (Boolean) -> Unit) = Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) { Text(label, Modifier.weight(1f).padding(top = 13.dp)); Switch(checked, change) }

@Composable private fun NumberField(value: String, change: (String) -> Unit, label: String) = OutlinedTextField(value, { change(it.filter { ch -> ch.isDigit() || ch == '.' || ch == '-' }) }, label = { Text(label) }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), singleLine = true, modifier = Modifier.fillMaxWidth())
private fun foreignMoney(value: BigDecimal, currency: String): String { val info = CurrencyCatalog.find(currency); return "${info?.symbol ?: "$currency "}${value.setScale(info?.decimals ?: 2, RoundingMode.HALF_UP)}" }
