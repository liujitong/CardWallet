package xyz.mlxkj.cradwallet.ui.asset

import xyz.mlxkj.cradwallet.data.amount.Amount
import xyz.mlxkj.cradwallet.data.currency.ConversionResult
import xyz.mlxkj.cradwallet.data.currency.CurrencyCatalog
import xyz.mlxkj.cradwallet.data.currency.ExchangeRateRepository
import xyz.mlxkj.cradwallet.data.entity.AccountPosition
import xyz.mlxkj.cradwallet.data.entity.BankCreditLimit
import java.math.BigDecimal

/**
 * 一家银行在某个币种下的授信使用情况。
 *
 * [complete] 为 false 表示该行有外币欠款但缺今日汇率——已用额度**算不全**，
 * 界面上必须显示「算不出来」而不是把部分合计当成准确值。
 */
data class FacilityRow(
    val bankName: String,
    val limit: BigDecimal,
    val used: BigDecimal,
    val complete: Boolean
) {
    /**
     * 负债率 = 已用 / 授信。
     *
     * 授信为 0（没配置）或已用算不全时是 `null`——**这两个都是「不知道」而不是 0%**，
     * 界面必须区分开：0% 是「一分没用」，null 是「没法算」。
     */
    val ratio: Float?
        get() = if (limit.signum() <= 0 || !complete) null
        else (used.toDouble() / limit.toDouble()).coerceIn(0.0, 1.0).toFloat()

    /** 剩余可用额度；算不全时为 `null`。 */
    val available: BigDecimal? get() = if (complete) limit - used else null
}

/**
 * 同一币种下的授信汇总。
 *
 * 不同币种之间不做任何折算，所以按币种分组分别展示；
 * 各行有各自的「上限」，彼此不构成一个共同的百分百，因此是**一组 meter**，不是堆叠条形图。
 */
data class CurrencyFacility(val currency: String, val rows: List<FacilityRow>) {
    val limit: BigDecimal get() = rows.fold(BigDecimal.ZERO) { sum, r -> sum + r.limit }
    val used: BigDecimal get() = rows.fold(BigDecimal.ZERO) { sum, r -> sum + r.used }
    val complete: Boolean get() = rows.all { it.complete }

    /** 整体负债率；授信为 0 或任一外币缺今日汇率时为 `null`（see [FacilityRow.ratio]）。 */
    val ratio: Float?
        get() = if (limit.signum() <= 0 || !complete) null
        else (used.toDouble() / limit.toDouble()).coerceIn(0.0, 1.0).toFloat()
}

/** 算「已用额度」时要计入的头寸类型。 */
val LIABILITY_TYPES = setOf(AccountPosition.TYPE_DEBT, AccountPosition.TYPE_LOAN_PRINCIPAL)

/**
 * 某家银行在 [currency] 下的已用额度，以及**是否算得完整**。
 *
 * 只统计已确认的信用卡欠款与贷款本金；任一外币缺今日汇率就把 complete 置为 false——
 * 沿用全项目「汇率一律不许猜」的约定：宁可说算不出来，也不按 1:1 或旧汇率顶替。
 *
 * 欠款**本来就在 [rows] 里**（头寸是金额的唯一来源），不需要再从别处补一份。
 */
suspend fun usedInCurrency(
    currency: String,
    rows: List<AssetRow>,
    exchangeRates: ExchangeRateRepository
): Pair<BigDecimal, Boolean> {
    var sum = BigDecimal.ZERO
    var complete = true
    rows.filter {
        it.position.positionType in LIABILITY_TYPES && it.position.confirmed && it.position.amount != null
    }.forEach { row ->
        when (val converted = exchangeRates.convertToBase(row.position.amount, row.position.currency, currency)) {
            is ConversionResult.Success -> sum += converted.amount
            else -> complete = false
        }
    }
    return sum to complete
}

/**
 * 按**银行显示名**匹配（资产页资产行口径）。
 *
 * 资产页的行以「银行名」聚合（无卡账户可能没有机构代码快照），所以这里
 * 用名字匹配；管理页走 [buildCreditFacilitiesByCode]，用**机构代码**精确匹配。
 */
suspend fun buildCreditFacilities(
    limits: List<BankCreditLimit>,
    banks: List<BankAssets>,
    exchangeRates: ExchangeRateRepository
): List<CurrencyFacility> = buildFacilities(
    limits,
    rowsOf = { limit -> banks.firstOrNull { it.bankName == limit.bankName }?.rows.orEmpty() },
    exchangeRates
)

/**
 * 按**机构代码**匹配（银行授信管理页口径）。
 *
 * `financial_accounts.institutionCode` 与 `bank_credit_limits.bankCode` 同源，
 * 比名字匹配精确：银行改名后两条快照会短暂不一致，代码不会。
 */
suspend fun buildCreditFacilitiesByCode(
    limits: List<BankCreditLimit>,
    rowsByBankCode: Map<String, List<AssetRow>>,
    exchangeRates: ExchangeRateRepository
): List<CurrencyFacility> = buildFacilities(
    limits,
    rowsOf = { limit -> rowsByBankCode[limit.bankCode].orEmpty() },
    exchangeRates
)

/**
 * 把若干条授信聚合成 [CurrencyFacility]。
 *
 * **按币种分组，币种之间绝不折算**——这是全项目的硬约定：不同币种没有共同的
 * 百分百，凑成一个数字只会得到一个假的比例。
 */
private suspend fun buildFacilities(
    limits: List<BankCreditLimit>,
    rowsOf: suspend (BankCreditLimit) -> List<AssetRow>,
    exchangeRates: ExchangeRateRepository
): List<CurrencyFacility> = limits
    .groupBy { CurrencyCatalog.normalize(it.currency) }
    .map { (currency, currencyLimits) ->
        CurrencyFacility(
            currency = currency,
            rows = currencyLimits.map { limit ->
                val usage = usedInCurrency(currency, rowsOf(limit), exchangeRates)
                FacilityRow(
                    bankName = limit.bankName,
                    // 直接从最小单位还原：经过 double 会在大额上差几分。
                    limit = Amount.toMajor(limit.amountMinor, currency),
                    used = usage.first,
                    complete = usage.second
                )
            }.sortedByDescending { it.limit }
        )
    }
    .sortedBy { it.currency }
