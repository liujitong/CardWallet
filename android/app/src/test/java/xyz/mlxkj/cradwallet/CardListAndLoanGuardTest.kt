package xyz.mlxkj.cradwallet

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 6.0.0-9 用户实测报的四个问题的守卫。
 *
 * 它们有一个共同点：**都不是崩溃**，而是「界面上看起来少了一块 / 点错地方」，
 * 行为测试很难稳定覆盖（要造完整库 + 驱动界面），读源码断言反而最稳。
 */
class CardListAndLoanGuardTest {

    private val base = File("src/main/java/xyz/mlxkj/cradwallet")

    private fun source(relative: String): String {
        val file = File(base, relative)
        assertTrue("源文件不存在，请检查路径：${file.absolutePath}", file.exists())
        return file.readText()
    }

    /**
     * 贷款/投资「不在负债/资产里」：只写业务条款、不建账户与头寸。
     *
     * 金额只有 `account_positions` 一个来源，`loans` / `investments` 从 DB 28 起
     * 只是业务条款表。只写本表 = 这笔钱在资产页根本不出现（6.0.0-8 用户实测：
     * 「新增个贷款，你会发现贷款不计算在负债之内」）。
     */
    @Test
    fun `贷款与投资新增时必须建账户并写头寸`() {
        val loan = SourceScan.code(source("data/repository/LoanRepository.kt"))
        val loanUpsert = loan
            .substringAfter("suspend fun upsert")
            .substringBefore("suspend fun deleteById")
        assertTrue("贷款 upsert 必须建账户", loanUpsert.contains("insertAccount("))
        assertTrue(
            "贷款 upsert 必须写 LOAN_PRINCIPAL 头寸（金额只有这一条来源）",
            loanUpsert.contains("AccountPosition.TYPE_LOAN_PRINCIPAL")
        )
        assertTrue("建完账户要把 accountId 回写到贷款上", loanUpsert.contains("accountId = newId"))

        val invest = SourceScan.code(source("data/repository/InvestmentRepository.kt"))
        val investUpsert = invest
            .substringAfter("suspend fun upsert")
            .substringBefore("suspend fun deleteById")
        assertTrue("投资 upsert 必须建账户", investUpsert.contains("insertAccount("))
        assertTrue(
            "投资 upsert 必须写 INVESTMENT_PRINCIPAL 头寸",
            investUpsert.contains("AccountPosition.TYPE_INVESTMENT_PRINCIPAL")
        )

        // 删除时也要清账户与头寸：只墓碑业务行的话，本金还挂在负债里。
        assertTrue(
            "删除贷款要连账户一起墓碑",
            loan.substringAfter("suspend fun deleteById").contains("financial_accounts")
        )
        assertTrue(
            "删除投资要连账户一起墓碑",
            invest.substringAfter("suspend fun deleteById").contains("financial_accounts")
        )
    }

    /** 资产页挑「代表卡」必须只认正 id，展示与点击也要是同一张卡。 */
    @Test
    fun `资产页代表卡只从正id里挑`() {
        val vm = SourceScan.code(source("ui/asset/AssetViewModel.kt"))
        assertTrue(
            "head 与 ownerCardId 都必须过滤掉非正 id",
            vm.contains("val head = members.firstOrNull { it.id > 0L }")
        )
    }

    /**
     * 多张卡共用一个账户时，卡片块点开要看**账户**，不是某一张卡。
     *
     * 这一块标题就是账户名、副标题写着「N 张卡共用此账户」，代表整个账户；
     * 以前一律跳「代表卡」的详情，用户看到的是「点开招商银行个人消费账户，
     * 弹出来的却是运通工程师卡」（6.0.0-8 实测）。
     */
    @Test
    fun `多卡共用账户时点卡片块要进账户详情`() {
        val screen = SourceScan.code(source("ui/asset/AssetScreen.kt"))
        val branch = screen.substringAfter("items(cardGroups, key =")
        assertTrue("共用账户要走 onOpenAccount", branch.contains("group.shared -> onOpenAccount("))
        assertTrue("单卡才走卡片详情", branch.contains("onCardClick(group.ownerCardId)"))

        val nav = SourceScan.code(source("ui/navigation/NavGraph.kt"))
        assertTrue(
            "导航要把 onOpenAccount 接到账户详情页",
            nav.contains("onOpenAccount = { navController.navigate(NavRoute.creditAccountDetail(it)) }")
        )
    }

    /** 卡片详情页不再有「实体卡面」区块（每张卡只有一个卡面，与基本信息重复）。 */
    @Test
    fun `卡片详情页不再显示实体卡面栏`() {
        val screen = SourceScan.code(source("ui/wallet/CardDetailScreen.kt"))
        assertFalse(
            "「实体卡面」区块已按要求移除",
            screen.contains("""InfoSection("实体卡面")""")
        )
    }
}
