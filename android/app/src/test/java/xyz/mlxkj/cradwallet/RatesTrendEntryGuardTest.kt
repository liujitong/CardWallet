package xyz.mlxkj.cradwallet

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 「汇率走势」这道入口的守卫。
 *
 * 项目里有一条反复被验证的教训：**功能写了 ≠ 用户能用得到**。
 * 页面、ViewModel、导航路由都齐了，但「我的」页上没有那一行，用户就永远发现不了。
 * 所以这里钉三件事：
 *
 * 1. 「我的」页有「汇率走势」与「汇率 API 设置」两个一级入口，且**相邻**——
 *    看不到走势的人第一反应就是「数据源是不是没配」，设置必须伸手能够到；
 * 2. 导航把两个回调接到对应路由上（少一个就是死入口）；
 * 3. 走势页本身只读：不出现任何写库 / 保存 / 缓存调用。
 */
class RatesTrendEntryGuardTest {

    private val root = File("src/main/java/xyz/mlxkj/cradwallet")

    private fun source(relative: String): String {
        val file = File(root, relative)
        assertTrue("源文件不存在，请检查路径：${file.absolutePath}", file.exists())
        return file.readText()
    }

    @Test
    fun `我的页有汇率走势与汇率设置两个一级入口且相邻`() {
        val profile = SourceScan.code(source("ui/profile/ProfileScreen.kt"))
        val trendAt = profile.indexOf("MenuEntry(\"汇率走势\"")
        val settingsAt = profile.indexOf("MenuEntry(\"汇率 API 设置\"")
        assertTrue("「我的」页必须有「汇率走势」一级入口", trendAt >= 0)
        assertTrue("汇率设置必须跟着前置，否则用户看不到走势会以为没配数据源", settingsAt >= 0)
        assertTrue(
            "两个入口必须相邻：隔着一堆无关菜单就等于没前置",
            trendAt >= 0 && settingsAt >= 0 &&
                profile.substring(minOf(trendAt, settingsAt), maxOf(trendAt, settingsAt))
                    .count { it == '\n' } <= 3
        )
    }

    @Test
    fun `导航把两个入口接到各自的路由`() {
        val nav = SourceScan.code(source("ui/navigation/NavGraph.kt"))
        assertTrue(
            "「我的」页的汇率走势回调必须接到 FX_RATES_TREND",
            nav.contains("onFxRatesTrend = { navController.navigate(NavRoute.FX_RATES_TREND) }")
        )
        assertTrue(
            "「我的」页的汇率设置回调必须接到 FX_SETTINGS",
            nav.contains("onFxSettings = { navController.navigate(NavRoute.FX_SETTINGS) }")
        )
        assertTrue(
            "必须真的注册 FX_RATES_TREND 这个目的地",
            nav.contains("composable(NavRoute.FX_RATES_TREND)")
        )
        assertTrue(
            "走势页要能跳到汇率设置（取不到汇率时用户有下一步）",
            nav.contains("onOpenFxSettings = { navController.navigate(NavRoute.FX_SETTINGS) }")
        )
    }

    @Test
    fun `汇率设置不再埋在基础资料与服务里`() {
        // 「前置」的意思是**搬上来**，不是复制一份：同一个页面留两个入口，
        // 下次改入口时一定会漏改其中一个。
        val nav = SourceScan.code(source("ui/navigation/NavGraph.kt"))
        val menu = nav.substringAfter("composable(NavRoute.REFERENCE_SERVICES)")
            .substringBefore(")) { navController.popBackStack() }")
        assertFalse(
            "基础资料与服务里不该再保留汇率 API 设置（它已经前置到「我的」页）",
            menu.contains("FX_SETTINGS")
        )
    }

    @Test
    fun `走势页只读不写任何缓存`() {
        val code = SourceScan.code(source("ui/fx/RatesTrendScreen.kt")) +
            SourceScan.code(source("ui/fx/RatesTrendViewModel.kt"))
        assertFalse("走势页不该写数据库", code.contains("dao.") || code.contains("database."))
        assertFalse("1.3 起没有汇率缓存表，不该再出现 FxRateCache", code.contains("FxRateCache"))
        // 实时报价只从 ExchangeRateRepository 拿：它是进程内缓存 + 数据源，不落库。
        assertTrue("实时汇率必须走 ExchangeRateRepository", code.contains("exchangeRates."))
    }
}
