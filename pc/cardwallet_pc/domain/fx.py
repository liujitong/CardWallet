"""外币购汇还款的纯函数层。移植自 Android `data/fxrepayment/FxRepaymentCalculator.kt`。

三条口径必须分清（用户在 2.9 明确要求过）：

* **估值中间价**（`VALUATION_MID`）：通用汇率接口给的中间价，**只用于算购汇区间/百分位**；
* **银行现汇卖出价**（`BANK_SPOT_SELL`）：真正买外币要付的价，今日指导价只认中国银行官方牌价；
* **实际成交价**（`ACTUAL_EXECUTED`）：用户实际成交后回填，用于算真实成本。

三套数**绝不混算**：区间分析只吃估值序列，成本估算只吃现汇卖出价/成交价。
"""
from __future__ import annotations

from dataclasses import dataclass
from decimal import ROUND_HALF_UP, Decimal
from typing import Sequence

from .models import FxQuoteType

ZERO = Decimal(0)
_P12 = Decimal("1E-12")
_CENT = Decimal("0.01")


def _q(value: Decimal, exp: Decimal) -> Decimal:
    return value.quantize(exp, rounding=ROUND_HALF_UP)


def decimal(value) -> Decimal:
    """把字符串/None 稳妥转成 Decimal（对应 Kotlin 的 `decimal()`）。"""
    if value is None:
        return ZERO
    if isinstance(value, Decimal):
        return value
    try:
        return Decimal(str(value).strip())
    except Exception:  # noqa: BLE001
        return ZERO


def normalized_rate(raw, unit: int) -> Decimal:
    """把「每 N 外币」的报价标准化成「每 1 外币」。中行牌价按每 100 外币报价。"""
    return _q(decimal(raw) / Decimal(max(int(unit or 1), 1)), _P12)


# ------------------------------------------------------------------ 成本

@dataclass(frozen=True)
class RepaymentCostInput:
    remaining_foreign: Decimal
    existing_foreign: Decimal
    reserved_foreign: Decimal
    rate: Decimal
    fixed_fee_cny: Decimal = ZERO
    fee_rate: Decimal = ZERO          # 例如 0.003 表示 0.3%
    discount_cny: Decimal = ZERO


@dataclass(frozen=True)
class RepaymentCost:
    purchase_foreign: Decimal
    cny_cost: Decimal


def calculate_repayment_cost(inp: RepaymentCostInput) -> RepaymentCost:
    """还需要买多少外币、大概花多少人民币。成本绝不为负。"""
    purchase = max(
        inp.remaining_foreign - inp.existing_foreign - inp.reserved_foreign, ZERO
    )
    principal = purchase * inp.rate
    cost = principal + inp.fixed_fee_cny + principal * inp.fee_rate - inp.discount_cny
    return RepaymentCost(
        purchase_foreign=purchase.normalize(),
        cny_cost=_q(max(cost, ZERO), _CENT),
    )


# ------------------------------------------------------- 区间分析（百分位）

@dataclass(frozen=True)
class RateWindowRule:
    minimum_samples: int
    minimum_span_days: int


WINDOW_7_DAY = RateWindowRule(3, 0)
WINDOW_30_DAY = RateWindowRule(20, 25)


@dataclass(frozen=True)
class RateAnalysis:
    current: Decimal
    minimum: Decimal
    maximum: Decimal
    average: Decimal
    rank: int
    sample_count: int
    percentile: int
    label: str
    sufficient: bool
    saving_against_average: Decimal


