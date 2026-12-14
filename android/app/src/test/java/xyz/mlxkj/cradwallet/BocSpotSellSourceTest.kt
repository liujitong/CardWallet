package xyz.mlxkj.cradwallet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.mlxkj.cradwallet.data.fxrepayment.BOC_CURRENCY_ALIASES
import xyz.mlxkj.cradwallet.data.fxrepayment.BocOfficial
import xyz.mlxkj.cradwallet.data.fxrepayment.BocQuoteRow
import xyz.mlxkj.cradwallet.data.fxrepayment.BocSpotSellParser
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * 中国银行牌价解析。
 *
 * 样本 `boc_whpj_sample.html` 是从 https://www.boc.cn/sourcedb/whpj/ 抓取的真实表格片段
 * （2026-09-13 10:30 那期），测试只做离线解析，不联网。
 */
class BocSpotSellSourceTest {

    private fun sample(): String = javaClass.classLoader!!
        .getResource("boc_whpj_sample.html")!!.readText(Charsets.UTF_8)

    private fun rowOf(rows: List<BocQuoteRow>, currency: String) =
        rows.firstOrNull { it.currency == currency }

    @Test
    fun `真实牌价页面能解析出主要币种`() {
        val rows = BocSpotSellParser.parse(sample())
        assertTrue("应当解析出多个币种，实际 ${rows.size} 条", rows.size >= 20)
        listOf("USD", "EUR", "JPY", "GBP", "HKD").forEach {
            assertNotNull("缺少 $it", rowOf(rows, it))
        }
    }

    @Test
    fun `每100外币报价必须折算成每1外币`() {
        val rows = BocSpotSellParser.parse(sample())
        val usd = rowOf(rows, "USD")!!
        val per100 = usd.rawPer100.toBigDecimal()
        val per1 = usd.normalizedRate.toBigDecimal()
        // 归一化值 = 原始值 / 100，误差不超过 1e-8
        assertEquals(0, per100.divide(java.math.BigDecimal(100), 8, java.math.RoundingMode.HALF_UP)
            .compareTo(per1.setScale(8, java.math.RoundingMode.HALF_UP)))
        assertTrue("美元每 1 外币应在 5~10 之间，实际 $per1", per1.toDouble() in 5.0..10.0)
    }

    @Test
    fun `日元按100报价时不会被当成单单位价格`() {
        val rows = BocSpotSellParser.parse(sample())
        val jpy = rowOf(rows, "JPY")!!
        val raw = jpy.rawPer100.toBigDecimal()
        val normalized = jpy.normalizedRate.toBigDecimal()
        assertTrue("日元原始报价应按 100 计（约 4~6），实际 $raw", raw.toDouble() in 3.0..9.0)
        assertTrue("日元折 1 单位后应小于 0.1，实际 $normalized", normalized.toDouble() < 0.1)
        assertTrue(normalized.toDouble() > 0.0)
    }

    @Test
    fun `牌价时间按北京时间解析`() {
        val rows = BocSpotSellParser.parse(sample())
        val usd = rowOf(rows, "USD")!!
        val text = Instant.ofEpochMilli(usd.quotedAt).atZone(ZoneId.of("Asia/Shanghai"))
            .format(DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm:ss"))
        assertTrue("牌价时间应带日期：$text", text.startsWith("2026/09/13"))
    }

    @Test
    fun `现汇卖出价为空的币种被跳过`() {
        val rows = BocSpotSellParser.parse(sample())
        // 中国银行页面上「文莱元」这一期没有现汇卖出价，不能拿空值或 0 冒充价格。
        rows.forEach { assertTrue("${it.currency} 的归一化价格必须为正", it.normalizedRate.toBigDecimal().signum() > 0) }
    }

    @Test
    fun `没有牌价表格时返回空列表而不是报错`() {
        assertTrue(BocSpotSellParser.parse("<html><body>维护中</body></html>").isEmpty())
        assertTrue(BocSpotSellParser.parse("").isEmpty())
    }

    @Test
    fun `页面结构改变导致取不到价格时返回空而不是猜`() {
        val broken = """
            <table id="priceTable"><thead><tr><th>货币名称</th></tr></thead>
            <tr data-currency='美元'><td>美元</td></tr></table>
        """.trimIndent()
        assertTrue(BocSpotSellParser.parse(broken).isEmpty())
    }

    @Test
    fun `未知币种直接跳过而不是乱映射`() {
        val html = """
            <table id="priceTable"><thead></thead>
            <tr data-currency='火星币'><td>火星币</td><td>1</td><td>1</td><td>999</td><td>999</td><td>999</td><td class="pjrq">2026/09/13 10:30:00</td><td>10:30:00</td></tr>
            <tr data-currency='美元'><td>美元</td><td>710</td><td>710</td><td>712.34</td><td>712.34</td><td>711</td><td class="pjrq">2026/09/13 10:30:00</td><td>10:30:00</td></tr>
            </table>
        """.trimIndent()
        val rows = BocSpotSellParser.parse(html)
        assertEquals(1, rows.size)
        assertEquals("USD", rows.single().currency)
        assertEquals("7.1234", rows.single().normalizedRate)
    }

    @Test
    fun `同一币种出现多行时取发布时间最新的那条`() {
        val html = """
            <table id="priceTable"><thead></thead>
            <tr data-currency='美元'><td>美元</td><td>710</td><td>710</td><td>712.34</td><td>712.34</td><td>711</td><td class="pjrq">2026/09/13 09:00:00</td><td>09:00:00</td></tr>
            <tr data-currency='美元'><td>美元</td><td>711</td><td>711</td><td>713.50</td><td>713.50</td><td>712</td><td class="pjrq">2026/09/13 15:00:00</td><td>15:00:00</td></tr>
            </table>
        """.trimIndent()
        val rows = BocSpotSellParser.parse(html)
        assertEquals(1, rows.size)
        assertEquals("7.135", rows.single().normalizedRate)
    }

    @Test
    fun `官方来源常量与币种映射自洽`() {
        assertEquals(100, BocOfficial.QUOTE_UNIT)
        assertEquals("CNY", BocOfficial.BASE_CURRENCY)
        assertEquals("USD", BOC_CURRENCY_ALIASES["美元"])
        assertEquals("JPY", BOC_CURRENCY_ALIASES["日元"])
        assertEquals("KRW", BOC_CURRENCY_ALIASES["韩国元"])
        assertNull(BOC_CURRENCY_ALIASES["不存在的币种"])
    }
}
