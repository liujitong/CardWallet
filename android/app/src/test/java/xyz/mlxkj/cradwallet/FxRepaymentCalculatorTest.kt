package xyz.mlxkj.cradwallet

import org.junit.Assert.*
import org.junit.Test
import xyz.mlxkj.cradwallet.data.fxrepayment.*
import java.math.BigDecimal

/**
 * 2.8 外币还款助手的计算核心。
 *
 * 这里刻意全部用 BigDecimal + 十进制字符串：核心金额链路一旦退化成 Double 连续运算，
 * 分位四舍五入就会在边界上漂移，而账单金额是要和银行对账的。
 */
class FxRepaymentCalculatorTest {

    // ---------- 四、报价单位标准化 ----------

    @Test fun quotePer100IsNormalizedWithoutDouble() {
        assertEquals("0.047123", normalizedRate("4.7123", 100).stripTrailingZeros().toPlainString())
    }

    @Test fun jpyQuotePer100MeansEachYenCostsQuoteDividedBy100() {
        // 日元牌价通常写作「100 日元 = 4.7123 人民币」，直接当单单位价格会放大 100 倍。
        val perYen = normalizedRate("4.7123", 100)
        val cost = calculateRepaymentCost(
            RepaymentCostInput(BigDecimal("50000"), ZERO, ZERO, perYen)
        )
        // 50000 × 0.047123 = 2356.15
        assertEquals("2356.15", cost.cnyCost.toPlainString())
    }

    @Test fun quoteUnitOneKeepsRateAsIs() {
        assertEquals("7.1234", normalizedRate("7.1234", 1).stripTrailingZeros().toPlainString())
    }

    @Test fun quoteUnitZeroOrNegativeFallsBackToOne() {
        // 脏数据不应该把汇率除以 0 或变成负数。
        assertEquals("7.2", normalizedRate("7.2", 0).stripTrailingZeros().toPlainString())
        assertEquals("7.2", normalizedRate("7.2", -5).stripTrailingZeros().toPlainString())
    }

    @Test fun malformedQuoteNeverThrows() {
        assertEquals(BigDecimal.ZERO, decimal("abc"))
        assertEquals(BigDecimal.ZERO, decimal(null))
        assertEquals(BigDecimal.ZERO, decimal("  "))
    }

    // ---------- 五、购汇金额与人民币成本 ----------

    @Test fun costSubtractsHeldAndPurchasedThenRoundsToCnyCent() {
        val result = calculateRepaymentCost(
            RepaymentCostInput(
                remainingForeign = BigDecimal("1000"), existingForeign = BigDecimal("100"),
                reservedForeign = BigDecimal("200"), rate = BigDecimal("7.123456"),
                fixedFeeCny = BigDecimal("2"), feeRate = BigDecimal("0.003"), discountCny = BigDecimal("5")
            )
        )
        assertEquals("700", result.purchaseForeign.toPlainString())
        // 700×7.123456 = 4986.4192；+2 固定费；+0.3% = 14.9593；−5 优惠 → 4998.3785 → 4998.38
        assertEquals("4998.38", result.cnyCost.toPlainString())
    }

    @Test fun purchaseNeedNeverGoesBelowZero() {
        val result = calculateRepaymentCost(
            RepaymentCostInput(BigDecimal("100"), BigDecimal("500"), BigDecimal("500"), BigDecimal("7.1"))
        )
        assertEquals(BigDecimal.ZERO, result.purchaseForeign)
        assertEquals("0.00", result.cnyCost.toPlainString())
    }

    @Test fun roundingIsHalfUpOnTheCent() {
        // 1×0.005 = 0.005 → HALF_UP 应为 0.01，而不是银行家舍入的 0.00。
        val result = calculateRepaymentCost(
            RepaymentCostInput(BigDecimal("1"), ZERO, ZERO, BigDecimal("0.005"))
        )
        assertEquals("0.01", result.cnyCost.toPlainString())
    }

    @Test fun discountLargerThanPrincipalClampsToZeroNotNegative() {
        val result = calculateRepaymentCost(
            RepaymentCostInput(BigDecimal("10"), ZERO, ZERO, BigDecimal("7"), discountCny = BigDecimal("9999"))
        )
        assertEquals("0.00", result.cnyCost.toPlainString())
    }

