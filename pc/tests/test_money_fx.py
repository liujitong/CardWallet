"""金额口径与购汇算法。写错就会把钱算错，所以断言写得死一些。"""
from __future__ import annotations

from decimal import Decimal

import pytest

from cardwallet_pc.domain import fx
from cardwallet_pc.domain.money import (
    currency_exponent,
    decimal_to_minor,
    format_amount,
    format_liability,
    from_cents,
    minor_to_decimal,
    round_cent,
    sum_cents,
    to_cents,
    to_decimal,
)


# --------------------------------------------------------------- 金额

def test_round_cent_is_half_up():
    assert round_cent(Decimal("1.005")) == Decimal("1.01")
    assert round_cent(Decimal("1.004")) == Decimal("1.00")
    assert round_cent(Decimal("-1.005")) == Decimal("-1.01")
    assert round_cent(Decimal("2.675")) == Decimal("2.68")


def test_sum_is_exact_in_cents():
    """0.1 + 0.2 这类浮点问题在分单位下不应出现。"""
    values = [Decimal("0.1")] * 10
    assert sum_cents(values) == Decimal("1.00")
    assert sum_cents([Decimal("0.005")] * 2) == Decimal("0.02")  # 各自进位
    assert sum_cents([]) == Decimal("0.00")
    assert sum_cents([None, Decimal("3.33"), "4.44"]) == Decimal("7.77")


def test_cents_roundtrip():
    for text in ("0.00", "0.01", "1234.56", "-99.99"):
        assert from_cents(to_cents(Decimal(text))) == Decimal(text)


def test_to_decimal_handles_dirty_input():
    assert to_decimal(None) is None
    assert to_decimal("") is None
    assert to_decimal("abc") is None
    assert to_decimal(" 1,234.50 ") == Decimal("1234.50")
    # float 经由 repr 走，避免二进制尾巴
    assert to_decimal(0.1) == Decimal("0.1")
    assert to_decimal(None, default=Decimal(0)) == Decimal(0)


def test_format_amount_and_liability():
    assert format_amount(Decimal("1234.5")) == "¥1,234.50"
    assert format_amount(Decimal("-1234.5")) == "-¥1,234.50"
    assert format_amount(Decimal("1234.5"), show_sign=True) == "+¥1,234.50"
    assert format_amount(Decimal("10"), currency="USD") == "$10.00"

    # 信用卡欠款：库里正数，界面负数
    assert format_liability(Decimal("1000")) == "-¥1,000.00"
    assert format_liability(Decimal("-1000")) == "-¥1,000.00"


def test_minor_units_scale_per_currency():
    """最小货币单位的倍率跟着币种走：同样一个整数，在不同币种下是不同的钱。"""
    assert minor_to_decimal(12345678, "CNY") == Decimal("123456.78")
    assert minor_to_decimal(12345678, "USD") == Decimal("123456.78")
    assert minor_to_decimal(5000, "JPY") == Decimal("5000")
    assert minor_to_decimal(5000, "KRW") == Decimal("5000")
    assert minor_to_decimal(1234567, "KWD") == Decimal("1234.567")
    # 未知币种按两位小数处理
    assert minor_to_decimal(1250, "XYZ") == Decimal("12.50")
    assert currency_exponent("jpy") == 0
    assert currency_exponent("tnd") == 3
    assert currency_exponent(None) == 2


def test_minor_null_is_unknown_not_zero():
    """NULL = 未知。补成 0 会把「还没核对」说成「欠款为零」。"""
    assert minor_to_decimal(None, "CNY") is None
    assert decimal_to_minor(None, "CNY") is None


def test_minor_roundtrip():
    for currency, minor, text in (("CNY", 12345678, "123456.78"),
                                  ("JPY", 5000, "5000"),
                                  ("KWD", 1234567, "1234.567"),
                                  ("CNY", -10000, "-100.00")):
        assert minor_to_decimal(minor, currency) == Decimal(text)
        assert decimal_to_minor(Decimal(text), currency) == minor


