package xyz.mlxkj.cradwallet.ui.fx

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import xyz.mlxkj.cradwallet.data.currency.RateQuote
import java.math.RoundingMode

/**
 * 汇率走势折线：近 7 / 30 日的日度报价。
 *
 * 配色跟随意向（本项目一贯口径：**涨红跌绿**）——末点比首点高就画上涨色。
 * 只有一个样本时画一个点，不画线；没有样本时什么都不画，由调用方给文案。
 */
@Composable
fun RateTrendChart(series: List<RateQuote>, modifier: Modifier = Modifier) {
    if (series.isEmpty()) return
    val values = series.map { it.rate.toFloat() }
    val min = values.min()
    val max = values.max()
    val span = (max - min).takeIf { it > 0f } ?: 1f
    val rising = values.last() >= values.first()
    val line = if (rising) Color(0xFFD32F2F) else Color(0xFF2E7D32)
    val grid = MaterialTheme.colorScheme.outlineVariant
    val onSurface = MaterialTheme.colorScheme.onSurfaceVariant

    Canvas(modifier.fillMaxWidth().height(140.dp)) {
        // 参考线：真实最高 / 最低各一条，别让用户从一条平线上读不出任何信息。
        listOf(0f, 0.5f, 1f).forEach { fraction ->
            val y = size.height * fraction
            drawLine(grid, Offset(0f, y), Offset(size.width, y), strokeWidth = 1f)
        }
        if (values.size == 1) {
            drawCircle(line, 6f, Offset(size.width / 2, size.height / 2))
            return@Canvas
        }
        fun x(index: Int) = size.width * index / (values.size - 1)
        fun y(value: Float) = size.height - ((value - min) / span) * size.height
        val path = Path()
        values.forEachIndexed { index, value ->
            if (index == 0) path.moveTo(x(index), y(value)) else path.lineTo(x(index), y(value))
        }
        drawPath(path, line, style = Stroke(width = 4f))
        // 末点标注：今天在哪一格高度上，一眼可见。
        drawCircle(onSurface, 5f, Offset(x(values.size - 1), y(values.last())))
    }
}

/** 汇率保留 4 位小数：JPY/CNY 量级在 0.0046 附近，2 位会把所有币种显示成 0.00。 */
fun formatRate(rate: Double): String =
    java.math.BigDecimal.valueOf(rate).setScale(4, RoundingMode.HALF_UP).toPlainString()
