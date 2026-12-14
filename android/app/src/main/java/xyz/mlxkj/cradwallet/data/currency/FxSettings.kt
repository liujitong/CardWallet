package xyz.mlxkj.cradwallet.data.currency

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 汇率数据源的可配置项。
 *
 * 只有这三项会**落盘**（换设备/重启后仍然生效）；最近一次请求结果属于运行状态，
 * 只放内存，避免每次请求都写一次 SharedPreferences。
 */
data class FxSettings(
    /** 总开关。关闭后不发起任何网络请求，外币金额只按原币种独立统计。 */
    val enabled: Boolean = true,
    /** 可选。留空时使用 exchangerate.dev 的匿名试用额度（每 IP 每分钟 12 次、每小时 100 次）。 */
    val apiKey: String = "",
    /** 接口地址。默认官方地址，可指向自建代理。 */
    val baseUrl: String = DEFAULT_BASE_URL
) {
    companion object {
        const val DEFAULT_BASE_URL = "https://api.exchangerate.dev"
    }
}

/**
 * 最近一次汇率请求的结果，只用于「汇率 API 设置」页展示，不落盘。
 *
 * [rateLimitRemaining] 取自响应头 `X-RateLimit-Remaining`，便于用户判断额度是否够用。
 */
data class FxRuntimeStatus(
    val lastAttemptAt: Long = 0L,
    val lastSuccessAt: Long = 0L,
    val lastMessage: String = "",
    val isError: Boolean = false,
    val rateLimitRemaining: Int? = null,
    /**
     * 最近一次失败的**接口错误码**（`invalid_pair` / `rate_limited` / …），
     * 拿不到错误对象时为空串。用来区分「这个币种永久不支持」与「这次网络不好」。
     */
    val lastErrorCode: String = ""
) {
    val hasResult: Boolean get() = lastMessage.isNotBlank()

    /**
     * 改配置时清掉陈旧结论。
     *
     * 不清的话，刚把新 Key 填好的用户点「测试连接」失败时，看到的是**上一轮**
     * 留下的「API Key 无效」——一条与他此刻状态无关的旧消息。
     */
    fun cleared(): FxRuntimeStatus = FxRuntimeStatus(rateLimitRemaining = rateLimitRemaining)
}

/**
 * 汇率设置的唯一读写入口（SharedPreferences 落盘 + StateFlow 广播）。
 *
 * 界面通过 [settings] / [status] 观察，数据层通过 [current] 同步读取；
 * 任何与用户偏好相关的改变都由用户在这个设置页里主动完成，不需要迁移与弹窗。
 */