def test_decimal_to_minor_rounds_half_up():
    """主单位最多保留币种自己的小数位，多出来的按 HALF_UP 进位而不是截断。"""
    assert decimal_to_minor(Decimal("1.005"), "CNY") == 101      # 进到分
    assert decimal_to_minor(Decimal("1.004"), "CNY") == 100
    assert decimal_to_minor(Decimal("2500.4"), "JPY") == 2500    # JPY 没有小数位
    assert decimal_to_minor(Decimal("1.0004"), "KWD") == 1000


# ----------------------------------------------------------- 成本估算

def test_repayment_cost_basic():
    result = fx.calculate_repayment_cost(fx.RepaymentCostInput(
        remaining_foreign=Decimal("1000"),
        existing_foreign=Decimal("200"),
        reserved_foreign=Decimal("100"),
        rate=Decimal("7.1234"),
    ))
    assert result.purchase_foreign == Decimal("700")
    assert result.cny_cost == Decimal("4986.38")  # 700 * 7.1234


def test_repayment_cost_applies_fee_and_discount():
    result = fx.calculate_repayment_cost(fx.RepaymentCostInput(
        remaining_foreign=Decimal("100"),
        existing_foreign=Decimal("0"),
        reserved_foreign=Decimal("0"),
        rate=Decimal("7.0000"),
        fixed_fee_cny=Decimal("20"),
        fee_rate=Decimal("0.003"),
        discount_cny=Decimal("5"),
    ))
    # 700 + 20 + 2.10 - 5 = 717.10
    assert result.cny_cost == Decimal("717.10")


def test_repayment_cost_never_negative():
    result = fx.calculate_repayment_cost(fx.RepaymentCostInput(
        remaining_foreign=Decimal("100"),
        existing_foreign=Decimal("500"),   # 已经买多了
        reserved_foreign=Decimal("0"),
        rate=Decimal("7"),
    ))
    assert result.purchase_foreign == Decimal("0")
    assert result.cny_cost == Decimal("0.00")


def test_normalized_rate_from_100_unit_quote():
    """中行牌价按每 100 外币报价，必须标准化成每 1 外币。"""
    assert fx.normalized_rate("712.34", 100) == Decimal("7.123400000000")
    assert fx.normalized_rate("7.1234", 1) == Decimal("7.123400000000")
    assert fx.normalized_rate("1", 0) == Decimal("1.000000000000")  # unit 兜底为 1


# ----------------------------------------------------------- 区间分析

def _series(n, start=Decimal("7.00"), step=Decimal("0.01")):
    return [start + step * i for i in range(n)]


def test_analysis_requires_minimum_samples():
    rule = fx.WINDOW_7_DAY  # 3 条样本
    result = fx.analyze_rates(Decimal("7.10"), _series(2), Decimal("100"), rule)
    assert result.sufficient is False
    assert result.label == "历史数据不足"
    assert result.saving_against_average == Decimal("0.00")


def test_thirty_day_window_requires_span_days():
    """只有最近几天的数据不能冒充「近 30 日」。"""
    rule = fx.WINDOW_30_DAY  # 20 条 + 覆盖 25 天
    samples = _series(25)
    too_short = fx.analyze_rates(Decimal("7.10"), samples, Decimal("100"), rule, span_days=10)
    assert too_short.sufficient is False
    ok = fx.analyze_rates(Decimal("7.10"), samples, Decimal("100"), rule, span_days=25)
    assert ok.sufficient is True
    assert ok.sample_count == 25


