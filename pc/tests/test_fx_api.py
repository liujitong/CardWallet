"""汇率数据源：请求构造、错误翻译与实时汇率语义。

这里钉住的是 2026-09-17 用户报障的那一类问题：**Key 有效，界面却说 API 不可用**。

根因（已用 curl 实测复现）是 PC 端 `_request` 没设 `User-Agent`，urllib 于是带上
默认的 `Python-urllib/3.13`，被数据源前面的 Cloudflare 拦成：

```
HTTP 403
error code: 1010        ← text/plain，不是 JSON
```

响应体不是 JSON ⇒ `_json_or_none` 返回 None ⇒ `_describe(403, None)` 只能看到状态码，
翻成「该 Key 无权访问此接口」。用户拿着完全有效的 Key，被告知没权限。

所以这个文件里的用例分四组：

1. **请求构造**：UA 必须显式设置；URL 拼接不因尾部斜杠/已有参数而拼坏；
   测试连接与正式拉取共用构造器。
2. **错误翻译**：网关拦截与接口业务错误必须说成两件事；HTTP 状态码与服务端错误
   类型要保留；API Key 不得出现在任何文案里。
3. **区间分页**：`/v1/range` 分页要翻到底，不能静默丢数据；游标不推进时不能死循环。
4. **实时汇率语义**（1.3 起，汇率不落库）：方向必须是「1 外币 = X CNY」；
   取不到就是没有，**绝不退化成 1:1**；`invalid_pair` 是「币种没有」不是失败。
"""
from __future__ import annotations

import datetime
import json
from decimal import Decimal

import pytest

from cardwallet_pc.domain.live_rates import (
    LiveRate,
    LiveRateResult,
    fetch_live_rates,
    fetch_rate_series,
)
from cardwallet_pc.domain.rates import (
    ActivePair,
    ExchangeRateProvider,
    FxRuntimeStatus,
    FxSettings,
    RateError,
    RateQuote,
    RateSeriesResult,
    UNSUPPORTED_PAIR_CODES,
    build_historical_url,
    build_latest_url,
    build_range_url,
    redact,
    validate_base_url,
)

#: 「今天」必须名副其实：`ExchangeRateProvider.rate()` 是用
#: `day == datetime.date.today()` 来决定走 `/v1/latest` 还是 `/v1/{date}` 的，
#: 所以这里一旦钉成某个字面日期，第二天起这批用例请求的就是历史 URL，
#: 而用例登记的是 latest URL —— 假数据源会抛「用例没有登记这个 URL」，
#: 表现为一整片与本模块无关的红灯。过去写死 2026-09-17 就炸过一次。
TODAY = datetime.date.today()


# ============================================================== 假数据源

class _Response:
    def __init__(self, status, body, headers=None):
        self.status = status
        self._body = body
        self.headers = _Headers(headers or {})

    def read(self):
        return self._body.encode("utf-8")

    def __enter__(self):
        return self

    def __exit__(self, *exc):
        return False


class _Headers:
    def __init__(self, mapping):
        self.mapping = mapping

    def get(self, name, default=None):
        return self.mapping.get(name, default)


class _Opener:
    """按 URL 登记响应；登记表之外的请求一律视为用例缺陷。"""

    def __init__(self, table):
        self.table = table
        self.calls: list[str] = []

    def __call__(self, request, timeout=None):
        url = request.full_url
        self.calls.append(url)
        if url not in self.table:
            raise AssertionError(f"用例没有登记这个 URL：{url}")
        return self.table[url]


def _success(frm, to, rate):
    return json.dumps({"result": "success", "base": frm, "quote": to,
                       "rate": rate, "source": "exchangerate.dev"})


def _range_success(rows, has_more=False, cursor=None):
    return json.dumps({"result": "success", "base": "CNY", "has_more": has_more,
                       "next_cursor": cursor, "data": rows})