@Singleton
class FxSettingsStore @Inject constructor(
    @ApplicationContext context: Context
) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _settings = MutableStateFlow(
        FxSettings(
            enabled = prefs.getBoolean(KEY_ENABLED, true),
            apiKey = prefs.getString(KEY_API_KEY, "").orEmpty(),
            baseUrl = prefs.getString(KEY_BASE_URL, FxSettings.DEFAULT_BASE_URL)
                ?.takeIf { it.isNotBlank() }
                ?: FxSettings.DEFAULT_BASE_URL
        )
    )

    /** 当前配置，供 [ExchangeRateProvider] 在 IO 线程同步读取。 */
    val current: FxSettings get() = _settings.value

    val settings: StateFlow<FxSettings> = _settings.asStateFlow()

    private val _status = MutableStateFlow(FxRuntimeStatus())
    val status: StateFlow<FxRuntimeStatus> = _status.asStateFlow()

    /** 让 [ExchangeRateRepository] 感知配置变化的指纹，见 [ExchangeRateProvider.configToken]。 */
    fun configToken(): String = current.run {
        "$enabled|${baseUrl.trim()}|${apiKey.trim().hashCode()}"
    }

    fun setEnabled(enabled: Boolean) {
        _settings.value = current.copy(enabled = enabled)
        prefs.edit().putBoolean(KEY_ENABLED, enabled).apply()
        clearStatus()
    }

    fun setApiKey(key: String) {
        val value = key.trim()
        _settings.value = current.copy(apiKey = value)
        prefs.edit().putString(KEY_API_KEY, value).apply()
        clearStatus()
    }

    /**
     * 设置接口地址。
     *
     * 校验规则与 PC 端 `validate_base_url` 对齐：只允许干净的 HTTPS 地址，
     * 拒绝内嵌账号、查询串与片段。此前这里只做 `trim().trimEnd('/')`，
     * 用户把带参数的地址贴进来会照单全收，两端行为不一致。
     *
     * @return 校验失败的原因；成功返回 null。
     */
    fun setBaseUrl(url: String): String? {
        val raw = url.trim().trimEnd('/')
        if (raw.isBlank()) {
            applyBaseUrl(FxSettings.DEFAULT_BASE_URL)
            return null
        }
        validateBaseUrl(raw)?.let { return it }
        applyBaseUrl(raw)
        return null
    }

    private fun applyBaseUrl(value: String) {
        _settings.value = current.copy(baseUrl = value)
        prefs.edit().putString(KEY_BASE_URL, value).apply()
        clearStatus()
    }

    fun resetBaseUrl() {
        applyBaseUrl(FxSettings.DEFAULT_BASE_URL)
    }

    /**
     * 请求成功。
     *
     * 这里**不写**「连接正常」这种结论性文案：请求成功只说明拿到了一份合法响应，
     * 到底有没有换出报价，要等上层真的去用（折算、走势）才知道。
     * 早先在这里直接写「连接正常」，于是响应成功但解析不出报价时，界面会显示
     * 「连接失败：连接正常」——一句自相矛盾的话。
     */
    fun recordSuccess(rateLimitRemaining: Int?) {
        val now = System.currentTimeMillis()
        _status.value = FxRuntimeStatus(
            lastAttemptAt = now,
            lastSuccessAt = now,
            lastMessage = "",
            isError = false,
            rateLimitRemaining = rateLimitRemaining
        )
    }

    fun recordError(message: String, apiCode: String = "") {
        _status.value = _status.value.copy(
            lastAttemptAt = System.currentTimeMillis(),
            lastMessage = redactApiKey(message).ifBlank { "请求失败" },
            isError = true,
            lastErrorCode = apiCode
        )
    }

    fun clearStatus() {
        _status.value = FxRuntimeStatus(rateLimitRemaining = _status.value.rateLimitRemaining)
    }

    /** 把文本里的 API Key 换成 `***`，兜底防止第三方异常文本把它带出去。 */
    private fun redactApiKey(text: String): String {
        val key = current.apiKey
        return if (key.length >= 6) text.replace(key, "***") else text
    }

    companion object {
        const val PREFS_NAME = "card_wallet_fx_prefs"
        private const val KEY_ENABLED = "fx_enabled"
        private const val KEY_API_KEY = "fx_api_key"
        private const val KEY_BASE_URL = "fx_base_url"
    }
}

/**
 * 校验接口地址，规则与 PC 端 `domain/rates.validate_base_url` 逐条对齐。
 *
 * @return 不合法时返回原因（中文，可直接展示）；合法返回 null。
 */
fun validateBaseUrl(url: String): String? {
    val raw = url.trim()
    if (raw.isEmpty()) return "接口地址不能为空"
    val parsed = runCatching { java.net.URI(raw) }.getOrNull()
        ?: return "接口地址格式不正确"
    if (!parsed.scheme.equals("https", ignoreCase = true)) return "只允许 HTTPS 接口地址"
    if (parsed.userInfo != null) return "接口地址不能包含账号信息"
    if (parsed.rawQuery != null || parsed.rawFragment != null) {
        return "接口地址不能带查询参数或片段"
    }
    if (parsed.host.isNullOrBlank()) return "接口地址缺少主机名"
    return null
}
