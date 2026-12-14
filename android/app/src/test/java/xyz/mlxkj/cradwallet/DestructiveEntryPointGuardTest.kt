package xyz.mlxkj.cradwallet

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 「永久删除」入口的静态守卫（2.7）。
 *
 * 2.7 把卡片的一次性「删除」改成了四态生命周期，并明确规定：
 * **普通卡包、卡片列表、卡片详情页都不得提供永久删除**；永久删除只允许放在
 * 「我的 → 历史卡片」页，且必须手动输入卡号后四位。
 *
 * 这条规则靠人工 review 很容易失守（复制粘贴一个 IconButton 就够了），
 * 而一旦失守，用户几年的账单与还款记录可能被一次误触清掉。所以这里直接**读源码**断言：
 * - 高风险确认框 `DeleteForeverDialog` 只允许被历史卡片页引用；
 * - 卡包与卡片详情页不出现任何直接删除卡片的调用。
 *
 * 它不是单元测试意义上的「行为测试」，但跑在 JVM 上、不依赖设备，
 * 是这条约束最便宜的守门人。
 */
class DestructiveEntryPointGuardTest {

    private val base = File("src/main/java/xyz/mlxkj/cradwallet")

    private fun source(relative: String): String {
        val file = File(base, relative)
        assertTrue("源文件不存在，请检查路径：${file.absolutePath}", file.exists())
        return file.readText()
    }

    @Test
    fun `永久删除确认框只能出现在历史卡片页`() {
        val referencing = base.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filter { it.name != "DeleteForeverDialog.kt" }
            .filter { it.readText().contains("DeleteForeverDialog(") }
            .map { it.name }
            .toList()
        assertTrue(
            "除定义文件外，只有历史卡片页可以引用 DeleteForeverDialog，实际：$referencing",
            referencing == listOf("InactiveCardsScreen.kt")
        )
    }

    @Test
    fun `卡包页不提供永久删除`() {
        val list = source("ui/wallet/CardListScreen.kt")
        assertFalse("卡包页不应再调用删除卡片", list.contains("deleteCard"))
        assertFalse("卡包页不应出现删除卡片入口", list.contains("DeleteForeverDialog"))
        // 长按改为生命周期操作
        assertTrue("卡包页长按应改为暂停 / 冻结 / 注销", list.contains("setLifecycle"))
    }

    @Test
    fun `卡片详情页不提供永久删除`() {
        val detail = source("ui/wallet/CardDetailScreen.kt")
        assertFalse("卡片详情页不应再调用删除卡片", detail.contains("deleteCard"))
        assertFalse("卡片详情页不应出现删除卡片入口", detail.contains("DeleteForeverDialog"))
        assertTrue("卡片详情页应改为注销", detail.contains("closeCard"))
    }

    /**
     * 永久删除卡片**不级联删除**历史账单、还款流水与它独占账户上的头寸。
     *
     * 为什么必须走墓碑：读路径一律过滤 `deletedAt IS NULL`，墓碑与物理删除在界面上
     * 等价，但墓碑保住了「这条曾经存在」的痕迹，也让 `account_positions` 这类
     * 复合主键上的旧行与新行不会相撞。
     *
     * （CardWallet 起 `shared_asset_links` 与 `credit_card_account_members` 都已删除，
     * 因此这里不再断言「为套卡 / 成员关系写墓碑」——没有的东西不需要守。）
     */
    @Test
    fun `永久删除卡片不级联删除历史账单与还款流水`() {
        val repo = source("data/repository/CardRepository.kt")
        // 只取 deleteById 的方法体，避免把文件里其它方法也算进来。
        // 锚点用「`suspend fun deleteById` 开头的这一行到函数闭合」——
        // 不要写死 `(id: Long) {`：3.2.2 起它变成了表达式体
        // （`= database.withTransaction {`），锚点写死会让 `substringAfter`
        // 找不到分隔符而**返回整个文件**，断言于是全部落空却仍然「通过」。
        val deleteBody = repo.substringAfter("suspend fun deleteById")
            .substringBefore("\n    }")
        assertFalse("删除卡片不应删账单", deleteBody.contains("creditCardStatementDao"))
        assertFalse("删除卡片不应删还款流水", deleteBody.contains("statementPaymentDao"))
        assertFalse("删除卡片不应物理删除资产账户", deleteBody.contains("deleteAccount"))
        assertTrue(
            "删除卡片应为卡片本身写墓碑",
            deleteBody.contains("""tombstone("cards",""")
        )
        assertTrue(
            "删除卡片应为它独占账户上的头寸写墓碑",
            // 表名单独成行的写法也要能匹配（格式化后 `tombstone(` 后面可能换行）
            deleteBody.contains("account_positions") &&
                deleteBody.contains("""tombstone(""")
        )
    }
}
