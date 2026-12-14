package xyz.mlxkj.cradwallet.data.planning

import xyz.mlxkj.cradwallet.data.currency.RateQuote
import xyz.mlxkj.cradwallet.data.currency.RateWindow
import xyz.mlxkj.cradwallet.data.currency.RateWindowStats
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/**
 * 一条「换汇还款更划算」的提示。
 *
 * [window] 表示这个最低价是在多长的窗口里成立的：近 7 日最低只是「这一周里最便宜」，
 * 近 30 日最低才说明「这个月都没见过这么好的价」，后者对还款决策的价值明显更大，
 * 因此文案必须把窗口写清楚，不能都含糊地叫「汇率较低」。
 */
data class FxHint(val window: RateWindow, val rate: Double, val asOf: LocalDate) {
    val windowLabel: String get() = if (window == RateWindow.LAST_30_DAYS) "近 30 日最低" else "近 7 日最低"
}

/**
 * 汇率较优提醒的判定规则（2.7）。
 *
 * 口径：**相同外币欠款，兑换成本货币的汇率越低越优**（欠款以本币计价，汇率跌了就少还钱）。
 * 存款侧（持有外币）恰好相反，因此这条路只服务于 `kind = CREDIT` 的外币欠款。
 *
 * 三条硬约束，避免「误报」——宁可少提示，也不能拿不牢靠的汇率让用户做还款决定：
 * 1. **必须有当次报价**，且报价日期不早于昨天（外汇周末休市，允许滞后 1 天）；
 * 2. **窗口样本不能太少**（近 7 日至少 3 条），否则「最低」只是样本少造成的假象；
 * 3. 报价那一天必须真的落在窗口里，避免拿今天的价格去比一段不含今天的历史。
 *
 * 近 30 日最低只在**历史确实够长**时才宣称：至少 20 条样本，且最早一条距今天
 * 不少于 25 天（覆盖了整月，中间没有大段空洞）；否则退回到「近 7 日最低」的说法。
 *
 * 纯函数，注入「今天」而不是读系统时钟，可直接被 JVM 单元测试覆盖（见 `FxHintsTest`）。
 */
object FxHintRules {

    /** 近 7 日窗口至少要有的样本数。 */
    const val MIN_SAMPLES_7_DAYS = 3

    /** 宣称「近 30 日最低」前，30 日窗口至少要有的样本数。 */
    const val MIN_SAMPLES_30_DAYS = 20

    /** 宣称「近 30 日最低」前，最早样本距今天至少要有的天数。 */
    const val MIN_SPAN_DAYS_30_DAYS = 25

    /** 报价允许的最大滞后天数（0 = 必须是今天的报价）。 */
    const val MAX_QUOTE_AGE_DAYS = 1

    private const val EPSILON = 1e-7

    fun evaluate(
        today: LocalDate,
        quote: RateQuote?,
        sevenDays: RateWindowStats,
        thirtyDays: RateWindowStats
    ): FxHint? {
        if (quote == null || !quote.valid) return null
        if (quote.asOf.isAfter(today)) return null
        if (ChronoUnit.DAYS.between(quote.asOf, today) > MAX_QUOTE_AGE_DAYS) return null

        val samples7 = sevenDays.samples.filter { it.valid }
        if (samples7.size < MIN_SAMPLES_7_DAYS) return null
        if (samples7.none { it.asOf == quote.asOf }) return null
        val lowest7 = samples7.minByOrNull { it.rate } ?: return null
        if (!sameRate(quote.rate, lowest7.rate)) return null

        val samples30 = thirtyDays.samples.filter { it.valid }
        // 用 minOf 而不是 first()：样本顺序是调用方的实现细节，判断「历史够不够长」
        // 不该依赖它恰好按日期升序排好。
        val oldest30 = samples30.minOfOrNull { it.asOf }
        val historyLongEnough = samples30.size >= MIN_SAMPLES_30_DAYS &&
            samples30.any { it.asOf == quote.asOf } &&
            oldest30 != null && oldest30 <= today.minusDays(MIN_SPAN_DAYS_30_DAYS.toLong())
        val lowest30 = if (historyLongEnough) samples30.minByOrNull { it.rate } else null
        return if (lowest30 != null && sameRate(quote.rate, lowest30.rate)) {
            FxHint(RateWindow.LAST_30_DAYS, quote.rate, quote.asOf)
        } else {
            FxHint(RateWindow.LAST_7_DAYS, quote.rate, quote.asOf)
        }
    }

    /** 汇率是浮点数，比较「是不是同一个最低价」时必须留容差。 */
    fun sameRate(a: Double, b: Double): Boolean = kotlin.math.abs(a - b) <= EPSILON

    /** 展示用汇率：最多 6 位小数，去掉多余的 0。 */
    fun formatRate(rate: Double): String =
        java.math.BigDecimal.valueOf(rate).setScale(6, java.math.RoundingMode.HALF_UP)
            .stripTrailingZeros().toPlainString()
}