    @Test fun proportionalFeeIsComputedOnPrincipalOnly() {
        // 手续费按外币折算后的人民币本金计算，不应该把固定费也算进基数。
        val result = calculateRepaymentCost(
            RepaymentCostInput(
                BigDecimal("1000"), ZERO, ZERO, BigDecimal("7"),
                fixedFeeCny = BigDecimal("10"), feeRate = BigDecimal("0.01")
            )
        )
        // 7000 + 10 + 70 = 7080
        assertEquals("7080.00", result.cnyCost.toPlainString())
    }

    @Test fun multiCurrencyBillsAreNeverAddedDirectly() {
        // 同一张卡多币种分别计算：USD 与 JPY 的成本各自独立，调用方不能相加后再算。
        val usd = calculateRepaymentCost(RepaymentCostInput(BigDecimal("100"), ZERO, ZERO, BigDecimal("7.1")))
        val jpy = calculateRepaymentCost(RepaymentCostInput(BigDecimal("10000"), ZERO, ZERO, BigDecimal("0.047")))
        assertEquals("710.00", usd.cnyCost.toPlainString())
        assertEquals("470.00", jpy.cnyCost.toPlainString())
    }

    // ---------- 六、近7日 / 近30日分析 ----------

    @Test fun currentMinimumIsOnlyClaimedWhenExactlyMinimum() {
        val a = analyzeRates(BigDecimal("7.10"), listOf(BigDecimal("7.10"), BigDecimal("7.20"), BigDecimal("7.30")), BigDecimal("100"), WINDOW_7_DAY)
        assertEquals("历史最低", a.label)
        assertEquals(1, a.rank)
        assertEquals("10.00", a.savingAgainstAverage.toPlainString())
    }

    @Test fun nearMinimumIsNotReportedAsHistoricalLow() {
        // 7.11 比最低的 7.10 高一点点，只能算「较优」，不能写成历史最低。
        val a = analyzeRates(BigDecimal("7.11"), listOf(BigDecimal("7.10"), BigDecimal("7.20"), BigDecimal("7.30")), BigDecimal("100"), WINDOW_7_DAY)
        assertNotEquals("历史最低", a.label)
        assertEquals(2, a.rank)
    }

    @Test fun percentileBucketsFollowTwentySixtyRule() {
        // 11 个样本：7.00…7.10，当前 7.02 → 有 2 个更便宜，百分位 = 2*100/10 = 20 → 较优
        val samples = (0..10).map { BigDecimal("7.00").add(BigDecimal(it).movePointLeft(2)) }
        val good = analyzeRates(BigDecimal("7.02"), samples, BigDecimal("100"), WINDOW_7_DAY)
        assertEquals(20, good.percentile)
        assertEquals("较优", good.label)

        val normal = analyzeRates(BigDecimal("7.06"), samples, BigDecimal("100"), WINDOW_7_DAY)
        assertEquals("一般", normal.label)

        val high = analyzeRates(BigDecimal("7.10"), samples, BigDecimal("100"), WINDOW_7_DAY)
        assertEquals("偏高", high.label)
    }

    @Test fun analysisReportsMinMaxAverageAndSampleCount() {
        val a = analyzeRates(BigDecimal("7.20"), listOf(BigDecimal("7.10"), BigDecimal("7.20"), BigDecimal("7.30")), BigDecimal("500"), WINDOW_7_DAY)
        assertEquals("7.10", a.minimum.toPlainString())
        assertEquals("7.30", a.maximum.toPlainString())
        assertEquals("7.2", a.average.stripTrailingZeros().toPlainString())
        assertEquals(3, a.sampleCount)
        assertTrue(a.sufficient)
    }

    @Test fun savingAgainstAverageIsNegativeWhenCurrentIsWorse() {
        val a = analyzeRates(BigDecimal("7.30"), listOf(BigDecimal("7.10"), BigDecimal("7.20"), BigDecimal("7.30")), BigDecimal("1000"), WINDOW_7_DAY)
        // 均价 7.20，当前 7.30 → 多支出 100 元
        assertEquals("-100.00", a.savingAgainstAverage.toPlainString())
    }

