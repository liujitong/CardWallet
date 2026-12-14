package xyz.mlxkj.cradwallet.ui.planning

import org.junit.Assert.assertEquals
import org.junit.Test
import xyz.mlxkj.cradwallet.data.currency.CurrencyCatalog

/**
 * 概览卡 / 待办 / 日历共用的金额展示口径。
 *
 * 多币种是本版的重点之一：**只按币种分列，绝不折算合并**——概览卡上的数字
 * 不该藏着一个汇率假设。因此这里逐个锁住「符号用目录里的、小数位用该币种的法定位数」，
 * 目录里没有的币种则原样显示代码，绝不猜一个近似币种或 1:1 汇率顶替。
 *
 * 入参是**最小货币单位**的整数（`planningMoney` 只负责展示，不负责存储）：
 * 人民币「分」、日元「元」（无小数位）、科威特第纳尔「费尔」（三位小数）。
 */
class PlanningFormatTest {

    @Test
    fun `人民币与美元使用各自的符号`() {
        assertEquals("￥1200.00", planningMoney(120_000L, "CNY"))
        assertEquals("$300.50", planningMoney(30_050L, "USD"))
    }

    @Test
    fun `小数位按币种法定位数`() {
        // 日元没有小数位，不能显示成 ￥1200.00
        assertEquals("¥1200", planningMoney(1200L, "JPY"))
        // 科威特第纳尔是 3 位
        assertEquals("د.ك1.234", planningMoney(1234L, "KWD"))
    }

    @Test
    fun `目录里没有的币种原样保留代码`() {
        assertEquals("XYZ10.00", planningMoney(1000L, "XYZ"))
        assertEquals(2, CurrencyCatalog.decimalsOf("XYZ"))
    }

    @Test
    fun `币种代码大小写与空白都能归一`() {
        assertEquals("$1.00", planningMoney(100L, " usd "))
        assertEquals("￥1.00", planningMoney(100L, "cny"))
    }

    @Test
    fun `多币种金额只并排展示不折算合并`() {
        val text = figuresText(
            listOf(
                CurrencyFigure("CNY", 300_000L),
                CurrencyFigure("USD", 120_000L),
            )
        )
        assertEquals("￥3000.00 · $1200.00", text)
    }

    @Test
    fun `空列表展示为空串而不是 0`() {
        assertEquals("", figuresText(emptyList()))
    }
}