def analyze_rates(current: Decimal, samples: Sequence[Decimal],
                  purchase_amount: Decimal, rule: RateWindowRule,
                  span_days: int | None = None) -> RateAnalysis:
    """越低越优：买同样多的外币花的人民币越少。

    样本条数或覆盖天数不够时一律返回 `sufficient=False`，
    绝不用几天的数据冒充「近 30 日」的结论。
    """
    span = span_days if span_days is not None else (1 << 30)
    empty = RateAnalysis(current, ZERO, ZERO, ZERO, 0, 0, 0,
                         "历史数据不足", False, _q(ZERO, _CENT))

    valid = sorted(s for s in samples if s > ZERO)
    if current <= ZERO:
        return empty
    if len(valid) < rule.minimum_samples:
        return empty
    if span < rule.minimum_span_days:
        return empty

    average = _q(sum(valid, ZERO) / Decimal(len(valid)), _P12)
    strictly_cheaper = sum(1 for s in valid if s < current)
    rank = strictly_cheaper + 1
    denominator = max(len(valid) - 1, 1)
    percentile = min(100, max(0, strictly_cheaper * 100 // denominator))

    if current == valid[0]:
        label = "历史最低"
    elif percentile <= 20:
        label = "较优"
    elif percentile <= 60:
        label = "一般"
    else:
        label = "偏高"

    return RateAnalysis(
        current=current,
        minimum=valid[0],
        maximum=valid[-1],
        average=average,
        rank=rank,
        sample_count=len(valid),
        percentile=percentile,
        label=label,
        sufficient=True,
        saving_against_average=_q((average - current) * purchase_amount, _CENT),
    )


def analysis_from_series(current: Decimal, series: Sequence[tuple[str, Decimal]],
                         purchase_amount: Decimal, rule: RateWindowRule) -> RateAnalysis:
    """从 (日期, 汇率) 序列算窗口分析，并自动统计覆盖的不同自然日数。

    这是「通用 API 只算区间」的落点：调用方传进来的必须是估值中间价序列，
    不要把银行现汇卖出价混进来。
    """
    samples = [rate for _, rate in series]
    span_days = len({d for d, _ in series}) if series else 0
    return analyze_rates(current, samples, purchase_amount, rule, span_days)


# ------------------------------------------------------------ 分批购汇

@dataclass(frozen=True)
class PurchaseLot:
    foreign_amount: Decimal
    cny_paid: Decimal
    used_for_repayment: bool = False
    reversal_of_id: int | None = None


@dataclass(frozen=True)
class PurchaseSummary:
    purchased_foreign: Decimal
    cny_cost: Decimal
    weighted_rate: Decimal
    still_needed: Decimal
    unrepaid_foreign: Decimal
    lot_count: int


def summarize_purchases(lots: Sequence[PurchaseLot], remaining_foreign: Decimal,
                        existing_foreign: Decimal = ZERO) -> PurchaseSummary:
    """汇总分批购汇。

    冲正行把外币金额与人民币成本**同时取负**入账，所以外币、成本、未核销三个口径
    都必须对**全部**流水求和才能自然抵消；冲正行只从 `lot_count`（有效笔数）里排除，
    原记录本身保留不删，审计关系靠 `reversal_of_id` 维持。

    注意：只把成本按「非冲正行」求和是错的——那样冲正会冲掉外币却不冲掉成本，
    加权成交汇率会被抬高（例如 1000@7.1 冲正掉 500@7.2 后，成本仍记 10700 而
    外币只剩 1000，算出 10.7 的荒谬汇率）。
    """
    effective = [lot for lot in lots if lot.reversal_of_id is None]
    net_purchased = max(sum((lot.foreign_amount for lot in lots), ZERO), ZERO)
    cost = sum((lot.cny_paid for lot in lots), ZERO)
    unrepaid = max(sum((lot.foreign_amount for lot in lots
                        if not lot.used_for_repayment), ZERO), ZERO)
    rate = _q(cost / net_purchased, _P12) if net_purchased > ZERO else ZERO
    return PurchaseSummary(
        purchased_foreign=net_purchased.normalize(),
        cny_cost=_q(cost, _CENT),
        weighted_rate=rate.normalize(),
        still_needed=max(remaining_foreign - existing_foreign - unrepaid, ZERO).normalize(),
        unrepaid_foreign=unrepaid.normalize(),
        lot_count=len(effective),
    )


# --------------------------------------------------------------- 提醒

class FxAlertType:
    TARGET = "TARGET"
    SEVEN_GOOD = "SEVEN_GOOD"
    THIRTY_GOOD = "THIRTY_GOOD"
    DUE_3 = "DUE_3"
    OVERDUE = "OVERDUE"


@dataclass(frozen=True)
class FxAlertContext:
    rule_type: str
    enabled: bool = True
    target_rate: Decimal | None = None
    current_rate: Decimal | None = None
    quote_fresh: bool = False
    channel_configured: bool = False
    days_to_due: int | None = None
    settled: bool = False
    still_needs_purchase: bool = True
    seven: RateAnalysis | None = None
    thirty: RateAnalysis | None = None
    last_notified_date: str | None = None
    today: str = ""


@dataclass(frozen=True)
class FxAlertDecision:
    should_notify: bool
    message: str


def evaluate_fx_alert(ctx: FxAlertContext) -> FxAlertDecision:
    """三条硬规则：已还清不提醒；同规则同自然日只提醒一次；
    购汇渠道未配置时只提示去配置，绝不发「汇率最优」。"""
    nothing = FxAlertDecision(False, "")
    if not ctx.enabled or ctx.settled:
        return nothing
    if ctx.today and ctx.last_notified_date == ctx.today:
        return nothing

    price_rules = {FxAlertType.TARGET, FxAlertType.SEVEN_GOOD, FxAlertType.THIRTY_GOOD}
    if ctx.rule_type in price_rules and not ctx.channel_configured:
        return FxAlertDecision(
            True, "尚未配置购汇渠道，请先选择购汇银行后再查看汇率提醒。")
    if ctx.rule_type in price_rules and not ctx.quote_fresh:
        return nothing

    if ctx.rule_type == FxAlertType.TARGET:
        if ctx.current_rate is None or ctx.target_rate is None:
            return nothing
        if ctx.current_rate <= ctx.target_rate:
            return FxAlertDecision(True, "现汇卖出价已到达目标价格，请核对银行实际成交价。")
        return nothing

    if ctx.rule_type == FxAlertType.SEVEN_GOOD:
        return _good_window(ctx.seven, "近7日")
    if ctx.rule_type == FxAlertType.THIRTY_GOOD:
        return _good_window(ctx.thirty, "近30日")

    if ctx.rule_type == FxAlertType.DUE_3:
        days = ctx.days_to_due
        if days is None:
            return nothing
        if 1 <= days <= 3 and ctx.still_needs_purchase:
            return FxAlertDecision(
                True, f"距离还款日仅剩{days}天，仍有外币尚未完成购汇，建议尽快处理。")
        return nothing

    if ctx.rule_type == FxAlertType.OVERDUE:
        days = ctx.days_to_due
        if days is None:
            return nothing
        if days <= 0:
            return FxAlertDecision(True, "账单已经到期或逾期，请优先完成还款。")
        return nothing

    return nothing


def _good_window(analysis: RateAnalysis | None, window: str) -> FxAlertDecision:
    if analysis is not None and analysis.sufficient and analysis.percentile <= 20:
        return FxAlertDecision(
            True, f"购汇成本进入{window}较优区间，可查看预计还款成本。")
    return FxAlertDecision(False, "")


def urgency_advice(days: int, rate_label: str) -> str:
    if days < 0:
        return "账单已经逾期，请优先完成还款。"
    if days == 0:
        return "今天是还款日，请立即核对并完成还款。"
    if days <= 3:
        return f"距离还款日仅剩{days}天，建议优先避免逾期。"
    good = rate_label in ("较优", "历史最低")
    if days <= 7 and good:
        return "当前购汇成本较优，可以考虑购汇。"
    if days > 7 and good:
        return f"距离还款日还有{days}天，可以考虑分批购汇。"
    return f"距离还款日还有{days}天，可以继续观察购汇成本。"


# -------------------------------------------------------- 口径守卫

def ensure_valuation_series(quotes) -> list[Decimal]:
    """只接受估值中间价序列，混入其他口径直接报错。

    这是防止「用银行卖出价去算百分位」这类口径串味的最后一道闸门。
    """
    out = []
    for q in quotes:
        quote_type = q.quoteType if hasattr(q, "quoteType") else q.get("quoteType")
        if quote_type != FxQuoteType.VALUATION_MID.value:
            raise ValueError(
                f"区间分析只接受估值中间价（{FxQuoteType.VALUATION_MID.value}），"
                f"收到 {quote_type!r}——不同口径不能混算"
            )
        out.append(decimal(q.rate if hasattr(q, "rate") else q["rate"]))
    return out
