package xyz.mlxkj.cradwallet.ui.asset

import xyz.mlxkj.cradwallet.data.amount.Amount
import androidx.compose.foundation.background
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import xyz.mlxkj.cradwallet.data.currency.ConversionResult
import xyz.mlxkj.cradwallet.data.currency.CurrencyCatalog
import xyz.mlxkj.cradwallet.data.currency.CurrencyInfo
import xyz.mlxkj.cradwallet.data.currency.ExchangeRateRepository
import xyz.mlxkj.cradwallet.data.currency.RateQuote
import xyz.mlxkj.cradwallet.data.currency.RateWindow
import xyz.mlxkj.cradwallet.data.entity.AccountPosition
import xyz.mlxkj.cradwallet.data.entity.FinancialAccount
import xyz.mlxkj.cradwallet.data.entity.Card
import xyz.mlxkj.cradwallet.data.entity.CardFace
import xyz.mlxkj.cradwallet.data.repository.BalanceChange
import xyz.mlxkj.cradwallet.data.repository.changedBalance
import java.math.BigDecimal
import java.time.LocalDate

fun amountText(amount: Double?): String = amount?.let {
    if (it.isFinite()) BigDecimal.valueOf(it).stripTrailingZeros().toPlainString() else "异常金额，请重新设置"
} ?: "待配置"

/**
 * 负债类金额在界面上的展示数值。
 *
 * 欠款原值为正 → 显示为负；原值为负（信用卡溢缴款）→ 显示为正。
 * 于是「净资产 = 资产 + 负债（负）」在界面上自洽，见 [AssetScreen] 的汇总行。
 *
 * **只影响展示**：不写入、不改写任何已保存金额，数据库中的 `asset_accounts.amount`
 * 始终是用户输入的原值（信用卡欠款仍存正数），升级与迁移都不受影响。
 * 待配置（null）与异常金额（NaN / Infinity）不加符号。
 */
fun signedAmountText(amount: Double?, liability: Boolean): String {
    if (amount == null || !amount.isFinite()) return amountText(amount)
    val value = if (liability) -amount else amount
    if (value == 0.0) return "0" // 避免出现「-0」
    return amountText(value)
}

/** BigDecimal 金额 + 币种符号，负号在货币符号之前（`-￥1,146.83`）；保留原有的 scale。 */
fun moneyText(currency: String, value: BigDecimal): String {
    val symbol = CurrencyCatalog.find(currency)?.symbol.orEmpty()
    val digits = value.abs().toPlainString()
    return if (value.signum() < 0) "-$symbol$digits" else "$symbol$digits"
}

/** 币种符号 + 金额；[liability] 为 true 时按负债展示（欠款带负号）。 */
fun moneyText(currency: String, amount: Double?, liability: Boolean = false): String {
    if (amount == null || !amount.isFinite()) return amountText(amount)
    val value = if (liability) -amount else amount
    return moneyText(currency, BigDecimal.valueOf(value).stripTrailingZeros())
}

fun cardLabel(card: Card, face: CardFace?): String {
    val name = face?.cardName?.takeIf { it.isNotBlank() } ?: card.institution
    val tail = face?.tailNumber?.takeIf { it.isNotBlank() } ?: ""
    val org = face?.cardOrganization?.displayName ?: ""
    return buildString {
        append(name)
        if (tail.isNotBlank()) append(" 尾号").append(tail)
        if (org.isNotBlank()) append(" · ").append(org)
    }
}

/** 「感叹号」提示徽标：一眼能看出这里有说明可看，点开才是详情。 */
@Composable
fun InfoBadge(
    contentDescription: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Box(
        modifier = modifier
            .size(20.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.primaryContainer)
            .clickable(onClick = onClick)
            .semantics { this.contentDescription = contentDescription },
        contentAlignment = Alignment.Center
    ) {
        Text(
            "!",
            color = MaterialTheme.colorScheme.onPrimaryContainer,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Bold
        )
    }
}

