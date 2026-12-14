"""领域模型。字段名对应业务概念，**DB 列名见每个类的 `_MINOR_COLUMNS`**。

金额必须用 `Decimal` 承载。CardWallet 起库里所有金额列是 `INTEGER`
**最小货币单位**（`amountMinor` 这一族），于是读行时要多做一步：按行的币种
把它换算成主单位再交给业务层——这一步集中在 [`_RowModel.from_row`]，
domain 与 UI 一律只看到 `Decimal`，不再另外引入一套整数运算。

`NULL` = **未知**，落到 `Decimal | None` 字段上就是 None，绝不等价于 0。
"""
from __future__ import annotations

from dataclasses import MISSING, dataclass, field, fields
from decimal import Decimal
from enum import Enum
from typing import get_args, get_type_hints

from .money import format_amount, minor_to_decimal, to_decimal


class CardType(str, Enum):
    CREDIT = "CREDIT"
    DEBIT = "DEBIT"


class CardLifecycle(str, Enum):
    ACTIVE = "ACTIVE"
    CANCELLED = "CANCELLED"


class StatementStatus(str, Enum):
    UNPAID = "UNPAID"
    PARTIAL = "PARTIAL"
    PAID = "PAID"


class DebtAdjustmentStatus(str, Enum):
    NONE = "NONE"
    APPLIED = "APPLIED"
    REVERTED = "REVERTED"


class RepaymentMode(str, Enum):
    FIXED_FEE = "FIXED_FEE"      # 固定手续费（人民币）
    RATE = "RATE"                # 按比例收手续费
    DISCOUNT = "DISCOUNT"        # 直接减免


class FxQuoteType(str, Enum):
    VALUATION_MID = "VALUATION_MID"        # 通用估值中间价（区间分析用）
    BANK_SPOT_SELL = "BANK_SPOT_SELL"      # 银行现汇卖出价（今日指导价）
    ACTUAL_EXECUTED = "ACTUAL_EXECUTED"    # 实际成交价


class FxSource(str, Enum):
    BOCHINA_OFFICIAL = "BOCHINA_OFFICIAL"  # 中国银行官方牌价（唯一官方来源）
    GENERIC_API = "GENERIC_API"            # 通用汇率接口
    MANUAL = "MANUAL"                      # 用户手工录入


class AlertRuleType(str, Enum):
    TARGET_RATE = "TARGET_RATE"
    DEADLINE = "DEADLINE"


#: 免年费规则里「消费金额门槛」与「刷卡次数门槛」的关系。
#: 与 Android `Card.ANNUAL_FEE_OPERATOR_AND/OR` 同源同值——两端各写一份字面量，
#: 迟早会漂。判定一律用常量，不要再在界面里写 `== "OR"`。
ANNUAL_FEE_OPERATOR_AND = "AND"
ANNUAL_FEE_OPERATOR_OR = "OR"


class _RowModel:
    """按列名从 sqlite3.Row 构造；缺列时跳过而不是塞一个静默的 None。

    金额字段走两条路之一：

    * 在 [`_MINOR_COLUMNS`] 里的（库上是 `*Minor` 整数列）→ 按本行币种换算成
      主单位 `Decimal`；
    * 其余注解含 `Decimal` 的字段 → 直接从文本/浮点转 `Decimal`。
      少部分列（`fx_*` 的费率与购汇金额）在库里本来就是十进制**文本**，走这条。

    漏了转换，业务层的 `+=`、`sum()` 会直接抛 TypeError。
    """

    #: 字段名 → 库列名。只填**最小货币单位**那一族；值用来定位列，键是业务名。
    _MINOR_COLUMNS: dict[str, str] = {}

    #: 换算时取哪一列做币种。绝大多数表是 `currency`，卡上是 `baseCurrency`。
    _CURRENCY_COLUMN = "currency"

    @classmethod
    def from_row(cls, row) -> "_RowModel":
        names = {name: f for name, f in ((f.name, f) for f in fields(cls))}
        keys = set(row.keys())
        dec_fields = _decimal_fields(cls)
        minor = _minor_columns(cls)
        currency = row[cls._CURRENCY_COLUMN] if cls._CURRENCY_COLUMN in keys else None
        data = {}
        for name, spec in names.items():
            column = minor.get(name)
            if column is not None:
                if column in keys:
                    data[name] = minor_to_decimal(row[column], currency)
                continue
            if name not in keys:
                continue
            value = row[name]
            if name in dec_fields:
                fallback = spec.default if isinstance(spec.default, Decimal) else None
                if fallback is None and spec.default_factory is not MISSING:
                    built = spec.default_factory()
                    fallback = built if isinstance(built, Decimal) else None
                value = to_decimal(value, default=fallback)
            data[name] = value
        return cls(**data)  # type: ignore[arg-type]