def test_analysis_percentile_rank_and_label():
    samples = _series(101)          # 7.00 .. 8.00
    rule = fx.WINDOW_7_DAY

    lowest = fx.analyze_rates(samples[0], samples, Decimal("100"), rule)
    assert lowest.label == "历史最低"
    assert lowest.rank == 1
    assert lowest.percentile == 0
    assert lowest.minimum == Decimal("7.00")
    assert lowest.maximum == Decimal("8.00")

    cheapest = fx.analyze_rates(Decimal("7.10"), samples, Decimal("100"), rule)
    assert cheapest.rank == 11
    assert cheapest.percentile == 10
    assert cheapest.label == "较优"

    middle = fx.analyze_rates(Decimal("7.50"), samples, Decimal("100"), rule)
    assert middle.percentile == 50
    assert middle.label == "一般"

    high = fx.analyze_rates(Decimal("7.95"), samples, Decimal("100"), rule)
    assert high.label == "偏高"


def test_analysis_saving_against_average():
    samples = [Decimal("7.00"), Decimal("7.50"), Decimal("8.00")]
    result = fx.analyze_rates(Decimal("7.00"), samples, Decimal("1000"), fx.WINDOW_7_DAY)
    assert result.average == Decimal("7.500000000000")
    # 均价 7.5，现价 7.0，买 1000 省 500
    assert result.saving_against_average == Decimal("500.00")


def test_analysis_ignores_non_positive_samples():
    samples = [Decimal("0"), Decimal("-1"), Decimal("7.00"), Decimal("7.10"), Decimal("7.20")]
    result = fx.analyze_rates(Decimal("7.10"), samples, Decimal("100"), fx.WINDOW_7_DAY)
    assert result.sample_count == 3


def test_analysis_series_helper_counts_distinct_days():
    series = [("2026-09-01", Decimal("7.00")), ("2026-09-01", Decimal("7.05")),
              ("2026-09-02", Decimal("7.10"))]
    result = fx.analysis_from_series(Decimal("7.05"), series, Decimal("100"),
                                     fx.WINDOW_7_DAY)
    assert result.sample_count == 3
    assert result.sufficient is True


def test_analysis_from_series_rejects_thirty_day_window_with_few_days():
    series = [("2026-09-15", Decimal("7.0")) for _ in range(30)]
    result = fx.analysis_from_series(Decimal("7.0"), series, Decimal("100"),
                                     fx.WINDOW_30_DAY)
    assert result.sufficient is False  # 只有 1 个自然日


# ----------------------------------------------------------- 分批购汇

def test_summarize_purchases_with_reversal():
    """冲正行必须同时冲掉外币与人民币成本，否则加权汇率会被抬高。"""
    lots = [
        fx.PurchaseLot(Decimal("1000"), Decimal("7100")),
        fx.PurchaseLot(Decimal("500"), Decimal("3600")),
        # 冲正第 2 笔：外币与成本同时取负
        fx.PurchaseLot(Decimal("-500"), Decimal("-3600"), reversal_of_id=1),
    ]
    summary = fx.summarize_purchases(lots, remaining_foreign=Decimal("2000"))
    assert summary.purchased_foreign == Decimal("1000")
    assert summary.cny_cost == Decimal("7100.00")
    # 加权成交价 = 7100 / 1000，而不是 10700 / 1000
    assert summary.weighted_rate == Decimal("7.1")
    assert summary.lot_count == 2            # 冲正行不计入笔数
    assert summary.unrepaid_foreign == Decimal("1000")
    assert summary.still_needed == Decimal("1000")


def test_full_reversal_leaves_zero_cost():
    lots = [
        fx.PurchaseLot(Decimal("1000"), Decimal("7100")),
        fx.PurchaseLot(Decimal("-1000"), Decimal("-7100"), reversal_of_id=1),
    ]
    summary = fx.summarize_purchases(lots, remaining_foreign=Decimal("1000"))
    assert summary.purchased_foreign == Decimal("0")
    assert summary.cny_cost == Decimal("0.00")
    assert summary.weighted_rate == Decimal("0")
    assert summary.unrepaid_foreign == Decimal("0")
    assert summary.still_needed == Decimal("1000")
    assert summary.lot_count == 1