/** 币种标签，如 `CNY 人民币`。 */
@Composable
fun CurrencyTag(currency: String) {
    Text(CurrencyCatalog.label(currency), style = MaterialTheme.typography.labelLarge)
}

/**
 * 「≈ 折算金额 · 1 BASE = RATE（日期）」这一行的完整文案。
 *
 * 抽成纯函数便于单测。折算只展示、不写入；欠款按负债口径带负号，与账户行、汇总行一致。
 * [converted] 由调用方按本位币小数位 setScale 好，这里不再调整精度。
 */
fun conversionNoteText(
    baseCurrency: String,
    converted: BigDecimal,
    isDebt: Boolean,
    quote: RateQuote
): String {
    val shown = if (isDebt) converted.negate() else converted
    return "≈ ${moneyText(baseCurrency, shown)} ${CurrencyCatalog.label(baseCurrency)}" +
        " · 1 ${quote.base} = ${quote.rate}（${quote.asOf}）"
}

/**
 * 外币 → 本位币的折算说明（只展示，不改写任何金额）。
 *
 * 文案刻意压到一行：金额、汇率、日期各留一个必需信息，货币对与来源由币种标签和
 * 「汇率 API 设置」页承担，不在这里重复。金额待配置时整块不显示。
 */
@Composable
fun ForeignConversionNote(
    amount: Double?,
    currency: String,
    baseCurrency: String,
    exchangeRates: ExchangeRateRepository,
    isDebt: Boolean = false
) {
    if (CurrencyCatalog.normalize(currency) == CurrencyCatalog.normalize(baseCurrency)) return
    if (amount == null || !amount.isFinite()) return
    var result by remember(amount, currency, baseCurrency) { mutableStateOf<ConversionResult?>(null) }
    var history by remember(currency, baseCurrency) { mutableStateOf<List<RateQuote>>(emptyList()) }
    LaunchedEffect(amount, currency, baseCurrency) {
        result = exchangeRates.convertToBase(amount, currency, baseCurrency, LocalDate.now())
        history = exchangeRates.windowStats(currency, baseCurrency, RateWindow.LAST_30_DAYS).samples
    }
    val text = when (val r = result) {
        // 还没取到就先不占位，避免每次进页面闪一行字
        null -> return
        is ConversionResult.Success ->
            conversionNoteText(
                baseCurrency,
                r.amount.setScale(CurrencyCatalog.decimalsOf(baseCurrency), java.math.RoundingMode.HALF_UP),
                isDebt,
                r.quote
            )
        is ConversionResult.MissingRate -> "暂未取得汇率，按原币种独立统计。"
        is ConversionResult.InvalidAmount -> return
    }
    Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
        Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (history.size >= 2) {
            val today = (result as? ConversionResult.Success)?.quote
            val last7 = history.takeLast(7)
            val todayRate = today?.takeIf { it.asOf == LocalDate.now() }?.rate
            val is7DayBest = isDebt && todayRate != null && last7.minOfOrNull { it.rate }
                ?.let { kotlin.math.abs(todayRate - it) < 0.0000001 } == true
            val is30DayBest = isDebt && todayRate != null && history.minOfOrNull { it.rate }
                ?.let { kotlin.math.abs(todayRate - it) < 0.0000001 } == true
            if (is30DayBest || is7DayBest) {
                Surface(
                    color = if (is30DayBest) MaterialTheme.colorScheme.errorContainer
                    else MaterialTheme.colorScheme.tertiaryContainer,
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Text(
                        if (is30DayBest) "★ 今日为近 30 日最低汇率，适合关注还款"
                        else "★ 今日为近 7 日最低汇率，适合关注还款",
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 9.dp),
                        fontWeight = FontWeight.Bold,
                        color = if (is30DayBest) MaterialTheme.colorScheme.onErrorContainer
                        else MaterialTheme.colorScheme.onTertiaryContainer
                    )
                }
            }
            RateSparkline(history)
        }
    }
}

