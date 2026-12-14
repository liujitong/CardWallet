package xyz.mlxkj.cradwallet.data.currency

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import xyz.mlxkj.cradwallet.BuildConfig
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.time.LocalDate

/**
 * 请求头里的 User-Agent。**不能删**——见 [ExchangeRateDevProvider] 的类注释：
 * 数据源前置的 Cloudflare 会拦掉特定的默认 UA，并把拦截写成 403，
 * 再被误读成「你的 Key 没权限」。有单测盯着这个常量。
 *
 * 从 `BuildConfig.VERSION_NAME` 派生而不是写死版本号：3.2.4 把 PC 端的 UA
 * 也改成从 `__version__` 派生，两端的测试各自断言它的确切值。写死的话，
 * 下一次发布忘了改它就会退化成一个「看起来能连、实则被网关区别对待」的缺陷。
 */
internal const val USER_AGENT = "CardWallet/${BuildConfig.VERSION_NAME}"

/**
 * `/v1/range` 单页最多 366 行且**会分页**（`has_more` / `next_cursor`）。
 * 实测：请求 400 天只回 366 条、`has_more=true`。不翻页就会静默丢数据。
 */
internal const val RANGE_MAX_PAGES = 12

/**
 * 表示「这个币种数据源压根没有」而不是「这次请求失败了」的接口错误码。
 * 实测 TWD / MOP / MNT / KZT 都返回 `400 invalid_pair: unsupported symbol: XXX`。
 *
 * 1.3 起不再有 `fx_pair_states` 记覆盖进度，于是「永久不支持」不再落库；这个集合
 * 仍然有用：`series()` 的 [RateSeriesResult.Failure.unsupported] 靠它把
 * 「这个币种没有」与「这次网络不好」分开，界面才不会把一个新台币账户说成同步失败。
 */
internal val UNSUPPORTED_PAIR_CODES = setOf("invalid_pair", "unsupported_symbol", "unsupported_pair")

/**
 * 真实汇率数据源，接 [exchangerate.dev](https://exchangerate.dev/zh/docs)。
 *
 * 用到的三个接口（全部以「1 base = rate quote」为语义，与 [RateQuote] 一致）：
 * - 当天：`GET {baseUrl}/v1/latest/{FROM}?symbols={TO}`
 * - 历史某天：`GET {baseUrl}/v1/{YYYY-MM-DD}/{FROM}?symbols={TO}`
 * - 区间序列：`GET {baseUrl}/v1/range?base={FROM}&symbols={TO}&start_date=&end_date=`
 *
 * 设计约束（与离线实现一脉相承，任何时候都不许猜）：
 * - 请求失败、超出额度、币种不被支持、返回值非有限正数 → 一律返回 `null`，
 *   由 [Fx.convert] 转成显式的 [ConversionResult.MissingRate]，绝不退化成 1:1。
 * - 只把可读的失败原因写进 [FxSettingsStore.recordError]，界面据此提示，用户可自行排查。
 * - 不在此层做缓存：进程内缓存由 [ExchangeRateRepository] 负责（缓存键含 [configToken]）。
 *
 * 由 `DatabaseModule.provideExchangeRateProvider()` 显式构造并注入。
 *
 * ## 为什么每个请求都必须显式带 User-Agent
 *
 * 数据源前面是 Cloudflare，它会拦掉特定 UA。PC 端（Python urllib，默认 UA
 * `Python-urllib/3.x`）就因此收到 `403 error code: 1010`——响应体是 text/plain
 * **不是 JSON**，于是只能看到状态码 403，被翻成「该 Key 无权访问此接口」。
 * 用户拿着有效 Key 却被告知没权限，正是 2026-09-17 的报障。
 *
 * Android 走的 `HttpURLConnection` 默认 UA 恰好不被拦，所以**这个缺陷在本端没有
 * 显形**。但那是撞运气：UA 一旦被服务端策略调整就会同样中招。这里显式设置，
 * 让两端行为一致、也把这条依赖钉在代码里（[USER_AGENT] 有单测守着）。
 */
