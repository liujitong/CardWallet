"""汇率数据源层。移植自 Android `data/currency/ExchangeRateDevProvider.kt`。

设计约束（与 Android 完全一致，任何一条都不能放松）：

* **取不到就返回 None，绝不猜**。请求失败、超出额度、币种不支持、返回值非有限
  正数，一律返回 `None`，由调用方转成显式的「缺汇率」，**绝不退化成 1:1**。
  把拿不到汇率当成 1:1 是最危险的错误——它会让一个 USD 账户看起来只值 100 元。
* **区分「请求失败」与「区间无数据」**。外汇周末休市，本来就查不到数据；
  把「空区间」当成失败会导致每个周末无限重试。
* **本层不做缓存、不落库**。汇率一律实时获取（`ui.context.LiveRateService`），
  拿不到就明确缺汇率，**绝不用旧值冒充**，更绝不退化成 1:1。
* **只发 HTTPS**，并且拒绝带用户信息/查询串/片段的 base_url。

数据源为 [exchangerate.dev](https://exchangerate.dev/zh/docs)，三个接口语义都是
「1 base = rate quote」，与 `RateQuote` 一致：

* 当天：`GET {baseUrl}/v1/latest/{FROM}?symbols={TO}`
* 历史某天：`GET {baseUrl}/v1/{YYYY-MM-DD}/{FROM}?symbols={TO}`
* 区间序列：`GET {baseUrl}/v1/range?base={FROM}&symbols={TO}&start_date=&end_date=`

URL 一律由本模块的三个 `build_*_url()` 纯函数拼装，**测试连接与正式拉取走同一套
构造器、同一个 `_request()`、同一份鉴权逻辑**。历史上测试连接与正式拉取各拼各的，
于是出现「测试通过、正式拉取失败」——这类分叉在这里被结构性地排除。

## 为什么必须显式设 User-Agent（2026-09-17 定位）

数据源前面是 Cloudflare，而它会拦掉 urllib 的默认 UA：

```
User-Agent: Python-urllib/3.13  → HTTP 403，响应体是 text/plain 的 "error code: 1010"
User-Agent: CardWallet/3.2.2    → HTTP 200 {"result":"success",...}
```

被拦下来的响应**不是 JSON**，于是 `_json_or_none` 返回 None，`_describe` 只能看到
`code=403`，翻成「该 Key 无权访问此接口」——用户拿着完全有效的 Key 却被告知没权限。
这正是「Key 有效但界面提示 API 不可用」的根因。

所以本模块有两条硬规则：

1. **每个请求都必须带显式的 `USER_AGENT`**，绝不把 UA 交给 urllib 的默认值；
2. **非 JSON 的错误体不能被当成「API 语义的错误」**。网关拦截与接口返回的业务错误
   必须分开表达，否则任何中间层都能把网络问题伪装成「你的 Key 有问题」。
"""
from __future__ import annotations

import datetime
import json
import urllib.error
import urllib.parse
import urllib.request
from dataclasses import dataclass

from cardwallet_pc import __version__

DEFAULT_BASE_URL = "https://api.exchangerate.dev"
PROVIDER_ID = "exchangerate.dev"

#: 请求头里的 UA。**不能删**——见模块开头的 Cloudflare 说明。
USER_AGENT = f"CardWallet/{__version__}"

CONNECT_TIMEOUT_S = 10
READ_TIMEOUT_S = 10

#: `/v1/range` 单页最多返回 366 行并且**会分页**（`has_more` / `next_cursor`）。
#: 实测：请求 400 天只回 366 条、`has_more=true`。不翻页就会静默丢数据，
#: 还会把 `covered_until` 推到最后一天，之后再也不会补——这是最隐蔽的一种丢数据。
RANGE_MAX_PAGES = 12

# 免费匿名额度的提示阈值：低于这个余量就在界面上提醒用户考虑填 API Key。
LOW_QUOTA_THRESHOLD = 10

#: 表示「这个币种数据源压根没有」而不是「这次请求失败了」的接口错误码。
#: 实测 TWD / MOP / MNT / KZT 都返回 `400 invalid_pair: unsupported symbol: XXX`。
UNSUPPORTED_PAIR_CODES = frozenset({"invalid_pair", "unsupported_symbol",
                                    "unsupported_pair"})


class RateError(RuntimeError):
    """一次请求失败。`message` 已经是给人看的中文。"""


