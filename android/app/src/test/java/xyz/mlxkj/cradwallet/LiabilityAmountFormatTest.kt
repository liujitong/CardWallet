package xyz.mlxkj.cradwallet

import org.junit.Assert.assertEquals
import org.junit.Test
import xyz.mlxkj.cradwallet.data.currency.RateQuote
import xyz.mlxkj.cradwallet.ui.asset.conversionNoteText
import xyz.mlxkj.cradwallet.ui.asset.moneyText
import xyz.mlxkj.cradwallet.ui.asset.signedAmountText
import java.math.BigDecimal
import java.time.LocalDate

/**
 * 2.0BC：负债金额的展示口径。
 *
 * 背景：信用卡欠款在数据库里存的是**正数**（`asset_accounts.amount` 一直是用户输入的原值），
 * 界面统一以负数呈现，好让「净资产 = 资产 + 负债（负）」在视觉上自洽。
 *
 * 这里锁住三件事：
 * 1. 符号方向——欠款为负、溢缴款为正、零不带符号；
 * 2. 待配置与异常金额不加符号，也不因格式化崩掉；
 * 3. 负号位置在货币符号之前（`-￥1,146.83`），与 2.0BB「金额统一带货币符号」的排版一致。
 *
 * 这些函数只做展示，不接收也不返回可写状态——**没有任何一条用例涉及写库**。
 */
class LiabilityAmountFormatTest {

    private val quote = RateQuote("USD", "CNY", 7.2085, LocalDate.of(2026, 9, 11), "test")

    @Test
    fun creditDebtIsShownAsNegative() {
        assertEquals("-1146.83", signedAmountText(1146.83, liability = true))
        assertEquals("-321", signedAmountText(321.0, liability = true))
    }

    @Test
    fun debitBalanceKeepsItsSign() {
        assertEquals("1146.83", signedAmountText(1146.83, liability = false))
        assertEquals("0", signedAmountText(0.0, liability = false))
    }

    /** 信用卡溢缴款在库里是负数，代表银行欠用户钱，界面必须显示为正数。 */
    @Test
    fun creditOverpaymentIsShownAsPositive() {
        assertEquals("500", signedAmountText(-500.0, liability = true))
        assertEquals("￥500", moneyText("CNY", -500.0, liability = true))
    }

    @Test
    fun zeroIsNeverShownWithAMinusSign() {
        assertEquals("0", signedAmountText(0.0, liability = true))
        assertEquals("￥0", moneyText("CNY", 0.0, liability = true))
    }

    @Test
    fun unsetAndAbnormalAmountsKeepTheirOwnCopy() {
        assertEquals("待配置", signedAmountText(null, liability = true))
        assertEquals("异常金额，请重新设置", signedAmountText(Double.NaN, liability = true))
        assertEquals("异常金额，请重新设置", signedAmountText(Double.POSITIVE_INFINITY, liability = true))
        // 待配置不应该被套上货币符号（旧实现会渲染成「￥待配置」）
        assertEquals("待配置", moneyText("CNY", null, liability = true))
    }

    @Test
    fun minusSignComesBeforeTheCurrencySymbol() {
        assertEquals("-￥1146.83", moneyText("CNY", 1146.83, liability = true))
        assertEquals("￥1146.83", moneyText("CNY", 1146.83, liability = false))
        assertEquals("-$300", moneyText("USD", 300.0, liability = true))
    }

    @Test
    fun negativeNetWorthAlsoPutsTheSignFirst() {
        // 净资产为负（负债大于资产）时同样是「-￥…」
        assertEquals("-￥500", moneyText("CNY", BigDecimal.valueOf(-500).stripTrailingZeros()))
    }

    @Test
    fun convertedDebtIsShownAsNegativeToo() {
        val converted = BigDecimal("2162.55")
        assertEquals(
            "≈ -￥2162.55 人民币 · 1 USD = 7.2085（2026-09-11）",
            conversionNoteText("CNY", converted, isDebt = true, quote = quote)
        )
        assertEquals(
            "≈ ￥2162.55 人民币 · 1 USD = 7.2085（2026-09-11）",
            conversionNoteText("CNY", converted, isDebt = false, quote = quote)
        )
    }

    /** 折算精度由调用方按本位币小数位 setScale，这里验证小数位被原样保留。 */
    @Test
    fun convertedDecimalsArePreserved() {
        assertEquals(
            "≈ -￥2162.50 人民币 · 1 USD = 7.2085（2026-09-11）",
            conversionNoteText("CNY", BigDecimal("2162.50"), isDebt = true, quote = quote)
        )
    }
}
