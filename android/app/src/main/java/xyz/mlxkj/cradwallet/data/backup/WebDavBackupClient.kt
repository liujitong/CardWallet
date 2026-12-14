package xyz.mlxkj.cradwallet.data.backup

import okhttp3.Credentials
import xyz.mlxkj.cradwallet.BuildConfig
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.File
import java.net.URI
import java.net.URLDecoder
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

data class RemoteBackup(val name: String, val bytes: Long, val modifiedAt: Long)

/**
 * WebDAV 地址与目录名的**唯一**校验入口，备份客户端与增量同步客户端共用。
 *
 * 抽出来不是为了少写几行，而是因为这几条是安全边界：只允许 HTTPS、URL 里不得
 * 内嵌账号或查询串、远端目录名只允许 `[A-Za-z0-9._-]` 且拒绝 `.` / `..`。
 * 各写一份的那天，就是其中一份先被改松的那天。
 */
internal object WebDavUrls {

    /** 远端文件名的白名单。禁止 `/`、`\`、`..` 与控制字符——远端文件名是外部输入。 */
    val SAFE_FILE = Regex("""^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$""")

    /** UA 必须显式设置，且两端要一致（见 `ExchangeRateDevProvider` 里同一条教训）。 */
    const val USER_AGENT = "CardWallet/${BuildConfig.VERSION_NAME}"

    fun normalizedBase(serverUrl: String): String {
        val uri = URI(serverUrl.trim())
        require(
            uri.scheme.equals("https", true) && uri.host != null &&
                uri.userInfo == null && uri.query == null && uri.fragment == null
        ) { "服务器地址必须是有效的 HTTPS WebDAV 地址" }
        return serverUrl.trim().trimEnd('/') + "/"
    }

    fun safeSegments(folder: String): List<String> =
        folder.trim('/').split('/').filter(String::isNotBlank).also { segments ->
            require(
                segments.isNotEmpty() &&
                    segments.all { it.matches(Regex("""[A-Za-z0-9._-]+""")) && it != "." && it != ".." }
            ) { "远端目录只能包含字母、数字、点、短横线和下划线" }
        }

    /** 校验单个远端文件名，不合法直接拒绝。 */
    fun requireSafeName(name: String) {
        require(SAFE_FILE.matches(name) && name != "." && name != "..") {
            "远端文件名不合法：$name"
        }
    }
}

/** 最小 WebDAV 客户端，只实现备份所需的 MKCOL / PROPFIND / PUT / MOVE / GET。 */
@Singleton
class WebDavBackupClient @Inject constructor() {
    private val http = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(false)
        .build()

    fun test(settings: WebDavSettings) {
        ensureFolders(settings)
        request(settings, folderUrl(settings), "PROPFIND", headers = mapOf("Depth" to "0"), body = PROPFIND)
            .use { require(it.code in 200..299 || it.code == 207) { errorText(it.code) } }
    }

    fun upload(settings: WebDavSettings, source: File, fileName: String) {
        ensureFolders(settings)
        val temporary = "$fileName.uploading"
        request(settings, childUrl(settings, temporary), "PUT", file = source).use {
            require(it.code in 200..299) { errorText(it.code) }
        }
        request(settings, childUrl(settings, temporary), "MOVE",
            headers = mapOf("Destination" to childUrl(settings, fileName), "Overwrite" to "F")).use {
            require(it.code in 200..299) { errorText(it.code) }
        }
    }

    fun list(settings: WebDavSettings): List<RemoteBackup> {
        ensureFolders(settings)
        return request(settings, folderUrl(settings), "PROPFIND", headers = mapOf("Depth" to "1"), body = PROPFIND).use { response ->
            require(response.code == 207 || response.code in 200..299) { errorText(response.code) }
            parseList(checkNotNull(response.body).byteStream().buffered())
        }.filter { it.name.endsWith(".cwbackup") }.sortedByDescending(RemoteBackup::modifiedAt)
    }