@dataclass(frozen=True)
class RateQuote:
    """一次汇率报价：1 单位 `base` 折合 `rate` 单位 `quote`。"""

    base: str
    quote: str
    rate: float
    as_of: str          # ISO yyyy-MM-dd，字典序即时间序
    source: str

    @property
    def valid(self) -> bool:
        """只有有限正数才算有效报价；0、负数、NaN、Inf 一律无效。"""
        return _is_valid_number(self.rate)


@dataclass
class FxSettings:
    """汇率数据源的可配置项。三项都会落盘。"""

    enabled: bool = True
    api_key: str = ""                 # 留空走匿名试用额度
    base_url: str = DEFAULT_BASE_URL

    def config_token(self) -> str:
        """配置指纹。任何改变请求结果的配置变化都会让缓存键失效。"""
        return f"{PROVIDER_ID}|{self.enabled}|{self.base_url.strip()}|{hash(self.api_key.strip())}"

    def to_json(self) -> dict:
        return {"enabled": self.enabled, "api_key": self.api_key,
                "base_url": self.base_url}

    @classmethod
    def from_json(cls, data: dict | None) -> "FxSettings":
        data = data or {}
        base = str(data.get("base_url") or "").strip().rstrip("/")
        return cls(
            enabled=bool(data.get("enabled", True)),
            api_key=str(data.get("api_key") or "").strip(),
            base_url=base or DEFAULT_BASE_URL,
        )


@dataclass
class FxRuntimeStatus:
    """最近一次请求的结果，只用于界面展示，不落盘。

    `is_error` 只描述**最近一次请求**本身；它**不等于**「没有数据可用」。
    哪些币种拿到了、哪些没有，由调用方按 `live_rates` 的键自己看。
    """

    last_attempt_at: int = 0
    last_success_at: int = 0
    last_message: str = ""
    is_error: bool = False
    rate_limit_remaining: int | None = None
    #: 最近一次失败的**接口错误码**（`invalid_pair` / `rate_limited` / …），
    #: 拿不到错误对象时为空串。用来区分「这个币种永久不支持」与「这次网络不好」——
    #: 前者不该无限重试，后者必须重试。
    last_error_code: str = ""

    @property
    def has_result(self) -> bool:
        return bool(self.last_message)

    def clear(self) -> None:
        """改配置时清掉陈旧结论，避免把上一次的失败原因展示给刚填好新 Key 的用户。"""
        self.last_message = ""
        self.is_error = False
        self.last_error_code = ""


class RateSeriesResult:
    """区间拉取结果。

    **必须区分失败与空区间**：`Failure` 表示请求本身没成功（断网、超额、服务端
    错误），稍后应当重试；`Success` 且列表为空表示接口正常应答但这段区间没有数据
    （外汇周末休市），重试多少次也不会有，覆盖进度应当直接推到最后一天。
    """

    __slots__ = ("quotes", "failure", "unsupported")

    def __init__(self, quotes: list[RateQuote] | None = None, failure: str = "",
                 unsupported: bool = False):
        self.quotes = quotes or []
        self.failure = failure
        #: 该币种**永久**不被数据源支持（`invalid_pair`）。这类失败重试多少次都一样，
        #: 所以既不计入「网络失败」，也不做退避重试——否则一个新台币账户就会让
        #: 整个汇率页永远显示红色失败。
        self.unsupported = unsupported

    @property
    def ok(self) -> bool:
        return not self.failure

    @classmethod
    def success(cls, quotes: list[RateQuote]) -> "RateSeriesResult":
        return cls(quotes=quotes)

    @classmethod
    def failed(cls, reason: str, unsupported: bool = False) -> "RateSeriesResult":
        return cls(failure=reason or "网络不可用", unsupported=unsupported)


def _is_valid_number(value) -> bool:
    try:
        f = float(value)
    except (TypeError, ValueError):
        return False
    return f == f and f not in (float("inf"), float("-inf")) and f > 0.0


def normalize_code(code: str) -> str:
    return (code or "").strip().upper()