    @Test fun insufficientHistoryDoesNotCreateConclusion() {
        val a = analyzeRates(BigDecimal("7"), listOf(BigDecimal("7"), BigDecimal("7.1")), BigDecimal.TEN, WINDOW_7_DAY)
        assertFalse(a.sufficient)
        assertEquals("历史数据不足", a.label)
        assertEquals(0, a.percentile)
    }

    @Test fun thirtyDayWindowRequiresTwentySamplesAndTwentyFiveDaysCoverage() {
        val twenty = (1..20).map { BigDecimal("7.0").add(BigDecimal(it).movePointLeft(3)) }
        // 20 条样本但只覆盖 5 个自然日 → 不能下「近30日」结论
        assertFalse(analyzeRates(BigDecimal("7.001"), twenty, BigDecimal.TEN, WINDOW_30_DAY, spanDays = 5).sufficient)
        // 覆盖 25 天 → 结论成立
        assertTrue(analyzeRates(BigDecimal("7.001"), twenty, BigDecimal.TEN, WINDOW_30_DAY, spanDays = 25).sufficient)
    }

    @Test fun zeroOrNegativeRatesAreIgnoredAsBadData() {
        val a = analyzeRates(BigDecimal("7.1"), listOf(BigDecimal("7.1"), BigDecimal("7.2"), BigDecimal("7.3"), BigDecimal("-1"), BigDecimal("0")), BigDecimal.TEN, WINDOW_7_DAY)
        assertEquals(3, a.sampleCount)
    }

    @Test fun nonPositiveCurrentRateYieldsInsufficient() {
        assertFalse(analyzeRates(BigDecimal.ZERO, listOf(BigDecimal("7.1"), BigDecimal("7.2"), BigDecimal("7.3")), BigDecimal.TEN, WINDOW_7_DAY).sufficient)
    }

    // ---------- 七、期限优先于抄底 ----------

    @Test fun deadlineOverridesRateTiming() {
        assertTrue(urgencyAdvice(2, "历史最低").contains("避免逾期"))
        assertTrue(urgencyAdvice(-1, "历史最低").contains("已经逾期"))
    }

    @Test fun todayDueIsCalledOutExplicitly() {
        assertTrue(urgencyAdvice(0, "偏高").contains("今天"))
    }

    @Test fun overSevenDaysWithGoodRateSuggestsBatching() {
        assertTrue(urgencyAdvice(8, "较优").contains("分批"))
    }

    @Test fun goodRateWithinFourToSevenDaysSuggestsBuying() {
        assertTrue(urgencyAdvice(5, "较优").contains("购汇"))
    }

    @Test fun farDueAndAverageRateSuggestsWaiting() {
        assertTrue(urgencyAdvice(20, "一般").contains("观察"))
    }

    // ---------- 八、分批购汇 ----------

    @Test fun batchPurchasesAggregateAndWeightAverageRate() {
        val summary = summarizePurchases(
            listOf(
                PurchaseLot("500", "3550", usedForRepayment = true),
                PurchaseLot("500", "3600")
            ),
            BigDecimal("1280")
        )
        assertEquals("1000", summary.purchasedForeign.stripTrailingZeros().toPlainString())
        assertEquals("7150.00", summary.cnyCost.toPlainString())
        // 加权均价 = 7150 / 1000 = 7.15
        assertEquals("7.15", summary.weightedRate.toPlainString())
        // 剩余 1280 − 已购未核销 500 = 780
        assertEquals("780", summary.stillNeeded.stripTrailingZeros().toPlainString())
        assertEquals("500", summary.unrepaidForeign.stripTrailingZeros().toPlainString())
        assertEquals(2, summary.lotCount)
    }

    @Test fun purchasedButUnusedReducesAmountStillToBuy() {
        val summary = summarizePurchases(listOf(PurchaseLot("1000", "7100")), BigDecimal("1000"))
        assertEquals(BigDecimal.ZERO, summary.stillNeeded)
        assertEquals("1000", summary.unrepaidForeign.stripTrailingZeros().toPlainString())
    }

    @Test fun existingBalanceAlsoReducesAmountToBuy() {
        val summary = summarizePurchases(listOf(PurchaseLot("200", "1420")), BigDecimal("1000"), existingForeign = BigDecimal("300"))
        // 1000 − 300 − 200 = 500
        assertEquals("500", summary.stillNeeded.stripTrailingZeros().toPlainString())
    }

