"""跨页面的汇总计算：净资产、待还、未来应还、本月已还、贷款与投资。

与 Qt 完全解耦，方便单测。所有人民币汇总走「转分求和 + HALF_UP」，
多币种一律**显式**折算：缺汇率的币种单独列出并标记 `converted=None`，
绝不用 1:1 或上一次的旧价偷偷顶上。
"""
from __future__ import annotations

import time
from dataclasses import dataclass, field
from decimal import Decimal

from .models import AccountPosition, CardType, FinancialAccount, StatementStatus
from .money import round_cent, sum_cents, to_decimal

ZERO = Decimal(0)
DAY_MS = 86_400_000


@dataclass
class CurrencyTotal:
    currency: str
    amount: Decimal
    converted: Decimal | None  # 折算成人民币；None = 缺汇率

    @property
    def has_rate(self) -> bool:
        return self.converted is not None


@dataclass
class DueItem:
    statement: object
    days_left: int
    cny_amount: Decimal | None   # 折算后的应还金额；None = 缺汇率

    @property
    def overdue(self) -> bool:
        return self.days_left < 0


@dataclass
class Overview:
    assets_cny: Decimal = ZERO
    liabilities_cny: Decimal = ZERO
    net_worth_cny: Decimal = ZERO
    missing_rates: list[str] = field(default_factory=list)
    credit_debt: list[CurrencyTotal] = field(default_factory=list)
    debit_balance: list[CurrencyTotal] = field(default_factory=list)
    loan_total_cny: Decimal = ZERO
    investment_total_cny: Decimal = ZERO
    due_items: list[DueItem] = field(default_factory=list)
    overdue_items: list[DueItem] = field(default_factory=list)
    paid_this_month_cny: Decimal = ZERO
    unsettled_count: int = 0
    unsettled_foreign: int = 0
    cards_active: int = 0
    cards_cancelled: int = 0

    @property
    def due_7_cny(self) -> Decimal:
        return self._sum_items(self.due_items)

    @property
    def overdue_cny(self) -> Decimal:
        return self._sum_items(self.overdue_items)

    def _sum_items(self, items: list[DueItem]) -> Decimal:
        return sum_cents(item.cny_amount for item in items if item.cny_amount is not None)

    @property
    def has_missing_rates(self) -> bool:
        return bool(self.missing_rates)

    @property
    def credit_debt_cny(self) -> Decimal:
        """信用卡欠款折算合计，**不含**未结清贷款。

        概览页「信用卡待还」用它。此前那一格误用了 [liabilities_cny]（信用卡欠款
        **加**未结清贷款），结果一笔房贷被算进"信用卡待还"里，数字比真实值大出
        一个数量级，用户看到的是一个完全没法解释的数。

        这里把口径固化成方法而不是让界面各自求和：`liabilities_cny`（总负债）与
        `credit_debt_cny`（信用卡欠款）是两个不同的量，界面上相邻两格，极易混用。
        """
        return sum_cents(item.converted for item in self.credit_debt
                         if item.converted is not None)


def _to_base(amount, currency: str, rates: dict[str, Decimal]) -> Decimal | None:
    value = to_decimal(amount)
    if value is None:
        return ZERO if currency == "CNY" else None
    if currency == "CNY":
        return value
    rate = rates.get(currency)
    if rate is None:
        return None
    return value * rate


