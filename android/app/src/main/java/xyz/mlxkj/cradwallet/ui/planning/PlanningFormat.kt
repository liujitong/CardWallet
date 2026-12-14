package xyz.mlxkj.cradwallet.ui.planning

import xyz.mlxkj.cradwallet.data.amount.Amount
import xyz.mlxkj.cradwallet.data.currency.CurrencyCatalog
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * 规划类界面（待办 / 日历 / 概览卡）共用的金额展示口径。
 *
 * 放在一处是为了让同一个数字在三个地方长得一样：小数位按币种目录决定（日元 0 位、
 * 科威特第纳尔 3 位），符号优先用目录里的符号，目录里没有的币种原样显示代码，不猜。
 */
internal fun planningMoney(minor: Long, currency: String): String {
    val text = Amount.toMajor(minor, currency).toPlainString()
    val symbol = CurrencyCatalog.find(currency)?.symbol ?: currency
    return "$symbol$text"
}

/**
 * 分币种金额列表 → 一行紧凑文本，例如 `$1,200.00 · ¥3,000.00`。
 *
 * 多币种不折算合并：合并需要一个汇率假设，而概览卡上的数字不该带假设。
 */
internal fun figuresText(figures: List<CurrencyFigure>): String =
    figures.joinToString(" · ") { planningMoney(it.amountMinor, it.currency) }
