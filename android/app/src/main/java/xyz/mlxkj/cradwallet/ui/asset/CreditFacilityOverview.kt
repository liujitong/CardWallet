package xyz.mlxkj.cradwallet.ui.asset

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import xyz.mlxkj.cradwallet.data.currency.CurrencyCatalog
import java.math.BigDecimal
import kotlin.math.PI

/**
 * 资产概览里的授信额度可视化。
 *
 * **按币种分组**：不同币种之间不做任何隐式折算（沿用全项目既有口径），
 * 所以每种币种各占一块，各自画一个环。
 *
 * **每个币种一个环形饼图**：整圈 = 该币种的总授信，扇区 = 各家银行的已用额度，
 * 剩下的一段是**可用**（中性色，不参与分类配色）。圆心写已用率。
 *
 * 为什么是环形而不是实心饼：中间能放一个关键数字（已用率），
 * 而实心饼的中心只能空着。
 *
 * 数据由 `AssetViewModel.creditFacilities` 算好（折算要经汇率仓库，是挂起调用），
 * 这里只做渲染——不在 Composable 里发起异步计算，避免重组取消导致内容永远填不上。
 *
 * 不用 hero 字号：`PortfolioHero` 里的「净资产」已经是本页唯一的 hero 数字。
 */
@Composable
fun CreditFacilityOverview(
    facilities: List<CurrencyFacility>,
    modifier: Modifier = Modifier
) {
    if (facilities.isEmpty()) return

    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(
                "授信额度",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            facilities.forEachIndexed { index, group ->
                if (index > 0) HorizontalDivider()
                CurrencyFacilityBlock(group)
            }
        }
    }
}

/**
 * 分类色板的前三个槽位，取自可视化规范里**已经验证过**的默认色板
 * （浅色 / 深色是同一组色相在两种底色上的步进，不是两套配色）。
 *
 * 只取前三槽是有意的：规范里只有前三个槽位能通过「任意两两比较」的色盲校验，
 * 而饼图的扇区会被跨圈两两对比，属于 all-pairs 场景。**第四家银行起折进「其他」**，
 * 而不是继续往下取颜色——第四个槽位的黄与第二个槽位的橙在色盲下几乎分不开。
 */
private val SERIES_LIGHT = listOf(Color(0xFF2A78D6), Color(0xFFEB6834), Color(0xFF1BAF7A))
private val SERIES_DARK = listOf(Color(0xFF3987E5), Color(0xFFD95926), Color(0xFF199E70))

/** 超出三类时合并成的「其他」段：中性灰，明确表示它不是一个独立的分类色。 */
private val SERIES_OTHER_LIGHT = Color(0xFF8A8A8A)
private val SERIES_OTHER_DARK = Color(0xFF9E9E9E)

private const val MAX_SERIES = 3

/** 一个扇区：值 + 颜色 + 图例文字。 */
private data class Slice(val label: String, val value: BigDecimal, val color: Color, val other: Boolean = false)