class ExchangeRateDevProvider(
    private val settingsStore: FxSettingsStore
) : ExchangeRateProvider {

    override val id: String = "exchangerate.dev"

    override val configToken: String get() = "$id|${settingsStore.configToken()}"

    override suspend fun rate(from: String, to: String, asOf: LocalDate): RateQuote? {
        val f = CurrencyCatalog.normalize(from)
        val t = CurrencyCatalog.normalize(to)
        if (f.isEmpty() || t.isEmpty()) return null
        if (f == t) return RateQuote(f, t, 1.0, asOf, "identity")

        val settings = settingsStore.current
        if (!settings.enabled) return null

        val url = if (asOf == LocalDate.now()) {
            FxEndpoint.latest(settings.baseUrl, f, t)
        } else {
            FxEndpoint.historical(settings.baseUrl, f, t, asOf)
        }

        return withContext(Dispatchers.IO) {
            val root = request(url, settings.apiKey) ?: return@withContext null
            root.toQuote(f, t, asOf)
        }
    }

    override suspend fun rateSeries(
        from: String,
        to: String,
        days: Int,
        endOn: LocalDate
    ): List<RateQuote> {
        val f = CurrencyCatalog.normalize(from)
        val t = CurrencyCatalog.normalize(to)
        if (f.isEmpty() || t.isEmpty() || f == t) return emptyList()

        val settings = settingsStore.current
        if (!settings.enabled) return emptyList()
        if (days <= 0) return emptyList()

        val start = endOn.minusDays((days - 1).toLong().coerceAtLeast(0L))

        return withContext(Dispatchers.IO) {
            // 统一走带翻页的 fetchRange：单页上限 366 行，PC 端用 400 天窗口，
            // 本端窗口是 30 天暂时用不到翻页——但两边共用同一条代码路径，
            // 将来把窗口调大不会突然静默丢数据。
            fetchRange(settings, f, t, start, endOn).first
        }
    }

    /**
     * 区间拉取（本地缓存按需补齐用）。
     *
     * 与 [rateSeries] 的关键区别：**区分「请求失败」与「区间无数据」**。
     * 请求失败必须让上层知道（好稍后重试），而空区间是正常结果（周末休市），
     * 上层据此不再反复请求同一段日期。
     */
    override suspend fun series(from: String, to: String, start: LocalDate, end: LocalDate): RateSeriesResult {
        val f = CurrencyCatalog.normalize(from)
        val t = CurrencyCatalog.normalize(to)
        if (f.isEmpty() || t.isEmpty() || f == t) return RateSeriesResult.Success(emptyList())

        val settings = settingsStore.current
        if (!settings.enabled) return RateSeriesResult.Failure("汇率换算已关闭")
        if (end.isBefore(start)) return RateSeriesResult.Success(emptyList())

        return withContext(Dispatchers.IO) {
            val (quotes, failure) = fetchRange(settings, f, t, start, end)
            if (failure != null) {
                RateSeriesResult.Failure(
                    settingsStore.status.value.lastMessage.ifBlank { failure },
                    unsupported = settingsStore.status.value.lastErrorCode in UNSUPPORTED_PAIR_CODES
                )
            } else {
                RateSeriesResult.Success(quotes)
            }
        }
    }

    /**
     * 拉取 [start, end] 的日序列，并按 `has_more` / `next_cursor` **翻到底**。
     *
     * `/v1/range` 单页最多 366 行。实测请求 400 天只回 366 条并带
     * `has_more=true`，不翻页就会静默丢数据。返回 `(报价, 失败原因)`，
     * 失败原因为 null 表示成功。
     */
    private fun fetchRange(
        settings: FxSettings,
        from: String,
        to: String,
        start: LocalDate,
        end: LocalDate
    ): Pair<List<RateQuote>, String?> {
        val merged = LinkedHashMap<LocalDate, RateQuote>()
        var cursor: String? = null
        repeat(RANGE_MAX_PAGES) {
            val url = FxEndpoint.range(settings.baseUrl, from, to, start, end, cursor)
            val root = request(url, settings.apiKey) ?: return merged.values.toList() to
                settingsStore.status.value.lastMessage.ifBlank { "网络不可用" }
            parseRange(root, from, to).forEach { merged[it.asOf] = it }

            val next = nextRangeCursor(root, cursor)
                ?: return merged.values.sortedBy { it.asOf } to null
            cursor = next
        }
        // 翻满上限仍有下一页：宁可少给也不假装完整，界面会显示「样本不足」。
        return merged.values.sortedBy { it.asOf } to null
    }

    /** 把 `/v1/range` 的 `data[]` 解析成按日期升序、逐日去重的报价列表。 */
    private fun parseRange(root: JSONObject, from: String, to: String): List<RateQuote> {
        val rows = root.optJSONArray("data") ?: return emptyList()
        return buildList {
            for (index in 0 until rows.length()) {
                val row = rows.optJSONObject(index) ?: continue
                val date = runCatching { LocalDate.parse(row.optString("date")) }.getOrNull() ?: continue
                val value = row.optJSONObject("rates")?.optDouble(to, Double.NaN) ?: Double.NaN
                if (!value.isFinite() || value <= 0.0) continue
                add(RateQuote(from, to, value, date, row.optString("source").ifBlank { id }))
            }
        }.sortedBy { it.asOf }.distinctBy { it.asOf }
    }

    /**
     * 执行一次 GET 并解析 JSON。失败时把原因写进 [FxSettingsStore]，返回 null。
     *
     * `Authorization: Bearer` 是可选头：不填 Key 即走匿名试用额度，接口文档明确支持。
     */
    private fun request(url: String, apiKey: String): JSONObject? {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty("Accept", "application/json")
                // 必须显式设置：留空就等于把请求交给 HttpURLConnection 的默认 UA，
                // 而默认 UA 是会被数据源前置的 Cloudflare 拦下的那一个（PC 端已经中招）。
                setRequestProperty("User-Agent", USER_AGENT)
                if (apiKey.isNotBlank()) {
                    setRequestProperty("Authorization", "Bearer $apiKey")
                }
                // 响应头里的额度信息要能读到（默认只读已缓存头，这里显式关闭缓存）
                useCaches = false
            }
            val code = connection.responseCode
            val body = (if (code in 200..299) connection.inputStream else connection.errorStream)
                ?.bufferedReader()?.use { it.readText() }.orEmpty()
            val remaining = connection.getHeaderField("X-RateLimit-Remaining")?.toIntOrNull()

            val json = body.takeIf { it.isNotBlank() }
                ?.let { runCatching { JSONObject(it) }.getOrNull() }

            if (code in 200..299 && json?.optString("result") == "success") {
                settingsStore.recordSuccess(remaining)
                json
            } else {
                settingsStore.recordError(
                    describe(code, json, body), json?.optString("code").orEmpty())
                null
            }
        } catch (e: Exception) {
            settingsStore.recordError(e.localizedMessage ?: e.javaClass.simpleName)
            null
        } finally {
            connection?.disconnect()
        }
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 10_000
        const val READ_TIMEOUT_MS = 10_000
    }
}

