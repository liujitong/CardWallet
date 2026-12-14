package xyz.mlxkj.cradwallet

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 「多张卡共用一个账户」的移出入口守卫。
 *
 * ## 这次盯的是什么
 *
 * `detachCard()` 从很早就在 `CreditAccountRepository` 里实现了，但**全项目没有任何
 * 界面调用它**——用户把两张卡关联之后就再也移不出来，只能改数据库。
 * 功能写了 ≠ 用户能用得到，这类「没有入口的实现」靠人工 review 发现不了，
 * 所以这里直接读源码把「入口存在」钉成断言。
 *
 * 顺带把移出的几条不变量也钉住（顺序、墓碑、金额上限），它们一旦被改坏，
 * 表现都是「金额凭空多出来」或者「卡指向一个不存在的账户」。
 */
class AccountManagementGuardTest {

    private val base = File("src/main/java/xyz/mlxkj/cradwallet")

    private fun source(relative: String): String {
        val file = File(base, relative)
        assertTrue("源文件不存在，请检查路径：${file.absolutePath}", file.exists())
        return file.readText()
    }

    /** 取某个函数体的可执行代码（剥注释后按函数名截段）。 */
    private fun bodyOf(fileText: String, signature: String, nextSignature: String): String {
        val code = SourceScan.code(fileText)
        val start = code.indexOf(signature)
        assertTrue("找不到函数：$signature", start >= 0)
        val end = code.indexOf(nextSignature, start)
        assertTrue("找不到函数的结尾（$nextSignature）", end > start)
        return code.substring(start, end)
    }

    @Test
    fun `账户管理页在基础资料与服务里有入口`() {
        val nav = source("ui/navigation/NavGraph.kt")
        assertTrue("导航图必须挂上账户管理页", nav.contains("AccountManagementScreen("))
        assertTrue("导航图必须跳到账户管理路由", nav.contains("NavRoute.ACCOUNT_MANAGEMENT"))

        // 入口必须落在「基础资料与服务」这个菜单里，而不是随便某个页面。
        val menuStart = nav.indexOf("composable(NavRoute.REFERENCE_SERVICES)")
        assertTrue("找不到基础资料与服务的 composable", menuStart >= 0)
        val menuEnd = nav.indexOf("composable(", menuStart + 10)
        val menu = nav.substring(menuStart, menuEnd)
        assertTrue("「基础资料与服务」里必须有「账户管理」这一项", menu.contains("账户管理"))
    }

    @Test
    fun `移出与加入都有界面调用点（不再是没有入口的实现）`() {
        val vm = SourceScan.code(source("ui/profile/AccountManagementViewModel.kt"))
        assertTrue("移出必须有调用点", vm.contains("creditAccountRepository.detachFromShared("))
        assertTrue("加入必须有调用点", vm.contains("creditAccountRepository.joinAccount("))
        assertTrue("列出共享账户必须有调用点", vm.contains("creditAccountRepository.sharedAccounts()"))
    }

