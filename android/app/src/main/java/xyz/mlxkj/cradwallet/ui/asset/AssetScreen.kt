package xyz.mlxkj.cradwallet.ui.asset

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AccountBalanceWallet
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.CreditCard
import androidx.compose.material.icons.filled.Savings
import androidx.compose.material.icons.filled.CurrencyExchange
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import xyz.mlxkj.cradwallet.data.currency.CurrencyCatalog
import xyz.mlxkj.cradwallet.data.currency.ExchangeRateRepository
import xyz.mlxkj.cradwallet.data.entity.AccountPosition
import xyz.mlxkj.cradwallet.ui.component.BankLogoLockup
import xyz.mlxkj.cradwallet.ui.component.CurrencyPickerField

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AssetScreen(
    viewModel: AssetViewModel = hiltViewModel(),
    planningViewModel: xyz.mlxkj.cradwallet.ui.planning.PlanningViewModel = hiltViewModel(),
    onCardClick: (Long) -> Unit = {},
    /** 打开某个账户的详情页（多张卡共用账户时，卡片块代表的是整个账户）。 */
    onOpenAccount: (Long) -> Unit = {},
    onNavigateToLoan: () -> Unit = {},
    onNavigateToInvestment: () -> Unit = {},
    onNavigateToTodo: () -> Unit = {},
    onNavigateToCalendar: () -> Unit = {},
    onNavigateToFxRepayment: () -> Unit = {},
    onNavigate: (xyz.mlxkj.cradwallet.data.planning.PlanningTarget) -> Unit = {}
) {
    val banks by viewModel.banks.collectAsState()
    val bankMap by viewModel.bankMap.collectAsState()
    val snackbarHostState = remember { SnackbarHostState() }
    val notice by viewModel.notice.collectAsState()
    val activeLoanCount by viewModel.activeLoanCount.collectAsState()
    val activeInvestmentCount by viewModel.activeInvestmentCount.collectAsState()
    val activeLoans by viewModel.activeLoans.collectAsState()
    val activeInvestments by viewModel.activeInvestments.collectAsState()
    val creditLimits by viewModel.creditLimits.collectAsState()
    val creditFacilities by viewModel.creditFacilities.collectAsState()
    // 2.7：首页概览的数字全部来自规划 ViewModel 的推导结果，避免在资产页重复订阅一遍账单与贷款。
    val homeMetrics by planningViewModel.homeMetrics.collectAsStateWithLifecycle()
    var selectedBank by rememberSaveable { mutableStateOf<String?>(null) }

    // 外币账户被自动移除、变更被拒绝等情况都用 Snackbar 提示一次，不打断操作
    LaunchedEffect(notice) {
        notice?.let {
            snackbarHostState.showSnackbar(it)
            viewModel.clearNotice()
        }
    }
    val currentBank = banks.firstOrNull { it.bankName == selectedBank }
    BackHandler(enabled = selectedBank != null) { selectedBank = null }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = { Text(selectedBank ?: "资产") },
                navigationIcon = {
                    if (selectedBank != null) IconButton(onClick = { selectedBank = null }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回银行列表")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background)
            )
        }
    ) { padding ->
        LazyColumn(
            Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(start = 18.dp, end = 18.dp, top = 8.dp, bottom = 104.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            if (selectedBank == null) {
                // 2.7：概览卡放在最上面——用户打开资产页最先想知道的是「这周要还什么」，
                // 其次才是各银行的分项明细。
                if (!homeMetrics.isEmpty) {
                    item(key = "home-overview") {
                        xyz.mlxkj.cradwallet.ui.planning.HomeOverviewCard(
                            metrics = homeMetrics,
                            onNavigate = onNavigate,
                            onOpenTodoCenter = onNavigateToTodo,
                            onOpenCalendar = onNavigateToCalendar
                        )
                    }
                }
                item(key = "fx-repayment-entry") {
                    Surface(
                        onClick = onNavigateToFxRepayment,
                        shape = RoundedCornerShape(18.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(Modifier.padding(15.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Icon(Icons.Filled.CurrencyExchange, null, tint = MaterialTheme.colorScheme.onSecondaryContainer)
                            Column(Modifier.weight(1f)) {
                                Text("外币还款助手", fontWeight = FontWeight.SemiBold)
                                Text("查看待还外币、预计人民币购汇成本与还款时机", style = MaterialTheme.typography.bodySmall)
                            }
                            Icon(Icons.Filled.ChevronRight, null)
                        }
                    }
                }
                item {
                    // 页首只走全部头寸：贷款与投资的本金也在里面（迁移给未结清的
                    // 贷款/投资建了头寸）。再把 `loanTotals` / `investmentTotals`
                    // 并进来，就是同一笔钱数两遍。
                    //
                    // 注意这里是**全局按币种重算**，不是把各银行的 `totals` 摊平——
                    // 摊平会让同一币种按银行各占一块（真实库 8 家银行 → 5 个
                    // 「人民币」区块），用户看到的就是「资产概览多了好多人民币账户」。
                    PortfolioHero(
                        calculateTotals(banks.flatMap { it.rows }.map { it.position }),
                        banks.sumOf { it.pending }
                    )
                }
                // 2.1：各银行授信与总授信 / 可用授信的可视化。
                // 没配置过任何授信额度时整块不出现——空卡片只会占地方；
                // 未配置的银行在各自的银行卡片里已经有「配置银行授信额度」入口。
                if (creditFacilities.isNotEmpty()) {
                    item {
                        CreditFacilityOverview(facilities = creditFacilities)
                    }
                }
                // 2.0BA：贷款（大负债）+ 投资（外部资产）按币种独立汇总，
                // 直接复用 CurrencyTotal 模型，按币种不折算展示。
                item {
                    Text("银行综合账户", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(top = 8.dp, bottom = 2.dp))
                }
                val bankNames = (banks.map { it.bankName } + activeLoans.map { it.bankName } +
                    activeInvestments.map { it.bankName }).filter { it.isNotBlank() }.distinct().sorted()
                if (bankNames.isEmpty()) item { EmptyAssets() }
                items(bankNames, key = { "bank:$it" }) { bankName ->
                    val bank = banks.firstOrNull { it.bankName == bankName }
                    val logo = bankMap[bankName]
                    val bankLoans = activeLoans.filter { it.bankName == bankName }
                    val bankInvestments = activeInvestments.filter { it.bankName == bankName }
                    // 同上：这家银行的贷款与投资本金已经在它账户的头寸里，
                    // 不能再按 `loans` / `investments` 表加一遍。
                    val totals = bank?.totals.orEmpty()
                    Card(
                        onClick = { selectedBank = bankName },
                        modifier = Modifier
                            .fillMaxWidth()
                            // 银行卡片本身没有文字（名字藏在横向 Logo 图片里），读屏会读成空节点，
                            // 这里补一个明确的可访问名称，顺带让「点银行展开明细」可被自动化测试定位。
                            .semantics { contentDescription = "查看$bankName 的明细" },
                        shape = RoundedCornerShape(22.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
                    ) {
                        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(13.dp)) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                BankLogoLockup(logo, Modifier.weight(1f, fill = false))
                                Spacer(Modifier.weight(1f))
                                Icon(Icons.Filled.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            if (logo == null) Text(bankName, style = MaterialTheme.typography.titleMedium)
                            totals.forEach { total -> BankTotalRow(total) }
                            creditLimits.filter { it.bankName == bankName }.forEach { limit ->
                                CreditFacilitySummary(limit, bank?.rows.orEmpty(), viewModel.exchangeRates)
                            }
                            // 「待配置」是这里唯一需要提醒的状态；跳转标签（贷款 / 投资 / 卡包）
                            // 与「N 张卡 · N 个卡片账户」计数已移除，避免同一屏重复提供导航入口。
                            if ((bank?.pending ?: 0) > 0) {
                                Text("${bank!!.pending} 项待配置", color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                }
            } else {
                val bankLoans = activeLoans.filter { it.bankName == selectedBank }
                val bankInvestments = activeInvestments.filter { it.bankName == selectedBank }
                item {
                    BankLogoLockup(bankMap[selectedBank], Modifier.fillMaxWidth())
                }
                currentBank?.totals?.forEach { total -> item(key = "total:${total.currency}") { CurrencySummaryCard(total) } }
                item {
                    Text("卡片", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(top = 8.dp))
                }
                // 只画**卡片类**账户。贷款与投资账户也带头寸、也要参与上面的
                // totals 合计，但它们由下面的「贷款」「投资」区块负责渲染——
                // 在这里再画一遍就是同一笔钱显示两遍（6.0.0-6 用户截图：招商的
                // 投资 7705.74 在「卡片」和「投资」各出现一次）。
                val cardGroups = currentBank?.cardGroups.orEmpty()
                if (cardGroups.isEmpty()) item { Text("此银行暂无卡片账户") }
                items(cardGroups, key = { "group:${it.accountId}" }) { group ->
                    ReadOnlyCardAccount(group, viewModel.exchangeRates) {
                        when {
                            // 多张卡共用一个账户时，这一块代表的是**整个账户**（标题就是
                            // 账户名、副标题写着「N 张卡共用此账户」），点它当然该看账户。
                            // 以前一律跳「代表卡」的详情，用户看到的是「点开招商银行个人
                            // 消费账户，弹出来的却是运通工程师卡」（6.0.0-8 实测）。
                            group.shared -> onOpenAccount(group.accountId)
                            // 账户名下已经没有卡（卡全注销 / 卡被删）时没有卡片详情可跳。
                            group.ownerCardId > 0L -> onCardClick(group.ownerCardId)
                        }
                    }
                }
                if (bankLoans.isNotEmpty()) {
                    item { Text("贷款", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold) }
                    items(bankLoans, key = { "loan:${it.id}" }) { loan ->
                        ReadOnlyExternalAccount("${loan.purpose.ifBlank { "贷款" }}", loan.currency,
                            loan.principal, loan.notes, liability = true, onNavigateToLoan)
                    }
                }
                if (bankInvestments.isNotEmpty()) {
                    item { Text("投资", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold) }
                    items(bankInvestments, key = { "investment:${it.id}" }) { investment ->
                        ReadOnlyExternalAccount("投资", investment.currency, investment.principal,
                            investment.notes, liability = false, onNavigateToInvestment)
                    }
                }
            }
        }
    }
}

@Composable
private fun ReadOnlyCardAccount(
    group: AssetGroup,
    exchangeRates: ExchangeRateRepository,
    onClick: () -> Unit
) {
    Card(onClick = onClick, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    // 多张卡共用一个账户（统一账户 / 套卡）时标题用**账户名**：
                    // 这一块代表整个账户、点开看到的也是账户下的卡片列表，用
                    // 「碰巧排第一」那张卡的名字会误导（6.0.0-6 用户反馈）。
                    Text(
                        if (group.shared) group.accountName.ifBlank { group.bankName }
                        else group.cardName.ifBlank { "卡片" },
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        if (group.shared) "${group.cardIds.size} 张卡共用此账户"
                        else "尾号 ${group.tailNumber}",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Icon(Icons.Filled.ChevronRight, "前往卡片详情")
            }
            group.rows.forEach { row ->
                val credit = row.position.positionType == AccountPosition.TYPE_DEBT
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(row.currencyLabel)
                        Text(if (row.account.confirmed && row.account.amount != null)
                            moneyText(row.account.currency, row.account.amount, liability = credit) else "待配置")
                    }
                    // 2.0BC：折算金额与汇率走势在资产页的银行详情同样可查
                    ForeignConversionNote(
                        row.account.amount, row.account.currency, row.baseCurrency,
                        exchangeRates, isDebt = credit
                    )
                }
            }
        }
    }
}

@Composable
private fun ReadOnlyExternalAccount(
    title: String,
    currency: String,
    amount: Double,
    notes: String,
    /** 贷款是负债（金额以负数展示）；投资是资产（保持正数）。 */
    liability: Boolean,
    onClick: () -> Unit
) {
    Card(onClick = onClick, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp)) {
        Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, fontWeight = FontWeight.SemiBold)
                Text("${moneyText(currency, amount, liability)} · ${CurrencyCatalog.label(currency)}")
                if (notes.isNotBlank()) Text(notes, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            }
            Icon(Icons.Filled.ChevronRight, "前往对应页面")
        }
    }
}

