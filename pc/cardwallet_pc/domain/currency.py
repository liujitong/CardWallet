"""ISO 4217 币种目录。与 Android `data/currency/CurrencyCatalog.kt` 同源。

三条设计约束（都是 Android 侧刻意的决定，这里照搬）：

* **不猜测**：目录里没有的代码原样保留并标为「未知币种」，绝不用近似币种顶替；
* 目录只影响展示，金额、汇总、套卡合并都不依赖它；
* `normalize()` 只做大写 + 去空白——它同时是「同一币种」的判定依据，
  任何模糊化都会让两张不同币种的卡被错误合并。
"""
from __future__ import annotations

import re
from dataclasses import dataclass

CODE_PATTERN = re.compile(r"^[A-Z]{3}$")


@dataclass(frozen=True)
class CurrencyInfo:
    code: str
    chinese_name: str
    symbol: str
    decimals: int = 2


MAJOR: tuple[CurrencyInfo, ...] = (
    # 常用
    CurrencyInfo("CNY", "人民币", "¥"),
    CurrencyInfo("USD", "美元", "$"),
    CurrencyInfo("EUR", "欧元", "€"),
    CurrencyInfo("JPY", "日元", "¥", 0),
    CurrencyInfo("GBP", "英镑", "£"),
    CurrencyInfo("HKD", "港元", "HK$"),
    CurrencyInfo("MOP", "澳门元", "MOP$"),
    CurrencyInfo("TWD", "新台币", "NT$"),
    CurrencyInfo("SGD", "新加坡元", "S$"),
    CurrencyInfo("KRW", "韩元", "₩", 0),
    CurrencyInfo("THB", "泰铢", "฿"),
    CurrencyInfo("MYR", "马来西亚林吉特", "RM"),
    CurrencyInfo("AUD", "澳大利亚元", "A$"),
    CurrencyInfo("CAD", "加拿大元", "C$"),
    CurrencyInfo("NZD", "新西兰元", "NZ$"),
    CurrencyInfo("CHF", "瑞士法郎", "CHF"),
    # 亚洲其他
    CurrencyInfo("IDR", "印尼盾", "Rp", 0),
    CurrencyInfo("PHP", "菲律宾比索", "₱"),
    CurrencyInfo("VND", "越南盾", "₫", 0),
    CurrencyInfo("INR", "印度卢比", "₹"),
    CurrencyInfo("PKR", "巴基斯坦卢比", "₨"),
    CurrencyInfo("BDT", "孟加拉塔卡", "৳"),
    CurrencyInfo("LKR", "斯里兰卡卢比", "Rs"),
    CurrencyInfo("NPR", "尼泊尔卢比", "Rs"),
    CurrencyInfo("KHR", "柬埔寨瑞尔", "៛"),
    CurrencyInfo("MMK", "缅甸元", "K"),
    CurrencyInfo("LAK", "老挝基普", "₭", 0),
    CurrencyInfo("MNT", "蒙古图格里克", "₮", 0),
    CurrencyInfo("KZT", "哈萨克斯坦坚戈", "₸"),
    # 中东 / 非洲
    CurrencyInfo("AED", "阿联酋迪拉姆", "د.إ"),
    CurrencyInfo("SAR", "沙特里亚尔", "﷼"),
    CurrencyInfo("QAR", "卡塔尔里亚尔", "﷼"),
    CurrencyInfo("KWD", "科威特第纳尔", "د.ك", 3),
    CurrencyInfo("BHD", "巴林第纳尔", "د.ب", 3),
    CurrencyInfo("OMR", "阿曼里亚尔", "﷼", 3),
    CurrencyInfo("JOD", "约旦第纳尔", "د.ا", 3),
    CurrencyInfo("ILS", "以色列新谢克尔", "₪"),
    CurrencyInfo("TRY", "土耳其里拉", "₺"),
    CurrencyInfo("EGP", "埃及镑", "E£"),
    CurrencyInfo("ZAR", "南非兰特", "R"),
    CurrencyInfo("NGN", "尼日利亚奈拉", "₦"),
    CurrencyInfo("KES", "肯尼亚先令", "KSh"),
    # 欧洲其他
    CurrencyInfo("RUB", "俄罗斯卢布", "₽"),
    CurrencyInfo("SEK", "瑞典克朗", "kr"),
    CurrencyInfo("NOK", "挪威克朗", "kr"),
    CurrencyInfo("DKK", "丹麦克朗", "kr"),
    CurrencyInfo("PLN", "波兰兹罗提", "zł"),
    CurrencyInfo("CZK", "捷克克朗", "Kč"),
    CurrencyInfo("HUF", "匈牙利福林", "Ft"),
    CurrencyInfo("RON", "罗马尼亚列伊", "lei"),
    CurrencyInfo("BGN", "保加利亚列弗", "лв"),
    CurrencyInfo("UAH", "乌克兰格里夫纳", "₴"),
    CurrencyInfo("ISK", "冰岛克朗", "kr", 0),
    # 美洲
    CurrencyInfo("BRL", "巴西雷亚尔", "R$"),
    CurrencyInfo("MXN", "墨西哥比索", "MX$"),
    CurrencyInfo("ARS", "阿根廷比索", "$"),
    CurrencyInfo("CLP", "智利比索", "$", 0),
    CurrencyInfo("COP", "哥伦比亚比索", "$", 0),
    CurrencyInfo("PEN", "秘鲁索尔", "S/"),
)

BY_CODE: dict[str, CurrencyInfo] = {c.code: c for c in MAJOR}
CODES: tuple[str, ...] = tuple(c.code for c in MAJOR)
BASE_CURRENCY = "CNY"


def normalize(raw: str | None) -> str:
    """币种比较的唯一口径：大写 + 去空白。**不做**任何别名映射。"""
    return (raw or "").strip().upper()


def is_code_shaped(raw: str | None) -> bool:
    return bool(CODE_PATTERN.match(normalize(raw)))


def find(raw: str | None) -> CurrencyInfo | None:
    return BY_CODE.get(normalize(raw))


def contains(raw: str | None) -> bool:
    return normalize(raw) in BY_CODE


def display_name(raw: str | None) -> str:
    """目录里没有就如实说「未知币种」，不猜。"""
    info = find(raw)
    return info.chinese_name if info else "未知币种"


def decimals(raw: str | None) -> int:
    info = find(raw)
    return info.decimals if info else 2


def is_base(raw: str | None) -> bool:
    return normalize(raw) == BASE_CURRENCY
