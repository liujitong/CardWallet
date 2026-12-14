package xyz.mlxkj.cradwallet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.mlxkj.cradwallet.data.entity.AccountPosition
import xyz.mlxkj.cradwallet.data.entity.Bank
import xyz.mlxkj.cradwallet.data.entity.Card
import xyz.mlxkj.cradwallet.data.entity.CardType
import xyz.mlxkj.cradwallet.data.entity.FinancialAccount
import xyz.mlxkj.cradwallet.data.repository.isSettledForeignDebt
import xyz.mlxkj.cradwallet.data.repository.legacyUnifiedAccountIds

/**
 * 2026-10-05 用户裁定的两条**金额级**规则。
 *
 * 它们是纯函数（不吃 Room、不吃 UI），所以在这里用真实源库的形状把边界钉死——
 * 这两条一旦走偏，表现都是「钱凭空少了」或「钱凭空多了」，而且在界面上看不出来。
 */
class LegacyAccountAndForeignDebtTest {

    private fun account(
        id: Long,
        institutionCode: String = "ICBC",
        institutionName: String = "中国工商银行",
        name: String = "World奋斗卡统一账户",
        type: String = FinancialAccount.TYPE_CREDIT,
        baseCurrency: String = "CNY",
    ) = FinancialAccount(
        id = id,
        institutionCode = institutionCode,
        institutionName = institutionName,
        name = name,
        accountType = type,
        baseCurrency = baseCurrency,
    )

    private fun debt(
        accountId: Long,
        currency: String,
        amountMinor: Long?,
        confirmed: Boolean = true,
        type: String = AccountPosition.TYPE_DEBT,
    ) = AccountPosition(
        accountId = accountId,
        positionType = type,
        currency = currency,
        amountMinor = amountMinor,
        confirmed = confirmed,
        updatedAt = 1L,
    )

    // ------------------------------------------------ 已确认的零外币欠款

    @Test
    fun `本位币之外、已确认、正好为 0 的欠款要物理移除`() {
        assertTrue(isSettledForeignDebt(debt(11, "JPY", 0L), account(11)))
        assertTrue(isSettledForeignDebt(debt(11, "USD", 0L), account(11)))
    }

    @Test
    fun `本位币已确认的 0 要保留`() {
        assertFalse(
            "本位币的 0 表达「本位币已结清」，不能被当成该清理的残留",
            isSettledForeignDebt(debt(11, "CNY", 0L), account(11))
        )
    }

    @Test
    fun `未知金额不等于 0`() {
        assertFalse("NULL = 未知，绝不等于 0", isSettledForeignDebt(debt(11, "JPY", null), account(11)))
        assertFalse("未确认的行也不算已结清", isSettledForeignDebt(debt(11, "JPY", 0L, confirmed = false), account(11)))
    }

    @Test
    fun `负余额与非零外币都不能删`() {
        assertFalse("负余额是溢缴款", isSettledForeignDebt(debt(11, "JPY", -1L), account(11)))
        assertFalse("非零外币欠款是真实负债", isSettledForeignDebt(debt(11, "USD", 969L), account(11)))
    }

    @Test
    fun `只认欠款，不动存款本金和估值`() {
        listOf(
            AccountPosition.TYPE_DEPOSIT,
            AccountPosition.TYPE_LOAN_PRINCIPAL,
            AccountPosition.TYPE_INVESTMENT_PRINCIPAL,
            AccountPosition.TYPE_INVESTMENT_VALUE,
        ).forEach { type ->
            assertFalse(
                "$type 的 0 不归这条规则管",
                isSettledForeignDebt(debt(11, "USD", 0L, type = type), account(11))
            )
        }
    }

    @Test
    fun `账户不存在时不清理`() {
        assertFalse(isSettledForeignDebt(debt(11, "JPY", 0L), null))
    }

    /** 币种比较走归一化：手写的小写 `usd` 与库里的 `USD` 是同一个币种。 */
    @Test
    fun `币种比较不区分大小写`() {
        assertTrue(isSettledForeignDebt(debt(11, "usd", 0L), account(11)))
        assertFalse(
            "本位币同样是归一化后比较，不能被大小写差异骗过去",
            isSettledForeignDebt(debt(11, "cny", 0L), account(11))
        )
    }

    // ------------------------------------------------ 遗留的银行级统一账户

    /** 源库里两个「XX个人消费账户」：只有中行那个没有成员卡。 */
    private val srcAccounts = listOf(
        account(6, "CMB", "招商银行", "招商银行个人消费账户"),
        account(7, "BOC", "中国银行", "长城BOC-AI信用卡"),
        account(8, "BOC", "中国银行", "长城万事达金卡数字版"),
        account(11, "ICBC", "中国工商银行", "World奋斗卡统一账户"),
        account(22, "ICBC", "中国工商银行", "中国工商银行个人消费账户"),
        account(23, "BOC", "中国银行", "中国银行个人消费账户"),
        account(12, "BOC", "中国银行", "中国银行存款账户", type = FinancialAccount.TYPE_DEPOSIT),
        account(25, "CDB", "国家开发银行", "国家开发银行 · 国家助学贷款", type = FinancialAccount.TYPE_LOAN),
    )

    private fun card(id: Long, institution: String, accountId: Long?) = Card(
        id = id,
        institution = institution,
        cardType = CardType.CREDIT,
        accountId = accountId,
    )

    private val srcCards = listOf(
        card(5, "中国银行", 7),
        card(6, "中国银行", 8),
        card(8, "中国工商银行", 11),
        card(11, "中国工商银行", 22),
        card(20, "中国工商银行", 11),
        card(12, "招商银行", 6),
        card(13, "招商银行", 6),
        card(14, "招商银行", 6),
        card(19, "招商银行", 6),
    )

    @Test
    fun `源库里只有中行账户 23 是遗留统一账户`() {
        val legacy = legacyUnifiedAccountIds(
            srcAccounts, srcCards, unifiedBankCodes = setOf("CMB")
        )
        assertEquals(setOf(23L), legacy)
        assertFalse(
            "工行账户 22 名下挂着卡 11，是正常的信用卡账户，不能当遗留清掉",
            22L in legacy
        )
        assertFalse("统一模式银行的账户本来就是正常的统一账户主体", 6L in legacy)
        assertFalse("合法的卡片共享账户（有成员卡）不动", 11L in legacy)
    }

    @Test
    fun `存款贷款投资账户永远不是遗留统一账户`() {
        // 就算名字恰好是「XX个人消费账户」，非信用卡账户也一律不归这条规则管。
        val odd = listOf(
            account(90, "ICBC", "中国工商银行", "中国工商银行个人消费账户", FinancialAccount.TYPE_DEPOSIT),
            account(91, "ICBC", "中国工商银行", "中国工商银行个人消费账户", FinancialAccount.TYPE_LOAN),
            account(92, "ICBC", "中国工商银行", "中国工商银行个人消费账户", FinancialAccount.TYPE_INVESTMENT),
        )
        assertTrue(legacyUnifiedAccountIds(odd, emptyList(), setOf("CMB")).isEmpty())
    }

    @Test
    fun `银行改成统一模式后该账户不再是遗留`() {
        assertTrue(
            legacyUnifiedAccountIds(srcAccounts, srcCards, setOf("CMB", "BOC")).isEmpty()
        )
    }
}
