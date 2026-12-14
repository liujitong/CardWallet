package xyz.mlxkj.cradwallet

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import xyz.mlxkj.cradwallet.data.currency.toQuote
import java.time.LocalDate

/**
 * exchangerate.dev 响应解析。
 *
 * 样本取自接口真实返回（2026-09-11 实抓），用来锁住三种路由的形状：
 * `/v1/latest/{base}?symbols=`、`/v1/{date}/{base}?symbols=`、`/v1/rate/{slug}`。
 * 解析层是「联网取数」里唯一容易悄悄读错字段的地方，所以单独钉住。
 */
class FxResponseParseTest {

    private val today: LocalDate = LocalDate.of(2026, 9, 11)

    @Test
    fun latestRouteReadsNestedRatesMap() {
        val json = JSONObject(
            """
            {"result":"success","base":"CNY","source":"live","sources":{"USD":"live"},
             "market_session":"open","timestamp":"2026-09-11T06:22:29Z",
             "rates":{"USD":0.14906,"JPY":22.963},"derived_symbols":["JPY"],"notice":"Indicative rates."}
            """.trimIndent()
        )
        val quote = json.toQuote("CNY", "USD", today)
        assertEquals(0.14906, quote!!.rate, 1e-9)
        assertEquals("CNY", quote.base)
        assertEquals("USD", quote.quote)
        assertEquals("live", quote.source)
    }

    @Test
    fun historicalRouteKeepsOwnSourceAndDate() {
        val json = JSONObject(
            """
            {"result":"success","base":"USD","date":"2026-09-09","source":"ecb_daily",
             "rates":{"CNY":6.70778},"is_forward_filled":false,"notice":"Indicative rates."}
            """.trimIndent()
        )
        val asOf = LocalDate.of(2026, 9, 9)
        val quote = json.toQuote("USD", "CNY", asOf)
        assertEquals(6.70778, quote!!.rate, 1e-9)
        assertEquals("ecb_daily", quote.source)
        assertEquals(asOf, quote.asOf)
    }

    @Test
    fun singlePairRouteReadsFlatRateField() {
        val json = JSONObject(
            """
            {"result":"success","pair":"usd-cny","base":"USD","quote":"CNY","rate":6.7085,
             "source":"live","derived":false,"notice":"Indicative rates."}
            """.trimIndent()
        )
        val quote = json.toQuote("USD", "CNY", today)
        assertEquals(6.7085, quote!!.rate, 1e-9)
        assertEquals("live", quote.source)
    }

    @Test
    fun mismatchedPairIsRejectedInsteadOfSilentlyUsed() {
        // 接口返回的是 EUR→USD，调用方却按 USD→CNY 解读：必须拒绝，否则会算错钱
        val json = JSONObject(
            """{"result":"success","base":"EUR","quote":"USD","rate":1.0824,"source":"live"}"""
        )
        assertNull(json.toQuote("USD", "CNY", today))
    }

    @Test
    fun nonPositiveOrMissingRateIsTreatedAsUnknown() {
        assertNull(JSONObject("""{"result":"success","base":"USD","quote":"CNY","rate":0}""").toQuote("USD", "CNY", today))
        assertNull(JSONObject("""{"result":"success","base":"USD","quote":"CNY","rate":-1}""").toQuote("USD", "CNY", today))
        assertNull(JSONObject("""{"result":"error","code":"data_unavailable","message":"x"}""").toQuote("USD", "CNY", today))
        assertNull(JSONObject("""{"result":"success","base":"USD","rates":{}}""").toQuote("USD", "CNY", today))
    }
}