    @Test fun reversalRowsAreNettedOutButExcludedFromLotCount() {
        val summary = summarizePurchases(
            listOf(
                PurchaseLot("1000", "7100"),
                PurchaseLot("-1000", "-7100", reversalOfId = 1L)
            ),
            BigDecimal("1000")
        )
        assertEquals(BigDecimal.ZERO, summary.purchasedForeign)
        assertEquals(1, summary.lotCount)
        // 冲正必须同时冲掉成本与未核销金额，否则加权汇率会被抬高
        assertEquals("0.00", summary.cnyCost.toPlainString())
        assertEquals(BigDecimal.ZERO, summary.unrepaidForeign)
        assertEquals("1000", summary.stillNeeded.stripTrailingZeros().toPlainString())
    }

    @Test fun partialReversalKeepsWeightedRateConsistent() {
        val summary = summarizePurchases(
            listOf(
                PurchaseLot("1000", "7100"),
                PurchaseLot("500", "3600"),
                PurchaseLot("-500", "-3600", reversalOfId = 2L)
            ),
            BigDecimal("2000")
        )
        assertEquals("1000", summary.purchasedForeign.stripTrailingZeros().toPlainString())
        assertEquals("7100.00", summary.cnyCost.toPlainString())
        // 7100 / 1000 = 7.1；错误实现会算成 10700 / 1000 = 10.7
        assertEquals("7.1", summary.weightedRate.toPlainString())
        assertEquals("1000", summary.unrepaidForeign.stripTrailingZeros().toPlainString())
        assertEquals("1000", summary.stillNeeded.stripTrailingZeros().toPlainString())
        assertEquals(2, summary.lotCount)
    }

    @Test fun emptyPurchaseHistoryLeavesFullRemaining() {
        val summary = summarizePurchases(emptyList(), BigDecimal("900"))
        assertEquals("900", summary.stillNeeded.stripTrailingZeros().toPlainString())
        assertEquals(BigDecimal.ZERO, summary.weightedRate)
        assertEquals(0, summary.lotCount)
    }

    // ---------- 十一、提醒判定与去重 ----------

    @Test fun settledBillNeverProducesFxAlert() {
        val decision = evaluateFxAlert(
            FxAlertContext(FxAlertType.TARGET, targetRate = BigDecimal("7.1"), currentRate = BigDecimal("7.0"), quoteFresh = true, channelConfigured = true, settled = true, today = "2026-09-13")
        )
        assertFalse(decision.shouldNotify)
    }

    @Test fun sameRuleSameDayIsNotifiedOnlyOnce() {
        val base = FxAlertContext(FxAlertType.DUE_3, channelConfigured = true, daysToDue = 2, stillNeedsPurchase = true, today = "2026-09-13")
        assertTrue(evaluateFxAlert(base).shouldNotify)
        assertFalse(evaluateFxAlert(base.copy(lastNotifiedDate = "2026-09-13")).shouldNotify)
        // 换一天又能提醒
        assertTrue(evaluateFxAlert(base.copy(lastNotifiedDate = "2026-09-12")).shouldNotify)
    }

    @Test fun unconfiguredChannelNeverSendsBestRateNotification() {
        val decision = evaluateFxAlert(
            FxAlertContext(FxAlertType.SEVEN_GOOD, quoteFresh = true, channelConfigured = false, today = "2026-09-13")
        )
        assertTrue(decision.shouldNotify)
        assertTrue(decision.message.contains("尚未配置购汇渠道"))
        assertFalse(decision.message.contains("最优"))
    }

    @Test fun unconfiguredChannelStillAllowsDeadlineAlerts() {
        // 渠道没配置也该提醒还款期限，不能什么都不说。
        assertTrue(evaluateFxAlert(FxAlertContext(FxAlertType.OVERDUE, channelConfigured = false, daysToDue = -1, today = "2026-09-13")).shouldNotify)
        assertTrue(evaluateFxAlert(FxAlertContext(FxAlertType.DUE_3, channelConfigured = false, daysToDue = 3, stillNeedsPurchase = true, today = "2026-09-13")).shouldNotify)
    }

