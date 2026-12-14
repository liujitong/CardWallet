package xyz.mlxkj.cradwallet.data.fxrepayment

import java.math.BigDecimal
import java.math.RoundingMode

private val ZERO = BigDecimal.ZERO

fun decimal(value: String?): BigDecimal = value?.trim()?.toBigDecimalOrNull() ?: ZERO
fun normalizedRate(raw: String, unit: Int): BigDecimal =
    decimal(raw).divide(BigDecimal(unit.coerceAtLeast(1)), 12, RoundingMode.HALF_UP)

data class RepaymentCostInput(
    val remainingForeign: BigDecimal,
    val existingForeign: BigDecimal,
    val reservedForeign: BigDecimal,
    val rate: BigDecimal,
    val fixedFeeCny: BigDecimal = ZERO,
    /** 例如 0.003 表示 0.3%。 */
    val feeRate: BigDecimal = ZERO,
    val discountCny: BigDecimal = ZERO
)

data class RepaymentCost(
    val purchaseForeign: BigDecimal,
    val cnyCost: BigDecimal
)

fun calculateRepaymentCost(input: RepaymentCostInput): RepaymentCost {
    val purchase = input.remainingForeign.subtract(input.existingForeign).subtract(input.reservedForeign).max(ZERO)
    val principal = purchase.multiply(input.rate)
    val cost = principal.add(input.fixedFeeCny).add(principal.multiply(input.feeRate)).subtract(input.discountCny).max(ZERO)
    return RepaymentCost(purchase.stripTrailingZeros(), cost.setScale(2, RoundingMode.HALF_UP))
}

/** 近 N 日窗口的口径：样本条数与覆盖天数门槛。样本不足时一律不给结论。 */
data class RateWindowRule(val minimumSamples: Int, val minimumSpanDays: Int)

val WINDOW_7_DAY = RateWindowRule(3, 0)
val WINDOW_30_DAY = RateWindowRule(20, 25)

data class RateAnalysis(
    val current: BigDecimal,
    val minimum: BigDecimal,
    val maximum: BigDecimal,
    val average: BigDecimal,
    /** 今日价格在窗口内的排名，1 表示最便宜（最划算）。 */
    val rank: Int,
    val sampleCount: Int,
    val percentile: Int,
    val label: String,
    val sufficient: Boolean,
    /** 用当前价而不是窗口均价，买同样的外币能省下多少人民币；为负表示多支出。 */
    val savingAgainstAverage: BigDecimal
)

/**
 * 越低越优（买同样多的外币花的人民币越少）。
 *
 * [spanDays] 是样本覆盖的不同自然日数，[rule] 里 30 日窗口要求至少覆盖 25 天，
 * 避免只有最近几天的数据就生成"近30日"结论。
 */
fun analyzeRates(
    current: BigDecimal,
    samples: List<BigDecimal>,
    purchaseAmount: BigDecimal,
    rule: RateWindowRule,
    spanDays: Int = Int.MAX_VALUE
): RateAnalysis {
    val insufficient = RateAnalysis(current, ZERO, ZERO, ZERO, 0, 0, 0, "历史数据不足", false, ZERO.setScale(2))
    val valid = samples.filter { it > ZERO }
    if (current <= ZERO) return insufficient
    if (valid.size < rule.minimumSamples) return insufficient
    if (spanDays < rule.minimumSpanDays) return insufficient
    val sorted = valid.sorted()
    val average = valid.reduce(BigDecimal::add).divide(BigDecimal(valid.size), 12, RoundingMode.HALF_UP)
    val strictlyCheaper = sorted.count { it < current }
    val rank = strictlyCheaper + 1
    val denominator = (sorted.size - 1).coerceAtLeast(1)
    val percentile = (strictlyCheaper * 100 / denominator).coerceIn(0, 100)
    val label = when {
        current.compareTo(sorted.first()) == 0 -> "历史最低"
        percentile <= 20 -> "较优"
        percentile <= 60 -> "一般"
        else -> "偏高"
    }
    return RateAnalysis(
        current, sorted.first(), sorted.last(), average, rank, sorted.size, percentile, label, true,
        average.subtract(current).multiply(purchaseAmount).setScale(2, RoundingMode.HALF_UP)
    )
}