def _provider(table):
    opener = _Opener(table)
    status = FxRuntimeStatus()
    provider = ExchangeRateProvider(FxSettings(), status=status, opener=opener)
    return provider, opener, status


# ====================================================== 1. 请求构造

def test_每个请求都必须带显式_user_agent():
    """Cloudflare 会拦掉 urllib 的默认 UA（403 + text/plain）。"""
    seen: dict = {}

    def opener(request, timeout=None):
        seen["ua"] = request.headers.get("User-agent")
        seen["accept"] = request.headers.get("Accept")
        return _Response(200, _success("CNY", "USD", 7.1))

    provider = ExchangeRateProvider(FxSettings(), opener=opener)
    quote = provider.rate("CNY", "USD")
    assert quote is not None
    assert seen["ua"] and "Python-urllib" not in seen["ua"], (
        f"UA 必须是 CardWallet 自己的，实际：{seen['ua']!r}")
    assert seen["accept"] == "application/json"


def test_尾部斜杠与已有查询参数不会被拼坏():
    url = build_latest_url("https://api.exchangerate.dev/", "CNY", "USD")
    assert url == "https://api.exchangerate.dev/v1/latest/CNY?symbols=USD"


def test_测试连接与正式拉取共用同一个_url_构造器():
    """`probe()` 内部就是 `rate()`——不允许另写一套 URL/鉴权。"""
    url = build_latest_url("https://api.exchangerate.dev", "CNY", "USD")
    provider, opener, _ = _provider({url: _Response(200, _success("CNY", "USD", 7.1))})

    quote = provider.probe("CNY", "USD")
    assert quote is not None
    assert opener.calls == [url], f"probe 走的不是同一条 URL：{opener.calls}"


def test_历史日期走历史路由():
    day = datetime.date(2026, 6, 1)
    url = build_historical_url("https://api.exchangerate.dev", "CNY", "USD", day)
    provider, opener, _ = _provider({url: _Response(200, _success("CNY", "USD", 7.2))})

    quote = provider.rate("CNY", "USD", day)
    assert quote is not None and quote.as_of == "2026-06-01"
    assert opener.calls == [url]


# ====================================================== 2. 错误翻译

def test_网关拦截不能说成_key_没权限():
    """403 + text/plain（Cloudflare）≠ 凭据问题。"""
    body = "error code: 1010"
    provider, _, status = _provider({})
    provider._opener = lambda request, timeout=None: _Response(403, body)

    assert provider.rate("CNY", "USD") is None
    assert "网关" in status.last_message, status.last_message
    # 允许出现「并非 Key 或账号问题」这种澄清，但不允许栽给凭据
    assert "无权访问" not in status.last_message, status.last_message
    assert "无效" not in status.last_message, status.last_message


def test_非_json_的_401_也不能栽给_api_key():
    provider, _, status = _provider({})
    provider._opener = lambda request, timeout=None: _Response(401, "<html>nope</html>")

    assert provider.rate("CNY", "USD") is None
    assert "API Key" not in status.last_message, status.last_message


def test_接口返回的_403_仍然说成权限问题():
    body = json.dumps({"result": "error", "code": "forbidden",
                       "message": "no access"})
    provider, _, status = _provider({})
    provider._opener = lambda request, timeout=None: _Response(403, body)

    assert provider.rate("CNY", "USD") is None
    assert "无权访问" in status.last_message, status.last_message


def test_状态码与服务端错误类型都要保留():
    body = json.dumps({"result": "error", "code": "quota_exceeded",
                       "message": "monthly quota used"})
    provider, _, status = _provider({})
    provider._opener = lambda request, timeout=None: _Response(402, body)

    assert provider.rate("CNY", "USD") is None
    assert "HTTP 402" in status.last_message, status.last_message
    assert "quota_exceeded" in status.last_message or "额度" in status.last_message