    fun download(settings: WebDavSettings, name: String, destination: File) {
        require(name.matches(Regex("""CardWallet-[A-Za-z0-9._-]+\.cwbackup"""))) { "远端文件名无效" }
        request(settings, childUrl(settings, name), "GET").use { response ->
            require(response.code == 200) { errorText(response.code) }
            val declaredBytes = response.body?.contentLength() ?: -1L
            require(declaredBytes <= MAX_BACKUP_BYTES) { "云端备份超过512 MB，已取消下载" }
            checkNotNull(response.body).byteStream().use { input ->
                destination.outputStream().use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    var copied = 0L
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        copied += count
                        if (copied > MAX_BACKUP_BYTES) {
                            destination.delete()
                            throw IllegalArgumentException("云端备份超过512 MB，已取消下载")
                        }
                        output.write(buffer, 0, count)
                    }
                }
            }
        }
    }

    /**
     * 逐级建目录，**每一级都确认存在**。
     *
     * 判据：**先查再建，只看 PROPFIND 的结果**。
     * 坚果云对已存在集合的 MKCOL 回 409（不是 RFC 的 405），而 409 又是
     * 「父级不可见」的码，两种含义从状态码上分不开；先查一次就把「已存在」
     * 这个最常见的情况彻底绕开，也顺带避免了同一轮里对同一路径反复 MKCOL。
     *
     * 另外坚果云**不会**在创建子级时连带创建父级，所以必须从 base 起逐级建到
     * 目标——不能指望中间层被子级顺带创建出来。
     */
    private fun ensureFolders(settings: WebDavSettings) {
        var current = WebDavUrls.normalizedBase(settings.serverUrl)
        WebDavUrls.safeSegments(settings.remoteFolder).forEach { segment ->
            current += "$segment/"
            ensureOne(settings, current, segment)
        }
    }

    private fun ensureOne(settings: WebDavSettings, url: String, label: String) {
        var lastCode = 0
        repeat(MKCOL_RETRIES + 1) { attempt ->
            // 先查再建：已存在 → 直接完成，一个 MKCOL 都不发。
            if (folderExists(settings, url)) return
            lastCode = request(settings, url, "MKCOL").use { it.code }
            if (folderExists(settings, url)) return
            if (attempt < MKCOL_RETRIES) {
                Thread.sleep((MKCOL_BACKOFF_MS * (attempt + 1)).toLong())
                return@repeat
            }
            // 限流/服务端故障时不加「目录创建后仍无法访问」——那句话成立的隐含
            // 前提是目录确实建不出来；被限流时目录可能已经建成了，只是查不到。
            if (lastCode != 0 && !isTransientStatus(lastCode)) {
                error("${errorText(lastCode)}（目录 $label 创建后仍无法访问）")
            }
            error(errorText(lastCode))
        }
    }

    private fun folderExists(settings: WebDavSettings, url: String): Boolean =
        request(settings, url, "PROPFIND", headers = mapOf("Depth" to "0"), body = PROPFIND).use {
            it.code == 207 || it.code in 200..299
        }

    private fun folderUrl(settings: WebDavSettings) = WebDavUrls.normalizedBase(settings.serverUrl) +
        WebDavUrls.safeSegments(settings.remoteFolder).joinToString("/", postfix = "/")

    private fun childUrl(settings: WebDavSettings, name: String) = folderUrl(settings) + name

    private fun request(
        settings: WebDavSettings,
        url: String,
        method: String,
        headers: Map<String, String> = emptyMap(),
        body: String? = null,
        file: File? = null
    ): Response {
        require(settings.username.isNotBlank() && settings.appPassword.isNotBlank()) { "请填写账号和应用密码" }
        val content = when {
            body != null -> body.toRequestBody("application/xml; charset=utf-8".toMediaType())
            file != null -> file.asRequestBody("application/octet-stream".toMediaType())
            method in setOf("MKCOL", "MOVE") -> ByteArray(0).toRequestBody(null)
            else -> null
        }
        val request = Request.Builder().url(url)
            .header("Authorization", Credentials.basic(settings.username, settings.appPassword, Charsets.UTF_8))
            .header("User-Agent", WebDavUrls.USER_AGENT)
            .apply { headers.forEach(::header) }
            .method(method, content)
            .build()
        return http.newCall(request).execute()
    }

    private fun parseList(input: java.io.InputStream): List<RemoteBackup> {
        val parser = XmlPullParserFactory.newInstance().apply { isNamespaceAware = true }.newPullParser()
        parser.setFeature("http://xmlpull.org/v1/doc/features.html#process-docdecl", false)
        parser.setInput(input, "UTF-8")
        val result = mutableListOf<RemoteBackup>()
        var href = ""; var length = 0L; var modified = 0L
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) when (parser.name.lowercase()) {
                "response" -> { href = ""; length = 0; modified = 0 }
                "href" -> href = parser.nextText()
                "getcontentlength" -> length = parser.nextText().toLongOrNull() ?: 0
                "getlastmodified" -> modified = runCatching { ZonedDateTime.parse(parser.nextText(), DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() }.getOrDefault(0)
            } else if (event == XmlPullParser.END_TAG && parser.name.equals("response", true) && href.isNotBlank()) {
                val name = URLDecoder.decode(href.trimEnd('/').substringAfterLast('/'), Charsets.UTF_8.name())
                if (name.isNotBlank()) result += RemoteBackup(name, length, modified)
            }
            event = parser.next()
        }
        return result
    }

    private fun errorText(code: Int) = when (code) {
        401, 403 -> "认证失败，请检查坚果云账号和第三方应用密码"
        404 -> "WebDAV 地址或远端目录不存在"
        409 -> "远端目录创建失败"
        412 -> "同名备份已存在，请稍后重试"
        423 -> "云端文件被锁定，请稍后重试"
        429 -> "请求过于频繁，云端已限流，请稍后重试"
        503 -> "云端暂时不可用（HTTP 503，通常是请求过于频繁被限流），请稍后重试"
        507 -> "云端存储空间不足"
        in 500..599 -> "云端服务异常（HTTP $code），请稍后重试"
        in 300..399 -> "服务器返回重定向，请填写最终 HTTPS 地址"
        else -> "WebDAV 请求失败（HTTP $code）"
    }

    /** 区分「重试会好」与「得改配置」。 */
    private fun isTransientStatus(code: Int): Boolean =
        code == 429 || code == 502 || code == 503 || code == 504 || code in 500..599

    companion object {
        private const val MAX_BACKUP_BYTES = 512L * 1024L * 1024L
        private const val PROPFIND = """<?xml version="1.0" encoding="utf-8"?><d:propfind xmlns:d="DAV:"><d:prop><d:getcontentlength/><d:getlastmodified/></d:prop></d:propfind>"""

        /** `MKCOL` 的重试预算：坚果云对刚建好的目录会瞬时回 409（索引未就绪）。 */
        private const val MKCOL_RETRIES = 4
        private const val MKCOL_BACKOFF_MS = 600
    }
}