def build_overview(repo, rates: dict[str, Decimal], *, now_ms: int | None = None,
                   horizon_days: int = 7) -> Overview:
    """一次算清概览页需要的全部数字。"""
    now = now_ms if now_ms is not None else int(time.time() * 1000)
    ov = Overview()
    missing: set[str] = set()

    # ---- 卡包计数
    for card in repo.cards(include_cancelled=True):
        if card.is_active:
            ov.cards_active += 1
        else:
            ov.cards_cancelled += 1

    # ---- 资产 / 负债（信用卡欠款正数存储，展示与计入负债时按正数）
    credit = repo.credit_debt_by_currency()
    debit = repo.debit_balance_by_currency()

    assets_cents: list[Decimal] = []
    liab_cents: list[Decimal] = []

    for code, amount in sorted(debit.items()):
        if amount == ZERO:
            continue
        converted = _to_base(amount, code, rates)
        ov.debit_balance.append(CurrencyTotal(code, round_cent(amount), converted))
        if converted is None:
            missing.add(code)
        else:
            assets_cents.append(converted)

    for code, amount in sorted(credit.items()):
        if amount == ZERO:
            continue
        converted = _to_base(amount, code, rates)
        ov.credit_debt.append(CurrencyTotal(code, round_cent(amount), converted))
        if converted is None:
            missing.add(code)
        else:
            liab_cents.append(converted)

    # ---- 贷款与投资（未结清计入）
    #
    # 金额一律从**头寸**取，条款表上的 `originalPrincipal` / `cost` 一概不参与：
    # 它们是「当初借了多少 / 当初投了多少」，与「现在还剩多少 / 现在值多少」
    # 是两个不同的事实，相加就是把同一笔钱数两遍。
    loan_groups = repo.loan_principal_by_currency()
    for code, amount in loan_groups.items():
        converted = _to_base(amount, code, rates)
        if converted is None:
            missing.add(code)
        else:
            liab_cents.append(converted)

    inv_groups: dict[str, Decimal] = {}
    for (_account_id, code), amount in repo.investment_positions().items():
        inv_groups[code] = inv_groups.get(code, ZERO) + amount
    for code, amount in inv_groups.items():
        converted = _to_base(amount, code, rates)
        if converted is None:
            missing.add(code)
        else:
            assets_cents.append(converted)

    # ---- 待还账单（未来 N 天 + 逾期）
    unsettled = repo.unsettled_statements()
    ov.unsettled_count = len(unsettled)
    for st in unsettled:
        if st.currency != "CNY":
            ov.unsettled_foreign += 1
        days = int((st.dueDate - now) // DAY_MS) if st.dueDate else 0
        cny = _to_base(st.outstanding, st.currency, rates)
        if st.currency != "CNY" and cny is None:
            missing.add(st.currency)
        item = DueItem(st, days, cny)
        if not st.dueDate:
            ov.due_items.append(item)
        elif days < 0:
            ov.overdue_items.append(item)
        elif days <= horizon_days:
            ov.due_items.append(item)

    # ---- 本月已还
    month_start = _month_start_ms(now)
    ov.paid_this_month_cny = sum_cents([repo.paid_total_between(month_start, now)])

    ov.assets_cny = sum_cents(assets_cents)
    ov.liabilities_cny = sum_cents(liab_cents)
    ov.net_worth_cny = round_cent(ov.assets_cny - ov.liabilities_cny)
    ov.loan_total_cny = sum_cents(
        v for v in (_to_base(a, c, rates) for c, a in loan_groups.items()) if v is not None
    )
    ov.investment_total_cny = sum_cents(
        v for v in (_to_base(a, c, rates) for c, a in inv_groups.items()) if v is not None
    )
    ov.missing_rates = sorted(missing)
    # 未来应还按到期日升序
    ov.due_items.sort(key=lambda item: item.statement.dueDate)
    ov.overdue_items.sort(key=lambda item: item.statement.dueDate)
    return ov


def _month_start_ms(now_ms: int) -> int:
    import datetime as _dt

    dt = _dt.datetime.fromtimestamp(now_ms / 1000)
    start = dt.replace(day=1, hour=0, minute=0, second=0, microsecond=0)
    return int(start.timestamp() * 1000)


# --------------------------------------------------------------- 资产页

@dataclass
class AssetLine:
    source: str          # card / loan / investment
    ref_id: int          # 对应的卡片 id / 贷款 id / 投资 id（点这一行跳过去用）
    institution: str
    card_name: str
    card_tail: str
    kind: str            # CREDIT = 欠款, DEBIT = 余额
    currency: str
    amount: Decimal
    converted: Decimal | None
    note: str = ""
    #: 金额所在的账户 id。「确认状态」也是账户级头寸的属性，
    #: 界面要按它过滤（而不是按 `ref_id`——一行可能对应多张共用账户的卡）。
    account_id: int = 0


def asset_lines(repo, rates: dict[str, Decimal]) -> list[AssetLine]:
    """资产页只读汇总：**逐个头寸**。

    金额只有一个来源——`account_positions`。贷款与投资的当前金额也在里面，
    所以下面不再遍历 `loans` / `investments` 另加一遍：那会把同一笔钱数两次
    （一行变成负债、一行变成资产，页面合计还对得上，就是凭空多出双倍的钱）。

    账户下的卡只提供展示信息（机构名、卡名、尾号），金额归属由账户决定。
    """
    cards = {c.id: c for c in repo.cards(include_cancelled=True)}
    accounts = {a.id: a for a in repo.financial_accounts()}
    cards_by_account: dict[int, list] = {}
    for card in cards.values():
        if card.accountId is not None:
            cards_by_account.setdefault(card.accountId, []).append(card)

    # 贷款 / 投资的账户 → 它那条业务明细的 id：点这一行要跳到对应页面，
    # 而金额本身已经在头寸里，不能再按条款表上的原始本金 / 成本加一遍。
    # 只要未结清的：结清之后 Loan.is_settled 由手机端置位，
    # 它的头寸不再进入净资产（这里同样不计）。
    loan_by_account = {loan.accountId: loan.id
                       for loan in repo.loans(include_settled=False) if loan.accountId}
    investment_by_account = {inv.accountId: inv.id
                             for inv in repo.investments(include_settled=False)
                             if inv.accountId}
    # 有「估值」头寸的账户/币种：它取代了同一账户同币种的本金头寸——
    # 同一个持有额只留一笔，成本与估值绝不相加。
    investment_value_keys = {
        (p.accountId, p.currency) for p in repo.positions()
        if (p.positionType == AccountPosition.TYPE_INVESTMENT_VALUE
            and p.amount is not None)
    }

    lines: list[AssetLine] = []
    for pos in repo.positions():
        amount = to_decimal(pos.amount)
        if amount is None:
            continue
        fin = accounts.get(pos.accountId)
        members = cards_by_account.get(pos.accountId) or []
        # 无卡信用卡账户上的 0 元头寸是「卡片并账 / 套卡共享」腾空后留下的残渣：
        # 卡片改指共享账户时，原账户按设计保留（历史账单挂在它上面），但它那笔
        # 0 元欠款再显示出来就只是多出来的「¥0」行。
        # **只跳 0 元**：有余额的无卡账户照常显示，一分钱都不会被藏起来；
        # 贷款 / 投资账户类型不同，不受这条影响。
        if (not members
                and amount == 0
                and fin is not None
                and fin.accountType == FinancialAccount.TYPE_CREDIT):
            continue
        # 一个账户可能有多张卡共用（统一账户 / 套卡），展示取 id 最小的那张。
        card = min(members, key=lambda c: c.id) if members else None
        account_type = fin.accountType if fin else FinancialAccount.TYPE_CREDIT
        if account_type == FinancialAccount.TYPE_LOAN:
            if pos.accountId not in loan_by_account:
                continue
            source, ref_id = "loan", loan_by_account[pos.accountId]
        elif account_type == FinancialAccount.TYPE_INVESTMENT:
            if pos.accountId not in investment_by_account:
                continue
            source, ref_id = "investment", investment_by_account[pos.accountId]
            # 同一账户同一币种可能同时存着「本金」与「估值」两条头寸：有了估值，
            # 本金那条就是被它取代的旧口径，再显示就变成同一笔钱的两行。
            if (pos.positionType == AccountPosition.TYPE_INVESTMENT_PRINCIPAL
                    and (pos.accountId, pos.currency) in investment_value_keys):
                continue
        else:
            source, ref_id = "card", (card.id if card else pos.accountId)
        lines.append(AssetLine(
            source=source,
            ref_id=ref_id,
            account_id=pos.accountId,
            institution=(card.institution if card else "")
            or (fin.institutionName if fin else ""),
            card_name=card.cardName if card else (fin.name if fin else pos.label),
            card_tail=card.tail if card else "",
            kind=(CardType.CREDIT.value if pos.is_debt else CardType.DEBIT.value),
            currency=pos.currency,
            amount=round_cent(amount),
            converted=_to_base(amount, pos.currency, rates),
            note="" if (card is None or card.is_active) else "已注销卡片",
        ))
    # 不再有「贷款 / 投资另算一段」：它们的本金已经是账户上的头寸，
    # 由上面的循环统一产出（`label` 就是用途 / 备注）。
    lines.sort(key=lambda line: (line.institution, line.source, line.ref_id, line.currency))
    return lines


def totals_by_currency(lines: list[AssetLine]) -> dict[str, dict[str, Decimal]]:
    """按币种给出 {余额, 欠款} 小计（同币种直接相加，不折算）。"""
    out: dict[str, dict[str, Decimal]] = {}
    for line in lines:
        bucket = out.setdefault(line.currency, {"debit": ZERO, "credit": ZERO})
        if line.kind == CardType.CREDIT.value:
            bucket["credit"] += line.amount
        else:
            bucket["debit"] += line.amount
    return out


# --------------------------------------------------------------- 待办

@dataclass
class TodoItem:
    kind: str
    title: str
    detail: str
    severity: str        # danger / warning / neutral
    target: str = ""     # 跳转目标页 key
    ref_id: int | None = None


def build_todos(repo, *, now_ms: int | None = None, warn_days: int = 3) -> list[TodoItem]:
    """派生待办：逾期账单、临近还款、未结清账单、待购汇的外币账单、手工事件。"""
    now = now_ms if now_ms is not None else int(time.time() * 1000)
    items: list[TodoItem] = []

    for st in repo.unsettled_statements():
        days = int((st.dueDate - now) // DAY_MS) if st.dueDate else None
        label = f"{st.institutionSnapshot} {st.cardNameSnapshot} {st.cardTailSnapshot}"
        if st.currency != "CNY":
            label += f"（{st.currency}）"
        outstanding = st.outstanding
        if days is not None and days < 0:
            items.append(TodoItem("overdue", f"账单已逾期 {-days} 天：{label}",
                                  f"应还 {outstanding}", "danger", "statements", st.id))
        elif days is not None and days <= warn_days:
            items.append(TodoItem("due", f"还有 {days} 天到期：{label}",
                                  f"应还 {outstanding}", "warning", "statements", st.id))
        else:
            items.append(TodoItem("unsettled", f"未结清账单：{label}",
                                  f"应还 {outstanding}", "neutral", "statements", st.id))

        if st.currency != "CNY":
            purchases = repo.fx_purchases(st.id)
            # 冲正行金额本身为负，直接对所有流水求和即为净额
            net_bought = sum(
                (to_decimal(p.foreignAmount) or ZERO) for p in purchases
            )
            if net_bought < outstanding:
                items.append(TodoItem(
                    "fx", f"外币账单仍需购汇：{label}",
                    f"尚需 {outstanding - net_bought:.2f} {st.currency}",
                    "warning", "fx", st.id))

    for event in repo.financial_events():
        if event.completed:
            continue
        when = time.strftime("%Y-%m-%d", time.localtime(event.eventDate / 1000)) \
            if event.eventDate else "未定日期"
        items.append(TodoItem("event", event.title or "未命名事项",
                              f"{when} · {event.notes}".strip(" ·"),
                              "neutral", "todos", event.id))

    order = {"danger": 0, "warning": 1, "neutral": 2}
    items.sort(key=lambda item: order.get(item.severity, 3))
    return items