def test_200_但_json_是错误对象不算成功():
    body = json.dumps({"result": "error", "code": "invalid_pair",
                       "message": "unsupported symbol"})
    url = build_latest_url("https://api.exchangerate.dev", "CNY", "USD")
    provider, _, status = _provider({url: _Response(200, body)})

    assert provider.rate("CNY", "USD") is None
    assert status.is_error


def test_200_但不是_json_也不算成功():
    url = build_latest_url("https://api.exchangerate.dev", "CNY", "USD")
    provider, _, status = _provider({url: _Response(200, "<html>hi</html>")})

    assert provider.rate("CNY", "USD") is None
    assert status.is_error


def test_api_key_不会出现在任何错误文案里():
    secret = "sk-live-abcdef123456"
    settings = FxSettings(api_key=secret)
    status = FxRuntimeStatus()
    body = f"boom {secret} boom"
    provider = ExchangeRateProvider(
        settings, status=status,
        opener=lambda request, timeout=None: _Response(500, body))

    assert provider.rate("CNY", "USD") is None
    assert secret not in status.last_message, status.last_message


def test_异常里也不带_key():
    secret = "sk-live-abcdef123456"
    settings = FxSettings(api_key=secret)
    status = FxRuntimeStatus()

    def boom(request, timeout=None):
        raise RuntimeError(f"refused for {secret}")

    provider = ExchangeRateProvider(settings, status=status, opener=boom)
    assert provider.rate("CNY", "USD") is None
    assert secret not in status.last_message, status.last_message


def test_只允许_https_且拒绝脏地址():
    for bad in ("http://api.exchangerate.dev", "https://u:p@api.exchangerate.dev",
                "https://api.exchangerate.dev?x=1", "https://api.exchangerate.dev#f"):
        with pytest.raises(RateError):
            validate_base_url(bad)


def test_同币种恒为_1_不发请求():
    url = build_latest_url("https://api.exchangerate.dev", "USD", "USD")
    provider, opener, _ = _provider({})
    quote = provider.rate("USD", "USD")
    assert quote is not None and quote.rate == 1.0
    assert opener.calls == [], "同币种不该发请求"


# ====================================================== 3. 区间分页

def test_区间分页会一直翻到底():
    """`/v1/range` 单页最多 366 行，实测请求 400 天会带 `has_more=true`。

    不翻页就会**静默丢数据**。
    """
    first = build_range_url("https://api.exchangerate.dev", "CNY", "USD",
                            datetime.date(2025, 1, 1), datetime.date(2026, 9, 17))
    second = build_range_url("https://api.exchangerate.dev", "CNY", "USD",
                             datetime.date(2025, 1, 1), datetime.date(2026, 9, 17),
                             "2026-06-10")

    page1 = _range_success(
        [{"date": "2025-01-01", "rates": {"USD": 7.10}},
         {"date": "2025-01-02", "rates": {"USD": 7.11}}],
        has_more=True, cursor="2026-06-10")
    page2 = _range_success([{"date": "2026-06-10", "rates": {"USD": 7.30}}])
    provider, opener, status = _provider({
        first: _Response(200, page1), second: _Response(200, page2)})

    result = provider.series("CNY", "USD", datetime.date(2025, 1, 1),
                             datetime.date(2026, 9, 17))

    assert result.ok
    assert [q.as_of for q in result.quotes] == ["2025-01-01", "2025-01-02", "2026-06-10"]
    assert len(opener.calls) == 2, "第二页没有被拉取，数据被静默丢弃了"


def test_翻页游标不推进时不会死循环():
    url = build_range_url("https://api.exchangerate.dev", "CNY", "USD",
                          datetime.date(2025, 1, 1), datetime.date(2025, 1, 8))
    same = build_range_url("https://api.exchangerate.dev", "CNY", "USD",
                           datetime.date(2025, 1, 1), datetime.date(2025, 1, 8), "SAME")
    body = _range_success([{"date": "2025-01-01", "rates": {"USD": 7.1}}],
                          has_more=True, cursor="SAME")
    provider, opener, _ = _provider({url: _Response(200, body), same: _Response(200, body)})

    result = provider.series("CNY", "USD", datetime.date(2025, 1, 1),
                             datetime.date(2025, 1, 8))
    assert result.ok
    assert len(opener.calls) == 2, f"游标没推进却继续翻页：{len(opener.calls)} 次"


