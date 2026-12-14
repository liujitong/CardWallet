package xyz.mlxkj.cradwallet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import xyz.mlxkj.cradwallet.data.currency.RateQuote
import xyz.mlxkj.cradwallet.data.currency.RateWindow
import xyz.mlxkj.cradwallet.data.currency.RateWindowStats
import xyz.mlxkj.cradwallet.data.planning.FxHintRules
import java.time.LocalDate

/**
 * 汇率较优提醒的判定（2.7）。
 *
 * 口径：**相同外币欠款，兑换本币的汇率越低越优**——欠款以本币计价，汇率跌了就少还钱。
 *
 * 这组用例的重点其实不是「什么时候提示」，而是**什么时候绝不提示**：
 * 数据缺失、样本太少、报价过期时都必须返回 null。宁可少提示一次，
 * 也不能拿一条不牢靠的汇率让用户去做还款决定。
 */
class FxHintsTest {

    private val today = LocalDate.of(2026, 9, 13)

    private fun quote(date: LocalDate, rate: Double) = RateQuote("USD", "CNY", rate, date, "test")

    private fun stats(window: RateWindow, vararg rows: Pair<LocalDate, Double>) = RateWindowStats(
        window = window,
        from = "USD",
        to = "CNY",
        samples = rows.map { (date, rate) -> quote(date, rate) }
    )

    /** 近 7 日：今天 7.10 是最低（样本按日期升序，与 windowStats 的输出一致）。 */
    private val sevenDays = stats(
        RateWindow.LAST_7_DAYS,
        today.minusDays(4) to 7.30,
        today.minusDays(2) to 7.25,
        today.minusDays(1) to 7.24,
        today to 7.10,
    )

    /** 覆盖近 30 日，今天同样是最低。 */
    private val thirtyDaysCovered = stats(
        RateWindow.LAST_30_DAYS,
        *((0..29).reversed().map { offset -> today.minusDays(offset.toLong()) to 7.10 + offset * 0.01 }).toTypedArray()
    )

    /** 只有 7 天历史：样本不够，不足以宣称「近 30 日最低」。 */
    private val thirtyDaysShort = stats(
        RateWindow.LAST_30_DAYS,
        today.minusDays(4) to 7.30,
        today.minusDays(2) to 7.25,
        today.minusDays(1) to 7.24,
        today to 7.10,
    )

    @Test
    fun `今天处于近 7 日最低时提示`() {
        val hint = FxHintRules.evaluate(today, quote(today, 7.10), sevenDays, thirtyDaysShort)
        assertEquals(RateWindow.LAST_7_DAYS, hint?.window)
        assertEquals(7.10, hint!!.rate, 1e-9)
        assertEquals("近 7 日最低", hint.windowLabel)
    }

    @Test
    fun `历史足够长且今天也是近 30 日最低时升级文案`() {
        val hint = FxHintRules.evaluate(today, quote(today, 7.10), sevenDays, thirtyDaysCovered)
        assertEquals(RateWindow.LAST_30_DAYS, hint?.window)
        assertEquals("近 30 日最低", hint!!.windowLabel)
    }

    @Test
    fun `历史不足一个月时只宣称近 7 日最低`() {
        val hint = FxHintRules.evaluate(today, quote(today, 7.10), sevenDays, thirtyDaysShort)
        assertEquals(RateWindow.LAST_7_DAYS, hint?.window)
    }

    @Test
    fun `今天不是最低价时不提示`() {
        // 近 7 日里出现过 7.05，今天 7.10 更贵，谈不上「较优」
        val window = stats(
            RateWindow.LAST_7_DAYS,
            today.minusDays(3) to 7.05,
            today.minusDays(1) to 7.20,
            today to 7.10,
        )
        assertNull(FxHintRules.evaluate(today, quote(today, 7.10), window, thirtyDaysShort))
    }

    @Test
    fun `报价过期不提示`() {
        // 数据源三天前就断了：宁可不提醒，也不拿旧汇率让用户做决定
        assertNull(FxHintRules.evaluate(today, quote(today.minusDays(3), 7.10), sevenDays, thirtyDaysCovered))
    }

    @Test
    fun `报价缺失或无效不提示`() {
        assertNull(FxHintRules.evaluate(today, null, sevenDays, thirtyDaysCovered))
        assertNull(FxHintRules.evaluate(today, quote(today, 0.0), sevenDays, thirtyDaysCovered))
        assertNull(FxHintRules.evaluate(today, quote(today, Double.NaN), sevenDays, thirtyDaysCovered))
    }

    @Test
    fun `窗口样本太少不提示`() {
        val thin = stats(RateWindow.LAST_7_DAYS, today.minusDays(1) to 7.30, today to 7.10)
        assertNull(FxHintRules.evaluate(today, quote(today, 7.10), thin, thirtyDaysCovered))
    }

    @Test
    fun `今天的报价不在窗口样本里不提示`() {
        val window = stats(
            RateWindow.LAST_7_DAYS,
            today.minusDays(4) to 7.30,
            today.minusDays(2) to 7.25,
            today.minusDays(1) to 7.10,
        )
        assertNull(FxHintRules.evaluate(today, quote(today, 7.10), window, thirtyDaysCovered))
    }

    @Test
    fun `昨天或前天的报价仍可用于判断（周末休市）`() {
        // 外汇周末休市，周一早上拿到的还是上周五的报价，滞后一天不该被判成「数据过期」。
        val window = stats(
            RateWindow.LAST_7_DAYS,
            today.minusDays(4) to 7.30,
            today.minusDays(2) to 7.25,
            today.minusDays(1) to 7.20,
            today to 7.28,
        )
        val hint = FxHintRules.evaluate(today, quote(today.minusDays(1), 7.20), window, thirtyDaysShort)
        assertEquals(RateWindow.LAST_7_DAYS, hint?.window)
    }

    @Test
    fun `汇率越低越优 - 更低的报价会取代更高的最低价`() {
        val cheap = stats(
            RateWindow.LAST_7_DAYS,
            today.minusDays(3) to 7.05,
            today.minusDays(1) to 7.20,
            today to 7.05,
        )
        val hint = FxHintRules.evaluate(today, quote(today, 7.05), cheap, thirtyDaysShort)
        assertEquals(RateWindow.LAST_7_DAYS, hint?.window)
        assertEquals(7.05, hint!!.rate, 1e-9)
    }
    @Test
    fun `汇率格式化去掉多余的零`() {
        assertEquals("7.2085", FxHintRules.formatRate(7.2085))
        assertEquals("7.1", FxHintRules.formatRate(7.100000))
    }
}