def validate_base_url(url: str) -> str:
    """只允许干净的 HTTPS 地址。返回规范化后的地址，不合法则抛 `RateError`。

    与 WebDAV 侧同一套严格标准：拒绝 http、拒绝内嵌账号、拒绝查询串与片段——
    这些都可能把 API Key 或用户身份悄悄带出去。
    """
    raw = (url or "").strip()
    if not raw:
        raise RateError("接口地址不能为空")
    parsed = urllib.parse.urlsplit(raw)
    if parsed.scheme.lower() != "https":
        raise RateError("只允许 HTTPS 接口地址")
    if parsed.username or parsed.password:
        raise RateError("接口地址不能包含账号信息")
    if parsed.query or parsed.fragment:
        raise RateError("接口地址不能带查询参数或片段")
    if not parsed.hostname:
        raise RateError("接口地址缺少主机名")
    return urllib.parse.urlunsplit(
        (parsed.scheme, parsed.netloc, parsed.path.rstrip("/"), "", "")
    )


# --------------------------------------------------------------- URL 构造器
#
# 三个纯函数，测试连接与正式拉取**共用**。参数一律经 `urllib.parse.quote` 编码，
# 因此 base_url 若是带了尾部 `/` 或者已带查询串的畸形值，也不会把路径拼坏；
# 而这类畸形值在 `validate_base_url` 那一步就已经被拒绝了（尾部 `/` 被规范掉）。

def build_latest_url(base_url: str, frm: str, to: str) -> str:
    """当天汇率：`{base}/v1/latest/{FROM}?symbols={TO}`。"""
    base = validate_base_url(base_url)
    return (f"{base}/v1/latest/{_seg(frm)}"
            f"?symbols={urllib.parse.quote(normalize_code(to), safe='')}")


def build_historical_url(base_url: str, frm: str, to: str,
                         day: datetime.date) -> str:
    """历史某天：`{base}/v1/{YYYY-MM-DD}/{FROM}?symbols={TO}`。"""
    base = validate_base_url(base_url)
    return (f"{base}/v1/{_iso(day)}/{_seg(frm)}"
            f"?symbols={urllib.parse.quote(normalize_code(to), safe='')}")


def build_range_url(base_url: str, frm: str, to: str, start: datetime.date,
                    end: datetime.date, cursor: str | None = None) -> str:
    """区间序列：`{base}/v1/range?...`；`cursor` 非空时带上翻页参数。"""
    base = validate_base_url(base_url)
    url = (f"{base}/v1/range?base={_seg(frm)}"
           f"&symbols={urllib.parse.quote(normalize_code(to), safe='')}"
           f"&start_date={_iso(start)}&end_date={_iso(end)}")
    if cursor:
        url += f"&cursor={urllib.parse.quote(str(cursor), safe='')}"
    return url


def _seg(code: str) -> str:
    return urllib.parse.quote(normalize_code(code), safe='')


def redact(text: str, api_key: str = "") -> str:
    """把文本里的 API Key 换成 `***`。

    Key 走的是 `Authorization` 头、不在 URL 里，所以正常情况下日志里本来就没有它。
    但错误文本可能来自第三方库、代理或异常原文，这里做一道**兜底**：
    任何要展示或落盘的字符串都先过这个函数，Key 就绝不会出现在日志、错误报告里。
    """
    out = text or ""
    key = (api_key or "").strip()
    if key and len(key) >= 6:
        out = out.replace(key, "***")
    return out


