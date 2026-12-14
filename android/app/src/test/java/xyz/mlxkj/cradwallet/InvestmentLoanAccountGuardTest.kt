package xyz.mlxkj.cradwallet

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 编辑投资 / 贷款时，**绝不能新建账户** —— 账户是「钱记在哪儿」，不是表单字段。
 *
 * 这是 [CardEditGuardTest] 那条「编辑不改变归属」的同一类事故，只是发生在
 * 投资与贷款上（2026-09-26 用户实测：招行资产从 8939.62 涨到 16646.08）。
 *
 * 完整链条：
 *
 * 1. 编辑页的表单里没有 `accountId`（`InvestmentFormState` / `LoanFormState`
 *    都不带它 —— 它是数据层的东西，不该让用户填）；
 * 2. 保存时构造的 `Investment(...)` / `Loan(...)` 于是 `accountId = null`；
 * 3. `@Upsert` 是**全字段覆盖** → 库里那条的 `accountId` 被清成 NULL；
 * 4. `syncAccount` 见「没有账户」→ `accountDao.insertAccount(...)` **新建一个**；
 * 5. 旧账户连同它上面的 `INVESTMENT_PRINCIPAL` / `LOAN_PRINCIPAL` 头寸留在原地
 *    没人认领，而资产页是**按账户汇总头寸**的 → 同一笔钱被算两遍。
 *
 * 触发门槛极低：**编辑任意一笔投资 / 贷款都会中招，而且每保存一次就多一个账户**。
 * 所以给两个仓库各钉一条读源码的守卫（行为测试要造完整 Room 库才跑得起来，
 * 而这条约束的后果是「用户钱的事」）。
 */
class InvestmentLoanAccountGuardTest {

    private val base = File("src/main/java/xyz/mlxkj/cradwallet")

    private fun source(relative: String): String {
        val file = File(base, relative)
        assertTrue("源文件不存在，请检查路径：${file.absolutePath}", file.exists())
        return file.readText()
    }

    @Test
    fun `编辑投资必须保住原有账户`() {
        val code = SourceScan.code(source("data/repository/InvestmentRepository.kt"))
        val body = code
            .substringAfter("suspend fun upsert(investment: Investment)")
            .substringBefore("private suspend fun ownedAccountId")

        assertTrue(
            "upsert() 必须显式回填 accountId（`investment.accountId ?: ownedAccountId(...)`）。" +
                "表单不带归属，直接落库会把它清成 NULL，紧接着 syncAccount 就新建账户、" +
                "把原本金头寸留在旧账户上——资产页就把同一笔理财算两遍",
            body.contains("accountId = investment.accountId ?: ownedAccountId(investment.id)")
        )
        assertTrue(
            "回填的来源必须是**库里那一条**，不是表单传进来的值",
            code.contains("id.takeIf { it != 0L }?.let { investmentDao.getById(it)?.accountId }")
        )
        assertFalse(
            "不能再把表单传进来的对象直接 upsert —— 那是这个 bug 的原始写法",
            body.contains("investmentDao.upsert(investment.copy(updatedAt = now))")
        )
        assertTrue(
            "真正的新增（id = 0）仍要能建出账户，别把修复做成「永远不建账户」",
            code.contains("accountDao.insertAccount(")
        )
    }

    @Test
    fun `编辑贷款必须保住原有账户`() {
        val code = SourceScan.code(source("data/repository/LoanRepository.kt"))
        val body = code
            .substringAfter("suspend fun upsert(loan: Loan)")
            .substringBefore("private suspend fun ownedAccountId")

        assertTrue(
            "upsert() 必须显式回填 accountId（`loan.accountId ?: ownedAccountId(...)`）——" +
                "否则每保存一次贷款就多一个账户，负债按账户数翻倍",
            body.contains("accountId = loan.accountId ?: ownedAccountId(loan.id)")
        )
        assertTrue(
            "回填的来源必须是**库里那一条**",
            code.contains("id.takeIf { it != 0L }?.let { loanDao.getById(it)?.accountId }")
        )
        assertFalse(
            "不能再把表单传进来的对象直接 upsert",
            body.contains("loanDao.upsert(loan.copy(updatedAt = now))")
        )
        assertTrue(
            "真正的新增（id = 0）仍要能建出账户",
            code.contains("accountDao.insertAccount(")
        )
    }

    @Test
    fun `两个仓库的新增与编辑必须共用同一条 upsert`() {
        // 分开写「新增」和「编辑」两条路，迟早只修一条。事实也确实如此：
        // 表单不带 accountId 这个毛病，卡、投资、贷款三处是一模一样的形状，
        // 卡那边 6.0.0-7 修了，投资/贷款这边一直漏着。
        // 断言「同一个 upsert 里既回填、又保留建账户的能力」。
        for (repo in listOf("InvestmentRepository.kt", "LoanRepository.kt")) {
            val code = SourceScan.code(source("data/repository/$repo"))
            val body = code
                .substringAfter("suspend fun upsert(")
                .substringBefore("private suspend fun ownedAccountId")
            assertTrue(
                "$repo 的 upsert 必须同时具备「回填旧账户」与「syncAccount 兜底」",
                body.contains("ownedAccountId(") && body.contains("syncAccount(")
            )
        }
    }
}