@Composable
private fun CreditFacilitySummary(
    limit: xyz.mlxkj.cradwallet.data.entity.BankCreditLimit,
    rows: List<AssetRow>,
    exchangeRates: xyz.mlxkj.cradwallet.data.currency.ExchangeRateRepository
) {
    var used by remember(limit, rows) { mutableStateOf<java.math.BigDecimal?>(null) }
    var complete by remember(limit, rows) { mutableStateOf(true) }
    LaunchedEffect(limit, rows) {
        var sum = java.math.BigDecimal.ZERO
        var allRates = true
        rows.filter {
            it.position.positionType == AccountPosition.TYPE_DEBT &&
                it.position.confirmed && it.position.amount != null
        }
            .forEach { row ->
                when (val converted = exchangeRates.convertToBase(
                    row.account.amount, row.account.currency, limit.currency
                )) {
                    is xyz.mlxkj.cradwallet.data.currency.ConversionResult.Success -> sum += converted.amount
                    else -> allRates = false
                }
            }
        used = sum
        complete = allRates
    }
    val info = CurrencyCatalog.find(limit.currency)
    val label = info?.chineseName ?: limit.currency
    val symbol = info?.symbol.orEmpty()
    val usedValue = used
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text("${label}授信  $symbol${amountText(limit.amount)}", fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.primary)
        Text(
            if (usedValue == null) "正在按今日汇率计算…"
            else if (!complete) "部分外币缺少今日汇率，暂无法完整计算可用额度"
            else {
                val decimals = CurrencyCatalog.decimalsOf(limit.currency)
                val shownUsed = usedValue.setScale(decimals, java.math.RoundingMode.HALF_UP).toPlainString()
                val available = (java.math.BigDecimal.valueOf(limit.amount) - usedValue)
                    .max(java.math.BigDecimal.ZERO).setScale(decimals, java.math.RoundingMode.HALF_UP).toPlainString()
                "已用 $symbol$shownUsed · 可用 $symbol$available"
            },
            style = MaterialTheme.typography.bodySmall,
            color = if (complete) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error
        )
    }
}