/**
 * 数据源的 URL 构造器。
 *
 * **测试连接与正式拉取共用这一份**——两边各拼各的，就一定会出现
 * 「测试成功、正式拉取失败」这种最难查的分叉。
 */
internal object FxEndpoint {

    fun latest(baseUrl: String, from: String, to: String): String =
        "${clean(baseUrl)}/v1/latest/${enc(from)}?symbols=${enc(to)}"

    fun historical(baseUrl: String, from: String, to: String, day: LocalDate): String =
        "${clean(baseUrl)}/v1/$day/${enc(from)}?symbols=${enc(to)}"

    fun range(
        baseUrl: String,
        from: String,
        to: String,
        start: LocalDate,
        end: LocalDate,
        cursor: String? = null
    ): String {
        val base = "${clean(baseUrl)}/v1/range?base=${enc(from)}&symbols=${enc(to)}" +
            "&start_date=$start&end_date=$end"
        return if (cursor.isNullOrBlank()) base
        else "$base&cursor=${java.net.URLEncoder.encode(cursor, "UTF-8")}"
    }

    /** 去掉尾部斜杠，避免拼出 `//v1/latest` 这种歧义 URL。 */
    private fun clean(baseUrl: String): String = baseUrl.trim().trimEnd('/')

    private fun enc(code: String): String =
        java.net.URLEncoder.encode(CurrencyCatalog.normalize(code), "UTF-8")
}

/**
 * 把 HTTP 状态码与接口错误码翻成用户能看懂的一句话。
 *
 * **保留 HTTP 状态码和服务端错误类型**（任务要求），但**不含 API Key**。
 *
 * 关键分支：`json == null` 且响应体不是 JSON，说明错误**不是接口返回的业务错误**，
 * 而是中间的网关/CDN 拦下来的。这种情况绝不能翻成「你的 Key 没权限」——
 * 那会把网络层问题栽到用户凭据头上，正是 PC 端 2026-09-17 报障的成因。
 */
