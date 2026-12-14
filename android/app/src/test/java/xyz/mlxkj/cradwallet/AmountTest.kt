package xyz.mlxkj.cradwallet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.mlxkj.cradwallet.data.amount.Amount
import java.math.BigDecimal

/**
 * `Amount` —— CardWallet 唯一的金额口径。
 *
 * 这里锁的不是「某个界面显示对不对」，而是**钱到底怎么算**。
 * 换算错了不会报错，只会让用户看到多两位数的金额，所以每一条都必须钉死。
 *
 * 三条不能破的：
 * 1. 最小单位 ↔ 主单位必须整除（漏了小数点位移 = 金额放大 100 倍，真的发生过）；
 * 2. 未知（`null`）不等于 0，任何汇总里有未知分量，结果就是未知；
 * 3. 不同币种永不相加——要合并必须显式给汇率。
 */
class AmountTest {

    private fun major(minor: Long, currency: String): String = Amount.toMajor(minor, currency).toPlainString()

    // ─── 单位换算 ───

    @Test fun 最小单位转主单位按币种位移小数点() {
        assertEquals("1200.00", major(120_000L, "CNY"))
        assertEquals("12.34", major(1234L, "CNY"))
        assertEquals("0.01", major(1L, "CNY"))
        assertEquals("-12.34", major(-1234L, "CNY"))
    }

    @Test fun 零小数与三位小数的币种() {
        // 日元没有小数位：最小单位就是「元」
        assertEquals("1200", major(1200L, "JPY"))
        assertEquals("45000", major(45000L, "JPY"))
        // 科威特第纳尔三位
        assertEquals("1.234", major(1234L, "KWD"))
        assertEquals("12.340", major(12_340L, "KWD"))
    }

    @Test fun 目录里没有的币种按两位处理() {
        assertEquals(2, Amount.scale("XYZ"))
        assertEquals("10.00", major(1000L, "XYZ"))
        // 大小写与空白先归一
        assertEquals("10.00", major(1000L, " xyz "))
    }

    @Test fun 主单位转最小单位按四舍五入() {
        assertEquals(1234L, Amount.fromMajor(BigDecimal("12.34"), "CNY"))
        assertEquals(1235L, Amount.fromMajor(BigDecimal("12.345"), "CNY"))
        assertEquals("1200 元 = 120000 分", 120_000L, Amount.fromMajor(BigDecimal("1200"), "CNY"))
        // 日元：输入带小数也按无小数处理，绝不产生「0.5 日元」
        assertEquals(1200L, Amount.fromMajor(BigDecimal("1200.4"), "JPY"))
    }

    @Test fun 来回换算不丢值() {
        listOf(0L, 1L, 99L, 1234L, 120_000L, -120_000L).forEach { minor ->
            assertEquals(minor, Amount.fromMajor(Amount.toMajor(minor, "CNY"), "CNY"))
        }
    }

    /**
     * 超出 64 位整数范围的输入必须给出**可读的**错误，而不是溢出成 0 或抛英文栈。
     *
     * 金额列是 `INTEGER`（最小单位），两位小数币种的上限约 9.2e16 元。手滑多打十几个 0
     * 在真实输入里并不罕见；`longValueExact()` 原本抛 `ArithmeticException("Overflow")`，
     * 到界面上就是一句用户看不懂的提示。
     */
    @Test fun 超出范围的金额给出可读错误而不是静默溢出() {
        val huge = BigDecimal("100000000000000000000") // 1e20 元
        val error = runCatching { Amount.fromMajor(huge, "CNY") }.exceptionOrNull()
        assertTrue("应当抛 IllegalArgumentException，实际：$error", error is IllegalArgumentException)
        assertTrue("提示要说人话：${error?.message}", error?.message?.contains("范围") == true)
        // 表单解析同样把它当「未知」，不是 0
        assertNull(Amount.parse("100000000000000000000", "CNY"))
    }

    @Test fun 表单输入空串与非法值是未知而不是零() {
        assertNull("空串 = 未知，不是 0", Amount.parse("", "CNY"))
        assertNull(Amount.parse("   ", "CNY"))
        assertNull(Amount.parse("abc", "CNY"))
        assertEquals(1234L, Amount.parse("12.34", "CNY"))
        assertEquals(1234L, Amount.parse(" 12.34 ", "CNY"))
        assertEquals(100_000L, Amount.parse("1,000", "CNY"))
    }

    // ─── 未知不是零 ───

    @Test fun 含未知分量时整体未知() {
        assertNull(Amount.sumOrNull(listOf(100L, null)))
        assertEquals(300L, Amount.sumOrNull(listOf(100L, 200L)))
        assertNull("全未知的结果也是未知，不是 0", Amount.sumOrNull(listOf(null, null)))
    }

    @Test fun 已知部分求和同时报告未知笔数() {
        val sum = Amount.sumKnown(listOf(100L, null, 200L))
        assertEquals(300L, sum.known)
        assertEquals(1, sum.unknownCount)
        assertNull(sum.exactOrNull())

        val exact = Amount.sumKnown(listOf(100L, 200L))
        assertEquals(300L, exact.exactOrNull())
    }

    // ─── 展示 ───

    @Test fun 格式化带币种符号与千分位_未知显示文案() {
        assertEquals("未知", Amount.format(null, "CNY"))
        assertEquals("￥1,200.00", Amount.format(120_000L, "CNY"))
        assertEquals("-￥12.34", Amount.format(-1234L, "CNY"))
        assertEquals("¥45,000", Amount.format(45000L, "JPY"))
        assertEquals("￥123,456.78", Amount.format(12_345_678L, "CNY"))
        assertEquals("", Amount.toPlainString(null, "CNY"))
    }

    // ─── 折算 ───

    @Test fun 折算显式给汇率并按目标币种精度舍入() {
        // 1 USD = 7.25 CNY
        assertEquals(72_500L, Amount.convert(10_000L, "USD", "CNY", BigDecimal("7.25")))
        // 同币种直接返回原值，不需要汇率
        assertEquals(10_000L, Amount.convert(10_000L, "CNY", "CNY", BigDecimal("999")))
    }

    // ─── 拆分守恒 ───

    @Test fun 拆分各份之和恰好等于原值() {
        val parts = Amount.split(100L, listOf(1L, 1L, 1L))
        assertEquals(100L, parts.sum())
        assertEquals(listOf(34L, 33L, 33L), parts)

        // 负数也要守恒（拆负债）
        assertEquals(-100L, Amount.split(-100L, listOf(1L, 1L, 1L)).sum())
        // 权重全零时不除零
        assertEquals(listOf(0L, 0L), Amount.split(100L, listOf(0L, 0L)))
    }
}
