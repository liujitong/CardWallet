package xyz.mlxkj.cradwallet

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.mlxkj.cradwallet.data.currency.FxEndpoint
import xyz.mlxkj.cradwallet.data.currency.RateQuote
import xyz.mlxkj.cradwallet.data.currency.RateSeriesResult
import xyz.mlxkj.cradwallet.data.currency.USER_AGENT
import xyz.mlxkj.cradwallet.data.currency.describe
import xyz.mlxkj.cradwallet.data.currency.looksLikeGatewayBlock
import xyz.mlxkj.cradwallet.data.currency.nextRangeCursor
import xyz.mlxkj.cradwallet.data.currency.validateBaseUrl
import java.time.LocalDate

/**
 * 汇率数据源的**接口层**契约。
 *
 * 与 PC 端 `pc/tests/test_fx_api.py` 同源，覆盖同一批场景：
 * 请求构造、错误翻译、区间分页。
 *
 * 背景（2026-09-17 报障）：PC 端因为没设 User-Agent，被数据源前置的 Cloudflare
 * 拦成 `403 error code: 1010`——响应体是 text/plain 不是 JSON，于是只看到状态码，
 * 被翻成「该 Key 无权访问此接口」。用户拿着有效 Key 却被告知没权限。
 * Android 走的默认 UA 恰好没被拦，所以这个缺陷**在本端没有显形**——
 * 但那是撞运气，下面第一条就是防止 UA 依赖被悄悄改掉。
 *
 * 汇率本身「取不到就不给」的语义（绝不退化成 1:1、旧价不冒充新价）在
 * [ExchangeRateTest] 里钉住，与本文件分工不重叠。
 */
class FxApiStatusTest {

    private val today: LocalDate = LocalDate.of(2026, 9, 17)

    // ---------------------------------------------------------- 请求构造

    @Test
    fun userAgentIsPinnedAndIsNotAStockClient() {
        assertTrue("UA 不能为空——留空就是把请求交给会被拦的默认值", USER_AGENT.isNotBlank())
        assertTrue("UA 里不该出现 urllib / Dalvik 这类会被网关盯上的默认标识",
            USER_AGENT.startsWith("CardWallet/"))
    }

    @Test
    fun urlBuildersTolerateTrailingSlash() {
        assertEquals(
            "https://api.exchangerate.dev/v1/latest/CNY?symbols=USD",
            FxEndpoint.latest("https://api.exchangerate.dev/", "cny", "usd")
        )
        assertEquals(
            "https://api.exchangerate.dev/v1/2026-01-02/CNY?symbols=USD",
            FxEndpoint.historical("https://api.exchangerate.dev", "CNY", "USD",
                LocalDate.of(2026, 1, 2))
        )
    }

    @Test
    fun rangeUrlCarriesCursorOnlyWhenPaging() {
        val start = LocalDate.of(2025, 1, 1)
        val end = LocalDate.of(2026, 9, 17)
        val first = FxEndpoint.range("https://api.exchangerate.dev", "CNY", "USD", start, end)
        assertEquals(
            "https://api.exchangerate.dev/v1/range?base=CNY&symbols=USD" +
                "&start_date=2025-01-01&end_date=2026-09-17",
            first
        )
        val second = FxEndpoint.range("https://api.exchangerate.dev", "CNY", "USD",
            start, end, "2026-06-10")
        assertTrue(second.endsWith("&cursor=2026-06-10"))
    }

    @Test
    fun baseUrlValidationMatchesPc() {
        assertNull(validateBaseUrl("https://api.exchangerate.dev"))
        assertNotNull("http 必须拒绝：Basic 与 Bearer 都会明文上路",
            validateBaseUrl("http://api.exchangerate.dev"))
        assertNotNull("带查询参数会让路径语义变味，必须拒绝",
            validateBaseUrl("https://api.exchangerate.dev?key=1"))
        assertNotNull("不能内嵌账号",
            validateBaseUrl("https://user:pw@api.exchangerate.dev"))
        assertNotNull(validateBaseUrl(""))
    }

    // ---------------------------------------------------------- 错误翻译

