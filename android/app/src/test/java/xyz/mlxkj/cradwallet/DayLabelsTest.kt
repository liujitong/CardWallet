package xyz.mlxkj.cradwallet

import org.junit.Assert.assertEquals
import org.junit.Test
import xyz.mlxkj.cradwallet.data.planning.dayGroupLabel
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * 日历日期分组标题（2.7）。
 *
 * 回归的是一个真实缺陷：只要日期比今天早，标题就无条件写「已逾期 N 天」，
 * 于是已经还清的账单、已经勾完的自定义事项，上面照样顶着「已逾期 6 天」。
 * 这里把「当天是否还有未完成事项」作为入参，逐档钉住文案。
 */
class DayLabelsTest {

    private val format = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { isLenient = false }

    /** 固定「今天」为 2026-09-12，避免用例随系统日期漂移。 */
    private val today = startOfDay("2026-09-12")

    private fun startOfDay(value: String): Long = Calendar.getInstance().apply {
        timeInMillis = format.parse(value)!!.time
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    private fun label(date: String, allCompleted: Boolean = false): String =
        dayGroupLabel(startOfDay(date), today, allCompleted)

    // ─── 当天与未来 ───

    @Test
    fun `当天显示今天`() {
        assertEquals("今天", label("2026-09-12"))
    }

    @Test
    fun `未来一天与两天用明天后天`() {
        assertEquals("明天", label("2026-09-13"))
        assertEquals("后天", label("2026-09-14"))
    }

    @Test
    fun `更远的未来显示间隔天数`() {
        assertEquals("5 天后", label("2026-09-17"))
        assertEquals("30 天后", label("2026-10-12"))
    }

    // ─── 过去：关键分支 ───

    @Test
    fun `过去一天与两天用昨天前天`() {
        assertEquals("昨天", label("2026-09-11"))
        assertEquals("前天", label("2026-09-10"))
    }

    @Test
    fun `过去且有未完成事项才算已逾期`() {
        assertEquals("已逾期 6 天", label("2026-09-06"))
    }

    @Test
    fun `过去但当天事项已全部完成时不显示已逾期`() {
        assertEquals("已完成", label("2026-09-06", allCompleted = true))
    }

    @Test
    fun `三天前已完成的日期同样不显示已逾期`() {
        assertEquals("已完成", label("2026-09-09", allCompleted = true))
        assertEquals("已逾期 3 天", label("2026-09-09", allCompleted = false))
    }

    @Test
    fun `昨天与前天已完成时保留相对时间说法`() {
        // 这两天本来就只说明「哪一天」，不带逾期含义，不必替换成「已完成」。
        assertEquals("昨天", label("2026-09-11", allCompleted = true))
        assertEquals("前天", label("2026-09-10", allCompleted = true))
    }

    @Test
    fun `今天的事项是否完成不影响今天这个说法`() {
        assertEquals("今天", label("2026-09-12", allCompleted = true))
    }
}
