package xyz.mlxkj.cradwallet.ui.profile

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Image
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import xyz.mlxkj.cradwallet.data.statement.FinancialImportRow
import xyz.mlxkj.cradwallet.data.statement.FinancialImportStatus
import xyz.mlxkj.cradwallet.data.statement.ScreenshotEntryKind
import xyz.mlxkj.cradwallet.ui.asset.moneyText

/**
 * 从云闪付截图更新储蓄卡余额（我的 → 从截图更新余额）。
 *
 * 三步走：**选图 → 逐条预览并勾选 → 确认更新**。中间不碰任何数据——
 * 截图识别一定会出错（认错银行、漏掉小数、串行），所以必须让人看到
 * 「哪张卡、从多少改到多少」之后再自己点确认。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BalanceImportScreen(
    onNavigateBack: () -> Unit = {},
    viewModel: BalanceImportViewModel = hiltViewModel()
) {
    val phase by viewModel.phase.collectAsStateWithLifecycle()
    val rows by viewModel.rows.collectAsStateWithLifecycle()
    val message by viewModel.message.collectAsStateWithLifecycle()
    val readError by viewModel.readError.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }

    // 系统照片选择器：**不需要任何存储权限**，用户只授权这一张图
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        uri?.let(viewModel::read)
    }

    LaunchedEffect(message) {
        message?.let {
            snackbarHostState.showSnackbar(it)
            viewModel.clearMessage()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("截图识别与更新") },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                }
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { padding ->
        when (phase) {
            BalanceImportViewModel.Phase.IDLE -> IdleContent(
                modifier = Modifier.padding(padding),
                readError = readError,
                onPick = { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
            )

            BalanceImportViewModel.Phase.READING ->
                BusyContent(Modifier.padding(padding), "正在识别…")

            BalanceImportViewModel.Phase.APPLYING ->
                BusyContent(Modifier.padding(padding), "正在更新…")

            BalanceImportViewModel.Phase.REVIEW -> ReviewContent(
                modifier = Modifier.padding(padding),
                rows = rows,
                onToggle = viewModel::toggle,
                onSelectAll = { viewModel.setAll(true) },
                onSelectNone = { viewModel.setAll(false) },
                onApply = viewModel::apply,
                onRepick = {
                    viewModel.reset()
                    picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                }
            )
        }
    }
}

@Composable
private fun IdleContent(modifier: Modifier, readError: String?, onPick: () -> Unit) {
    Column(
        modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
        ) {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("选择账户截图", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(
                    "支持云闪付、中行、工行账户页及银行理财页。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    "识别结果会先预览；只有勾选并确认后才会写入。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    "图片仅在本机识别。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }
        }

        readError?.let {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
            ) {
                Text(
                    it,
                    modifier = Modifier.padding(16.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onErrorContainer
                )
            }
        }

        Button(onClick = onPick, modifier = Modifier.fillMaxWidth()) {
            Icon(Icons.Filled.Image, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("选择截图")
        }
    }
}

@Composable
private fun BusyContent(modifier: Modifier, text: String) {
    Column(
        modifier = modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        CircularProgressIndicator()
        Spacer(Modifier.height(14.dp))
        Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun ReviewContent(
    modifier: Modifier,
    rows: List<FinancialImportRow>,
    onToggle: (Int) -> Unit,
    onSelectAll: () -> Unit,
    onSelectNone: () -> Unit,
    onApply: () -> Unit,
    onRepick: () -> Unit
) {
    val ready = rows.count { it.status == FinancialImportStatus.READY }
    val selected = rows.count { it.willUpdate }

    Column(modifier.fillMaxSize()) {
        Column(Modifier.padding(horizontal = 18.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                "识别到 ${rows.size} 条，其中 $ready 条可以更新",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            if (ready > 0) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = onSelectAll) { Text("全选") }
                    TextButton(onClick = onSelectNone) { Text("全不选") }
                }
            }
        }
        HorizontalDivider()

        LazyColumn(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(horizontal = 18.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            itemsIndexed(rows) { index, row -> ImportRowCard(row) { onToggle(index) } }
        }

        HorizontalDivider()
        Row(
            Modifier.fillMaxWidth().padding(18.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedButton(onClick = onRepick) { Text("重新选图") }
            Spacer(Modifier.weight(1f))
            Button(onClick = onApply, enabled = selected > 0) {
                Text(if (selected > 0) "确认更新 $selected 条" else "没有可更新项")
            }
        }
    }
}

@Composable
private fun ImportRowCard(row: FinancialImportRow, onToggle: () -> Unit) {
    val selectable = row.status == FinancialImportStatus.READY
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(
            containerColor = when (row.status) {
                FinancialImportStatus.READY -> MaterialTheme.colorScheme.surfaceContainer
                else -> MaterialTheme.colorScheme.surfaceContainerLow
            }
        )
    ) {
        Row(
            Modifier.fillMaxWidth().padding(start = 10.dp, end = 16.dp, top = 12.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Checkbox(checked = row.willUpdate, enabled = selectable, onCheckedChange = { onToggle() })
            Spacer(Modifier.width(4.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    // 优先显示库里的**标准机构名 + 卡名**，让人一眼看出「认成了哪张卡」；
                    // 没匹配上时退回截图原文（已做有限归一化）并标出「未匹配」，
                    // 用户才知道是哪一条对不上。
                    row.targetName.ifBlank {
                        if (row.entry.kind == ScreenshotEntryKind.INVESTMENT) row.entry.productName
                        else "${row.bankDisplay.ifBlank { row.entry.bankLabel }}（未匹配）"
                    },
                    fontWeight = FontWeight.SemiBold,
                    style = MaterialTheme.typography.bodyLarge
                )
                Text(
                    listOf(row.entry.source.displayName, row.entry.masked)
                        .filter(String::isNotBlank).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                // 目标账户：写进哪个账户是「这笔钱记到哪」的最终答案，必须让人看见。
                row.entry.kind.targetAccountHint(row)?.let { target ->
                    Text(
                        target,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Text(
                    detailOf(row),
                    style = MaterialTheme.typography.bodySmall,
                    color = when (row.status) {
                        FinancialImportStatus.READY -> MaterialTheme.colorScheme.onSurfaceVariant
                        else -> MaterialTheme.colorScheme.error
                    }
                )
            }
        }
    }
}

/** 「目标账户：招商银行存款账户（CNY 余额）」这类提示；没有目标时返回 null。 */
private fun ScreenshotEntryKind.targetAccountHint(row: FinancialImportRow): String? {
    val account = row.account ?: return null
    if (account.accountId <= 0L) return null
    val name = row.card?.account?.name ?: row.card?.institution ?: return null
    val kind = when (this) {
        ScreenshotEntryKind.DEBIT_BALANCE -> "余额"
        ScreenshotEntryKind.CREDIT_DEBT -> "欠款"
        ScreenshotEntryKind.INVESTMENT -> "持仓"
    }
    return "目标账户：$name（${account.currency} $kind）"
}

@Composable
private fun detailOf(row: FinancialImportRow): String {
    val currency = row.entry.currency
    val now = moneyText(currency, row.currentAmount)
    val target = moneyText(currency, row.entry.amount.toDouble())
    val subject = when (row.entry.kind) {
        ScreenshotEntryKind.DEBIT_BALANCE -> "余额"
        ScreenshotEntryKind.CREDIT_DEBT -> "欠款"
        ScreenshotEntryKind.INVESTMENT -> "持仓"
    }
    return when (row.status) {
        FinancialImportStatus.READY -> if (row.currentAmount == null) "$subject 待配置 → $target" else "$subject $now → $target"
        FinancialImportStatus.UNCHANGED -> "$subject 已是 $target"
        FinancialImportStatus.NO_TARGET -> "未找到对应卡片"
        FinancialImportStatus.AMBIGUOUS -> "卡号匹配到多条卡片，请手动处理"
        FinancialImportStatus.WRONG_CARD_TYPE -> "卡片类型与截图含义不一致"
        FinancialImportStatus.CONFLICT -> "同一账户同币种出现不同金额，请先核对后再更新"
    }
}