    @Test
    fun `共享账户的判定：银行统一账户、多卡共用或空账户，并排除遗留统一账户`() {
        val repo = source("data/repository/CreditAccountRepository.kt")
        val body = bodyOf(
            repo,
            "suspend fun sharedAccounts()",
            "suspend fun joinCandidatesFor",
        )
        // 2026-09-26 改：判据从「≥2 张卡」放宽成「≠1 张卡」。
        //
        // 起因是中国银行的归属错位——万事达卡挂错了账户，而它该去的那个账户空着；
        // 原来的「≥2 张卡」把空账户挡在门外，用户在页面上**根本看不到**它，
        // 于是永远没法把卡放回去。
        //
        // 2026-10-05 再改：**银行级统一账户也要进来**。此前他们被整类排除（理由是
        // 「那边由银行管理页的开关负责」），结果招商银行明明是统一账户行，
        // 账户管理里却根本找不到它。现在三类账户进页面：银行统一账户、多卡共用、
        // 0 张卡（还没放卡的落点）；唯独 1 张卡的账户不列——那是按卡管理的正常形态。
        assertTrue(
            "必须排除「恰好 1 张卡」的账户（按卡管理的正常形态，不该在这页出现）",
            body.contains("!= 1")
        )
        assertFalse(
            "不能再退回「>= 2 张卡」：那会把空账户挡在门外，归属就再也修不回来",
            body.contains(">= 2")
        )
        assertTrue(
            "银行级统一账户必须能出现在这里（否则招行这类统一账户行整行缺席）",
            body.contains("it.institutionCode in unifiedBanks")
        )
        assertFalse(
            "不能再整类排除统一账户——那正是招商银行找不到的原因",
            body.contains("!in unifiedBanks")
        )
        assertTrue(
            "只列信用卡账户：存款/贷款/投资账户不该出现在「卡与账户归属」管理里",
            body.contains("TYPE_CREDIT")
        )
        assertTrue(
            "遗留的银行级统一账户（银行已非统一模式、零成员卡）要从列表里排除",
            body.contains("it.id !in legacy")
        )
    }

    /**
     * 遗留银行级统一账户的**泛化判据**：不能写成「凡是 PER_CARD 银行就清掉它所有账户」。
     *
     * 2026-10-05 用户裁定：未开启银行级统一结算的银行不得保留银行级统一账户。
     * 但单卡账户（工行账户 22 名下还挂着卡 11）、存款、贷款、投资和合法的局部共享
     * （工行账户 11 名下的 World奋斗 卡）都必须原样保留——判据必须建立在
     * **账户类别 + 命名来源 + 有没有成员卡** 上，而不是账户数量或银行模式本身。
     */
    @Test
    fun `遗留统一账户的判据建立在类别与成员卡上，不是按银行一刀切`() {
        val repo = SourceScan.code(source("data/repository/CreditAccountRepository.kt"))
        val body = bodyOf(
            repo,
            "internal fun legacyUnifiedAccountIds(",
            "data class ManagedCard(",
        )
        assertTrue("只认信用卡账户", body.contains("FinancialAccount.TYPE_CREDIT"))
        assertTrue("必须确实没有成员卡", body.contains("it.id !in memberAccountIds"))
        assertTrue(
            "必须是「银行级统一账户」那种命名——单卡自有账户即使被搬空也是合法落点",
            body.contains("FinancialAccount.defaultName(it.institutionName)")
        )
        assertTrue("银行已经不是统一模式才算遗留", body.contains("it.institutionCode !in unifiedBankCodes"))
        assertFalse(
            "不能按银行一刀切删掉它所有账户",
            body.contains("DELETE FROM financial_accounts WHERE institutionCode")
        )
    }

    /** 银行级统一账户的成员不能单张移出：那会把统一结算拆成一卡一账户。 */
    @Test
    fun `统一账户成员不允许逐张移出`() {
        val repo = source("data/repository/CreditAccountRepository.kt")
        val body = bodyOf(
            repo,
            "suspend fun detachFromShared",
            "private suspend fun movePositionsInto",
        )
        assertTrue(
            "移出前必须挡住银行级统一账户的成员",
            body.contains("require(bank?.creditAccountMode != Bank.CARD_MODE_UNIFIED)")
        )
    }

    @Test
    fun `移出时先建自有账户再改归属外键`() {
        val repo = source("data/repository/CreditAccountRepository.kt")
        val body = bodyOf(
            repo,
            "suspend fun detachFromShared",
            "private suspend fun movePositionsInto",
        )
        val insertAt = body.indexOf("dao.insertAccount(")
        val setAt = body.indexOf("cardDao.setAccountId(cardId, ownId, now)")
        assertTrue("必须先给卡建自己的账户", insertAt >= 0)
        assertTrue("必须把外键改指新账户", setAt >= 0)
        assertTrue(
            "顺序不能反：外键先指过去的话，中间态里卡会指向一个还不存在的账户",
            insertAt < setAt
        )
        // 日期必须沿用共享账户：这些卡加入时就把日期让给了账户，读 card.billingDay 是 null。
        assertTrue("自有账户的账单日要沿用共享账户", body.contains("billingDay = shared.billingDay"))
        assertTrue("自有账户的还款日要沿用共享账户", body.contains("repaymentDay = shared.repaymentDay"))
    }

