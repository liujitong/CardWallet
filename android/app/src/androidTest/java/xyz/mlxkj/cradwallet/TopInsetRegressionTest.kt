package xyz.mlxkj.cradwallet

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 顶部系统栏留白回归测试。
 *
 * 背景（1.0FJ 修复前的问题）：`MainActivity` 使用 `enableEdgeToEdge()`，外层 `Scaffold`
 * 已经把状态栏高度作为 `innerPadding` 下发给 `NavHost`；如果子页面自己的 `TopAppBar`
 * （默认 `windowInsets = 系统栏顶部`）或嵌套 `Scaffold` 再叠加一次同样的高度，
 * 顶部就会出现约 **两倍状态栏高** 的空白。
 *
 * 断言的是「标题相对状态栏底部的额外偏移」，而不是绝对像素：
 * - 正常：`TopAppBar` 内部垂直居中带来的偏移，标题两行 ≈ 44dp、AppBar 高 64dp，
 *   上下各约 10dp，因此额外偏移远小于 [MAX_EXTRA_DP]。
 * - 异常：额外偏移 ≈ 一个完整的状态栏高度（本机 28dp）+ 居中偏移，必然超过阈值。
 *
 * 这样写不依赖具体机型的状态栏高度，在任何设备上都能区分修复前后。
 */
@RunWith(AndroidJUnit4::class)
class TopInsetRegressionTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    /** TopAppBar 内部居中允许的最大额外偏移（dp），含字号缩放余量。 */
    private val maxExtraDp = 24f

    /** 首页标题「卡包」的文案，同时也是底部导航项文案，取最靠上的那个。 */
    private val walletTitle = "卡包"

    @Test
    fun walletTitleSitsJustBelowStatusBar() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val density = instrumentation.targetContext.resources.displayMetrics.density

            var statusBarPx = 0
            scenario.onActivity { activity ->
                val insets = ViewCompat.getRootWindowInsets(activity.window.decorView)
                statusBarPx = insets?.getInsets(WindowInsetsCompat.Type.statusBars())?.top ?: 0
            }

            val titleTopPx = awaitWalletTitleTop()
            val extraPx = titleTopPx - statusBarPx
            val extraDp = extraPx / density

            assertTrue(
                "标题「$walletTitle」顶部(${titleTopPx}px) 不应落在状态栏内部（状态栏高 ${statusBarPx}px）",
                extraPx >= 0
            )
            assertTrue(
                "顶部留白异常：标题顶部(${titleTopPx}px) 比状态栏底部(${statusBarPx}px) 多出 ${"%.1f".format(extraDp)}dp，" +
                    "超过 ${maxExtraDp}dp 上限，系统栏高度被重复计算了",
                extraDp <= maxExtraDp
            )
        }
    }

    /**
     * 等待首页标题出现并返回它在屏幕上的顶部坐标。
     *
     * 启动期间可能弹出更新日志/银行数据等对话框（对话框是独立窗口，
     * 会占据 `rootInActiveWindow`），因此先逐一点掉再找标题。
     * 使用无障碍接口而非 Compose 测试时钟，避免启动页的无限进度动画让框架判定「永不空闲」。
     */
    private fun awaitWalletTitleTop(): Int {
        val deadline = System.currentTimeMillis() + 30_000
        while (System.currentTimeMillis() < deadline) {
            val root = instrumentation.uiAutomation.rootInActiveWindow
            findNodeTop(root, walletTitle)?.let { return it }
            dismissStartupDialog(root)
            Thread.sleep(150)
        }
        error("启动超时：未找到首页标题「$walletTitle」")
    }

    /** 返回文本匹配节点中最靠上的顶部坐标（同一文案可能同时出现在标题和底部导航）。 */
    private fun findNodeTop(node: AccessibilityNodeInfo?, text: String): Int? {
        if (node == null) return null
        var best: Int? = null
        if (node.isVisibleToUser && (node.text?.toString() == text || node.contentDescription?.toString() == text)) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            best = rect.top
        }
        for (i in 0 until node.childCount) {
            val child = findNodeTop(node.getChild(i), text) ?: continue
            if (best == null || child < best) best = child
        }
        return best
    }

    /** 逐一点掉启动期的对话框，让 `rootInActiveWindow` 回到应用主界面。 */
    private fun dismissStartupDialog(root: AccessibilityNodeInfo?) {
        val buttons = listOf("知道了", "暂不更新", "确认更新")
        for (label in buttons) {
            val target = findClickable(root, label) ?: continue
            if (target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return
        }
    }

    private fun findClickable(node: AccessibilityNodeInfo?, text: String): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isVisibleToUser && (node.text?.toString() == text || node.contentDescription?.toString() == text)) {
            var target: AccessibilityNodeInfo? = node
            while (target != null && !target.isClickable) target = target.parent
            if (target != null) return target
        }
        for (i in 0 until node.childCount) {
            findClickable(node.getChild(i), text)?.let { return it }
        }
        return null
    }
}