_MINOR_COLUMNS_CACHE: dict[type, dict[str, str]] = {}


def _minor_columns(cls: type) -> dict[str, str]:
    """类上「字段 → 最小货币单位列」的映射。按类缓存，与 `_decimal_fields` 同款。"""
    cached = _MINOR_COLUMNS_CACHE.get(cls)
    if cached is None:
        cached = dict(getattr(cls, "_MINOR_COLUMNS", {}) or {})
        _MINOR_COLUMNS_CACHE[cls] = cached
    return cached


_DECIMAL_FIELDS_CACHE: dict[type, frozenset[str]] = {}


def _decimal_fields(cls: type) -> frozenset[str]:
    """类上哪些字段注解含 `Decimal`（含 `Optional[Decimal]`）。结果按类缓存。"""
    cached = _DECIMAL_FIELDS_CACHE.get(cls)
    if cached is not None:
        return cached
    try:
        hints = get_type_hints(cls)
    except Exception:  # noqa: BLE001 - 解析失败就退回字符串注解，尽力而为
        hints = {f.name: f.type for f in fields(cls)}
    names = set()
    for name, hint in hints.items():
        if any(candidate is Decimal for candidate in (hint, *get_args(hint))):
            names.add(name)
    result = frozenset(names)
    _DECIMAL_FIELDS_CACHE[cls] = result
    return result


# ------------------------------------------------------------------ 卡片

@dataclass
class CardFace(_RowModel):
    """实体卡面（DB 25 起单独成表）。

    一张逻辑卡下 1..N 张：
    * 多个非副卡卡面、卡组织不同 = **套卡**（银联 + VISA，本来就是一张卡）；
    * `isSupplementary = 1` = **副卡**（账务同样归这张逻辑卡）。

    卡号 / 卡种名 / 卡组织 / 等级 / 卡面图**只在这里**——`cards` 上那 6 列
    24→25 已经 DROP。展示口径统一走 [`Card.primary_face`]，别在页面里各写一套。
    """

    id: int = 0
    cardId: int = 0
    cardNumber: str = ""
    cardName: str = ""
    cardOrganization: str = ""
    cardLevel: str | None = None
    cardFaceType: str = "SOLID"
    cardFaceImage: bytes | None = None
    #: SQLite 里是 0/1。声明成 int 而不是 bool：`_RowModel` 只做 Decimal 转换，
    #: 用 `bool` 会拿到裸的 0/1 而不报错，读代码的人会以为它是真布尔。
    isSupplementary: int = 0
    sortOrder: int = 0
    createdAt: int = 0
    updatedAt: int = 0
    deletedAt: int | None = None

    @property
    def tail(self) -> str:
        digits = "".join(ch for ch in (self.cardNumber or "") if ch.isdigit())
        return digits[-4:] if len(digits) >= 4 else digits

    @property
    def supplementary(self) -> bool:
        return bool(self.isSupplementary)


