package xyz.mlxkj.cradwallet

import android.content.Intent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import xyz.mlxkj.cradwallet.data.planning.PlanningTarget
import xyz.mlxkj.cradwallet.data.planning.TodoItem
import xyz.mlxkj.cradwallet.data.planning.TodoKind
import xyz.mlxkj.cradwallet.data.planning.TodoPriority
import xyz.mlxkj.cradwallet.ui.planning.CurrencyFigure
import xyz.mlxkj.cradwallet.ui.planning.HomeMetrics
import xyz.mlxkj.cradwallet.ui.planning.HomeOverviewCard
import xyz.mlxkj.cradwallet.ui.theme.CradWalletTheme

/**
 * 资产页「资金总览」卡片（2.7）。
 *
 * 覆盖三件容易在小屏或深色模式下出问题的事：
 * 1. **多币种分列不折算**：人民币、美元、日元各自带符号显示（日元不带小数位），不做任何合并；
 * 2. **窄屏仍能渲染**：把内容限宽到 320dp（主流小屏可用宽度）时不会撑破；
 * 3. **点行即跳转**：点「信用卡待还」去账单页、点「贷款余额」去贷款页。
 *
 * 顺带断言深色模式下主题确实切到了深色配色——「深底深字」这类问题在浅色测试机上永远发现不了。
 *
 * 这里**刻意不用 `createAndroidComposeRule`**：它内部会走 `Espresso.onIdle()`，而 Espresso 3.5.1
 * 的 `InputManagerEventInjectionStrategy` 还要反射 `InputManager.getInstance()`——该方法在新版
 * Android（本机模拟器 API 37）已不可用，任何一次 `waitForIdle` 都会抛
 * `NoSuchMethodException`。项目里其余界面测试统一改用公开无障碍接口（`UiAutomation`）来断言，
 * 本文件保持一致。
 */