    /**
     * 已注销的卡**不再作为账户成员**出现，也不能被移出 / 加入（2026-11-21 用户第 4 点）。
     *
     * 原来的 `sharedAccounts()` 把 `cards.accountId` 上的卡整列出来，注销的也照列，
     * 于是「账户管理」里能看到一张死卡，还能对它点「移出」——移出会替它新建一个
     * 自有账户、把头寸和账单搬过去，等于凭空复活一张注销卡。
     *
     * 判据不能写死成「列表长度」：要按**在用的卡**过滤，注销的只留一个计数，
     * 让界面能区分「还没放卡」和「卡都注销了」。
     */
    @Test
    fun `已注销的卡不作为账户成员也不参与移出加入`() {
        val repo = source("data/repository/CreditAccountRepository.kt")
        val list = bodyOf(
            repo,
            "suspend fun sharedAccounts()",
            "suspend fun joinCandidatesFor",
        )
        assertTrue(
            "成员列表必须只取在用的卡",
            list.contains("filter { it.lifecycleStatus != Card.LIFECYCLE_CLOSED }")
        )
        assertTrue(
            "注销的卡要留一个计数给界面（区分「还没放卡」和「卡都注销了」）",
            list.contains("closedCardCount = members.size - live.size")
        )

        listOf(
            "suspend fun joinCandidatesFor" to "suspend fun joinAccount",
            "suspend fun shareCandidatesFor" to "suspend fun ensureOwnAccount",
        ).forEach { (start, end) ->
            val body = bodyOf(repo, start, end)
            assertTrue(
                "$start 的候选卡必须排除已注销的卡（否则能把它搬进另一个账户）",
                body.contains("it.lifecycleStatus != Card.LIFECYCLE_CLOSED")
            )
        }

        val detach = bodyOf(repo, "suspend fun detachFromShared", "private suspend fun movePositionsInto")
        assertTrue(
            "移出本身也要挡住注销卡——界面不列它只是第一层，入口还可能来自别处",
            detach.contains("require(card.lifecycleStatus != Card.LIFECYCLE_CLOSED)")
        )
    }

    @Test
    fun `账户管理页对卡都注销的账户只做说明不给操作`() {
        val screen = SourceScan.code(source("ui/profile/AccountManagementScreen.kt"))
        assertTrue(
            "「还没放卡」那句话只在真的没有卡时说——卡都注销了不是「放卡」的落点",
            screen.contains("account.cards.isEmpty() && account.closedCardCount == 0")
        )
        assertTrue(
            "副标题要能显示「卡已注销」这一档",
            screen.contains("account.closedCardCount > 0")
        )
        // 成员行的操作按钮只挂在成员列表上，列表本身已经没有注销卡。
        assertTrue("成员行的移出按钮仍在成员循环里", screen.contains("account.cards.forEach { card ->"))
    }

    @Test
    fun `移出的金额既不能超支也不能物理删除`() {
        val repo = source("data/repository/CreditAccountRepository.kt")
        val body = bodyOf(
            repo,
            "suspend fun detachFromShared",
            "private suspend fun movePositionsInto",
        )
        // 金额是最小单位的整数：整数比较即可，不再需要 0.005 的浮点容差。
        assertTrue("带走金额不能超过账户上的欠款", body.contains("minor(amount, currency) <= currentMinor"))
        assertTrue("原账户要按整数扣减（守恒）", body.contains("val remaining = currentMinor - takeMinor"))
        assertFalse(
            "头寸只能墓碑，绝不物理删除",
            body.contains("DELETE FROM account_positions")
        )
    }
}
