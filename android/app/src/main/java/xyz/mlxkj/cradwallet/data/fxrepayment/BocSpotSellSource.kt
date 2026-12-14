package xyz.mlxkj.cradwallet.data.fxrepayment

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.math.BigDecimal
import java.math.RoundingMode
import java.net.HttpURLConnection
import java.net.URL
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.inject.Inject

/**
 * 中国银行外汇牌价——本应用**唯一**的官方牌价信源。
 *
 * 口径分工（2.8.1 起，非常重要，别再混用）：
 * - **中国银行官方牌价**：给「今日指导价格」与「预计人民币成本」用。购汇是**买入外币**，
 *   对应牌价里的**现汇卖出价**，不是中间价、不是现汇买入价、不是现钞价。
 * - **通用汇率 API（exchangerate.dev）**：只用来算「近 7 / 30 日的相对高低区间」。
 *   它与中国银行牌价差得很远（中间价 vs 银行卖出价），**绝不**拿它算人民币成本。
 *
 * 为什么只认中国银行：它是唯一提供公开、可直接核对、逐币种列出现汇卖出价的官方页面，
 * 用户能在银行 App 里一分钟内核对。其他银行要么没有公开页面，要么只有营销页价格。
 * 因此「官方牌价」这一档只有一个来源，界面上会明示来源与发布时间，不假装是成交价。
 *
 * 报价单位：中国银行所有牌价都是**每 100 外币**折人民币（日元、韩元尤其明显），
 * 必须除以 100 才能当「1 单位外币多少人民币」用——见 [BocQuoteRow.normalizedRate]。
 */
object BocOfficial {
    const val BANK_CODE = "BOC"
    const val BANK_NAME = "中国银行"
    const val SOURCE_ID = "BOCHINA_OFFICIAL"
    const val PAGE_URL = "https://www.boc.cn/sourcedb/whpj/"
    const val QUOTE_UNIT = 100
    const val BASE_CURRENCY = "CNY"
}

/**
 * 中国银行牌价页的中文币种名 → ISO 4217。
 *
 * 只收录牌价页真实列出的币种；页面改版出现新币种时这里加一行即可，
 * 解析到不认识的名字会**跳过**而不是猜，避免出现错币种的价格。
 */
val BOC_CURRENCY_ALIASES: Map<String, String> = mapOf(
    "美元" to "USD", "欧元" to "EUR", "日元" to "JPY", "英镑" to "GBP", "港币" to "HKD",
    "澳大利亚元" to "AUD", "加拿大元" to "CAD", "瑞士法郎" to "CHF", "新加坡元" to "SGD",
    "韩国元" to "KRW", "韩元" to "KRW", "新西兰元" to "NZD", "澳门元" to "MOP", "澳门币" to "MOP",
    "泰国铢" to "THB", "卢布" to "RUB", "俄罗斯卢布" to "RUB", "林吉特" to "MYR", "马来西亚林吉特" to "MYR",
    "印尼卢比" to "IDR", "印度卢比" to "INR", "菲律宾比索" to "PHP", "瑞典克朗" to "SEK",
    "丹麦克朗" to "DKK", "挪威克朗" to "NOK", "土耳其里拉" to "TRY", "新台币" to "TWD", "台币" to "TWD",
    "巴西雷亚尔" to "BRL", "阿联酋迪拉姆" to "AED", "文莱元" to "BND", "捷克克朗" to "CZK",
    "匈牙利福林" to "HUF", "以色列谢克尔" to "ILS", "以色列新谢克尔" to "ILS", "柬埔寨瑞尔" to "KHR",
    "科威特第纳尔" to "KWD", "哈萨克斯坦坚戈" to "KZT", "蒙古图格里克" to "MNT", "墨西哥比索" to "MXN",
    "尼泊尔卢比" to "NPR", "巴基斯坦卢比" to "PKR", "波兰兹罗提" to "PLN", "卡塔尔里亚尔" to "QAR",
    "塞尔维亚第纳尔" to "RSD", "沙特里亚尔" to "SAR", "南非兰特" to "ZAR", "越南盾" to "VND",
)

/** 一条解析出来的中国银行现汇卖出价。金额一律十进制文本，不经过 Double。 */
data class BocQuoteRow(
    /** ISO 4217 币种。 */
    val currency: String,
    /** 页面原始值：每 100 外币折多少人民币。 */
    val rawPer100: String,
    /** 标准化后的「买 1 单位外币需要多少人民币」。 */
    val normalizedRate: String,
    /** 牌价发布时间（页面上是北京时间）。 */
    val quotedAt: Long,
    /** 中行折算价（每 100 外币），仅作参考展示，可能为 null。 */
    val midPer100: String?,
)

data class BocFetchResult(
    val rows: List<BocQuoteRow>,
    /** null 表示成功；非空是可以直接展示给用户的失败原因。 */
    val error: String?,
)

