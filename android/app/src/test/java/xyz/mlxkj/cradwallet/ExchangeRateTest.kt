package xyz.mlxkj.cradwallet

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import xyz.mlxkj.cradwallet.data.currency.ConversionResult
import xyz.mlxkj.cradwallet.data.currency.ExchangeRateRepository
import xyz.mlxkj.cradwallet.data.currency.ExchangeRateProvider
import xyz.mlxkj.cradwallet.data.currency.Fx
import xyz.mlxkj.cradwallet.data.currency.OfflineExchangeRateProvider
import xyz.mlxkj.cradwallet.data.currency.RateQuote
import xyz.mlxkj.cradwallet.data.currency.RateWindow
import java.math.BigDecimal
import java.time.LocalDate

/**
 * 汇率抽象层：离线实现只认「同币种」、拿不到汇率必须显式返回未知，
 * 以及未来接真实数据源后「近 7 日 / 近 30 日最佳」的落点。
 */
class ExchangeRateTest {

    private val today: LocalDate = LocalDate.of(2026, 9, 11)

    /** 假装是真实数据源的测试替身，用来验证接口接上之后行为不变。 */
    private class FakeProvider(private val series: Map<String, List<RateQuote>>) : ExchangeRateProvider {
        override val id = "fake"
        override suspend fun rate(from: String, to: String, asOf: LocalDate): RateQuote? =
            series["$from->$to"]?.firstOrNull { it.asOf == asOf }
        override suspend fun rateSeries(from: String, to: String, days: Int, endOn: LocalDate): List<RateQuote> =
            series["$from->$to"].orEmpty().filter { !it.asOf.isAfter(endOn) }
    }

    @Test fun offlineProviderOnlyKnowsIdentityRate() = runBlocking<Unit> {
        val provider = OfflineExchangeRateProvider()
        // 同币种仍然是 1:1，不影响任何展示
        assertEquals(1.0, provider.rate("CNY", "CNY", today)!!.rate, 0.0)
        assertEquals("cny", provider.rate("cny", "cny", today)!!.base.lowercase())
        // 跨币种一律「不知道」，绝不猜
        assertNull(provider.rate("USD", "CNY", today))
        assertNull(provider.rate("USD", "JPY", today))
        assertTrue(provider.rateSeries("USD", "CNY", 7, today).isEmpty())
    }

    @Test fun convertReturnsIdentityForSameCurrencyEvenWithoutAnyProvider() {
        val result = Fx.convert(1146.83, "cny", "CNY", null, today)
        assertTrue(result is ConversionResult.Success)
        assertEquals(0, BigDecimal("1146.83").compareTo((result as ConversionResult.Success).amount))
    }

    @Test fun convertRefusesToGuessWhenRateIsMissing() {
        val missing = Fx.convert(300.0, "USD", "CNY", null, today)
        assertTrue("缺汇率必须显式失败而不是按 1:1 计算", missing is ConversionResult.MissingRate)
        assertEquals("USD", (missing as ConversionResult.MissingRate).from)
        assertEquals("CNY", missing.to)

        // 报价方向不对、数值非法，同样按缺失处理
        val wrongDirection = RateQuote("CNY", "USD", 0.14, today, "fake")
        assertTrue(Fx.convert(300.0, "USD", "CNY", wrongDirection, today) is ConversionResult.MissingRate)
        assertTrue(Fx.convert(300.0, "USD", "CNY", RateQuote("USD", "CNY", 0.0, today, "fake"), today) is ConversionResult.MissingRate)
        assertTrue(Fx.convert(300.0, "USD", "CNY", RateQuote("USD", "CNY", Double.NaN, today, "fake"), today) is ConversionResult.MissingRate)
    }

    @Test fun convertUsesValidQuoteAndRoundsToTargetMinorUnit() {
        val quote = RateQuote("USD", "CNY", 7.1812, today, "fake")
        val result = Fx.convert(300.0, "USD", "CNY", quote, today)
        assertTrue(result is ConversionResult.Success)
        assertEquals(0, BigDecimal("2154.36").compareTo((result as ConversionResult.Success).amount))
        assertEquals("fake", result.quote.source)
        val rounded = Fx.convert(1.0, "USD", "CNY", RateQuote("USD", "CNY", 7.186, today, "fake"), today)
        assertEquals(BigDecimal("7.19"), (rounded as ConversionResult.Success).amount)
    }

    @Test fun invalidAmountIsReportedInsteadOfTreatedAsZero() {
        assertTrue(Fx.convert(null, "USD", "CNY", RateQuote("USD", "CNY", 7.0, today, "f"), today) is ConversionResult.InvalidAmount)
        assertTrue(Fx.convert(Double.NaN, "USD", "CNY", RateQuote("USD", "CNY", 7.0, today, "f"), today) is ConversionResult.InvalidAmount)
    }