    @Test
    fun gatewayBlockIsNotReportedAsAKeyProblem() {
        // 真实响应体：text/plain，不是 JSON
        val message = describe(403, null, "error code: 1010")
        assertFalse("网关拦截被说成了 Key 权限问题：$message", message.contains("无权访问"))
        assertTrue(message, message.contains("网关") || message.contains("拦截"))
        assertTrue("状态码要保留", message.contains("403"))
    }

    @Test
    fun apiForbiddenIsStillReportedAsPermissionProblem() {
        val json = JSONObject("""{"result":"error","code":"forbidden","message":"nope"}""")
        val message = describe(403, json, "")
        assertTrue(message, message.contains("403") && message.contains("forbidden"))
    }

    @Test
    fun statusCodeAndServerErrorTypeArePreserved() {
        val cases = listOf(
            Triple(401, JSONObject("""{"code":"invalid_api_key"}"""), "invalid_api_key"),
            Triple(429, JSONObject("""{"code":"rate_limited"}"""), ""),
            Triple(400, JSONObject("""{"code":"invalid_pair"}"""), "invalid_pair"),
        )
        cases.forEach { (code, json, apiCode) ->
            val message = describe(code, json, "")
            assertTrue("缺少 HTTP 状态码：$message", message.contains(code.toString()))
            if (apiCode.isNotEmpty()) {
                assertTrue("缺少服务端错误类型：$message", message.contains(apiCode))
            }
        }
    }

    @Test
    fun gatewayDetectionOnlyFiresOnNonJsonBodies() {
        assertTrue(looksLikeGatewayBlock("error code: 1010"))
        assertTrue(looksLikeGatewayBlock("<html><body>503</body></html>"))
        assertTrue(looksLikeGatewayBlock("Attention Required! | Cloudflare"))
        assertFalse("正常 JSON 不能被当成网关页",
            looksLikeGatewayBlock("""{"result":"success"}"""))
        assertFalse(looksLikeGatewayBlock(""))
    }

    // ---------------------------------------------------------- 分页

    @Test
    fun pagingContinuesWhileTheServerSaysThereIsMore() {
        // 实测：请求 400 天只回 366 条，带 has_more=true 与 next_cursor。
        // 不翻页就会静默丢数据，还会把覆盖进度推到最后一天——之后再也不会补。
        val page = JSONObject("""{"has_more":true,"next_cursor":"2026-06-10"}""")
        assertEquals("2026-06-10", nextRangeCursor(page, null))
    }

    @Test
    fun pagingStopsAtTheLastPage() {
        val page = JSONObject("""{"has_more":false,"next_cursor":null}""")
        assertNull(nextRangeCursor(page, null))
    }

    @Test
    fun pagingStopsWhenTheServerDoesNotAdvanceTheCursor() {
        // 少了这条就是一个死循环，一路把额度烧干
        val page = JSONObject("""{"has_more":true,"next_cursor":"2026-06-10"}""")
        assertNull(nextRangeCursor(page, "2026-06-10"))
    }

    @Test
    fun pagingStopsWhenNoCursorIsProvided() {
        val page = JSONObject("""{"has_more":true}""")
        assertNull("没有 cursor 就没有翻页依据，硬翻会重复拉同一页", nextRangeCursor(page, null))
    }

    @Test
    fun dedupeKeepsTheLaterValueForTheSameDay() {
        // 翻页会跨页重叠（下一页从 next_cursor 那天开始），同一天以后出现的为准
        val quotes = listOf(
            RateQuote("CNY", "USD", 7.20, today, "test"),
            RateQuote("CNY", "USD", 7.25, today, "test"),
        )
        assertEquals(7.25, quotes.associateBy { it.asOf }[today]?.rate ?: 0.0, 1e-9)
    }

    // ---------------------------------------------- 「没有这个币种」≠ 失败

    @Test
    fun unsupportedFailureCarriesItsOwnFlag() {
        val failure = RateSeriesResult.Failure("HTTP 400 数据源不支持该币种（invalid_pair）",
            unsupported = true)
        assertTrue(failure.unsupported)
        val network = RateSeriesResult.Failure("请求超时")
        assertFalse("网络失败不能被当成永久不支持", network.unsupported)
    }
}
