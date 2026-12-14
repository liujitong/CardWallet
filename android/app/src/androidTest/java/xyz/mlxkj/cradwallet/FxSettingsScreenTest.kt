package xyz.mlxkj.cradwallet

import android.content.Intent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.mlxkj.cradwallet.data.currency.FxSettingsStore
import xyz.mlxkj.cradwallet.data.currency.OfflineExchangeRateProvider
import xyz.mlxkj.cradwallet.ui.profile.ProfileScreen
import xyz.mlxkj.cradwallet.ui.settings.FxSettingsScreen
import xyz.mlxkj.cradwallet.ui.settings.FxSettingsViewModel

/**
 * 「我的 → 汇率 API 设置」入口与该页本身。
 *
 * 这里刻意注入 [OfflineExchangeRateProvider]：跨币种必然返回 null，于是「测试连接」一定走失败分支，
 * 用例不依赖网络、不受实时汇率波动影响；要验证的是界面与状态流接线，而不是行情本身。
 */
class FxSettingsScreenTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    private fun awaitNode(text: String): AccessibilityNodeInfo {
        val deadline = System.currentTimeMillis() + 10000
        while (System.currentTimeMillis() < deadline) {
            find(instrumentation.uiAutomation.rootInActiveWindow, text)?.let { return it }
            Thread.sleep(100)
        }
        error("未找到界面文本：$text")
    }

    private fun find(node: AccessibilityNodeInfo?, text: String): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isVisibleToUser && (node.text?.toString() == text || node.contentDescription?.toString() == text)) return node
        for (i in 0 until node.childCount) find(node.getChild(i), text)?.let { return it }
        return null
    }

    private fun click(text: String) {
        val deadline = System.currentTimeMillis() + 10000
        while (System.currentTimeMillis() < deadline) {
            clickable(instrumentation.uiAutomation.rootInActiveWindow, text)?.let {
                if (it.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return
            }
            Thread.sleep(100)
        }
        error("未找到可点击的界面文本：$text")
    }

    private fun clickable(node: AccessibilityNodeInfo?, text: String): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isVisibleToUser && (node.text?.toString() == text || node.contentDescription?.toString() == text)) {
            var target: AccessibilityNodeInfo? = node
            while (target != null && !target.isClickable) target = target.parent
            if (target != null) return target
        }
        for (i in 0 until node.childCount) clickable(node.getChild(i), text)?.let { return it }
        return null
    }

    private fun waitFor(predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5000
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return
            Thread.sleep(50)
        }
    }

    @Test
    fun fxSettingsScreenFollowsSwitchAndProbeResult() = runBlocking<Unit> {
        val context = instrumentation.targetContext
        val store = FxSettingsStore(context)
        val original = store.current
        val viewModel = FxSettingsViewModel(store, OfflineExchangeRateProvider())
        try {
            store.setEnabled(true)
            ActivityScenario.launch<ComponentActivity>(Intent(context, ComponentActivity::class.java)).use { scenario ->
                scenario.onActivity { activity ->
                    activity.setContent { MaterialTheme { FxSettingsScreen({}, viewModel) } }
                }

                // 页面结构：标题、开关、可选 Key、接口地址、测试按钮
                awaitNode("汇率 API 设置")
                awaitNode("启用汇率换算")
                awaitNode("外币账户会按实时汇率折算成本位币展示")
                awaitNode("API Key（可选）")
                awaitNode("接口地址")
                awaitNode("测试连接")

                // 开关关闭后提示语随之变化，且不会再去请求行情
                viewModel.setEnabled(false)
                awaitNode("已关闭：不发起任何网络请求，外币按原币种独立统计")
                viewModel.testConnection()
                waitFor { viewModel.testResult.value != null }
                assertTrue(
                    "关闭状态下点测试应提示先打开开关，实际：${viewModel.testResult.value}",
                    viewModel.testResult.value == "汇率换算当前是关闭状态，请先打开上面的开关。"
                )

                // 打开后测试连接会真的走一次数据源；离线源必然拿不到 USD→CNY，
                // 于是显示失败而非编造汇率。
                //
                // 3.2.2 起失败文案从「连接失败：X」改成「未能取得汇率：X」——
                // 旧文案在 `recordSuccess` 会把 lastMessage 写成「连接正常」的那一版里，
                // 失败时会显示成「连接失败：连接正常」这种自相矛盾的句子。
                viewModel.setEnabled(true)
                viewModel.testConnection()
                waitFor {
                    val text = viewModel.testResult.value
                    text != null && (text.startsWith("连接正常") || text.startsWith("未能取得汇率"))
                }
                assertTrue(
                    "拿不到汇率必须显式失败，实际：${viewModel.testResult.value}",
                    viewModel.testResult.value!!.startsWith("未能取得汇率")
                )
            }
        } finally {
            store.setEnabled(original.enabled)
            store.setApiKey(original.apiKey)
            store.setBaseUrl(original.baseUrl)
        }
    }

    @Test
    fun profileGroupsReferenceServices() = runBlocking<Unit> {
        val context = instrumentation.targetContext
        var openedReferenceServices = false
        ActivityScenario.launch<ComponentActivity>(Intent(context, ComponentActivity::class.java)).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    MaterialTheme { ProfileScreen(onReferenceServices = { openedReferenceServices = true }) }
                }
            }
            awaitNode("基础资料与服务")
            awaitNode("卡组织、银行与汇率服务")
            click("基础资料与服务")
            waitFor { openedReferenceServices }
            assertTrue("点击「基础资料与服务」应触发跳转回调", openedReferenceServices)
        }
    }
}