/**
 * 中国银行牌价页解析（**纯函数**，不碰网络，可被 JVM 单测直接喂真实 HTML 样本）。
 *
 * 页面结构（2026 年实测）：
 * ```html
 * <table id="priceTable">
 *   <tr data-currency='美元'>
 *     <td>美元</td><td>现汇买入</td><td>现钞买入</td><td>现汇卖出</td>
 *     <td>现钞卖出</td><td>中行折算价</td><td class="pjrq">2026/09/13 10:30:00</td><td>10:30:00</td>
 *   </tr>
 * </table>
 * ```
 * 单元格顺序固定，因此按下标取；任何一步取不到值就跳过该行，绝不补 0、绝不猜。
 */
object BocSpotSellParser {

    private val ROW = Regex("""<tr[^>]*data-currency=['"]([^'"]+)['"][^>]*>(.*?)</tr>""", RegexOption.DOT_MATCHES_ALL)
    private val CELL = Regex("""<td[^>]*>(.*?)</td>""", RegexOption.DOT_MATCHES_ALL)
    private val TAG = Regex("""<[^>]+>""")
    private val TIME = DateTimeFormatter.ofPattern("yyyy/M/d H:mm:ss")
    private val ZONE = ZoneId.of("Asia/Shanghai")

    private const val IDX_SPOT_SELL = 3
    private const val IDX_MID = 5
    private const val IDX_PUBLISH = 6

    /** 归一化精度：牌价本身只有 2 位小数，除以 100 后留 8 位足够，且不会引入假精度。 */
    private const val NORMALIZED_SCALE = 8

    fun parse(html: String, nowMillis: Long = System.currentTimeMillis()): List<BocQuoteRow> {
        val table = priceTable(html) ?: return emptyList()
        val parsed = ROW.findAll(table).mapNotNull { match ->
            val iso = BOC_CURRENCY_ALIASES[match.groupValues[1].trim()] ?: return@mapNotNull null
            val cells = CELL.findAll(match.groupValues[2])
                .map { TAG.replace(it.groupValues[1], "").trim() }
                .toList()
            if (cells.size <= IDX_PUBLISH) return@mapNotNull null
            val sell = cells[IDX_SPOT_SELL].toBigDecimalOrNull()?.takeIf { it.signum() > 0 } ?: return@mapNotNull null
            val mid = cells[IDX_MID].toBigDecimalOrNull()?.takeIf { it.signum() > 0 }
            val quotedAt = runCatching {
                LocalDateTime.parse(cells[IDX_PUBLISH], TIME).atZone(ZONE).toInstant().toEpochMilli()
            }.getOrDefault(nowMillis)
            BocQuoteRow(
                currency = iso,
                rawPer100 = sell.toPlainString(),
                normalizedRate = sell.divide(BigDecimal(BocOfficial.QUOTE_UNIT), NORMALIZED_SCALE, RoundingMode.HALF_UP)
                    .stripTrailingZeros().toPlainString(),
                quotedAt = quotedAt,
                midPer100 = mid?.toPlainString(),
            )
        }
        // 同一币种页面可能出现多行（历史区块），取发布时间最新的那条。
        return parsed.groupBy { it.currency }.values.mapNotNull { rows -> rows.maxByOrNull { it.quotedAt } }
            .sortedBy { it.currency }
    }

    /** 只取牌价表那一段，避免页头页尾的其他表格干扰。 */
    private fun priceTable(html: String): String? {
        val start = html.indexOf("id=\"priceTable\"")
        if (start < 0) return null
        val end = html.indexOf("</table>", start)
        return if (end < 0) html.substring(start) else html.substring(start, end)
    }
}

/**
 * 抓取中国银行外汇牌价。
 *
 * 失败语义：请求失败 / 页面改版解析不出任何行 → 返回 [BocFetchResult.error]，
 * 由调用方展示「用最近一次缓存 + 缓存时间」。**绝不**清除已有历史价格。
 */
open class BocSpotSellSource @Inject constructor() {

    open suspend fun fetch(nowMillis: Long = System.currentTimeMillis()): BocFetchResult = withContext(Dispatchers.IO) {
        var connection: HttpURLConnection? = null
        try {
            connection = (URL(BocOfficial.PAGE_URL).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty(
                    "User-Agent",
                    "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120 Mobile Safari/537.36"
                )
                setRequestProperty("Accept", "text/html")
                useCaches = false
            }
            val code = connection.responseCode
            if (code !in 200..299) {
                return@withContext BocFetchResult(emptyList(), "中国银行牌价页返回 HTTP $code")
            }
            val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val rows = BocSpotSellParser.parse(body, nowMillis)
            if (rows.isEmpty()) {
                BocFetchResult(emptyList(), "未能从中国银行牌价页解析出价格，页面可能已改版")
            } else {
                BocFetchResult(rows, null)
            }
        } catch (e: Exception) {
            BocFetchResult(emptyList(), e.localizedMessage ?: "网络不可用")
        } finally {
            connection?.disconnect()
        }
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 15_000
        const val READ_TIMEOUT_MS = 15_000
    }
}
