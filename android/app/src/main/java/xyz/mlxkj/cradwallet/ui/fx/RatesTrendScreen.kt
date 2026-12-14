package xyz.mlxkj.cradwallet.ui.fx

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import xyz.mlxkj.cradwallet.data.currency.CurrencyCatalog
import java.math.RoundingMode

/**
 * 「汇率走势」：实时汇率 + 近 7 / 30 日序列。**只读**，不写任何缓存表。
 *
 * 与 PC 端 `ui/pages/rates.py` 是同一个页面：两端共用窗口门槛，
 * 所以同一个币种在两端看到的结论一致。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RatesTrendScreen(
    onBack: () -> Unit,
    onOpenFxSettings: () -> Unit,
    viewModel: RatesTrendViewModel = hiltViewModel()
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("汇率走势") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                }
            )
        }
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (state.currencies.isEmpty()) {
                ElevatedCard {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(state.emptyHint, style = MaterialTheme.typography.bodyMedium)
                        if (!state.enabled) {
                            OutlinedButton(onClick = onOpenFxSettings) { Text("去打开汇率换算") }
                        }
                    }
                }
                return@Column
            }

            // ─── 币种与窗口 ───
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                state.currencies.forEach { code ->
                    FilterChip(
                        selected = state.selected == code,
                        onClick = { viewModel.selectCurrency(code) },
                        label = { Text("${CurrencyCatalog.label(code)} $code") }
                    )
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TrendWindow.entries.forEach { window ->
                        FilterChip(
                            selected = state.window == window,
                            onClick = { viewModel.selectWindow(window) },
                            label = { Text(window.label) }
                        )
                    }
                }
                Spacer(Modifier.weight(1f))
                if (state.loading) {
                    CircularProgressIndicator(Modifier.width(20.dp).height(20.dp), strokeWidth = 2.dp)
                } else {
                    Button(onClick = viewModel::load) { Text("重新获取") }
                }
            }

            val row = state.row
            if (row == null) {
                if (state.loading) Text("正在获取汇率…", style = MaterialTheme.typography.bodyMedium)
                return@Column
            }

            // ─── 实时汇率 ───
            ElevatedCard {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("实时汇率", style = MaterialTheme.typography.labelMedium)
                    if (row.live != null) {
                        Text(
                            "1 ${row.currency} = ¥${formatRate(row.live.rate)} CNY",
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            "数据日期 ${row.live.asOf} · 来源 ${row.live.source}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        Text(
                            row.error ?: "没有取到汇率。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }

            // ─── 走势 ───
            ElevatedCard {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("${state.window.label}走势（1 ${row.currency} 折合的人民币）", style = MaterialTheme.typography.labelMedium)
                    if (row.series.isEmpty()) {
                        Text("这段区间没有数据。", style = MaterialTheme.typography.bodyMedium)
                    } else {
                        RateTrendChart(row.series)
                        Text(
                            "${row.series.first().asOf} → ${row.series.last().asOf} · ${row.series.size} 个样本",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            // ─── 结论 ───
            ElevatedCard {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("${state.window.label}结论", style = MaterialTheme.typography.labelMedium)
                    val analysis = row.analysis
                    if (analysis == null || !analysis.sufficient) {
                        Text(
                            "历史数据不足：${state.window.label}至少需要 ${state.window.rule.minimumSamples} 个样本，" +
                                "现在只有 ${row.series.size} 个。样本不够就不给结论，不拿几天的数据冒充一个月。",
                            style = MaterialTheme.typography.bodyMedium
                        )
                    } else {
                        Text(
                            "${analysis.label} · 在 ${analysis.sampleCount} 个样本中排第 ${analysis.rank}",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            "最低 ${analysis.minimum.stripTrailingZeros().toPlainString()} · " +
                                "最高 ${analysis.maximum.stripTrailingZeros().toPlainString()} · " +
                                "均价 ${analysis.average.setScale(4, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()} · " +
                                "排名 ${analysis.percentile}%",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            }

            HorizontalDivider()
            Text(
                "方向统一为「1 外币 = X 人民币」。汇率实时获取、不写入数据库；" +
                    "取不到时不猜、不按 1:1 折算，相关合计会明确留空。数据源与 API Key 在「汇率 API 设置」。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(24.dp))
        }
    }
}