@Composable
private fun RateSparkline(samples: List<RateQuote>) {
    var days by rememberSaveable { mutableIntStateOf(7) }
    val visible = if (days == 7) samples.takeLast(7) else samples
    val lineColor = MaterialTheme.colorScheme.primary
    val min = visible.minOf { it.rate }
    val max = visible.maxOf { it.rate }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("汇率走势", style = MaterialTheme.typography.labelMedium)
            Spacer(Modifier.weight(1f))
            FilterChip(selected = days == 7, onClick = { days = 7 }, label = { Text("7天") })
            Spacer(Modifier.width(6.dp))
            FilterChip(selected = days == 30, onClick = { days = 30 }, label = { Text("30天") })
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("近 $days 日", style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("最低 ${"%.4f".format(min)} · 最高 ${"%.4f".format(max)}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Canvas(Modifier.fillMaxWidth().height(56.dp)) {
            val range = (max - min).takeIf { it > 0.0 } ?: 1.0
            val step = size.width / (visible.size - 1)
            val path = Path()
            visible.forEachIndexed { index, quote ->
                val x = index * step
                val y = size.height - ((quote.rate - min) / range * size.height * 0.82 + size.height * 0.09).toFloat()
                if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            drawPath(path, lineColor, style = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round))
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(visible.first().asOf.toString(), style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(visible.last().asOf.toString(), style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/**
 * 单个币种子账户：币种 + 金额一行，操作按钮同行右侧，说明文字按需追加。
 *
 * 资产页与卡片详情页共用同一段 UI，保证两处口径完全一致。
 */
@Composable
fun AssetAccountContent(
    row: AssetRow,
    exchangeRates: ExchangeRateRepository,
    onEdit: () -> Unit,
    onRemove: (() -> Unit)? = null,
    /**
     * 是否展示「≈ 折算金额 + 汇率走势」。
     *
     * 2.0BC 起折算信息统一收拢到资产页（银行列表与银行详情两处都有），
     * 卡片详情页的资产区只保留金额本身，传 false。
     */
    showConversion: Boolean = true,
    /**
     * 只读：金额**改不了**，因为它已经被别处接管（统一账户的成员卡）。
     *
     * 统一账户启用后卡上的欠款由账户统一记账。这时再留一个「修改欠款」按钮，
     * 用户改完会发现账户页的数字纹丝不动——等于给了一个假入口，而且两个数字
     * 从此再也对不上。所以这里是「不显示」而不是「显示了再报错」。
     */
    readOnly: Boolean = false
) {
    val account = row.account
    val credit = account.positionType == AccountPosition.TYPE_DEBT
    val unknown = !CurrencyCatalog.contains(account.currency) && CurrencyCatalog.isCodeShaped(account.currency)
    Column(
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 10.dp, bottom = 2.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            CurrencyTag(account.currency)
            Spacer(Modifier.width(8.dp))
            Text(
                if (credit) "欠款" else "余额",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.weight(1f))
            if (!account.confirmed) {
                Text("待确认", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.error)
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(moneyText(account.currency, account.amount, liability = credit), style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f))
            if (readOnly) {
                // 金额已被统一账户接管：这里只负责显示。
                Text(
                    "由统一账户记账",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                Button(onClick = onEdit) { Text(if (credit) "修改欠款" else "修改余额") }
                if (row.removable && onRemove != null) {
                    IconButton(onClick = onRemove, modifier = Modifier.size(44.dp)) {
                        Icon(
                            Icons.Filled.DeleteOutline,
                            contentDescription = "移除 ${CurrencyCatalog.label(account.currency)} 账户",
                            modifier = Modifier.size(20.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
        if (!account.confirmed) Text("待确认 · 未计入汇总", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        if (unknown) Text("未收录的币种代码，按原样保存与统计。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (!row.linked) Text("卡片已删除，资产仍保留。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (row.cardChanged) Text("卡片资料已变更，此资产仍按原银行、类型和币种管理。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (showConversion) {
            ForeignConversionNote(account.amount, account.currency, row.baseCurrency, exchangeRates, isDebt = credit)
        }
        Spacer(Modifier.height(2.dp))
    }
}

/**
 * 卡片详情页的资产区。
 *
 * **统一账户成员卡只剩一行归属入口**（见下面 `readOnly` 分支）：欠款/存款只能在
 * 账户详情页配置，卡上不再显示任何卡级金额——这一块以前会长出「人民币欠款 / 待配置 /
 * 未计入汇总」三行，那是「卡也持有一份钱」的旧模型留下的，6.0.0 删掉了。
 * 套卡共享入口也一并删除：套卡现在就是一个账户，没有可并的账。
 *
 * @param managedAccountName 非空表示这张卡属于某个**统一账户**：欠款已经交给账户
 *   统一记账，卡上的金额改为**只读**，并且给一个去账户页的入口。
 *
 *   为什么整块只读而不是「允许改、两边同步」：统一账户的本意就是「一个结算主体、
 *   一处记账」。卡级欠款行在开启时已经墓碑化，卡上的数字与账户里的数字不再是同一份
 *   数据；再留编辑入口，改完也只会落到一张看得见的卡身上、账户的欠款一动不动。
 *
 * @param onOpenCreditLimit 前往**银行授信额度管理**。授信是银行给的、跨卡共享的
 *   额度，真正的管理入口在「我的 → 基础资料与服务」；这里放一个直达按钮是因为
 *   用户最常从某张信用卡想起这件事，但**不在这里编辑**——同一家银行同币种的额度
 *   被所有卡共享，在单张卡下面改容易误导成「只改了这一张」。
 */
@Composable
fun CardAssetSection(
    cardId: Long,
    viewModel: AssetViewModel = hiltViewModel(),
    managedAccountName: String? = null,
    onOpenManagedAccount: () -> Unit = {},
    onOpenCreditLimit: () -> Unit = {}
) {
    val rows by viewModel.rows.collectAsState()
    val groups by viewModel.groups.collectAsState()
    val saving by viewModel.saving.collectAsState()
    val error by viewModel.error.collectAsState()
    val bankMap by viewModel.bankMap.collectAsState()
    val creditLimits by viewModel.creditLimits.collectAsState()
    var editing by remember { mutableStateOf<AccountPosition?>(null) }
    var removing by remember { mutableStateOf<AccountPosition?>(null) }
    var addingCurrency by remember { mutableStateOf(false) }
    val group = groups.firstOrNull { cardId in it.cardIds }
    val mine = rows.filter { cardId in it.cardIds }.sortedWith(compareBy({ !it.primaryCurrency }, { it.account.currency }))
    val readOnly = managedAccountName != null
    if (readOnly) {
        // 这张卡的账务归账户：把「在这里能看到什么、要改去哪儿」说清楚。
        // 按钮必须**显式**（「去账户页修改」，而不是不起眼的「查看 ›」）——
        // 6.0.0-7 用户反馈「欠款交给了银行，而且银行是没有任何修改方式的」，
        // 就是没认出那个灰色小链接。
        Surface(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp).fillMaxWidth(),
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.secondaryContainer
        ) {
            Row(
                Modifier.padding(start = 14.dp, end = 8.dp, top = 10.dp, bottom = 10.dp)
                    .fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "账务归属：$managedAccountName",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSecondaryContainer
                    )
                    Text(
                        "欠款与存款记在账户上，在账户页修改",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer
                    )
                }
                Button(onClick = onOpenManagedAccount) { Text("去账户页修改") }
            }
        }
    }
    if (readOnly) {
        // 成员卡到此为止：**只显示归属**。下面的卡级金额行、授信按钮、添加外币
        // 通通不渲染——那些数字属于账户，在卡上再显示一遍就是 prompt 明令禁止的
        // 「卡级账务又长出来一份」。要改金额请点上面的「查看 ›」去账户页。
        return
    }
    if (group == null || mine.isEmpty()) {
        Text("正在读取资产…", modifier = Modifier.padding(16.dp))
    } else {
        val bank = bankMap[group.bankName]
        if (group.kind == FinancialAccount.TYPE_CREDIT && bank != null) {
            val facility = creditLimits.firstOrNull { it.bankCode == bank.code }
            OutlinedButton(onClick = onOpenCreditLimit, modifier = Modifier.padding(horizontal = 16.dp)) {
                Text(
                    if (facility == null) "配置银行授信额度"
                    else "银行授信 · ${facility.currency} ${amountText(facility.amount)}"
                )
            }
        }
        mine.forEach { row ->
            AssetAccountContent(
                row = row,
                exchangeRates = viewModel.exchangeRates,
                onEdit = { viewModel.error.value = null; editing = row.account },
                onRemove = {
                    viewModel.error.value = null
                    removing = row.account
                },
                // 2.0BC：折算金额与汇率走势统一收拢到资产页，卡片详情只保留金额本身
                showConversion = false,
                readOnly = readOnly
            )
        }
        // 统一账户成员卡不再需要「添加外币账户」：新增币种记下来也无处可用——
        // 账单、还款与欠款都以账户为主体，卡上的外币行不参与任何计算。
        if (!readOnly) OutlinedButton(
            onClick = { viewModel.error.value = null; addingCurrency = true },
            modifier = Modifier.padding(horizontal = 16.dp)
        ) {
            Icon(Icons.Filled.Add, null, Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text("添加外币账户")
        }
    }
    editing?.let { account ->
        AssetBalanceDialog(account, saving, error, { editing = null }) { input, mode ->
            viewModel.save(account, input, mode) { editing = null }
        }
    }
    removing?.let { account ->
        AlertDialog(
            onDismissRequest = { if (!saving) removing = null },
            title = { Text("移除 ${CurrencyCatalog.label(account.currency)} 账户？") },
            text = { Text("只会删除这一条外币记录，本位币账户与其它的币种不受影响。移除后可以重新添加。") },
            confirmButton = {
                TextButton(enabled = !saving, onClick = {
                    viewModel.removeCurrency(account, group?.baseCurrency ?: account.currency) { removing = null }
                }) { Text("移除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(enabled = !saving, onClick = { removing = null }) { Text("取消") } }
        )
    }
    if (addingCurrency && group != null) {
        AddCurrencyDialog(
            baseCurrency = group.baseCurrency,
            existing = mine.map { it.account.currency },
            saving = saving,
            error = error,
            onDismiss = { if (!saving) { addingCurrency = false; viewModel.error.value = null } }
        ) { code ->
            viewModel.addCurrency(cardId, code) { addingCurrency = false }
        }
    }
}

/**
 * 套卡共享管理。
 *
 * 页面里只保留一行紧凑状态 + 一个「感叹号」入口：关联了哪几张卡、共享规则、
 * 解除后的还原行为全部收进弹窗，避免把长文案平铺在资产卡里。
 */
@Composable
fun AddCurrencyDialog(
    baseCurrency: String,
    existing: List<String>,
    saving: Boolean,
    error: String?,
    onDismiss: () -> Unit,
    onPick: (String) -> Unit
) {
    var query by rememberSaveable { mutableStateOf("") }
    var custom by rememberSaveable { mutableStateOf("") }
    val taken = existing.map { CurrencyCatalog.normalize(it) }.toSet()
    val filtered = CurrencyCatalog.MAJOR.filter { info ->
        val q = query.trim()
        q.isEmpty() || info.code.contains(q.uppercase()) || info.chineseName.contains(q)
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("添加外币账户") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("再记一笔外币账户，与本位币 ${CurrencyCatalog.label(baseCurrency)} 各自独立、互不折算。")
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text("搜索币种") },
                    singleLine = true,
                    enabled = !saving,
                    modifier = Modifier.fillMaxWidth()
                )
                LazyColumn(Modifier.heightIn(max = 260.dp)) {
                    items(filtered, key = { it.code }) { info ->
                        CurrencyOption(info, taken.contains(info.code), saving, onPick)
                    }
                }
                HorizontalDivider()
                Text("目录里没有？直接输入 ISO 4217 代码", style = MaterialTheme.typography.bodySmall)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = custom,
                        onValueChange = { custom = it.uppercase().take(3) },
                        label = { Text("币种代码") },
                        placeholder = { Text("如 USD") },
                        singleLine = true,
                        enabled = !saving,
                        modifier = Modifier.weight(1f)
                    )
                    Button(
                        enabled = !saving && CurrencyCatalog.isCodeShaped(custom) && custom !in taken,
                        onClick = { onPick(custom) }
                    ) { Text("添加") }
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = { TextButton(enabled = !saving, onClick = onDismiss) { Text("取消") } }
    )
}

@Composable
private fun CurrencyOption(info: CurrencyInfo, taken: Boolean, saving: Boolean, onPick: (String) -> Unit) {
    ListItem(
        headlineContent = { Text(CurrencyCatalog.pickerLabel(info)) },
        supportingContent = { if (taken) Text("已添加", color = MaterialTheme.colorScheme.onSurfaceVariant) },
        trailingContent = { Text(info.symbol, color = MaterialTheme.colorScheme.onSurfaceVariant) },
        modifier = Modifier.clickable(enabled = !saving && !taken) { onPick(info.code) }
    )
}

@Composable
fun AssetBalanceDialog(
    account: AccountPosition,
    saving: Boolean,
    error: String?,
    onDismiss: () -> Unit,
    onSave: (String, BalanceChange) -> Unit
) {
    var mode by rememberSaveable(account.accountId, account.positionType, account.currency) { mutableStateOf(BalanceChange.SET) }
    var input by rememberSaveable(account.accountId, account.positionType, account.currency) { mutableStateOf(account.amount?.toString() ?: "") }
    val credit = account.positionType == AccountPosition.TYPE_DEBT
    val adjustable = account.confirmed && account.amount?.isFinite() == true
    val preview = runCatching { changedBalance(account, input, mode) }.getOrNull()
    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text(if (credit) "修改欠款" else "修改余额") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("${account.label}（${CurrencyCatalog.label(account.currency)}）")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = mode == BalanceChange.SET, enabled = !saving, onClick = {
                        mode = BalanceChange.SET; input = account.amount?.toString() ?: ""
                    }, label = { Text("直接设置") })
                    FilterChip(selected = mode != BalanceChange.SET, enabled = !saving && adjustable, onClick = {
                        mode = BalanceChange.INCREASE; input = ""
                    }, label = { Text(if (credit) "新增 / 还款" else "收入 / 支出") })
                }
                if (!adjustable) Text("当前金额尚未确认，请先直接设置；不会将未知金额视为零。")
                if (mode != BalanceChange.SET) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(selected = mode == BalanceChange.INCREASE, enabled = !saving, onClick = { mode = BalanceChange.INCREASE }, label = { Text(if (credit) "新增欠款" else "收入") })
                        FilterChip(selected = mode == BalanceChange.DECREASE, enabled = !saving, onClick = { mode = BalanceChange.DECREASE }, label = { Text(if (credit) "还款" else "支出") })
                    }
                    Text("当前 ${amountText(account.amount)}，按输入金额增减，不是设置最终值。")
                } else Text("输入修改后的最终金额，将替换当前金额。")
                if (credit) Text("正数表示欠款，负数表示溢缴款。")
                OutlinedTextField(value = input, onValueChange = { input = it }, label = { Text("金额") }, singleLine = true,
                    enabled = !saving, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
                preview?.let { Text("修改后：${CurrencyCatalog.label(account.currency)} ${Amount.toPlainString(it, account.currency)}") }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = { TextButton(enabled = !saving, onClick = { onSave(input, mode) }) { Text(if (saving) "保存中" else "确认保存") } },
        dismissButton = { TextButton(enabled = !saving, onClick = onDismiss) { Text("稍后处理") } }
    )
}
