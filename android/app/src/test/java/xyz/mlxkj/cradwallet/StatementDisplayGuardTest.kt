package xyz.mlxkj.cradwallet

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 信用卡账单页「这笔账记在谁名下」的显示守卫。
 *
 * ## 为什么需要这一条
 *
 * 1.4 把账单主体改成了 `subjectType`（`ACCOUNT` / `CARD`），但界面上的卡名快照
 * （`cardNameSnapshot`）是 1.3 之前的产物：它本来是「出账的是哪张卡」的留痕，
 * 结果被摆在了账户名下面，于是**账户级账单看起来像是某张卡的账**。用户 2026-11-21
 * 的反馈原话是「依旧会显示招商银行运通工程师卡，似乎是快照」——他看到的正是这一行。
 *
 * 这类问题靠人工 review 发现不了：数据是对的、账户级断言也是对的，错的是
 * **界面把两条不同含义的信息摆在一起**。所以这里把「哪种账单显示哪一行」钉成断言。
 */
class StatementDisplayGuardTest {

    private val base = File("src/main/java/xyz/mlxkj/cradwallet")

    private fun source(relative: String): String {
        val file = File(base, relative)
        assertTrue("源文件不存在，请检查路径：${file.absolutePath}", file.exists())
        return file.readText()
    }

    private fun screen(): String = source("ui/statement/CreditCardStatementScreen.kt")

    /** 取两个锚点之间的可执行代码（剥注释）。 */
    private fun slice(code: String, start: String, end: String): String {
        val from = code.indexOf(start)
        assertTrue("找不到起点：$start", from >= 0)
        val to = code.indexOf(end, from + start.length)
        assertTrue("找不到终点：$end", to > from)
        return code.substring(from, to)
    }

    /**
     * ① 账户级账单：**不出现任何具体卡名**。
     *
     * 判断依据只用 `isAccountLevel`，不能退回「账户名查不到就用卡名兜底」——
     * 那正是 1.3 的做法，账户被删之后整段历史都会挂回某张卡。
     */
    @Test
    fun `账户级账单不显示具体卡名`() {
        val screen = screen()
        assertTrue(
            "卡片上的卡名/尾号必须只在按卡账单上出现",
            screen.contains(
                "if (!statement.isAccountLevel && statement.cardNameSnapshot.isNotBlank())"
            )
        )

        // statementOwnerLabel 的账户分支里不许出现卡名快照。
        val code = SourceScan.code(screen)
        val accountBranch = slice(
            code,
            "if (statement.isAccountLevel) {",
            "return snapshotLabel(statement, cardNames)"
        )
        assertFalse(
            "账户级账单的归属条里不许出现 cardNameSnapshot——它只是写入时的留痕，不是主体",
            accountBranch.contains("cardNameSnapshot")
        )
        assertTrue(
            "账户名查不到时要退回机构名，而不是退回卡名",
            accountBranch.contains("institutionSnapshot")
        )
    }

    /** ② 按卡账单：卡名必须还在。去掉它是另一种错——用户不知道自己记在谁名下。 */
    @Test
    fun `按卡账单仍然显示卡名与尾号`() {
        val code = SourceScan.code(screen())
        val body = slice(code, "private fun snapshotLabel(", "private fun formatDateTime")
        assertTrue("按卡账单的文案要带卡名", body.contains("cardNameSnapshot"))
        assertTrue("按卡账单的文案要带尾号", body.contains("尾号"))
        assertTrue("卡面与快照都查不到时退回机构名，不能返回空", body.contains("institutionSnapshot"))
    }

    /**
     * ③ 「卡注销了」只能作为**按卡账单**的附加说明。
     *
     * 账户级账单在成员卡注销后照常有效：主体是账户，不是那张卡。1.3 的错误标记
     * 正是「卡片已注销」——它让用户以为整段历史作废了。
     */
    @Test
    fun `账户级账单不因出账卡注销而失效`() {
        val code = SourceScan.code(screen())
        assertTrue(
            "「出账卡已注销」只能挂在按卡账单上",
            code.contains("if (!statement.isAccountLevel && cards.none { it.id == statement.cardId })")
        )
        assertFalse(
            "文案是「出账卡已注销」：它说的是那张留痕的卡，不是这笔账",
            code.contains("Text(\"卡片已注销\"")
        )
    }

    /**
     * ④ 录入界面只写「这笔账记在谁名下」，不解释实现。
     *
     * 用户 2026-11-21：「把那个什么：这笔账单属于账户····不改写它，这种 AI 提示语都去掉」。
     * 这些句子描述的是**数据怎么存**，对录账的人没有用；而且它们会被当成免责声明读，
     * 反而让人怀疑自己改坏了什么。
     */
    @Test
    fun `账单录入界面不解释归属是怎么存的`() {
        val screen = screen()
        listOf(
            "不改写它",
            "记录时的快照",
            "账单归属是记录时的快照",
            "只能保留历史并标记还清",
            "账单归属是记录时的",
        ).forEach { phrase ->
            assertFalse("界面里不该再出现这句解释：「$phrase」", screen.contains(phrase))
        }
        // RecordedOwner 只剩一行主体文字。
        val body = slice(SourceScan.code(screen), "private fun RecordedOwner(", "private fun SubjectPicker(")
        assertTrue("主体只显示一行文字", body.contains("Text(owner"))
        assertFalse("不许再跟一段说明文字", body.contains("Column(verticalArrangement"))
    }
}