@dataclass
class Card(_RowModel):
    """逻辑卡（一个卡账户）：账务的唯一所在。

    **没有**卡号 / 卡种 / 卡组织 / 等级 / 卡面图——那些在 `card_faces` 上。
    为了不改动 30 多处界面调用，这里把 6 个外观字段做成**由主卡面支撑的属性**：
    取值口径只有 [`Card.primary_face`] 一处，页面照旧写 `card.cardName` 即可。
    """

    id: int = 0
    institutionCode: str = ""
    institution: str = ""
    cardType: str = CardType.CREDIT.value
    baseCurrency: str = "CNY"
    annualFee: Decimal | None = None
    feeWaiverCondition: str | None = None
    annualFeeCycleStartMonth: int = 1
    annualFeeSpendThreshold: Decimal | None = None
    annualFeeTransactionThreshold: int | None = None
    annualFeeWaiverOperator: str = ANNUAL_FEE_OPERATOR_AND
    notes: str | None = None
    lifecycleStatus: str = CardLifecycle.ACTIVE.value
    sortOrder: int = 0
    createdAt: int = 0
    updatedAt: int = 0
    accountId: int | None = None
    deletedAt: int | None = None

    #: 库里的两项年费金额是最小货币单位整数；卡自己的币种是 `baseCurrency`。
    _MINOR_COLUMNS = {
        "annualFee": "annualFeeMinor",
        "annualFeeSpendThreshold": "annualFeeSpendThresholdMinor",
    }
    _CURRENCY_COLUMN = "baseCurrency"

    #: 全部卡面，按 `sortOrder, id` 排好序（由 [`Repository`] 装填，不是数据库列）。
    faces: list["CardFace"] = field(default_factory=list)

    #: 结算账户（**不是数据库列**，由 [`Repository`] 装填）。账单日 / 还款日从它
    #: 投影出来——这两项属于账户（同一账户下的卡共用一个账单日），卡上不再存。
    #: 这样取值口径只有 [`FinancialAccount`] 一处。
    account: "FinancialAccount | None" = field(default=None, repr=False, compare=False)

    @property
    def billingDay(self) -> int | None:
        """账单日。**唯一来源**是结算账户；没有账户时就是真的没有。"""
        return self.account.billingDay if self.account else None

    @property
    def repaymentDay(self) -> int | None:
        """还款日。同上。"""
        return self.account.repaymentDay if self.account else None

    # ------------------------------------------------------- 年费规则

    @property
    def has_structured_waiver(self) -> bool:
        """是否填了可计算的门槛。

        界面用它选标签：填了门槛是「免年费」（算得出来），
        只有旧文本时是「免年费条件」（只是句说明）。
        """
        return (self.annualFeeSpendThreshold is not None
                or self.annualFeeTransactionThreshold is not None)

    @property
    def annual_fee_waiver_text(self) -> str:
        """免年费规则的一句话文案。

        免年费条件既有可计算的字段，也保留了早年的自由文本，所以这里是两条路：

        * 填了任一门槛 → 用结构化字段拼：「消费满¥1,000.00 与 刷10次（1月起算）」；
        * 一个门槛都没填 → 退回**旧文本** `feeWaiverCondition`。用户手写的
          「刷满6次免次年年费（限新户）」里往往带着结构化字段表达不了的信息，
          展示不能吞掉它。

        两者都没有时返回空串，调用方自己决定显示「—」还是整行不显示。
        """
        parts: list[str] = []
        if self.annualFeeSpendThreshold is not None:
            parts.append(f"消费满{format_amount(self.annualFeeSpendThreshold)}")
        if self.annualFeeTransactionThreshold is not None:
            parts.append(f"刷{self.annualFeeTransactionThreshold}次")
        if parts:
            operator = ("或" if self.annualFeeWaiverOperator == ANNUAL_FEE_OPERATOR_OR
                        else "且")
            joined = f" {operator} ".join(parts)
            return f"{joined}（{self.annualFeeCycleStartMonth}月起算）"
        return self.feeWaiverCondition or ""

    # ------------------------------------------------------- 外观（来自主卡面）

    @property
    def primary_face(self) -> "CardFace | None":
        """主卡面：排序最前的那一张。没有卡面时返回 None，属性一律退回空串/默认值。"""
        return self.faces[0] if self.faces else None

    @property
    def cardNumber(self) -> str:
        face = self.primary_face
        return face.cardNumber if face else ""

    @property
    def cardName(self) -> str:
        face = self.primary_face
        return face.cardName if face else ""

    @property
    def cardOrganization(self) -> str:
        face = self.primary_face
        return face.cardOrganization if face else ""

    @property
    def cardLevel(self) -> str | None:
        face = self.primary_face
        return face.cardLevel if face else None

    @property
    def cardFaceType(self) -> str:
        face = self.primary_face
        return face.cardFaceType if face else "SOLID"

    @property
    def cardFaceImage(self) -> bytes | None:
        face = self.primary_face
        return face.cardFaceImage if face else None

    # ------------------------------------------------------- 套卡 / 副卡

    @property
    def supplementary_faces(self) -> list["CardFace"]:
        return [f for f in self.faces if f.supplementary]

    @property
    def version_faces(self) -> list["CardFace"]:
        """「这张卡的另一张脸」：非副卡、且不是主卡面的那些（套卡的第二个卡组织版本）。"""
        return [f for f in self.faces[1:] if not f.supplementary]

    @property
    def is_suit(self) -> bool:
        return bool(self.version_faces)

    @property
    def tail(self) -> str:
        digits = "".join(ch for ch in self.cardNumber if ch.isdigit())
        return digits[-4:] if len(digits) >= 4 else digits

    @property
    def masked_number(self) -> str:
        return f"****{self.tail}" if self.tail else ""

    @property
    def is_credit(self) -> bool:
        return self.cardType == CardType.CREDIT.value

    @property
    def is_active(self) -> bool:
        return self.lifecycleStatus != CardLifecycle.CANCELLED.value

    @property
    def display_label(self) -> str:
        return f"{self.institution} · {self.cardName}"