def test_summarize_purchases_deducts_unrepaid():
    lots = [fx.PurchaseLot(Decimal("800"), Decimal("5680"), used_for_repayment=False)]
    summary = fx.summarize_purchases(lots, remaining_foreign=Decimal("1000"),
                                     existing_foreign=Decimal("100"))
    assert summary.unrepaid_foreign == Decimal("800")
    # 1000 - 100 - 800 = 100
    assert summary.still_needed == Decimal("100")


# --------------------------------------------------------------- 提醒

def _ctx(**kw):
    base = dict(rule_type=fx.FxAlertType.TARGET, today="2026-09-15")
    base.update(kw)
    return fx.FxAlertContext(**base)


def test_settled_statement_never_notifies():
    assert fx.evaluate_fx_alert(_ctx(settled=True, current_rate=Decimal("7"),
                                     target_rate=Decimal("8"))).should_notify is False


def test_same_day_is_notified_once():
    decision = fx.evaluate_fx_alert(_ctx(
        current_rate=Decimal("7"), target_rate=Decimal("8"),
        last_notified_date="2026-09-15", channel_configured=True, quote_fresh=True,
    ))
    assert decision.should_notify is False


def test_price_rule_without_channel_only_asks_to_configure():
    decision = fx.evaluate_fx_alert(_ctx(
        current_rate=Decimal("7"), target_rate=Decimal("8"), channel_configured=False))
    assert decision.should_notify is True
    assert "配置" in decision.message
    assert "最优" not in decision.message


def test_price_rule_with_stale_quote_stays_silent():
    decision = fx.evaluate_fx_alert(_ctx(
        current_rate=Decimal("7"), target_rate=Decimal("8"),
        channel_configured=True, quote_fresh=False))
    assert decision.should_notify is False


def test_target_rate_reached():
    hit = fx.evaluate_fx_alert(_ctx(current_rate=Decimal("7.00"), target_rate=Decimal("7.00"),
                                    channel_configured=True, quote_fresh=True))
    assert hit.should_notify is True
    miss = fx.evaluate_fx_alert(_ctx(current_rate=Decimal("7.10"), target_rate=Decimal("7.00"),
                                     channel_configured=True, quote_fresh=True))
    assert miss.should_notify is False


def test_good_window_rules():
    samples = _series(101)
    cheap = fx.analyze_rates(Decimal("7.05"), samples, Decimal("100"), fx.WINDOW_7_DAY)
    assert cheap.percentile <= 20
    hit = fx.evaluate_fx_alert(_ctx(
        rule_type=fx.FxAlertType.SEVEN_GOOD, seven=cheap,
        channel_configured=True, quote_fresh=True))
    assert hit.should_notify is True
    assert "近7日" in hit.message

    pricy = fx.analyze_rates(Decimal("7.95"), samples, Decimal("100"), fx.WINDOW_7_DAY)
    assert fx.evaluate_fx_alert(_ctx(
        rule_type=fx.FxAlertType.THIRTY_GOOD, thirty=pricy,
        channel_configured=True, quote_fresh=True)).should_notify is False


def test_due_and_overdue_rules():
    due = fx.evaluate_fx_alert(_ctx(rule_type=fx.FxAlertType.DUE_3, days_to_due=2))
    assert due.should_notify is True and "2天" in due.message
    assert fx.evaluate_fx_alert(_ctx(
        rule_type=fx.FxAlertType.DUE_3, days_to_due=5)).should_notify is False

    overdue = fx.evaluate_fx_alert(_ctx(rule_type=fx.FxAlertType.OVERDUE, days_to_due=-2))
    assert overdue.should_notify is True and "逾期" in overdue.message


@pytest.mark.parametrize("days,label,keyword", [
    (-1, "较优", "逾期"),
    (0, "较优", "还款日"),
    (2, "一般", "仅剩2天"),
    (5, "较优", "可以考虑购汇"),
    (20, "历史最低", "分批购汇"),
    (20, "偏高", "继续观察"),
])
def test_urgency_advice(days, label, keyword):
    assert keyword in fx.urgency_advice(days, label)


# ----------------------------------------------------------- 口径守卫