/** 分批购汇的一笔流水在纯函数层的投影；冲正行的金额是负数。 */
data class PurchaseLot(
    val foreignAmount: String,
    val cnyPaid: String,
    val usedForRepayment: Boolean = false,
    val reversalOfId: Long? = null
)

data class PurchaseSummary(
    /** 已购汇总额（已扣除冲正）。 */
    val purchasedForeign: BigDecimal,
    /** 累计人民币成本（已扣除冲正）。 */
    val cnyCost: BigDecimal,
    /** 加权平均成交汇率 = 累计人民币成本 ÷ 已购汇总额。 */
    val weightedRate: BigDecimal,
    /** 尚需购汇金额 = max(剩余待还 − 可用同币种余额 − 已购未核销, 0)。 */
    val stillNeeded: BigDecimal,
    /** 已持有但尚未还款的外币金额。 */
    val unrepaidForeign: BigDecimal,
    /** 有效购汇笔数（不含冲正行）。 */
    val lotCount: Int
)

/**
 * 汇总分批购汇。
 *
 * 冲正行把外币金额与人民币成本**同时取负**入账，所以外币、成本、未核销三个口径
 * 都要对**全部**流水求和才能自然抵消；冲正行只从 [PurchaseSummary.lotCount] 里排除，
 * 原记录本身保留不删，审计关系靠 [PurchaseLot.reversalOfId] 维持。
 *
 * 只把成本按「非冲正行」求和是错的：那样冲正会冲掉外币却不冲掉成本，加权成交汇率
 * 会被抬高（例如 1000@7.1 冲正掉 500@7.2 后，成本仍记 10700 而外币只剩 1000，
 * 算出 10.7 的荒谬汇率）。PC 端同源实现见 `pc/cardwallet_pc/domain/fx.py`。
 */
fun summarizePurchases(
    lots: List<PurchaseLot>,
    remainingForeign: BigDecimal,
    existingForeign: BigDecimal = ZERO
): PurchaseSummary {
    val effective = lots.filter { it.reversalOfId == null }
    val cost = lots.fold(ZERO) { acc, lot -> acc + decimal(lot.cnyPaid) }
    val netPurchased = lots.fold(ZERO) { acc, lot -> acc + decimal(lot.foreignAmount) }.max(ZERO)
    val unrepaid = lots.filter { !it.usedForRepayment }
        .fold(ZERO) { acc, lot -> acc + decimal(lot.foreignAmount) }.max(ZERO)
    val rate = if (netPurchased.signum() > 0) cost.divide(netPurchased, 12, RoundingMode.HALF_UP) else ZERO
    return PurchaseSummary(
        purchasedForeign = netPurchased.stripTrailingZeros(),
        cnyCost = cost.setScale(2, RoundingMode.HALF_UP),
        weightedRate = rate.stripTrailingZeros(),
        stillNeeded = remainingForeign.subtract(existingForeign).subtract(unrepaid).max(ZERO).stripTrailingZeros(),
        unrepaidForeign = unrepaid.stripTrailingZeros(),
        lotCount = effective.size
    )
}

object FxAlertType {
    const val TARGET = "TARGET"
    const val SEVEN_GOOD = "SEVEN_GOOD"
    const val THIRTY_GOOD = "THIRTY_GOOD"
    const val DUE_3 = "DUE_3"
    const val OVERDUE = "OVERDUE"
}