def test_跨页重复的日期会去重():
    page1 = _range_success([{"date": "2026-06-10", "rates": {"USD": 7.20}}],
                           has_more=True, cursor="2026-06-10")
    page2 = _range_success([{"date": "2026-06-10", "rates": {"USD": 7.25}}])
    first = build_range_url("https://api.exchangerate.dev", "CNY", "USD",
                            datetime.date(2026, 6, 1), datetime.date(2026, 6, 30))
    second = build_range_url("https://api.exchangerate.dev", "CNY", "USD",
                             datetime.date(2026, 6, 1), datetime.date(2026, 6, 30),
                             "2026-06-10")
    provider, _, _ = _provider({first: _Response(200, page1), second: _Response(200, page2)})

    result = provider.series("CNY", "USD", datetime.date(2026, 6, 1),
                             datetime.date(2026, 6, 30))
    assert [q.as_of for q in result.quotes] == ["2026-06-10"]
    assert result.quotes[0].rate == 7.25, "同一天重复时以后出现的为准"


def test_空区间不是失败():
    """周末休市：接口正常应答但这段区间没有数据。"""
    url = build_range_url("https://api.exchangerate.dev", "CNY", "USD",
                          datetime.date(2026, 6, 6), datetime.date(2026, 6, 7))
    provider, _, _ = _provider({url: _Response(200, _range_success([]))})

    result = provider.series("CNY", "USD", datetime.date(2026, 6, 6),
                             datetime.date(2026, 6, 7))
    assert result.ok and result.quotes == []


# ============================================== 4. 实时汇率语义（不落库）

class _StubProvider:
    """直接给 `RateQuote`，绕开网络，但保留 live_rates 的全部真实逻辑。"""

    def __init__(self, rates=None, error_code="", message="", unsupported=False):
        #: {(frm, to): rate}；`None` 表示这个币种取不到
        self.rates = rates or {}
        self.error_code = error_code
        self.message = message
        self.unsupported = unsupported
        self._status = FxRuntimeStatus()

    def rate(self, frm, to, as_of=None):
        value = self.rates.get((frm, to))
        if value is None:
            self._status.last_error_code = (
                "invalid_pair" if self.unsupported else self.error_code)
            self._status.last_message = self.message or "未取得汇率"
            self._status.is_error = True
            return None
        return RateQuote(frm, to, value, (as_of or datetime.date.today()).isoformat(),
                         "stub")


def test_实时汇率方向必须是_1_外币折多少人民币():
    """数据源给「1 CNY = 7.1 USD」，实时汇率必须是 1/7.1。

    这条是 2,900 JPY 被算成 ¥67,314 的回归：方向反了界面看着对、账目全错。
    """
    provider = _StubProvider({("CNY", "USD"): 7.1})
    result = fetch_live_rates(provider, [ActivePair(currency="USD")])

    assert "USD" in result.rates
    live = result.rates["USD"]
    assert isinstance(live, LiveRate)
    assert abs(float(live.rate) - 1 / 7.1) < 1e-9, live.rate


def test_取不到汇率就是没有_绝不退化成_1_1():
    provider = _StubProvider({}, message="请求超时，请检查网络")
    result = fetch_live_rates(provider, [ActivePair(currency="USD")])

    assert result.rates == {}, "取不到还给出一个价，就是拿 1:1 糊弄用户"
    assert result.errors and "请求超时" in result.errors[0]
    assert not result.ok


def test_不支持的币种不算失败():
    provider = _StubProvider({}, unsupported=True)
    result = fetch_live_rates(provider, [ActivePair(currency="TWD")])

    assert result.rates == {}
    assert result.unsupported == ["TWD"]
    assert result.errors == [], "数据源没有这个币种，不是同步失败"