class ExchangeRateProvider:
    """真实汇率数据源。请求失败一律返回 None / Failure，不抛异常给业务层。"""

    id = PROVIDER_ID

    def __init__(self, settings: FxSettings, *, status=None, opener=None):
        self._settings = settings
        self._status = status if status is not None else FxRuntimeStatus()
        self._opener = opener or urllib.request.urlopen

    @property
    def config_token(self) -> str:
        return self._settings.config_token()

    # ------------------------------------------------------------ 单点

    def rate(self, frm: str, to: str, as_of: datetime.date | None = None) -> RateQuote | None:
        """取某个日期的单点汇率。今天是 `/v1/latest`，历史走 `/v1/{date}`。"""
        f = normalize_code(frm)
        t = normalize_code(to)
        if not f or not t:
            return None
        if f == t:
            return RateQuote(f, t, 1.0, _iso(as_of), "identity")
        if not self._settings.enabled:
            return None

        day = as_of or datetime.date.today()
        try:
            url = (build_latest_url(self._settings.base_url, f, t)
                   if day == datetime.date.today()
                   else build_historical_url(self._settings.base_url, f, t, day))
        except RateError as exc:
            self._record_error(str(exc))
            return None

        root = self._request(url)
        return _to_quote(root, f, t, day) if root is not None else None

    def probe(self, frm: str = "CNY", to: str = "USD") -> RateQuote | None:
        """「测试连接」用。**走的就是 `rate()`**，不另起一套请求逻辑。

        它存在的意义只是给 UI 一个语义明确的名字；任何在这里另写一份
        URL 拼接或鉴权的做法，都会重新制造出「测试通过、正式拉取失败」。
        """
        return self.rate(frm, to)

    # ------------------------------------------------------------ 区间

    def series(self, frm: str, to: str, start: datetime.date,
               end: datetime.date) -> RateSeriesResult:
        """取 [start, end] 的日序列。区分「请求失败」与「区间无数据」。"""
        f = normalize_code(frm)
        t = normalize_code(to)
        if not f or not t or f == t:
            return RateSeriesResult.success([])
        if not self._settings.enabled:
            return RateSeriesResult.failed("汇率换算已关闭")
        if end < start:
            return RateSeriesResult.success([])

        # `/v1/range` 单页上限 366 行且**会分页**：实测请求 400 天只回 366 条并带
        # `has_more=true` / `next_cursor`。不翻页 = 静默丢数据 + 覆盖进度被错误推到
        # 今天（之后再也不会补）。这里按 cursor 一直翻到 has_more 为假。
        quotes: list[RateQuote] = []
        cursor: str | None = None
        for _ in range(RANGE_MAX_PAGES):
            try:
                url = build_range_url(self._settings.base_url, f, t, start, end, cursor)
            except RateError as exc:
                self._record_error(str(exc))
                return RateSeriesResult.failed(str(exc))

            root = self._request(url)
            if root is None:
                return RateSeriesResult.failed(
                    self._status.last_message or "网络不可用",
                    unsupported=self._status.last_error_code in UNSUPPORTED_PAIR_CODES)

            page = _parse_range(root, f, t, self.id)
            quotes.extend(page)
            # 只有「接口明确说还有下一页、且确实给了 cursor」才继续翻。
            # 否则一次翻页失败就会把整段区间判成失败。
            next_cursor = root.get("next_cursor")
            if not root.get("has_more") or not next_cursor:
                break
            if next_cursor == cursor:
                break                     # 服务端没推进游标，防死循环
            cursor = str(next_cursor)
        else:
            # 翻满上限仍有下一页：宁可少写也不能假装覆盖完整，交给下一次调用继续补。
            pass

        return RateSeriesResult.success(_dedupe_by_day(quotes))

    def rate_series(self, frm: str, to: str, days: int,
                   end_on: datetime.date | None = None) -> list[RateQuote]:
        """近 N 日序列（按日期升序、逐日去重）。失败或无数据都返回空列表。"""
        if days <= 0:
            return []
        end = end_on or datetime.date.today()
        start = end - datetime.timedelta(days=max(days - 1, 0))
        result = self.series(frm, to, start, end)
        return result.quotes if result.ok else []

    # ------------------------------------------------------------ HTTP

    def _request(self, url: str) -> dict | None:
        """执行一次 GET 并解析 JSON。失败时把原因写进 status，返回 None。

        `User-Agent` **必须**显式设置：留给 urllib 的默认值 `Python-urllib/3.x`
        会被数据源前面的 Cloudflare 拦成 `403 error code: 1010`（响应体是
        text/plain，不是 JSON），进而被误翻成「Key 无权访问」。
        """
        request = urllib.request.Request(url, method="GET")
        request.add_header("Accept", "application/json")
        request.add_header("User-Agent", USER_AGENT)
        if self._settings.api_key.strip():
            request.add_header("Authorization", f"Bearer {self._settings.api_key.strip()}")

        try:
            with self._opener(request, timeout=CONNECT_TIMEOUT_S) as response:
                code = int(getattr(response, "status", 200))
                body = response.read().decode("utf-8", errors="replace")
                remaining = _header_int(response, "X-RateLimit-Remaining")
        except urllib.error.HTTPError as exc:
            body = ""
            try:
                body = exc.read().decode("utf-8", errors="replace")
            except Exception:  # noqa: BLE001
                pass
            payload = _json_or_none(body)
            self._record_error(_describe(exc.code, payload, raw_body=body),
                               (payload or {}).get("code"))
            return None
        except Exception as exc:  # noqa: BLE001 - 断网/超时/DNS 都走这里
            self._record_error(_short_reason(exc))
            return None

        payload = _json_or_none(body)
        if 200 <= code < 300 and (payload or {}).get("result") == "success":
            self._record_success(remaining)
            return payload
        self._record_error(_describe(code, payload, raw_body=body),
                           (payload or {}).get("code"))
        return None

    # ---------------------------------------------------------- status

    def _record_success(self, remaining: int | None) -> None:
        now = _now_ms()
        self._status.last_attempt_at = now
        self._status.last_success_at = now
        self._status.rate_limit_remaining = remaining
        self._status.is_error = False
        # 注意：这里**不写**「连接正常」这种结论性的文案。请求成功只说明拿到了一份
        # 合法响应；到底有没有换出报价，由 `_to_quote` 决定。早先在这里直接写
        # 「连接正常」，于是当响应成功但解析不出报价时，界面会显示
        # 「未能取到汇率。连接正常」——一句自相矛盾的话。
        self._status.last_message = ""
        self._status.last_error_code = ""

    def _record_error(self, message: str, api_code: object = "") -> None:
        self._status.last_attempt_at = _now_ms()
        self._status.last_message = redact(message or "请求失败", self._settings.api_key)
        self._status.last_error_code = str(api_code or "")
        self._status.is_error = True