    @Test fun roundingFollowsCurrencyMinorUnit() {
        assertEquals(BigDecimal("2.35"), Fx.roundToCurrency(BigDecimal("2.345"), "CNY"))
        assertEquals(BigDecimal("123"), Fx.roundToCurrency(BigDecimal("123.4"), "JPY"))
        assertEquals(BigDecimal("1.235"), Fx.roundToCurrency(BigDecimal("1.2345"), "KWD"))
    }

    @Test fun repositoryCachesQuotesAndDelegatesToProvider() = runBlocking<Unit> {
        var calls = 0
        val provider = object : ExchangeRateProvider {
            override val id = "counting"
            override suspend fun rate(from: String, to: String, asOf: LocalDate): RateQuote {
                calls++
                return RateQuote(from, to, 7.0, asOf, id)
            }
            override suspend fun rateSeries(from: String, to: String, days: Int, endOn: LocalDate) = emptyList<RateQuote>()
        }
        val repo = ExchangeRateRepository(provider)
        assertEquals(7.0, repo.rate("USD", "CNY", today)!!.rate, 0.0)
        assertEquals(7.0, repo.rate("USD", "CNY", today)!!.rate, 0.0)
        assertEquals("同一日期只向数据源要一次", 1, calls)
        assertEquals("counting", repo.providerId)

        // 离线数据源下折算必然返回「未知」，界面据此显示「暂未接入汇率」
        val offline = ExchangeRateRepository(OfflineExchangeRateProvider())
        assertTrue(offline.convertToBase(300.0, "USD", "CNY", today) is ConversionResult.MissingRate)
        assertTrue(offline.convertToBase(300.0, "CNY", "CNY", today) is ConversionResult.Success)
    }

    /** 用户在「汇率 API 设置」里改了开关 / Key / 地址后，不能让旧缓存继续生效。 */
    @Test fun changingProviderConfigInvalidatesCachedQuotes() = runBlocking<Unit> {
        var calls = 0
        var token = "enabled|https://api.exchangerate.dev|0"
        val provider = object : ExchangeRateProvider {
            override val id = "exchangerate.dev"
            override val configToken: String get() = token
            override suspend fun rate(from: String, to: String, asOf: LocalDate): RateQuote {
                calls++
                return RateQuote(from, to, 7.0, asOf, id)
            }
            override suspend fun rateSeries(from: String, to: String, days: Int, endOn: LocalDate) = emptyList<RateQuote>()
        }
        val repo = ExchangeRateRepository(provider)
        repo.rate("USD", "CNY", today)
        repo.rate("USD", "CNY", today)
        assertEquals("同一配置下同一天只请求一次", 1, calls)

        token = "enabled|https://api.exchangerate.dev|12345"
        repo.rate("USD", "CNY", today)
        assertEquals("配置指纹变化后必须重新取汇率", 2, calls)
    }

    /** 「近 7 日 / 近 30 日最佳」的落点：接口就绪，数据源一到就可用。 */
    @Test fun windowStatsExposeBothExtremesForBestRateCalculation() = runBlocking<Unit> {
        val series = (0..6).map { offset ->
            RateQuote("USD", "CNY", 7.0 + offset * 0.1, today.minusDays(offset.toLong()), "fake")
        }
        val repo = ExchangeRateRepository(FakeProvider(mapOf("USD->CNY" to series)))

        val week = repo.windowStats("USD", "CNY", RateWindow.LAST_7_DAYS, today)
        assertEquals(7, week.count)
        assertEquals(7.6, week.highest!!.rate, 1e-9)
        assertEquals(7.0, week.lowest!!.rate, 1e-9)
        assertEquals(7.3, week.average, 1e-9)
        // 方向由业务决定：还款省汇要最低，入账多得要最高
        assertEquals(7.0, week.extreme(preferHigherRate = false)!!.rate, 1e-9)
        assertEquals(7.6, week.extreme(preferHigherRate = true)!!.rate, 1e-9)

        val month = repo.windowStats("USD", "CNY", RateWindow.LAST_30_DAYS, today)
        assertEquals("只有 7 天数据时 30 日窗口按现有样本统计", 7, month.count)

        val empty = ExchangeRateRepository(OfflineExchangeRateProvider())
            .windowStats("USD", "CNY", RateWindow.LAST_7_DAYS, today)
        assertEquals(0, empty.count)
        assertNull(empty.highest)
        assertTrue(empty.average.isNaN())
    }
}
