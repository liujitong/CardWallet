package xyz.mlxkj.cradwallet

import org.junit.Assert.*
import org.junit.Test
import xyz.mlxkj.cradwallet.data.entity.AccountPosition
import xyz.mlxkj.cradwallet.data.entity.FinancialAccount
import xyz.mlxkj.cradwallet.ui.asset.calculateTotals
import xyz.mlxkj.cradwallet.ui.asset.CurrencyTotal
import java.math.BigDecimal

/**
 * 资产页的汇总口径。
 *
 * 金额从 CardWallet 起一律是**最小货币单位的整数**（人民币「分」），
 * 因此这里的断言是精确的——不再有「0.1+0.2」那类尾差需要容差。
 * `yuan()` 只负责把「元」写成人能读的样子。
 */
class AssetTotalsTest {

    /** 元 → 分。 */
    private fun yuan(v: Long): Long = v * 100

    /** 一条账户头寸：`(账户 id, 类型, 币种)` 是它业务上的全部坐标。 */
    private fun position(
        accountId: Long,
        type: String,
        currency: String,
        amount: Long?,
        confirmed: Boolean
    ) = AccountPosition(
        accountId = accountId,
        positionType = type,
        currency = currency,
        amountMinor = amount,
        confirmed = confirmed
    )

    private fun account(id: Long, institution: String, currency: String) = FinancialAccount(
        id = id,
        institutionName = institution,
        name = "${institution}账户",
        accountType = FinancialAccount.TYPE_DEPOSIT,
        baseCurrency = currency
    )

    @Test fun separatesCurrenciesAndExcludesPendingAmounts() {
        val rows = listOf(
            position(1, AccountPosition.TYPE_DEPOSIT, "CNY", 100_010L, true),
            position(2, AccountPosition.TYPE_DEBT, "CNY", 20_005L, true),
            position(3, AccountPosition.TYPE_DEBT, "CNY", yuan(500), false),
            position(4, AccountPosition.TYPE_DEPOSIT, "CNY", null, false),
            position(5, AccountPosition.TYPE_DEBT, "USD", -yuan(20), true)
        )
        val totals = calculateTotals(rows)
        assertEquals(2, totals.size)
        // 1000.10 - 200.05：整数上算就是 800.05，不是 800.049999…
        assertEquals("800.05", totals.first().net.toPlainString())
        assertEquals("20.00", totals.last().net.toPlainString())
        assertTrue(calculateTotals(emptyList()).isEmpty())
    }

    /** 同一个账户的两个币种头寸分别进各自的币种汇总，绝不互相折算或冲抵。 */
    @Test fun sameAccountMultipleCurrenciesAreTotalledSeparately() {
        val totals = calculateTotals(listOf(
            position(7, AccountPosition.TYPE_DEBT, "CNY", 114_683L, true),
            position(7, AccountPosition.TYPE_DEBT, "USD", yuan(300), true)
        ))
        assertEquals(listOf("CNY", "USD"), totals.map { it.currency })
        assertEquals("1146.83", totals.first().debts.toPlainString())
        assertEquals("300.00", totals.last().debts.toPlainString())
        assertEquals("人民币", xyz.mlxkj.cradwallet.data.currency.CurrencyCatalog.chineseName("CNY"))
        assertEquals("美元", xyz.mlxkj.cradwallet.data.currency.CurrencyCatalog.chineseName("USD"))
    }

    @Test fun groupsBanksAndSupportsRepaymentAndDirectSet() {
        val deposit = xyz.mlxkj.cradwallet.ui.asset.AssetRow(
            position(1, AccountPosition.TYPE_DEPOSIT, "CNY", yuan(100), true),
            account(1, "银行甲", "CNY")
        )
        val debt = xyz.mlxkj.cradwallet.ui.asset.AssetRow(
            position(2, AccountPosition.TYPE_DEBT, "CNY", yuan(40), true),
            account(2, "银行甲", "CNY")
        )
        val foreign = xyz.mlxkj.cradwallet.ui.asset.AssetRow(
            position(3, AccountPosition.TYPE_DEPOSIT, "USD", yuan(5), true),
            account(3, "银行乙", "CNY")
        )
        val groups = xyz.mlxkj.cradwallet.ui.asset.groupRowsByBank(listOf(deposit, debt, foreign))
        assertEquals(2, groups.size)
        assertEquals(
            6_000L,
            groups.first { it.bankName == "银行甲" }.totals.single().net
                .movePointRight(2).longValueExact()
        )
        // 还款 50 → 4000 分 - 5000 分
        assertEquals(
            -1_000L,
            xyz.mlxkj.cradwallet.data.repository.changedBalance(
                debt.position, "50", xyz.mlxkj.cradwallet.data.repository.BalanceChange.DECREASE
            )
        )
        // 直接设成 10 → 1000 分
        assertEquals(
            1_000L,
            xyz.mlxkj.cradwallet.data.repository.changedBalance(
                deposit.position, "10", xyz.mlxkj.cradwallet.data.repository.BalanceChange.SET
            )
        )
    }

    /** 贷款本金进**负债**一侧，投资本金进**资产**一侧——两者都由头寸直接得出。 */
    @Test fun loanPrincipalIsDebtAndInvestmentPrincipalIsAsset() {
        val totals = calculateTotals(
            listOf(
                position(1, AccountPosition.TYPE_DEPOSIT, "CNY", yuan(1000), true),
                position(2, AccountPosition.TYPE_DEBT, "CNY", yuan(200), true),
                position(3, AccountPosition.TYPE_LOAN_PRINCIPAL, "CNY", yuan(500), true),
                position(4, AccountPosition.TYPE_INVESTMENT_PRINCIPAL, "CNY", yuan(300), true),
                position(5, AccountPosition.TYPE_INVESTMENT_PRINCIPAL, "USD", yuan(20), true),
            )
        )
        assertEquals(listOf("CNY", "USD"), totals.map { it.currency })
        val cny = totals.first()
        assertEquals("存款 + 投资本金", BigDecimal("1300").setScale(0), cny.deposits.setScale(0))
        assertEquals("欠款 + 贷款本金", BigDecimal("700").setScale(0), cny.debts.setScale(0))
        assertEquals("600", cny.net.stripTrailingZeros().toPlainString())
        assertEquals("20", totals.last().net.stripTrailingZeros().toPlainString())
    }

    /**
     * 已结清的贷款 / 已赎回的投资**没有**头寸（迁移只给未结清的建），
     * 所以这里也不该出现它们的金额。这是资产页不再把还清的钱算成负债的依据。
     */
    @Test fun settledLoansHaveNoPositionAndThusDoNotCount() {
        val totals = calculateTotals(
            listOf(position(1, AccountPosition.TYPE_DEBT, "CNY", yuan(100), true))
        )
        assertEquals("100", totals.single().debts.stripTrailingZeros().toPlainString())
        assertEquals(BigDecimal.ZERO.setScale(0), totals.single().deposits.setScale(0))
    }
}