data class FxAlertContext(
    val ruleType: String,
    val enabled: Boolean = true,
    val targetRate: BigDecimal? = null,
    /** 当前银行现汇卖出价；为 null 表示还没有任何报价。 */
    val currentRate: BigDecimal? = null,
    /** 报价是否新鲜（当天或昨天），过期的缓存不触发价格类提醒。 */
    val quoteFresh: Boolean = false,
    /** 是否已配置购汇渠道；渠道待配置时绝不发送"汇率最优"类通知。 */
    val channelConfigured: Boolean = false,
    val daysToDue: Long? = null,
    val settled: Boolean = false,
    val stillNeedsPurchase: Boolean = true,
    val seven: RateAnalysis? = null,
    val thirty: RateAnalysis? = null,
    val lastNotifiedDate: String? = null,
    val today: String = ""
)

data class FxAlertDecision(val shouldNotify: Boolean, val message: String)

/**
 * 外币账单提醒判定（纯函数，便于 JVM 单测）。
 *
 * 三条硬规则：
 * 1. 已还清的账单不再产生任何购汇提醒；
 * 2. 同一规则、同一自然日只提醒一次（[FxAlertContext.lastNotifiedDate] 等于今天就不再发）；
 * 3. 购汇渠道处于「待配置」时，只提示去配置，**不能**发送"当前汇率最优"。
 */
fun evaluateFxAlert(context: FxAlertContext): FxAlertDecision {
    val nothing = FxAlertDecision(false, "")
    if (!context.enabled || context.settled) return nothing
    val today = context.today
    if (today.isNotBlank() && context.lastNotifiedDate == today) return nothing

    val priceRules = setOf(FxAlertType.TARGET, FxAlertType.SEVEN_GOOD, FxAlertType.THIRTY_GOOD)
    if (context.ruleType in priceRules && !context.channelConfigured) {
        return FxAlertDecision(true, "尚未配置购汇渠道，请先选择购汇银行后再查看汇率提醒。")
    }
    if (context.ruleType in priceRules && !context.quoteFresh) return nothing

    return when (context.ruleType) {
        FxAlertType.TARGET -> {
            val current = context.currentRate
            val target = context.targetRate
            if (current == null || target == null) nothing
            else if (current <= target) FxAlertDecision(true, "现汇卖出价已到达目标价格，请核对银行实际成交价。")
            else nothing
        }
        FxAlertType.SEVEN_GOOD -> goodWindow(context.seven, "近7日")
        FxAlertType.THIRTY_GOOD -> goodWindow(context.thirty, "近30日")
        FxAlertType.DUE_3 -> {
            val days = context.daysToDue ?: return nothing
            if (days in 1L..3L && context.stillNeedsPurchase) {
                FxAlertDecision(true, "距离还款日仅剩${days}天，仍有外币尚未完成购汇，建议尽快处理。")
            } else nothing
        }
        FxAlertType.OVERDUE -> {
            val days = context.daysToDue ?: return nothing
            if (days <= 0) FxAlertDecision(true, "账单已经到期或逾期，请优先完成还款。") else nothing
        }
        else -> nothing
    }
}

private fun goodWindow(analysis: RateAnalysis?, window: String): FxAlertDecision =
    if (analysis != null && analysis.sufficient && analysis.percentile <= 20) {
        FxAlertDecision(true, "购汇成本进入${window}较优区间，可查看预计还款成本。")
    } else FxAlertDecision(false, "")

fun urgencyAdvice(days: Long, rateLabel: String): String = when {
    days < 0 -> "账单已经逾期，请优先完成还款。"
    days == 0L -> "今天是还款日，请立即核对并完成还款。"
    days <= 3 -> "距离还款日仅剩${days}天，建议优先避免逾期。"
    days <= 7 && rateLabel in setOf("较优", "历史最低") -> "当前购汇成本较优，可以考虑购汇。"
    days > 7 && rateLabel in setOf("较优", "历史最低") -> "距离还款日还有${days}天，可以考虑分批购汇。"
    else -> "距离还款日还有${days}天，可以继续观察购汇成本。"
}
