"""实时汇率：现场拉取，**不落库、不用旧值冒充**。

对应 Android `data/currency/ExchangeRateRepository`（内存态那一支）。1.3 起汇率
缓存表（`fx_rates` / `fx_pair_states`）整体删除，汇率只以两种形式存在：

* **内存**（本模块 + `ui.context.AppContext.live_rates`）——进程内有效，重启重拉；
* **请求里**（`ExchangeRateProvider`）——取不到就明确缺汇率。

三条硬规则（任何一条都不能放松）：

1. **方向统一为「1 外币 = X 人民币」**。数据源给的是「1 CNY = rate 外币」
   （`RateQuote` 的语义），所以这里一律取倒数。历史上直接当乘数用，把 2,900 JPY
   算成 ¥67,314——汇率显示是对的，折算是反的。
2. **取不到就没有，绝不退化成 1:1**。按 1:1 折算等于让外币账目静默算错。
3. **区分「请求失败」与「币种不支持」**。`invalid_pair` 是该币种数据源没有，
   不是网络故障，不能算成失败。
"""
from __future__ import annotations

import datetime
from dataclasses import dataclass, field
from decimal import Decimal

from .rates import UNSUPPORTED_PAIR_CODES, ActivePair, normalize_code


@dataclass(frozen=True)
class LiveRate:
    """一条实时报价，方向固定为「1 外币 = `rate` 人民币」。"""

    currency: str
    rate: Decimal
    as_of: str
    source: str = "exchangerate.dev"

    @property
    def valid(self) -> bool:
        return self.rate > 0


@dataclass
class LiveRateResult:
    """一次实时拉取的结果。`rates` 里**只有**真的拿到了的币种。"""

    rates: dict[str, LiveRate] = field(default_factory=dict)
    #: 「{币种}：一句话原因」，只记**真的失败**（网络/超时/超额）。
    errors: list[str] = field(default_factory=list)
    #: 数据源压根不提供的币种（`invalid_pair`）。不算失败，也不该反复重试。
    unsupported: list[str] = field(default_factory=list)
    #: 真的发出去的请求数，用于额度自省与界面说明。
    requests: int = 0

    @property
    def ok(self) -> bool:
        return bool(self.rates) and not self.errors


def _to_cny_rate(quote) -> Decimal | None:
    """把「1 CNY = X 外币」的报价取倒数成「1 外币 = X CNY」。

    取倒数**必须**在 Decimal 里做：float 相除再转 Decimal 会带上二进制误差，
    7.10 的倒数可能是 0.14084507042253518...，界面四舍五入后与银行牌价差一分钱。
    """
    if quote is None or not quote.valid:
        return None
    try:
        value = Decimal(str(quote.rate))
    except Exception:  # noqa: BLE001
        return None
    if value <= 0:
        return None
    return (Decimal(1) / value).normalize()


def fetch_live_rates(provider, pairs, *, as_of: datetime.date | None = None) -> LiveRateResult:
    """按需实时拉取一组币种对。`provider` 需提供 `rate(frm, to, as_of)`。

    同一个 provider 里的 `FxRuntimeStatus` 会被逐次请求覆写，所以每个币种的
    结论都在**这一轮迭代内**当场取走，不等到最后统一读——那只会看到最后一个
    币种的状态，前面的失败原因全部丢失。
    """
    result = LiveRateResult()
    seen: set[str] = set()
    for pair in pairs:
        base, quote = pair.key
        code = normalize_code(quote)
        if not code or code == base or code in seen:
            continue
        seen.add(code)
        result.requests += 1
        quote_obj = provider.rate(base, quote, as_of)
        rate = _to_cny_rate(quote_obj)
        if rate is not None:
            result.rates[code] = LiveRate(
                currency=code, rate=rate,
                as_of=quote_obj.as_of, source=quote_obj.source)
            continue
        message = getattr(provider, "_status", None)
        reason = (getattr(message, "last_message", "") or "未取得汇率")
        error_code = getattr(message, "last_error_code", "") or ""
        if error_code in UNSUPPORTED_PAIR_CODES:
            result.unsupported.append(code)
        else:
            result.errors.append(f"{base}/{code}：{reason}")
    return result


def fetch_rate_series(provider, pair: ActivePair, days: int) -> list[tuple[str, Decimal]]:
    """近 N 日序列，`(日期, 1 外币 = X CNY)` 升序。失败或无数据返回空列表。

    方向与 `LiveRate` 一致（取倒数），因此图表、百分位分析与折算用的是同一口径。
    样本不足时**返回短序列**，由调用方用 `fx.WINDOW_*_DAY` 的样本数门槛把关，
    绝不拿几天的数据冒充「近 30 日」。
    """
    base, quote = pair.key
    if days <= 0 or not quote or quote == base:
        return []
    outcome = provider.rate_series(base, quote, days)
    return [(q.as_of, rate) for q in outcome
            if (rate := _to_cny_rate(q)) is not None]


__all__ = ["LiveRate", "LiveRateResult", "fetch_live_rates", "fetch_rate_series"]