# ------------------------------------------------------------------ 解析

def _to_quote(root: dict, frm: str, to: str, day: datetime.date) -> RateQuote | None:
    """把 `rates` / 单对 `rate` 两种响应统一成 `RateQuote`。

    同时做「返回的 base/quote 必须对得上」的防呆——接口偶尔会忽略 symbols
    返回别的币种，不校验就会把 JPY 的价当成 USD 的价写进库里。
    """
    rates = root.get("rates")
    value = None
    if isinstance(rates, dict):
        value = rates.get(to)
    if value is None:
        value = root.get("rate")
    if not _is_valid_number(value):
        return None
    base = str(root.get("base") or frm)
    quote = str(root.get("quote") or to)
    if base.upper() != frm.upper() or quote.upper() != to.upper():
        return None
    return RateQuote(frm, to, float(value), _iso(day),
                     str(root.get("source") or "exchangerate.dev"))


def _parse_range(root: dict, frm: str, to: str, source: str) -> list[RateQuote]:
    """把 `/v1/range` 的 `data[]` 解析成按日期升序、逐日去重的报价列表。"""
    rows = root.get("data")
    if not isinstance(rows, list):
        return []
    by_day: dict[str, RateQuote] = {}
    for row in rows:
        if not isinstance(row, dict):
            continue
        day = str(row.get("date") or "")
        try:
            datetime.date.fromisoformat(day)
        except ValueError:
            continue
        rates = row.get("rates")
        value = rates.get(to) if isinstance(rates, dict) else None
        if not _is_valid_number(value):
            continue
        by_day[day] = RateQuote(frm, to, float(value), day,
                                str(row.get("source") or source))
    return [by_day[d] for d in sorted(by_day)]


def _dedupe_by_day(quotes: list[RateQuote]) -> list[RateQuote]:
    """翻页会跨页重叠（下一页从 `next_cursor` 那天开始），按日期去重并升序。

    同一天出现两次时保留**后出现**的那条：分页顺序是从早到晚，后出现的是更靠近
    当前的写入，与单页内的「后来的覆盖先前的」保持一致。
    """
    by_day: dict[str, RateQuote] = {}
    for quote in quotes:
        by_day[quote.as_of] = quote
    return [by_day[d] for d in sorted(by_day)]