@dataclass
class Bank(_RowModel):
    code: str = ""
    displayName: str = ""
    horizontalLogoSvg: str = ""
    smallLogoSvg: str = ""
    brandColor: str = "#666666"
    horizontalLogoData: bytes | None = None
    horizontalLogoMimeType: str | None = None
    smallLogoData: bytes | None = None
    smallLogoMimeType: str | None = None
    createdAt: int = 0
    updatedAt: int = 0
    #: 信用卡账务模式：`PER_CARD`（按卡片分别管理，默认）/ `UNIFIED`（该行信用卡统一账户）。
    creditAccountMode: str = "PER_CARD"


@dataclass
class FinancialAccount(_RowModel):
    """结算账户：一等业务主体，**金额所在的那一层**。

    欠款 / 存款 / 贷款剩余本金 / 投资当前金额都记在它的头寸（`account_positions`）
    上，账单日与还款日也属于它——同一账户下的卡共用同一个账单日，这正是统一账户
    「成员卡只读继承」的含义。

    储蓄卡、每笔贷款与每笔投资都有自己的账户（[`accountType`] 区分）。
    PC 端只读展示，写入只在 Android。
    """

    TYPE_CREDIT = "CREDIT"
    TYPE_DEPOSIT = "DEPOSIT"
    TYPE_LOAN = "LOAN"
    TYPE_INVESTMENT = "INVESTMENT"

    id: int = 0
    institutionCode: str = ""
    institutionName: str = ""
    name: str = ""
    accountType: str = TYPE_CREDIT
    baseCurrency: str = "CNY"
    billingDay: int | None = None
    repaymentDay: int | None = None
    status: str = "ACTIVE"
    createdAt: int = 0
    updatedAt: int = 0
    disabledAt: int | None = None
    deletedAt: int | None = None

    @property
    def is_active(self) -> bool:
        return self.status == "ACTIVE" and self.deletedAt is None


@dataclass
class AccountPosition(_RowModel):
    """账户头寸：**金额的唯一所在**。

    主键是 `(账户, 类型, 币种)`——同一账户可以有「欠款 CNY」「存款 USD」等多条，
    互不折算。欠款正数存储、负数展示；`amount is None` 表示**待配置**，
    绝不当作零。

    贷款与投资也各有自己的头寸：剩余本金与当前估值都只从这里出。条款表
    （`loans` / `investments`）上的金额描述的是合同（原始本金 / 投入成本），
    不参与当前金额的汇总——两者相加就是把同一笔钱数两次。
    """

    TYPE_DEPOSIT = "DEPOSIT"
    TYPE_DEBT = "DEBT"
    TYPE_LOAN_PRINCIPAL = "LOAN_PRINCIPAL"
    TYPE_INVESTMENT_PRINCIPAL = "INVESTMENT_PRINCIPAL"
    TYPE_INVESTMENT_VALUE = "INVESTMENT_VALUE"
    TYPE_OTHER = "OTHER"

    accountId: int = 0
    positionType: str = TYPE_DEBT
    currency: str = "CNY"
    amount: Decimal | None = None
    confirmed: int = 0
    label: str = ""
    updatedAt: int = 0
    deletedAt: int | None = None

    _MINOR_COLUMNS = {"amount": "amountMinor"}

    @property
    def is_confirmed(self) -> bool:
        return bool(self.confirmed)

    @property
    def is_debt(self) -> bool:
        """是否属于「欠出去的钱」（信用卡欠款与在贷本金）。"""
        return self.positionType in (
            self.TYPE_DEBT, self.TYPE_LOAN_PRINCIPAL)


@dataclass
class BankRewardPoint(_RowModel):
    """银行积分（银行级，不随统一账户开关变动）。可自定义名称，只有当前数量。"""
    id: int = 0
    bankCode: str = ""
    bankName: str = ""
    name: str = "通用积分"
    amount: int = 0
    updatedAt: int = 0
    deletedAt: int | None = None


