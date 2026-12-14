package xyz.mlxkj.cradwallet.data.entity

/**
 * 「有欠款/余额的币种对」：某个外币 [currency] 需要折算到它所属账户的 [baseCurrency]。
 *
 * 由账户头寸与账户联合查询得出（`AssetDao.activePairs()`），是**实时汇率请求的唯一
 * 依据**：余额为 0 或未确认的账户不会进入这个集合，因此也不会为它去请求汇率。
 *
 * 1.3 起汇率不再落库，原先放在这里的 `FxRate` / `FxPairState` / `FxPairKey`
 * 随 `fx_rates` / `fx_pair_states` 两张表一起删除（schema v1 → v2）。
 */
data class ActiveCurrencyPair(
    val currency: String,
    val baseCurrency: String
)
