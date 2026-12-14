package xyz.mlxkj.cradwallet

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 弹窗表单的**失败原因必须钉在滚动区之外**。
 *
 * 1.1 为了不让键盘盖住「保存」，把弹窗表单收进 `DialogFormMaxHeight`(400dp) 的
 * `verticalScroll` 里。副作用是：**表单底部的行会被折到滚动区外**，而校验失败的
 * 提示原本就是滚动列的最后一行。
 *
 * 后果（2026-09-26 AVD 复现，用户原话「我创建不了新的账单」）：
 * 打开「新增账单」→ 填好主体和月份 → 忘了填金额 → 点「保存」→
 * **界面一动不动**（弹窗不关、按钮还在），报错其实已经写进状态，只是被折在
 * 滚动区底部看不见。用户只会以为「保存没反应 / 创建不了」。
 *
 * 所以约定：`error` 文本渲染在 `verticalScroll` 那一层**外面**，紧贴按钮。
 * 这条约束的后果是「用户能不能知道自己做错了什么」，用行为测试要开 AVD，
 * 这里钉成读源码的守卫。
 */
class DialogErrorVisibilityGuardTest {

    private val base = File("src/main/java/xyz/mlxkj/cradwallet")

    private fun source(relative: String): String {
        val file = File(base, relative)
        assertTrue("源文件不存在，请检查路径：${file.absolutePath}", file.exists())
        return file.readText()
    }

    /**
     * 截出**目标弹窗**那段源码。
     *
     * 一个文件里往往有多个 `AlertDialog`（账单页就有编辑/还款/流水三个），
     * 所以不能拿「第一个 `AlertDialog(`」当锚——那会锚到还款弹窗上，
     * `verticalScroll` 直接找不到。
     *
     * 锚点必须**只在本弹窗里出现一次**，否则 `lastIndexOf` 会锚到别处：
     * 日历页的「添加资金事项」在顶部按钮上也有一份，用它会截到按钮那段。
     * 这里统一用弹窗标题里那个只在 `else` 分支出现的「编辑…」文案。
     */
    private fun dialogBody(relative: String, uniqueText: String): String {
        val code = SourceScan.code(source(relative))
        val anchor = code.indexOf(uniqueText)
        assertTrue("$relative：找不到独有文案「$uniqueText」，守卫失效了", anchor >= 0)
        val start = code.lastIndexOf("AlertDialog(", anchor)
        assertTrue("$relative：「$uniqueText」前面没有 AlertDialog(，守卫失效了", start >= 0)
        val end = code.indexOf("confirmButton", start)
        assertTrue("$relative：这段弹窗里找不到 confirmButton，守卫失效了", end > start)
        return code.substring(start, end)
    }

    /**
     * 用**大括号深度**判断 `error?.let` 是否落在 `verticalScroll` 那个 Column 里。
     *
     * `verticalScroll` 出现时的深度记作 D；该 Column 的内容在深度回落到 D 时结束。
     * `error?.let` 的深度若 **> D**，说明它还在滚动列里面（违规）；
     * **<= D** 才算挪出去了。
     *
     * 为什么不按「最后一个 `}\n`」猜边界：Compose 里大括号与换行的组合千变万化，
     * 猜边界会把正确写法判成错的。数深度是精确的。
     */
    private fun assertErrorOutsideScroll(relative: String, uniqueText: String, label: String) {
        val body = dialogBody(relative, uniqueText)

        val errorIndex = body.indexOf("error?.let")
        assertTrue("$label：找不到 error?.let，守卫失效了，请检查源码形状", errorIndex >= 0)
        val scrollIndex = body.indexOf("verticalScroll")
        assertTrue("$label：找不到 verticalScroll，守卫失效了，请检查源码形状", scrollIndex >= 0)

        val scrollDepth = depthAt(body, scrollIndex)
        val errorDepth = depthAt(body, errorIndex)

        assertTrue(
            "$label：校验失败的原因必须渲染在 DialogFormMaxHeight+verticalScroll 那一层**外面**" +
                "（error 深度 $errorDepth 必须 ≤ 滚动列深度 $scrollDepth）。" +
                "留在滚动列里 = 表单内容一超长报错就被折到看不见的地方，" +
                "用户点「保存」看不到任何反应，会以为「创建不了账单」（2026-09-26 AVD 复现）",
            errorDepth <= scrollDepth
        )
    }

    /** 从串首数到 `index` 处，净大括号深度。 */
    private fun depthAt(s: String, index: Int): Int {
        var depth = 0
        for (i in 0 until index) {
            when (s[i]) {
                '{' -> depth++
                '}' -> depth--
            }
        }
        return depth
    }

    @Test
    fun `账单弹窗的报错必须钉在滚动区外`() {
        assertErrorOutsideScroll(
            "ui/statement/CreditCardStatementScreen.kt",
            "\"编辑月度账单\"",
            "账单弹窗"
        )
    }

    @Test
    fun `日历弹窗的报错必须钉在滚动区外`() {
        assertErrorOutsideScroll(
            "ui/planning/CalendarScreen.kt",
            "\"编辑资金事项\"",
            "日历弹窗"
        )
    }

    @Test
    fun `账单弹窗的保存按钮必须保持可点`() {
        // 报错能看见的前提是「按钮点得下去」：按钮一旦 disabled，用户连失败原因
        // 都触发不出来。（还款弹窗走的是另一条路——用 enabled 直接拦住非法输入，
        // 但账单表单的非法组合太多，逐个 disable 说不清原因，所以这里必须保持可点、
        // 由钉住的 error 文案解释。）
        val code = SourceScan.code(source("ui/statement/CreditCardStatementScreen.kt"))
        // 从编辑弹窗的 confirmButton 起、到它自己的 dismissButton 止——
        // 只圈这一段，避免把后面还款弹窗的 enabled 一起算进来。
        val saveButton = code
            .substringAfter("\"编辑月度账单\"")
            .substringAfter("confirmButton")
            .substringBefore("dismissButton")
        assertTrue(
            "没能圈出保存按钮那一段，守卫失效了（请检查源码形状）",
            saveButton.contains("Text(\"保存\")")
        )
        assertFalse(
            "账单弹窗的「保存」不能加 enabled= 条件：非法输入要靠按钮上方那行 error 说清楚，" +
                "disable 掉按钮只会让用户以为「点了没反应」",
            saveButton.contains("enabled")
        )
    }
}