@dataclass
class CardOrganizationLogo(_RowModel):
    """卡组织（银联 / VISA / 万事达…）的标识图。

    与 [Bank] 的 Logo 字段一样，两种格式并存，显示优先级为
    `imageData` → `svgData` → 程序化回退（品牌色标签 + 文字）：
    用户可以从文件或网址导入位图，也可以只留着矢量文本。
    """
    organization: str = ""
    displayName: str = ""
    svgData: str = ""
    imageData: bytes | None = None
    mimeType: str | None = None
    createdAt: int = 0
    updatedAt: int = 0




@dataclass
class BankCreditLimit(_RowModel):
    bankCode: str = ""
    bankName: str = ""
    currency: str = "CNY"
    amount: Decimal = Decimal(0)
    updatedAt: int = 0

    _MINOR_COLUMNS = {"amount": "amountMinor"}


# ------------------------------------------------------------- 贷款/投资

@dataclass
class Loan(_RowModel):
    """贷款**条款**。

    [`originalPrincipal`] 是签合同时的本金，**不是**当前还剩多少——后者是账户上
    的 `LOAN_PRINCIPAL` 头寸。负债汇总只取头寸：这里再算一遍，用户还了三年房贷
    之后看到的仍然是当初借的那个数。
    """

    id: int = 0
    bankCode: str = ""
    bankName: str = ""
    originalPrincipal: Decimal = Decimal(0)
    currency: str = "CNY"
    purpose: str = ""
    dueDate: int | None = None
    notes: str = ""
    settled: int = 0
    createdAt: int = 0
    updatedAt: int = 0
    #: 它对应的结算账户。**账面金额**记在 `account_positions` 上，两者靠这个外键对上。
    accountId: int | None = None
    deletedAt: int | None = None

    _MINOR_COLUMNS = {"originalPrincipal": "originalPrincipalMinor"}

    @property
    def is_settled(self) -> bool:
        return bool(self.settled)


@dataclass
class Investment(_RowModel):
    """投资**条款**。

    [`cost`] 是投入成本。当前仍然持有多少是账户上的头寸：有
    `INVESTMENT_VALUE` 取估值，否则取 `INVESTMENT_PRINCIPAL`；
    **成本与估值绝不相加**——加起来既不是成本也不是市值。
    """

    id: int = 0
    bankCode: str = ""
    bankName: str = ""
    cost: Decimal = Decimal(0)
    currency: str = "CNY"
    notes: str = ""
    maturityDate: int | None = None
    settled: int = 0
    createdAt: int = 0
    updatedAt: int = 0
    #: 它对应的结算账户，与 [`Loan.accountId`] 同义。
    accountId: int | None = None
    deletedAt: int | None = None

    _MINOR_COLUMNS = {"cost": "costMinor"}

    @property
    def is_settled(self) -> bool:
        return bool(self.settled)


# ------------------------------------------------------------------ 账单

@dataclass
class CreditCardStatement(_RowModel):
    id: int = 0
    #: 出账卡留痕，**可空**：账户级（`ACCOUNT`）账单没有出账卡也能记账。
    #: 卡注销 / 解绑 / 删除都不改写这一行。
    cardId: int | None = None
    #: 账单的**财务归属**，NOT NULL：`cardId` 与三个快照列只是历史留痕，
    #: 换绑卡片不会改写账单真实属于哪个账户。
    accountId: int = 0
    #: 账单主体：`ACCOUNT` = 统一账户（主体是 `accountId`，一个月一条，成员卡
    #: 注销不影响展示与统计）；`CARD` = 按卡管理（主体是 `cardId`）。
    subjectType: str = "CARD"
    cardNameSnapshot: str = ""
    institutionSnapshot: str = ""
    cardTailSnapshot: str = ""
    billingMonth: str = ""
    statementDate: int = 0
    currency: str = "CNY"
    amount: Decimal = Decimal(0)
    notes: str = ""
    status: str = StatementStatus.UNPAID.value
    dueDate: int = 0
    paidAt: int | None = None
    debtAdjustmentStatus: str = DebtAdjustmentStatus.NONE.value
    debtAdjustedAmount: Decimal = Decimal(0)
    paidAmount: Decimal = Decimal(0)
    minimumPayment: Decimal | None = None
    createdAt: int = 0
    updatedAt: int = 0
    deletedAt: int | None = None

    _MINOR_COLUMNS = {
        "amount": "amountMinor",
        "debtAdjustedAmount": "debtAdjustedAmountMinor",
        "paidAmount": "paidAmountMinor",
        "minimumPayment": "minimumPaymentMinor",
    }

    @property
    def is_settled(self) -> bool:
        return self.status == StatementStatus.PAID.value

    @property
    def is_account_level(self) -> bool:
        """是否账户级账单：主体是账户，成员卡注销不影响它的展示与统计。"""
        return self.subjectType == "ACCOUNT"

    @property
    def outstanding(self) -> Decimal:
        """尚未还清的部分。"""
        paid = to_decimal(self.paidAmount) or Decimal(0)
        total = to_decimal(self.amount) or Decimal(0)
        remaining = total - paid
        return remaining if remaining > 0 else Decimal(0)