@RunWith(AndroidJUnit4::class)
class PlanningOverviewUiTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    // ───────────────────────── 无障碍节点工具 ─────────────────────────

    private fun root(): AccessibilityNodeInfo? = instrumentation.uiAutomation.rootInActiveWindow

    private fun findNode(
        node: AccessibilityNodeInfo? = root(),
        predicate: (AccessibilityNodeInfo) -> Boolean,
    ): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isVisibleToUser && predicate(node)) return node
        for (i in 0 until node.childCount) findNode(node.getChild(i), predicate)?.let { return it }
        return null
    }

    private fun matches(node: AccessibilityNodeInfo, text: String): Boolean =
        node.text?.toString()?.contains(text) == true ||
            node.contentDescription?.toString()?.contains(text) == true

    /** 等到出现包含 [text] 的可见节点；超时后把整棵树打出来，方便定位「到底渲染成了什么」。 */
    private fun awaitText(text: String) {
        val deadline = System.currentTimeMillis() + 10000
        while (System.currentTimeMillis() < deadline) {
            findNode { matches(it, text) }?.let { return }
            Thread.sleep(100)
        }
        error("未找到界面文本：$text，界面：${dump(root())}")
    }

    /** 点包含 [text] 的节点（或其最近的 clickable 祖先）。 */
    private fun click(text: String) {
        val deadline = System.currentTimeMillis() + 10000
        while (System.currentTimeMillis() < deadline) {
            val node = findNode { matches(it, text) }
            var target = node
            while (target != null && !target.isClickable) target = target.parent
            if (target?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) return
            Thread.sleep(100)
        }
        error("未找到可点击的界面文本：$text，界面：${dump(root())}")
    }

    private fun dump(node: AccessibilityNodeInfo?): String {
        if (node == null) return "null"
        return "[${node.text}|${node.contentDescription}|${node.className}]" +
            (0 until node.childCount).joinToString { dump(node.getChild(it)) }
    }

    // ───────────────────────── 用例 ─────────────────────────

    // 金额一律是最小货币单位的整数（人民币「分」、日元「元」），不再是浮点主单位。
    private fun metrics() = HomeMetrics(
        creditDue = listOf(CurrencyFigure("CNY", 328_050L), CurrencyFigure("USD", 12_000L)),
        dueNext7Days = listOf(CurrencyFigure("CNY", 100_000L)),
        paidThisMonth = listOf(CurrencyFigure("CNY", 50_000L)),
        loanBalance = listOf(CurrencyFigure("CNY", 50_000_000L)),
        investmentTotal = listOf(CurrencyFigure("JPY", 120_000L)),
        topTodos = listOf(
            TodoItem(
                id = "statement-due-1",
                kind = TodoKind.UPCOMING_REPAYMENT,
                priority = TodoPriority.URGENT,
                title = "招商银行信用卡 2 天后还款",
                detail = "尾号5678 · 待还 1000",
                dueMillis = 1L,
                target = PlanningTarget.Statements,
            )
        ),
    )

    /** 渲染概览卡；[width] 用来模拟小屏可用宽度，[dark] 切换深色配色。 */
    private fun show(
        scenario: ActivityScenario<ComponentActivity>,
        width: Dp = 360.dp,
        dark: Boolean = false,
        navigate: (PlanningTarget) -> Unit = {},
        onScheme: (ColorScheme) -> Unit = {},
    ) {
        scenario.onActivity { activity ->
            activity.setContent {
                CradWalletTheme(darkTheme = dark) {
                    onScheme(MaterialTheme.colorScheme)
                    Box(Modifier.width(width)) {
                        HomeOverviewCard(
                            metrics = metrics(),
                            onNavigate = navigate,
                            onOpenTodoCenter = {},
                            onOpenCalendar = {},
                        )
                    }
                }
            }
        }
        awaitText("资金总览")
    }

    private fun launch(): ActivityScenario<ComponentActivity> =
        ActivityScenario.launch(Intent(context, ComponentActivity::class.java))

    @Test
    fun showsEveryCurrencyWithItsOwnSymbol() {
        launch().use { scenario ->
            show(scenario)
            // 人民币 ￥、美元 $、日元 ¥ 且不带小数（法定位数 0）
            awaitText("￥3280.50")
            awaitText("$120.00")
            awaitText("¥120000")
        }
    }

    @Test
    fun rendersOnNarrowScreen() {
        launch().use { scenario ->
            // 320dp：小屏手机的可用宽度，卡片不能因为放不下而崩掉
            show(scenario, width = 320.dp)
            awaitText("资金总览")
            awaitText("信用卡待还")
        }
    }

    @Test
    fun darkThemeUsesDarkSurfaceAndLightText() {
        launch().use { scenario ->
            var scheme: ColorScheme? = null
            show(scenario, dark = true, onScheme = { scheme = it })
            val colors = requireNotNull(scheme)
            assertTrue(
                "深色模式背景应当是深色，实际亮度 ${colors.background.luminance()}",
                colors.background.luminance() < 0.5f
            )
            assertTrue("深色模式文字应当是浅色", colors.onSurface.luminance() > 0.5f)
            awaitText("资金总览")
        }
    }

    @Test
    fun lightThemeUsesLightSurface() {
        launch().use { scenario ->
            var scheme: ColorScheme? = null
            show(scenario, dark = false, onScheme = { scheme = it })
            assertTrue("浅色模式背景应当是浅色", requireNotNull(scheme).background.luminance() > 0.5f)
        }
    }

    @Test
    fun tappingCreditDueNavigatesToStatements() {
        launch().use { scenario ->
            var target: PlanningTarget? = null
            show(scenario, navigate = { target = it })
            click("信用卡待还")
            assertEquals(PlanningTarget.Statements, target)
        }
    }

    @Test
    fun tappingLoanBalanceNavigatesToLoans() {
        launch().use { scenario ->
            var target: PlanningTarget? = null
            show(scenario, navigate = { target = it })
            click("贷款余额")
            assertEquals(PlanningTarget.Loan(0L), target)
        }
    }

    @Test
    fun tappingTodoOpensItsOwnTarget() {
        launch().use { scenario ->
            var target: PlanningTarget? = null
            show(scenario, navigate = { target = it })
            click("招商银行信用卡 2 天后还款")
            assertEquals(PlanningTarget.Statements, target)
        }
    }
}
