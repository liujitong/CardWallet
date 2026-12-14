"""金额口径：**库里是最小货币单位的整数，内存里一律 Decimal 主单位**。

跨端约定（与 Android 完全一致）：

* 数据库里所有金额列是 ``INTEGER`` **最小货币单位**（``amountMinor`` 这一族），
  倍率 = 币种的小数位（CNY/USD=2、JPY/KRW=0、KWD=3，见 [`currency_exponent`]）。
  读出来立刻按币种换算成 ``Decimal``，写路径只在 Android，PC 端只读。
* ``NULL`` 表示**未知**，绝不等于 0。`minor_to_decimal(None, ...)` 返回 None，
  不会退化成 0——借记余额未知和余额为零是两件事。
* 信用卡欠款 **正数存储、负数展示**。数据库里的 1234.56 表示「欠 1234.56」。
* 外币金额按币种分列，不做隐式汇率折算——需要折算的地方必须显式传入汇率。
"""
from __future__ import annotations

from decimal import ROUND_HALF_UP, Decimal, InvalidOperation

CENT = Decimal("0.01")
_ZERO = Decimal("0")

#: 币种小数位数表。**单一来源**：与 Android `CurrencyCatalog` / `Amount.SCALE_3`
#: 逐项一致（本机 `sql/schema_v1.sql` 与那边同一份契约），unknown 币种按两位小数。
#: 改这里必须同时改 Android 侧，否则同一个 `amountMinor` 两端会读出不同的钱。
ZERO_DECIMAL_CURRENCIES = frozenset({
    "JPY", "KRW", "VND", "IDR", "LAK", "CLP", "COP", "ISK", "MNT",
})
THREE_DECIMAL_CURRENCIES = frozenset({
    "KWD", "BHD", "JOD", "OMR", "TND",
})
#: 未知币种按两位小数处理——市面绝大多数币种都是两位，宁可比 ISO 表宽松
#: 也不要把主单位放大 100 倍。
DEFAULT_SCALE = 2


def currency_exponent(currency: str | None) -> int:
    """该币种的小数位数（0 / 2 / 3）。"""
    code = (currency or "").strip().upper()
    if code in ZERO_DECIMAL_CURRENCIES:
        return 0
    if code in THREE_DECIMAL_CURRENCIES:
        return 3
    return DEFAULT_SCALE


def currency_scale(currency: str | None) -> int:
    """最小货币单位的倍率：10 ** 小数位。"""
    return 10 ** currency_exponent(currency)


def to_decimal(value, *, default: Decimal | None = None) -> Decimal | None:
    """把任意来源的值稳妥地转成 Decimal（None / 空串 / 脏数据都不抛）。"""
    if value is None:
        return default
    if isinstance(value, Decimal):
        return value
    if isinstance(value, float):
        # 经由 str 转换，避免 0.1 变成 0.1000000000000000055511151231257827
        value = repr(value)
    try:
        text = str(value).strip().replace(",", "")
        if text == "":
            return default
        return Decimal(text)
    except (InvalidOperation, ValueError):
        return default


def round_cent(value: Decimal) -> Decimal:
    """按分四舍五入（HALF_UP）。人民币金额落库、展示前都要走这一步。"""
    return value.quantize(CENT, rounding=ROUND_HALF_UP)


def minor_to_decimal(minor, currency: str | None) -> Decimal | None:
    """最小货币单位的整数 → 主单位的 Decimal。

    ``None`` 进 ``None`` 出：**NULL 是「未知」而不是 0**。若在这里把未知补成零，
    一张还没配置额度的卡就会显示成「欠款 ¥0.00」，用户会以为自己核对过了。

    不认识的币种按两位小数处理（见 [`DEFAULT_SCALE`]）。整数除法在 Decimal 下是
    精确的，这里只再按币种小数位定一次标度，避免读出 ``0.3000…`` 这类尾巴。
    """
    dec = to_decimal(minor)
    if dec is None:
        return None
    exponent = currency_exponent(currency)
    quant = Decimal(1).scaleb(-exponent)
    return (dec / currency_scale(currency)).quantize(quant, rounding=ROUND_HALF_UP)


def decimal_to_minor(value, currency: str | None) -> int | None:
    """主单位的金额 → 最小货币单位的整数（HALF_UP）。

    PC 端没有写路径，这个函数主要是给「把主单位金额换算回最小单位」的换算与
    校验用（以及与 Android 对齐的换算单测）。``None`` 同样是「未知」。
    """
    dec = to_decimal(value)
    if dec is None:
        return None
    exponent = currency_exponent(currency)
    scaled = dec.scaleb(exponent)
    return int(scaled.quantize(Decimal(1), rounding=ROUND_HALF_UP))


def to_cents(value: Decimal) -> int:
    """转成整数分，用于求和——避免浮点累加漂移。"""
    return int(round_cent(value) * 100)


def from_cents(cents: int) -> Decimal:
    return (Decimal(cents) / 100).quantize(CENT, rounding=ROUND_HALF_UP)


def sum_cents(values) -> Decimal:
    """多项金额求和，先转分再相加，最后一次性还原成元。

    这是「人民币汇总按法定分单位 HALF_UP」的落点：中间过程全是整数，
    不会出现 0.1+0.2=0.30000000000000004 这类问题。
    """
    total = 0
    for value in values:
        dec = to_decimal(value)
        if dec is None:
            continue
        total += to_cents(dec)
    return from_cents(total)


def format_amount(value, *, currency: str = "CNY", show_sign: bool = False) -> str:
    """展示格式化：千分位 + 两位小数 + 币种符号。"""
    dec = to_decimal(value, default=_ZERO) or _ZERO
    dec = round_cent(dec)
    symbol = CURRENCY_SYMBOLS.get(currency.upper(), currency.upper() + " ")
    sign = ""
    if dec < 0:
        sign, dec = "-", -dec
    elif show_sign and dec > 0:
        sign = "+"
    return f"{sign}{symbol}{dec:,.2f}"


def format_liability(value, *, currency: str = "CNY") -> str:
    """负债展示：库里存正数，这里展示成负数（欠款为负）。"""
    dec = to_decimal(value, default=_ZERO) or _ZERO
    return format_amount(-abs(dec), currency=currency)


def format_debt_display(value, *, currency: str = "CNY") -> str:
    """信用卡欠款展示：storage 正数 → 界面负数。"""
    return format_liability(value, currency=currency)


def parse_amount(text: str, *, default: Decimal | None = None) -> Decimal | None:
    """把用户输入解析成金额；非法输入返回 default，由调用方决定如何提示。"""
    return to_decimal(text, default=default)


CURRENCY_SYMBOLS = {
    "CNY": "¥",
    "USD": "$",
    "EUR": "€",
    "GBP": "£",
    "JPY": "¥",
    "HKD": "HK$",
    "MOP": "MOP$",
    "TWD": "NT$",
    "SGD": "S$",
    "AUD": "A$",
    "CAD": "C$",
    "CHF": "CHF ",
    "KRW": "₩",
    "THB": "฿",
    "MYR": "RM ",
    "NZD": "NZ$",
    "RUB": "₽",
}


def currency_symbol(code: str) -> str:
    return CURRENCY_SYMBOLS.get((code or "").upper(), f"{code} ")