@dataclass
class StatementPayment(_RowModel):
    id: int = 0
    statementId: int = 0
    amount: Decimal = Decimal(0)
    currency: str = "CNY"
    paidAt: int = 0
    adjustedDebt: int = 0
    adjustedAmount: Decimal = Decimal(0)
    notes: str = ""
    createdAt: int = 0
    deletedAt: int | None = None

    _MINOR_COLUMNS = {
        "amount": "amountMinor",
        "adjustedAmount": "adjustedAmountMinor",
    }


@dataclass
class FinancialEvent(_RowModel):
    id: int = 0
    title: str = ""
    eventDate: int = 0
    amount: Decimal | None = None
    currency: str = "CNY"
    notes: str = ""
    completed: int = 0
    createdAt: int = 0
    updatedAt: int = 0
    deletedAt: int | None = None

    _MINOR_COLUMNS = {"amount": "amountMinor"}


# --------------------------------------------------------------- 外币购汇

@dataclass
class RepaymentFxProfile(_RowModel):
    cardId: int = 0
    mode: str = RepaymentMode.FIXED_FEE.value
    bankCode: str | None = None
    fixedFeeCny: Decimal = Decimal(0)
    feeRate: Decimal = Decimal(0)
    discountCny: Decimal = Decimal(0)
    updatedAt: int = 0


@dataclass
class BankFxQuote(_RowModel):
    id: int = 0
    bankCode: str = ""
    baseCurrency: str = "CNY"
    foreignCurrency: str = "USD"
    rawRate: Decimal = Decimal(0)
    quoteUnit: int = 100
    normalizedRate: Decimal = Decimal(0)
    quoteType: str = FxQuoteType.BANK_SPOT_SELL.value
    source: str = FxSource.MANUAL.value
    quotedAt: int = 0
    fetchedAt: int = 0
    manual: int = 0

    @property
    def is_official(self) -> bool:
        return self.source == FxSource.BOCHINA_OFFICIAL.value


@dataclass
class FxPurchaseRecord(_RowModel):
    id: int = 0
    statementId: int = 0
    bankCode: str = ""
    foreignCurrency: str = "USD"
    foreignAmount: Decimal = Decimal(0)
    cnyPaid: Decimal = Decimal(0)
    executedRate: Decimal = Decimal(0)
    feeCny: Decimal = Decimal(0)
    discountCny: Decimal = Decimal(0)
    purchasedAt: int = 0
    notes: str = ""
    usedForRepayment: int = 0
    reversalOfId: int | None = None
    createdAt: int = 0

    @property
    def is_reversal(self) -> bool:
        return self.reversalOfId is not None


@dataclass
class FxPurchaseAllocation(_RowModel):
    id: int = 0
    purchaseId: int = 0
    statementId: int = 0
    foreignAmount: Decimal = Decimal(0)
    appliedAt: int = 0
    reversedAt: int | None = None


@dataclass
class FxAlertRule(_RowModel):
    id: int = 0
    statementId: int = 0
    ruleType: str = AlertRuleType.TARGET_RATE.value
    targetRate: Decimal | None = None
    enabled: int = 1
    lastNotifiedDate: str | None = None
    updatedAt: int = 0


__all__ = [
    "Card", "CardFace", "Bank", "FinancialAccount", "AccountPosition",
    "BankCreditLimit", "Loan", "Investment",
    "CreditCardStatement", "StatementPayment", "FinancialEvent",
    "RepaymentFxProfile", "BankFxQuote", "FxPurchaseRecord",
    "FxPurchaseAllocation", "FxAlertRule",
    "CardType", "CardLifecycle", "StatementStatus", "DebtAdjustmentStatus",
    "RepaymentMode", "FxQuoteType", "FxSource", "AlertRuleType",
]