def test_valuation_series_rejects_mixed_quote_types():
    class Q:
        def __init__(self, t, r):
            self.quoteType = t
            self.rate = r

    good = [Q("VALUATION_MID", "7.1")]
    assert fx.ensure_valuation_series(good) == [Decimal("7.1")]

    mixed = [Q("VALUATION_MID", "7.1"), Q("BANK_SPOT_SELL", "7.2")]
    with pytest.raises(ValueError, match="不能混算"):
        fx.ensure_valuation_series(mixed)


# ----------------------------------------------------------- 汇率方向
#
# fx_rate_map 在 ui/common.py（要用 Qt 的地方顺手取），但它的**方向**是金额口径
# 问题，算错就是把钱算错，所以守卫放在这份金额测试里。

def _fx_db():
    import sqlite3

    from types import SimpleNamespace

    conn = sqlite3.connect(":memory:")
    conn.row_factory = sqlite3.Row
    conn.execute(
        "CREATE TABLE bank_fx_quotes (id INTEGER PRIMARY KEY, bankCode TEXT,"
        " baseCurrency TEXT, foreignCurrency TEXT, rawRate TEXT, quoteUnit INTEGER,"
        " normalizedRate TEXT, quoteType TEXT, source TEXT, quotedAt INTEGER,"
        " fetchedAt INTEGER, manual INTEGER)")
    return SimpleNamespace(conn=conn)


def test_fx_rate_map_用实时汇率且不取倒数():
    """实时汇率已经是「1 外币 = X CNY」（domain/live_rates 取过倒数）。

    方向这一条曾经出过大事故（2026-09-18）：2,900 JPY 被乘上 23.212 显示成
    ¥67,314.80，而 9.69 USD 被乘上 0.14909 显示成 ¥1.44——汇率展示是对的，
    折算是反的。现在倒数的活只在 `live_rates` 里做一次，这里直接用。
    """
    from cardwallet_pc.ui.common import fx_rate_map
    from cardwallet_pc.domain.money import round_cent

    repo = _fx_db()
    live = {"JPY": Decimal("0.0455"), "USD": Decimal("7.10")}

    rates = fx_rate_map(repo, live)
    assert rates["CNY"] == 1
    assert rates["JPY"] == Decimal("0.0455")
    assert rates["USD"] == Decimal("7.10")

    # 用真实口径回算：2,900 JPY ≈ ¥124.95、9.69 USD ≈ ¥68.80（常识区间）
    assert round_cent(Decimal("2900") * rates["JPY"]) == Decimal("131.95")
    assert round_cent(Decimal("9.69") * rates["USD"]) == Decimal("68.80")


def test_fx_rate_map_没有实时汇率时才回退银行牌价():
    """实时汇率缺失 → 用 bank_fx_quotes 的 VALUATION_MID（不取倒数）。"""
    from cardwallet_pc.ui.common import fx_rate_map

    repo = _fx_db()
    repo.conn.execute(
        "INSERT INTO bank_fx_quotes VALUES (1,'BOC','CNY','JPY','4.55',100,"
        "'0.0455','VALUATION_MID','中行',900,900,0)")
    repo.conn.execute(
        "INSERT INTO bank_fx_quotes VALUES (2,'BOC','CNY','USD','730',100,"
        "'7.30','BANK_SPOT_SELL','中行',900,900,0)")

    rates = fx_rate_map(repo, {})
    assert rates["JPY"] == Decimal("0.0455")          # 直接用，不取倒数
    assert "USD" not in rates, "卖出价永不入估值口径"
    assert rates["CNY"] == 1


def test_fx_rate_map_拿不到就明确缺着_绝不填_1_1():
    """没有实时汇率、也没有银行牌价时，这个币种必须不在 map 里。

    填 1:1 等于让外币账目静默算错——USD 账户会看起来只值 100 元。
    """
    from cardwallet_pc.ui.common import fx_rate_map

    rates = fx_rate_map(_fx_db(), {})
    assert dict(rates) == {"CNY": Decimal(1)}, rates