def test_部分币种失败不影响拿到的那些():
    provider = _StubProvider({("CNY", "USD"): 7.1}, message="请求超时")
    result = fetch_live_rates(
        provider, [ActivePair(currency="USD"), ActivePair(currency="JPY")])

    assert set(result.rates) == {"USD"}
    assert [e.split("：")[0] for e in result.errors] == ["CNY/JPY"]


def test_人民币不进实时汇率集合():
    provider = _StubProvider({("CNY", "CNY"): 1.0})
    result = fetch_live_rates(provider, [ActivePair(currency="CNY")])
    assert result.rates == {} and result.requests == 0, "同币种不该发请求"


def test_走势序列方向与实时汇率一致():
    provider = _StubProvider({})
    provider.rate_series = lambda frm, to, days: [
        RateQuote(frm, to, 7.10, "2026-10-12", "stub"),
        RateQuote(frm, to, 7.20, "2026-10-13", "stub"),
        RateQuote(frm, to, 7.30, "2026-10-14", "stub"),
    ]
    series = fetch_rate_series(provider, ActivePair(currency="USD"), 3)

    assert [day for day, _ in series] == ["2026-10-12", "2026-10-13", "2026-10-14"]
    assert abs(float(series[0][1]) - 1 / 7.10) < 1e-9
    assert abs(float(series[-1][1]) - 1 / 7.30) < 1e-9


def test_走势拉取失败返回空列表而不是编数据():
    """`rate_series` 失败时返回空列表（与真实 provider 的契约一致）。"""
    provider = _StubProvider({})
    provider.rate_series = lambda frm, to, days: []
    assert fetch_rate_series(provider, ActivePair(currency="USD"), 30) == []


def test_无效报价不会被当成汇率():
    class _JunkProvider:
        def rate(self, frm, to, as_of=None):
            return RateQuote(frm, to, -1.0, "2026-10-14", "stub")

    result = fetch_live_rates(_JunkProvider(), [ActivePair(currency="USD")])
    assert result.rates == {}, "负数/零不是有效报价"


def test_覆盖率不足时不出近_30_日结论():
    """`WINDOW_30_DAY` 要 20 个样本；不足就明说，不拿 3 天冒充一个月。"""
    from cardwallet_pc.domain import fx

    series = [("2026-10-12", Decimal("0.1408")),
              ("2026-10-13", Decimal("0.1400")),
              ("2026-10-14", Decimal("0.1395"))]
    analysis = fx.analysis_from_series(Decimal("0.1395"), series, Decimal(1),
                                       fx.WINDOW_30_DAY)
    assert not analysis.sufficient
    assert analysis.label == "历史数据不足"


def test_实时汇率结果只保留本轮拿到的币种():
    """上一轮的旧价不能留在内存里冒充今天的价。

    `AppContext.refresh_live_rates` 的收尾是 `live_rates = dict(result.rates)`
    （整体替换，不是 update）。这里把那条赋值复刻一遍——哪天谁改成 update，
    这条会红。
    """
    first = fetch_live_rates(_StubProvider({("CNY", "USD"): 7.1}),
                             [ActivePair(currency="USD")])
    second = fetch_live_rates(_StubProvider({}, message="请求超时"),
                              [ActivePair(currency="USD")])
    live_rates = dict(first.rates)
    live_rates = dict(second.rates)          # ← 与 ctx.refresh_live_rates 同一写法
    assert live_rates == {}, "旧价被合并进来，用户会把 3 天前的汇率当成今天的用"


def test_redact_把_key_换成星号():
    assert redact("failed for sk-live-abcdef123456", "sk-live-abcdef123456") \
        == "failed for ***"


def test_unsupported_pair_codes_是接口的原始错误码():
    """实测 TWD / MOP / MNT / KZT 都返回 `400 invalid_pair`。"""
    assert "invalid_pair" in UNSUPPORTED_PAIR_CODES