@Composable
private fun CurrencyFacilityBlock(group: CurrencyFacility) {
    val dark = isSystemInDarkTheme()
    val series = if (dark) SERIES_DARK else SERIES_LIGHT
    val otherColor = if (dark) SERIES_OTHER_DARK else SERIES_OTHER_LIGHT

    val complete = group.complete
    val usedRatio = if (complete) ratioOf(group.used, group.limit) else null

    // 颜色跟着**银行**走、不跟着金额排名走：按银行名排序决定用哪个槽位，
    // 否则某个行的欠款一变、所有颜色都会重新分配，看图的人就失去参照了。
    val stableOrder = group.rows.map { it.bankName }.sorted()
    val topBanks = group.rows.sortedByDescending { it.limit }.take(MAX_SERIES).map { it.bankName }.toSet()

    val slices = group.rows
        .filter { complete && it.used.signum() > 0 }
        .map { row ->
            val slot = stableOrder.indexOf(row.bankName)
            val isOther = row.bankName !in topBanks
            Slice(
                label = row.bankName,
                value = row.used,
                color = if (isOther) otherColor else series[slot.coerceIn(0, MAX_SERIES - 1)],
                other = isOther
            )
        }
        .sortedByDescending { it.value }
        .let { list ->
            // 第四家及以后合并成一条「其他」，避免扇区过多、也避免再往下取颜色
            val folded = list.filter { it.other }
            if (folded.size <= 1) list
            else list.filterNot { it.other } + Slice(
                label = "其他 ${folded.size} 家",
                value = folded.fold(BigDecimal.ZERO) { sum, s -> sum + s.value },
                color = otherColor,
                other = true
            )
        }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom) {
            Text(
                "${CurrencyCatalog.label(group.currency)}授信",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f)
            )
            // 「可用」是这里唯一可操作的数字，给它最高的视觉权重
            Text(
                if (complete) "可用 ${money(group.currency, group.limit - group.used)}"
                else "可用额度待计算",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            FacilityDonut(
                slices = slices,
                available = if (complete) group.limit - group.used else null,
                centerTop = usedRatio?.let { percent(it) } ?: "—",
                centerBottom = "已用"
            )
            Spacer(Modifier.width(18.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    if (complete) {
                        "总授信 ${money(group.currency, group.limit)}\n已用 ${money(group.currency, group.used)}"
                    } else {
                        "总授信 ${money(group.currency, group.limit)}\n部分外币缺今日汇率，已用无法完整计算"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // 图例同时承担「表格」的职责：每个值都能直接读出来，不依赖颜色
        group.rows.forEach { row ->
            val slice = slices.firstOrNull { it.label == row.bankName || (it.other && it.label.startsWith("其他")) }
            val swatch = if (row.used.signum() <= 0 || !complete) MaterialTheme.colorScheme.outlineVariant
            else slice?.color ?: otherColor
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(swatch)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    row.bankName,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.weight(1f),
                    maxLines = 1
                )
                Text(
                    if (row.complete) "已用 ${money(group.currency, row.used)} / ${money(group.currency, row.limit)}"
                    else "已用无法完整计算 / ${money(group.currency, row.limit)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        severityLabel(complete, usedRatio)?.let { label ->
            Text(
                label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error
            )
        }
    }
}

/**
 * 环形饼图。
 *
 * 整圈 = 总授信；[slices] 是各家银行的已用额度，[available] 是剩下的可用额度
 * （中性色，不参与分类配色）。扇区之间留 **2dp 的表面色间隙**把相邻段分开——
 * 规范里明确要求用间隙而不是描边，描边会给数据加上不存在的墨。
 *
 * 小于 3° 的极窄扇区不再扣间隙（扣了就整段消失），这是对比例的微小让步，
 * 换取「有欠款就一定看得见」。
 */
@Composable
private fun FacilityDonut(
    slices: List<Slice>,
    available: BigDecimal?,
    centerTop: String,
    centerBottom: String
) {
    val stroke = 16.dp
    val trackColor = MaterialTheme.colorScheme.surfaceVariant
    val total = slices.fold(BigDecimal.ZERO) { sum, s -> sum + s.value } + (available ?: BigDecimal.ZERO)

    Box(
        modifier = Modifier.size(112.dp),
        contentAlignment = Alignment.Center
    ) {
        Canvas(Modifier.size(112.dp)) {
            val strokePx = stroke.toPx()
            val diameter = size.minDimension - strokePx
            val topLeft = Offset((size.width - diameter) / 2f, (size.height - diameter) / 2f)
            val arcSize = Size(diameter, diameter)
            val radius = diameter / 2f

            // 底圈：整圈都是「总授信」，也就是可用部分的颜色
            drawArc(
                color = trackColor,
                startAngle = -90f,
                sweepAngle = 360f,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = strokePx)
            )

            if (total.signum() <= 0) return@Canvas
            // 2dp 表面间隙折算成角度：弧长 = 半径 × 弧度
            val gapDeg = ((2.dp.toPx() / radius) * (180.0 / PI)).toFloat()

            var start = -90f
            slices.forEach { slice ->
                val sweep = (slice.value.toDouble() / total.toDouble() * 360.0).toFloat()
                val drawn = if (sweep < 3f) sweep else (sweep - gapDeg).coerceAtLeast(0.5f)
                drawArc(
                    color = slice.color,
                    startAngle = start,
                    sweepAngle = drawn,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = Stroke(width = strokePx)
                )
                start += sweep
            }
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                centerTop,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            Text(
                centerBottom,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/**
 * 使用率的严重程度提示。**颜色不是唯一编码**：非正常状态一律带上文字，
 * 色觉障碍用户与灰度环境下同样读得出来。
 */
private fun severityLabel(complete: Boolean, ratio: Float?): String? = when {
    !complete -> "部分外币缺今日汇率，上图未包含这部分欠款"
    ratio == null -> null
    ratio >= 0.9f -> "接近额度上限"
    ratio >= 0.7f -> "已用较多"
    else -> null
}

private fun ratioOf(used: BigDecimal, limit: BigDecimal): Float? {
    if (limit.signum() <= 0) return null
    return (used.toDouble() / limit.toDouble()).coerceIn(0.0, 1.0).toFloat()
}

private fun percent(ratio: Float): String = "%.1f%%".format(ratio * 100)

private fun money(currency: String, value: BigDecimal): String =
    moneyText(currency, value.stripTrailingZeros())
