package xyz.mlxkj.cradwallet

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 底部导航栏的守卫：**点哪一栏就落在哪一栏的首页**。
 *
 * 用户 2026-10-14 的原话：「我点击了某个银行的投资，再点击资产页他会跳到投资页，
 * 不太符合我的要求」。根因是切 Tab 时写了 `saveState = true` + `restoreState = true`：
 * Navigation 会把整段 `[资产, 投资详情]` 存下来，再点底部栏时原样还原，
 * 于是用户点「资产」却落在投资详情上。
 *
 * 这条约束**不可能靠行为测试稳定覆盖**（要真的在设备上点四下），
 * 而它坏掉的方式很单一——就是把那两个开关改回 true，所以读源码断言最稳。
 */
class BottomNavGuardTest {

    private val root = File("src/main/java/xyz/mlxkj/cradwallet")

    private fun source(relative: String): String {
        val file = File(root, relative)
        assertTrue("源文件不存在，请检查路径：${file.absolutePath}", file.exists())
        return file.readText()
    }

    private val nav get() = SourceScan.code(source("ui/navigation/BottomNavBar.kt"))

    /** 切 Tab 的导航块：从 `navController.navigate(item.route) {` 到对应的右括号。 */
    private fun switchBlock(): String {
        val text = nav
        val start = text.indexOf("navController.navigate(item.route) {")
        assertTrue("找不到切 Tab 的导航调用", start >= 0)
        val end = text.indexOf("\n                    }", start)
        assertTrue("找不到导航块的结尾", end > start)
        return text.substring(start, end)
    }

    @Test
    fun `切换Tab时不保存被清掉的页面状态`() {
        assertFalse(
            "saveState = true 会把 [当前栏, 子页面] 整段存下来，切回来时还原成子页面",
            switchBlock().contains("saveState = true")
        )
    }

    @Test
    fun `切换Tab时不恢复旧状态`() {
        assertFalse(
            "restoreState = true 会还原上一次这一栏的样子，底部栏必须永远落在首页",
            switchBlock().contains("restoreState = true")
        )
    }

    @Test
    fun `切换Tab仍然清回起点并单实例`() {
        val block = switchBlock()
        assertTrue("仍要清回起点，否则返回栈会无限长", block.contains("popUpTo(navController.graph.startDestinationId)"))
        assertTrue("仍要 singleTop，连点不会叠出同一页", block.contains("launchSingleTop = true"))
    }
}
