package xyz.mlxkj.cradwallet.ui.bank

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CreditScore
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import xyz.mlxkj.cradwallet.data.currency.CurrencyCatalog
import xyz.mlxkj.cradwallet.data.entity.Bank
import xyz.mlxkj.cradwallet.ui.asset.CreditFacilityOverview
import xyz.mlxkj.cradwallet.ui.asset.CreditLimitDialog
import xyz.mlxkj.cradwallet.ui.asset.moneyText
import xyz.mlxkj.cradwallet.ui.component.BankPickerSheet

/**
 * 银行授信额度管理（「我的 → 基础资料与服务」进入）。
 *
 * 授信是**银行给额度**：同一家银行、同一币种的多张信用卡共享它，
 * 所以它不属于任何一张卡——这也是为什么入口从卡片详情页搬到这里：
 * 在「某张卡」下面改这个数字，用户看不到全貌，也猜不到改完之后影响谁。
 *
 * 这一页做三件事：
 *
 * 1. 上面一块总览（复用资产页那块环形图）：按币种给总授信、已用与**负债率**；
 * 2. 下面按「银行 × 币种」列出每一条，可改可删；
 * 3. 欠着钱但还没配额度的银行也列出来（标「未配置」），否则用户根本不知道该补谁。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BankCreditLimitScreen(
    onNavigateBack: () -> Unit,
    viewModel: BankCreditLimitViewModel = hiltViewModel()
) {
    val rows by viewModel.rows.collectAsStateWithLifecycle()
    val facilities by viewModel.facilities.collectAsStateWithLifecycle()
    val banks by viewModel.banks.collectAsStateWithLifecycle()
    val limits by viewModel.limits.collectAsStateWithLifecycle()
    val error by viewModel.error.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }

    /** 正在配/改的那一行；银行是新选的时也会造一个空行进来，好让表单有东西可填。 */
    var editing by remember { mutableStateOf<BankCreditRow?>(null) }
    var pickerOpen by remember { mutableStateOf(false) }

    LaunchedEffect(error) {
        val text = error ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(text)
        viewModel.error.value = null
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = { Text("银行授信额度") },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                }
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            contentPadding = PaddingValues(16.dp)
        ) {
            item {
                Text(
                    text = "授信额度由银行授予，同一家银行同一币种的多张卡共享；"
                        + "填好之后这里会按今日汇率算出各行与整体的负债率。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.outline
                )
            }
            item {
                Card(
                    onClick = { pickerOpen = true },
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Filled.Add, null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text("新增银行授信", fontWeight = FontWeight.SemiBold)
                            Text(
                                "按币种分别配置，同一家银行可以配多个币种",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
            if (facilities.isNotEmpty()) {
                item { CreditFacilityOverview(facilities) }
            }
            if (rows.isEmpty()) {
                item {
                    Column(
                        Modifier.fillMaxWidth().padding(vertical = 28.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Icon(Icons.Filled.CreditScore, null, Modifier.height(40.dp),
                            tint = MaterialTheme.colorScheme.outline)
                        Spacer(Modifier.height(8.dp))
                        Text("还没有配置任何银行授信额度", style = MaterialTheme.typography.bodyLarge)
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "用上面的「新增银行授信」开始。有欠款但没配额度的银行也会出现在这里，方便你补齐。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.outline
                        )
                    }
                }
            }
            items(rows, key = { "${it.bankCode}|${it.currency}" }) { row ->
                LimitRowCard(
                    row = row,
                    onEdit = { editing = row },
                    onRemove = { viewModel.remove(row) }
                )
            }
        }
    }

    // 表单复用资产页那个：额度条目的字段本来就只有「币种 + 金额」。
    // 银行实体可能已经不在 bank 表里（自建后又被删），那就用行里的快照补一个，
    // 保证老数据永远改得动。
    editing?.let { row ->
        val bank = banks.firstOrNull { it.code == row.bankCode }
            ?: Bank(code = row.bankCode, displayName = row.bankName)
        CreditLimitDialog(
            bank = bank,
            existing = limits.filter { it.bankCode == row.bankCode },
            error = error,
            onDismiss = { editing = null; viewModel.error.value = null },
            onSave = { currency, value -> viewModel.save(bank, currency, value) { editing = null } }
        )
    }

    // 选银行复用全局那个 Modal Bottom Sheet（带横版 Logo 的那一版）：
    // 早先这里自己写了一个 AlertDialog 列表，于是同一件事在授信页与贷款页/
    // 投资页/卡包里长得不一样，用户每进一个页面都要重新认一遍交互。
    if (pickerOpen) {
        BankPickerSheet(
            banks = banks,
            selected = null,
            allowNone = false,
            onPick = { bank ->
                pickerOpen = false
                if (bank != null) {
                    editing = BankCreditRow(
                        bank.code, bank.displayName, "CNY", null, java.math.BigDecimal.ZERO, true
                    )
                }
            },
            onDismiss = { pickerOpen = false },
            subtitle = "选择要配置授信额度的银行"
        )
    }
}

/** 一条「银行 × 币种」：授信、已用、负债率与操作。 */
@Composable
private fun LimitRowCard(
    row: BankCreditRow,
    onEdit: () -> Unit,
    onRemove: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        row.bankName,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        CurrencyCatalog.label(row.currency),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                TextButton(onClick = onEdit) {
                    Text(if (row.configured) "修改" else "配置")
                }
                if (row.configured) {
                    TextButton(onClick = onRemove) {
                        Text("移除", color = MaterialTheme.colorScheme.error)
                    }
                }
            }
            if (!row.configured) {
                Text(
                    "未配置授信 · 这家银行有 ${money(row)} 欠款",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error
                )
            } else {
                val ratio = row.ratio
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom) {
                    Text(
                        "已用 ${money(row)} / 授信 ${moneyText(row.currency, row.limit.stripTrailingZeros())}",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        if (ratio == null) "负债率 —" else "负债率 ${percent(ratio)}",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = if (ratio == null) MaterialTheme.colorScheme.error
                        else if (ratio >= 0.7f) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.primary
                    )
                }
                if (ratio == null) {
                    // 「算不出来」必须讲清楚原因：要么这家行有外币欠款缺今日汇率，
                    // 要么授信就是 0 ——两者都不是 0%。
                    Text(
                        if (row.complete) "授信为 0，暂无法计算负债率"
                        else "部分外币缺今日汇率，负债率暂无法完整计算",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    LinearProgressIndicator(
                        progress = { ratio },
                        modifier = Modifier.fillMaxWidth().height(8.dp),
                        color = if (ratio >= 0.7f) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.primary
                    )
                }
            }
        }
    }
}

private fun money(row: BankCreditRow): String =
    moneyText(row.currency, row.used.stripTrailingZeros())

private fun percent(ratio: Float): String = "%.1f%%".format(ratio * 100)
