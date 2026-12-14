package xyz.mlxkj.cradwallet.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import xyz.mlxkj.cradwallet.data.currency.ExchangeRateProvider
import xyz.mlxkj.cradwallet.data.currency.FxSettingsStore
import java.time.LocalDate
import javax.inject.Inject

/**
 * 「汇率 API 设置」页的状态持有者。
 *
 * 设置项一改就立即落盘（无需「保存」按钮）：用户偏好类的改动必须由用户主动完成且马上生效，
 * 不存在需要迁移或弹窗确认的隐式默认值。
 *
 * 1.3 起汇率**不落库**，所以这里不再有缓存统计与「立即更新」——实时汇率与近 7/30 日
 * 走势都在「汇率走势」页，那一页自己拉、自己展示。
 */
@HiltViewModel
class FxSettingsViewModel @Inject constructor(
    private val store: FxSettingsStore,
    private val provider: ExchangeRateProvider
) : ViewModel() {

    val settings = store.settings
    val status = store.status

    private val _testing = MutableStateFlow(false)
    val testing = _testing.asStateFlow()

    private val _testResult = MutableStateFlow<String?>(null)
    val testResult = _testResult.asStateFlow()

    fun setEnabled(enabled: Boolean) {
        store.setEnabled(enabled)
        _testResult.value = null
    }

    fun setApiKey(key: String) = store.setApiKey(key)

    /**
     * 改接口地址。校验不通过时不落盘，并把原因显示出来。
     *
     * 此前这里只做 `trim()`，带查询参数或 `http://` 的地址会照单全收，
     * 而 PC 端是拒绝的——同一份配置在两端行为不一致。
     */
    fun setBaseUrl(url: String) {
        store.setBaseUrl(url)?.let { reason ->
            _testResult.value = "接口地址不合法：$reason"
        }
    }

    fun resetBaseUrl() {
        store.resetBaseUrl()
        _testResult.value = null
    }

    /**
     * 真连一次 `USD → CNY`，结果直接展示给用户。
     *
     * 刻意绕过 [xyz.mlxkj.cradwallet.data.currency.ExchangeRateRepository] 的内存缓存，
     * 保证「测试连接」看到的是这一刻的真实网络结果，而不是上一次的取值。
     */
    fun testConnection() {
        if (_testing.value) return
        _testing.value = true
        _testResult.value = null
        viewModelScope.launch {
            _testResult.value = if (!store.current.enabled) {
                "汇率换算当前是关闭状态，请先打开上面的开关。"
            } else {
                val quote = provider.rate("USD", "CNY", LocalDate.now())
                if (quote != null) {
                    "连接正常：1 USD = ${quote.rate} CNY（来源 ${quote.source}，${quote.asOf}）"
                } else {
                    // 失败原因直接用服务端/网络层那句话。**不要**在这里再拼一个前缀词——
                    // 历史上写的是「连接失败：${lastMessage}」，而 recordSuccess 当时把
                    // lastMessage 设成了「连接正常」，于是失败时界面上出现
                    // 「连接失败：连接正常」。现在 recordSuccess 不再写结论性文案，
                    // 这里也不再自造前缀。
                    "未能取得汇率：${store.status.value.lastMessage.ifBlank { "未取得汇率，请检查网络或接口地址" }}"
                }
            }
            _testing.value = false
        }
    }
}