internal fun describe(code: Int, json: JSONObject?, rawBody: String = ""): String {
    val apiCode = json?.optString("code").orEmpty()
    val apiMessage = json?.optString("message").orEmpty()
    return when {
        code == 429 || apiCode == "rate_limited" || apiCode == "ip_rate_limited" ->
            "HTTP 429 请求过于频繁（已超出免费额度），请稍后再试或填写 API Key"
        apiCode == "quota_exceeded" -> "HTTP 402 本月额度已用完"
        apiCode == "invalid_api_key" || (json != null && code == 401) ->
            "HTTP 401 API Key 无效（invalid_api_key）"
        apiCode == "unsupported_base" -> "HTTP 400 该数据源不支持以此币种为基准（unsupported_base）"
        apiCode == "invalid_pair" -> "HTTP 400 数据源不支持该币种（invalid_pair）"
        apiCode == "live_unavailable" || apiCode == "source_unavailable" ->
            "HTTP $code 数据源暂时不可用，稍后会自动重试（$apiCode）"
        // **必须要求 json 非空**：接口真的回了 JSON 错误对象，才说明请求走到了
        // 服务端、401/403 才是凭据问题。若响应体不是 JSON，403 来自中间的网关，
        // 下面那条分支才是正确的解释——把两者混为一谈正是用户报障的成因。
        json != null && (apiCode == "forbidden" || code == 403) ->
            "HTTP 403 该 Key 无权访问此接口（forbidden）"
        apiMessage.isNotBlank() -> "HTTP $code $apiMessage（${apiCode.ifBlank { "unknown" }}）"
        looksLikeGatewayBlock(rawBody) ->
            "HTTP $code 请求被数据源前置网关拦截，并非 Key 或账号问题（${firstLine(rawBody)}）"
        code == 400 -> "HTTP 400 请求参数有误"
        else -> "HTTP $code"
    }
}

/**
 * 分页判据：这一页之后还要不要继续翻？要继续就返回下一个 cursor，否则返回 null。
 *
 * 抽成纯函数是为了能直接测——翻页逻辑写在网络循环里就只剩「看着像对」。
 * 三条停止条件，缺一条都会出问题：
 *
 * 1. `has_more` 不是 true → 正常到底，停；
 * 2. `next_cursor` 没给 → 没有翻页依据，停（硬翻会重复拉同一页）；
 * 3. **`next_cursor` 与当前相同 → 服务端没推进游标，停**。少了这条就是一个
 *    死循环，一路把额度烧干。
 */
internal fun nextRangeCursor(root: JSONObject, current: String?): String? {
    if (!root.optBoolean("has_more", false)) return null
    val next = root.optString("next_cursor").takeIf { it.isNotBlank() } ?: return null
    return if (next == current) null else next
}

/** Cloudflare 等前置网关的拦截页：正文是 text/plain，形如 `error code: 1010`。 */
internal fun looksLikeGatewayBlock(body: String): Boolean {
    val text = body.trim().lowercase()
    if (text.isEmpty()) return false
    return text.contains("error code:") || text.contains("<html") || text.contains("cloudflare")
}

private fun firstLine(body: String, limit: Int = 80): String =
    body.trim().lineSequence().firstOrNull().orEmpty().take(limit)

/**
 * 把 `rates` / 单对 `rate` 两种响应统一成 [RateQuote]，并做「返回的 base/quote 必须对得上」的防呆。
 *
 * 对 `/v1/latest/{BASE}?symbols=`、`/v1/{date}/{BASE}?symbols=` 与 `/v1/rate/{slug}`
 * 三种响应共用；`internal` 便于单测直接喂真实抓取的 JSON 样本。
 */
internal fun JSONObject.toQuote(from: String, to: String, asOf: LocalDate): RateQuote? {
    val value = optJSONObject("rates")?.optDouble(to, Double.NaN)
        ?: optDouble("rate", Double.NaN)
    if (!value.isFinite() || value <= 0.0) return null
    val base = optString("base").ifBlank { from }
    val quote = optString("quote").ifBlank { to }
    if (!base.equals(from, ignoreCase = true) || !quote.equals(to, ignoreCase = true)) return null
    return RateQuote(from, to, value, asOf, optString("source").ifBlank { "exchangerate.dev" })
}