def _describe(code: int, payload: dict | None, raw_body: str = "") -> str:
    """把 HTTP 状态码与接口错误码翻成用户能看懂的一句话。

    **必须保留 HTTP 状态码和服务端错误类型**（任务要求），所以每一句都带
    `HTTP nnn` 前缀，末尾再附上服务端的 `code`。但**不含 API Key**。

    关键分支：`payload is None` 且响应体不是 JSON，说明错误**不是接口返回的业务
    错误**，而是中间的网关/CDN 拦下来的。这种情况绝不能翻成「你的 Key 没权限」——
    那会把网络层问题栽到用户凭据头上，是本模块历史上最误导人的一条文案。
    """
    api_code = str((payload or {}).get("code") or "")
    api_message = str((payload or {}).get("message") or "")
    if code == 429 or api_code in ("rate_limited", "ip_rate_limited"):
        return "HTTP 429 请求过于频繁（已超出免费额度），请稍后再试或填写 API Key"
    if api_code == "quota_exceeded":
        return "HTTP 402 本月额度已用完"
    if api_code == "invalid_api_key" or (payload is not None and code == 401):
        return "HTTP 401 API Key 无效（invalid_api_key）"
    if api_code == "unsupported_base":
        return "HTTP 400 该数据源不支持以此币种为基准（unsupported_base）"
    if api_code == "invalid_pair":
        # 部分币种（实测：TWD / MOP / MNT / KZT）本就不在数据源的符号表里。
        # 这是**该币种**不可用，不是连接或 Key 的问题，文案必须区分开。
        return "HTTP 400 数据源不支持该币种（invalid_pair）"
    if api_code in ("live_unavailable", "source_unavailable"):
        return f"HTTP {code} 数据源暂时不可用，稍后会自动重试（{api_code}）"
    if payload is not None and (api_code == "forbidden" or code == 403):
        # **必须要求 payload 非空**：接口真的回了 JSON 错误对象，才说明请求走到了
        # 服务端、401/403 才是凭据问题。若响应体不是 JSON，403 来自中间的网关，
        # 下面那条网关分支才是正确的解释——把两者混为一谈正是用户报障的成因。
        return "HTTP 403 该 Key 无权访问此接口（forbidden）"
    if api_message:
        return f"HTTP {code} {api_message}（{api_code or 'unknown'}）"

    # 到这里说明没有可用的 JSON 错误对象。区分「网关拦截」与「接口返回了没有
    # JSON 体的错误」——两者都不是 Key 的问题。
    if _looks_like_gateway_block(raw_body or ""):
        return (f"HTTP {code} 请求被数据源前置网关拦截，"
                f"并非 Key 或账号问题（{_first_line(raw_body)}）")
    if code == 400:
        return "HTTP 400 请求参数有误"
    return f"HTTP {code}"


def _looks_like_gateway_block(body: str) -> bool:
    """Cloudflare 等前置网关的拦截页：正文是 text/plain，形如 `error code: 1010`。

    响应体不是 JSON ⇒ 请求根本没走到接口。把它当业务错误翻译就是误导用户。
    """
    text = (body or "").strip().lower()
    if not text:
        return False
    return "error code:" in text or "<html" in text or "cloudflare" in text


def _first_line(body: str, limit: int = 80) -> str:
    line = (body or "").strip().splitlines()[0] if (body or "").strip() else ""
    return line[:limit]


def _short_reason(exc: Exception) -> str:
    """把底层网络异常翻成一句人话，不要把 traceback 甩给用户。"""
    name = type(exc).__name__
    text = str(exc)
    if isinstance(exc, TimeoutError) or "timed out" in text.lower():
        return "请求超时，请检查网络"
    if "Name or service not known" in text or "getaddrinfo" in text:
        return "无法解析接口地址，请检查网络与地址"
    if "CERTIFICATE" in text.upper():
        return "证书校验失败，请检查接口地址"
    return f"{name}：{text}" if text else name


def _json_or_none(body: str) -> dict | None:
    if not body or not body.strip():
        return None
    try:
        payload = json.loads(body)
    except (ValueError, TypeError):
        return None
    return payload if isinstance(payload, dict) else None


def _header_int(response, name: str) -> int | None:
    try:
        raw = response.headers.get(name)
    except Exception:  # noqa: BLE001
        return None
    try:
        return int(raw) if raw is not None else None
    except (TypeError, ValueError):
        return None


def _iso(day: datetime.date | None) -> str:
    return (day or datetime.date.today()).isoformat()


def _now_ms() -> int:
    import time
    return int(time.time() * 1000)


# ------------------------------------------------------ 需要汇率的币种对

@dataclass(frozen=True)
class ActivePair:
    """「有余额/欠款的币种对」：某个外币需要折算到它所属卡片的基准币种。

    余额为 0 或未确认的账户不进这个集合，因此也不会为它去拉汇率。
    这是实时汇率的**唯一依据**——只拉用得上的，不盲目请求全量币种。
    """

    currency: str
    base_currency: str = "CNY"

    @property
    def key(self) -> tuple[str, str]:
        return normalize_code(self.base_currency) or "CNY", normalize_code(self.currency)


__all__ = [
    "DEFAULT_BASE_URL", "PROVIDER_ID", "LOW_QUOTA_THRESHOLD", "USER_AGENT",
    "RANGE_MAX_PAGES",
    "RateError", "RateQuote", "RateSeriesResult", "FxSettings", "FxRuntimeStatus",
    "ExchangeRateProvider", "ActivePair",
    "validate_base_url", "normalize_code",
    "build_latest_url", "build_historical_url", "build_range_url", "redact",
    "UNSUPPORTED_PAIR_CODES",
]