    @Test fun staleQuoteDoesNotTriggerPriceAlert() {
        val decision = evaluateFxAlert(
            FxAlertContext(FxAlertType.THIRTY_GOOD, quoteFresh = false, channelConfigured = true, today = "2026-09-13")
        )
        assertFalse(decision.shouldNotify)
    }

    @Test fun targetAlertOnlyFiresWhenCurrentAtOrBelowTarget() {
        val hit = evaluateFxAlert(FxAlertContext(FxAlertType.TARGET, targetRate = BigDecimal("7.10"), currentRate = BigDecimal("7.10"), quoteFresh = true, channelConfigured = true, today = "2026-09-13"))
        assertTrue(hit.shouldNotify)
        val miss = evaluateFxAlert(FxAlertContext(FxAlertType.TARGET, targetRate = BigDecimal("7.10"), currentRate = BigDecimal("7.11"), quoteFresh = true, channelConfigured = true, today = "2026-09-13"))
        assertFalse(miss.shouldNotify)
    }

    @Test fun goodWindowAlertRequiresSufficientSamples() {
        val insufficient = RateAnalysis(BigDecimal("7.1"), ZERO, ZERO, ZERO, 1, 1, 0, "历史数据不足", false, ZERO)
        assertFalse(evaluateFxAlert(FxAlertContext(FxAlertType.SEVEN_GOOD, quoteFresh = true, channelConfigured = true, seven = insufficient, today = "2026-09-13")).shouldNotify)
    }

    @Test fun goodWindowAlertFiresOnlyInBestTwentyPercent() {
        val good = RateAnalysis(BigDecimal("7.1"), BigDecimal("7.1"), BigDecimal("7.3"), BigDecimal("7.2"), 1, 10, 10, "较优", true, ZERO)
        val bad = RateAnalysis(BigDecimal("7.3"), BigDecimal("7.1"), BigDecimal("7.3"), BigDecimal("7.2"), 10, 10, 90, "偏高", true, ZERO)
        assertTrue(evaluateFxAlert(FxAlertContext(FxAlertType.SEVEN_GOOD, quoteFresh = true, channelConfigured = true, seven = good, today = "2026-09-13")).shouldNotify)
        assertFalse(evaluateFxAlert(FxAlertContext(FxAlertType.SEVEN_GOOD, quoteFresh = true, channelConfigured = true, seven = bad, today = "2026-09-13")).shouldNotify)
    }

    @Test fun dueThreeDoesNotFireWhenAlreadyPurchasedEnough() {
        assertFalse(evaluateFxAlert(FxAlertContext(FxAlertType.DUE_3, channelConfigured = true, daysToDue = 2, stillNeedsPurchase = false, today = "2026-09-13")).shouldNotify)
    }

    @Test fun dueThreeDoesNotFireBeyondThreeDays() {
        assertFalse(evaluateFxAlert(FxAlertContext(FxAlertType.DUE_3, channelConfigured = true, daysToDue = 6, stillNeedsPurchase = true, today = "2026-09-13")).shouldNotify)
    }

    @Test fun overdueAlertStopsWhenDueIsInTheFuture() {
        assertFalse(evaluateFxAlert(FxAlertContext(FxAlertType.OVERDUE, channelConfigured = true, daysToDue = 5, today = "2026-09-13")).shouldNotify)
    }

    @Test fun disabledRuleNeverNotifies() {
        assertFalse(evaluateFxAlert(FxAlertContext(FxAlertType.OVERDUE, enabled = false, channelConfigured = true, daysToDue = -3, today = "2026-09-13")).shouldNotify)
    }

    @Test fun alertMessagesAvoidPromisingReturns() {
        val text = evaluateFxAlert(
            FxAlertContext(
                FxAlertType.THIRTY_GOOD, quoteFresh = true, channelConfigured = true,
                thirty = RateAnalysis(BigDecimal("7.1"), BigDecimal("7.1"), BigDecimal("7.3"), BigDecimal("7.2"), 1, 30, 10, "较优", true, ZERO),
                today = "2026-09-13"
            )
        ).message
        assertFalse(text.contains("保证") || text.contains("预测") || text.contains("一定"))
    }

    companion object {
        private val ZERO = BigDecimal.ZERO
    }
}