@Composable
fun CreditLimitDialog(
    bank: xyz.mlxkj.cradwallet.data.entity.Bank,
    existing: List<xyz.mlxkj.cradwallet.data.entity.BankCreditLimit>,
    error: String?,
    onDismiss: () -> Unit,
    onSave: (String, String) -> Unit
) {
    var currency by rememberSaveable(bank.code) { mutableStateOf(existing.firstOrNull()?.currency ?: "CNY") }
    var value by rememberSaveable(bank.code, currency) { mutableStateOf(existing.firstOrNull { it.currency == currency }?.amount?.let(::amountText) ?: "") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("${bank.displayName}授信额度") },
        text = { Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            // 币种复用全局那个选择器（带中文名、可搜索）：早先这里是一个裸输入框，
            // 用户只能靠记忆敲三位代码，同一件事在别的页面却有下拉可选。
            CurrencyPickerField(
                value = currency,
                onValueChange = { currency = it },
                label = "币种",
                placeholder = "CNY"
            )
            OutlinedTextField(value, { value = it.filter { ch -> ch.isDigit() || ch == '.' } }, label = { Text("银行授信额度") }, singleLine = true)
            Text("同一银行、同一币种的信用卡共享此额度；已用额度取实际信用卡欠款合计。填 0 可移除配置。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        } },
        confirmButton = { TextButton(onClick = { onSave(currency, value) }) { Text("保存") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}

/** 一张卡（或一个套卡组）在资产页上的展示单元：卡头 + 全部币种子账户 + 套卡入口。 */
@Composable
private fun AssetGroupCard(
    group: AssetGroup,
    bankName: String,
    onCardClick: (Long) -> Unit,
    onEdit: (AccountPosition) -> Unit,
    onRemove: (AccountPosition) -> Unit,
    onAddCurrency: () -> Unit,
    viewModel: AssetViewModel
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
    ) {
        Row(
            Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f).padding(horizontal = 4.dp)) {
                // 多张卡共用一个账户时用**账户名**当标题（与详情页的卡片块同一口径），
                // 副标题也不再叫「套卡共享」——统一账户与套卡是两回事，
                // 而且「套卡」这个词对用户毫无意义（6.0.0-7）。
                Text(
                    if (group.shared) group.accountName.ifBlank { group.bankName }
                    else group.cardName.ifBlank { "卡片" },
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    buildString {
                        append(if (group.shared) "${group.cardIds.size} 张卡共用此账户 · " else "尾号 ${group.tailNumber} · ")
                        append("${CurrencyCatalog.label(group.baseCurrency)}")
                        if (group.foreignRows.isNotEmpty()) append(" · 另有 ${group.foreignRows.size} 个外币账户")
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (group.linked) IconButton(onClick = { onCardClick(group.ownerCardId) }) {
                Icon(Icons.Filled.ChevronRight, "查看卡片")
            }
        }
        group.rows.forEach { row ->
            AssetAccountContent(
                row = row,
                exchangeRates = viewModel.exchangeRates,
                onEdit = { onEdit(row.account) },
                onRemove = { onRemove(row.account) }
            )
        }
        OutlinedButton(
            onClick = onAddCurrency,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp)
        ) {
            Icon(Icons.Filled.Add, null, Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text("添加外币账户")
        }
        Spacer(Modifier.height(12.dp))
    }
}

@Composable
private fun PortfolioHero(totals: List<CurrencyTotal>, pending: Int) {
    Card(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(26.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
    ) {
        Column(Modifier.padding(22.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.primary) {
                    Icon(Icons.Filled.AccountBalanceWallet, null, Modifier.padding(10.dp), tint = MaterialTheme.colorScheme.onPrimary)
                }
                Spacer(Modifier.width(12.dp))
                Column {
                    Text("资产概览", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    Text("按币种独立统计，外币不折算", color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.7f))
                }
            }
            if (totals.isEmpty()) Text("确认卡片余额或欠款后，将在这里生成汇总。")
            totals.forEach { total ->
                val gross = total.deposits.abs() + total.debts.abs()
                val assetShare = if (gross.signum() == 0) 0f
                    else total.deposits.abs().divide(gross, 4, java.math.RoundingMode.HALF_UP).toFloat()
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.Bottom) {
                        Column {
                            Text(total.label, style = MaterialTheme.typography.labelLarge)
                            Text("净资产", color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.7f))
                        }
                        Text(total.money(total.net), style = MaterialTheme.typography.headlineMedium,
                            fontWeight = FontWeight.Bold)
                    }
                    LinearProgressIndicator(
                        progress = { assetShare },
                        modifier = Modifier.fillMaxWidth().height(9.dp),
                        color = MaterialTheme.colorScheme.primary,
                        trackColor = MaterialTheme.colorScheme.error.copy(alpha = 0.72f)
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("资产 ${total.money(total.deposits)}", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary)
                        Text("负债 ${total.liabilityMoney(total.debts)}", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error)
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.12f))
            }
            if (pending > 0) Text("$pending 项待配置，暂未计入汇总", color = MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
private fun BankTotalRow(total: CurrencyTotal) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(total.label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Metric(Icons.Filled.Savings, "余额", total.money(total.deposits), MaterialTheme.colorScheme.primary)
            Metric(Icons.Filled.CreditCard, "欠款", total.liabilityMoney(total.debts), MaterialTheme.colorScheme.error)
            Metric(Icons.Filled.AccountBalanceWallet, "净资产", total.money(total.net), MaterialTheme.colorScheme.tertiary)
        }
    }
}

@Composable
private fun RowScope.Metric(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, value: String, color: Color) {
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, Modifier.size(15.dp), tint = color)
            Spacer(Modifier.width(4.dp))
            Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text(value, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun CurrencySummaryCard(total: CurrencyTotal) {
    Card(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
    ) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            BankTotalRow(total)
        }
    }
}

@Composable
private fun EmptyAssets() {
    Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(22.dp)) {
        Column(Modifier.fillMaxWidth().padding(28.dp), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(Icons.Filled.AccountBalanceWallet, null, Modifier.size(44.dp), tint = MaterialTheme.colorScheme.primary)
            Text("暂无资产账户", style = MaterialTheme.typography.titleMedium)
            Text("先在卡包添加卡片，再设置余额或欠款。", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

private fun CurrencyTotal.money(value: java.math.BigDecimal): String =
    moneyText(currency, value.stripTrailingZeros())

/**
 * 负债金额在界面上以负数出现（[CurrencyTotal.debts] 为正表示欠款）。
 *
 * 与账户行、净资产采用同一口径：`净资产 = 资产 + 负债（负）`。
 * 只影响展示，不改写任何已保存金额。
 */
private fun CurrencyTotal.liabilityMoney(value: java.math.BigDecimal): String = money(value.negate())

/** 贷款 / 投资行：负债取 debts 并按负数展示，资产取 deposits。 */
private fun CurrencyTotal.signedAmount(liability: Boolean): String =
    if (liability) liabilityMoney(debts) else money(deposits)
