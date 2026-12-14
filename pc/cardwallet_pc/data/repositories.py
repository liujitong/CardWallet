"""数据访问层：把 SQLite 行映射成领域模型，并集中处理金额的换算。

**PC 端纯只读。** 它只负责把备份看明白——手机是唯一能写数据的端。原先的 25 个
`save_*` / `delete_*` / `add_*` / `set_*` 方法，以及挂在它们身上的变更日志机制
（用于把每次改动录成一条增量同步记录）已全部删除。要改数据请改手机端，再下载
新的备份。

约定：
* 时间戳统一用**毫秒整数**（与 Android 一致）；
* 读查询必须过滤 `deletedAt IS NULL`——墓碑行是留在库里的，不过滤就会把用户
  「删掉」的记录又显示出来；
* 金额列是最小货币单位整数，读出来按本行币种换算成主单位 `Decimal`；
  `NULL` = 未知，跳过而不是当 0 加进汇总。
"""
from __future__ import annotations

import time
from decimal import Decimal
from typing import Sequence

from ..domain import currency as cur
from ..domain.models import (
    AccountPosition,
    Bank,
    BankCreditLimit,
    BankFxQuote,
    BankRewardPoint,
    Card,
    CardFace,
    CardLifecycle,
    CardOrganizationLogo,
    CardType,
    CreditCardStatement,
    FinancialAccount,
    FinancialEvent,
    FxAlertRule,
    FxPurchaseAllocation,
    FxPurchaseRecord,
    FxQuoteType,
    Investment,
    Loan,
    RepaymentFxProfile,
    StatementPayment,
    StatementStatus,
)
from ..domain.money import minor_to_decimal

CANCELLED = CardLifecycle.CANCELLED.value


def now_ms() -> int:
    return int(time.time() * 1000)


class Repository:
    """一个连接上的全部**读**操作。"""

    def __init__(self, conn) -> None:
        self.conn = conn

    # ------------------------------------------------------------ 基础

    def _all(self, model, sql: str, params: Sequence = ()) -> list:
        return [model.from_row(r) for r in self.conn.execute(sql, params)]

    def _one(self, model, sql: str, params: Sequence = ()):
        row = self.conn.execute(sql, params).fetchone()
        return model.from_row(row) if row else None

    # ------------------------------------------------------------ 卡片

    def cards(self, *, include_cancelled: bool = True) -> list[Card]:
        sql = "SELECT * FROM cards WHERE deletedAt IS NULL"
        if not include_cancelled:
            sql += " AND lifecycleStatus != ?"
            return self._with_faces(self._all(Card, sql + " ORDER BY sortOrder, id", (CANCELLED,)))
        return self._with_faces(self._all(Card, sql + " ORDER BY sortOrder, id"))

    def card(self, card_id: int) -> Card | None:
        card = self._one(Card, "SELECT * FROM cards WHERE id = ?", (card_id,))
        return self._with_faces([card])[0] if card else None

    # ------------------------------------------------------------ 卡面

    #: SQLite 默认的绑定变量上限是 999。按 500 一批，留足余量。
    _FACE_CHUNK = 500

    def card_faces(self, card_id: int) -> list[CardFace]:
        """某张逻辑卡的全部卡面，按 `sortOrder, id` 排序（与 Android 同一口径）。"""
        return self._all(
            CardFace,
            "SELECT * FROM card_faces WHERE cardId = ? AND deletedAt IS NULL "
            "ORDER BY sortOrder, id",
            (card_id,),
        )

    def _faces_by_card(self, card_ids: Sequence[int]) -> dict[int, list[CardFace]]:
        """一次查齐多张卡的卡面。**不要在循环里逐卡查**——卡包一页几十张卡，
        逐卡查就是几十次往返。"""
        ids = list(dict.fromkeys(int(i) for i in card_ids))
        if not ids:
            return {}
        out: dict[int, list[CardFace]] = {}
        for start in range(0, len(ids), self._FACE_CHUNK):
            chunk = ids[start:start + self._FACE_CHUNK]
            holes = ",".join("?" * len(chunk))
            for row in self.conn.execute(
                f"SELECT * FROM card_faces WHERE cardId IN ({holes}) AND deletedAt IS NULL "
                f"ORDER BY cardId, sortOrder, id",
                chunk,
            ):
                face = CardFace.from_row(row)
                out.setdefault(face.cardId, []).append(face)
        return out

    def _with_faces(self, cards: list[Card]) -> list[Card]:
        """把卡面与结算账户装到逻辑卡上。

        **所有**返回 `Card` 的读路径都必须经过这里，否则：

        * `card.cardName` 会静默变成空串——界面表现为「卡名全没了」而不是报错；
        * `card.billingDay` / `repaymentDay` 会静默变成 None——账单日算不出来
          不会报错，只会让提醒不响，是最难发现的一类漏改。

        账户一次查完再回填，不在循环里逐卡查库。
        """
        faces = self._faces_by_card([c.id for c in cards])
        for card in cards:
            card.faces = faces.get(card.id, [])
        accounts = self._accounts_by_id([c.accountId for c in cards])
        for card in cards:
            card.account = accounts.get(card.accountId)
        return cards

    def _accounts_by_id(self, account_ids: list[int | None]
                        ) -> dict[int, FinancialAccount]:
        ids = sorted({int(a) for a in account_ids if a is not None})
        if not ids:
            return {}
        placeholders = ",".join("?" * len(ids))
        rows = self._all(
            FinancialAccount,
            f"SELECT * FROM financial_accounts WHERE id IN ({placeholders}) "
            "AND deletedAt IS NULL",
            tuple(ids))
        return {a.id: a for a in rows}

    # ------------------------------------------------------------ 银行

    def banks(self) -> list[Bank]:
        return self._all(Bank, "SELECT * FROM banks ORDER BY displayName")

    def bank(self, code: str) -> Bank | None:
        return self._one(Bank, "SELECT * FROM banks WHERE code = ?", (code,))

    def card_org_logos(self) -> dict[str, CardOrganizationLogo]:
        """卡组织标识图，按 `organization`（`VISA` / `UNIONPAY` / …）索引。

        卡面右下角的徽章用它。这张表没有墓碑列（它不参与同步，是可重建的展示数据），
        所以查询里没有 `deletedAt IS NULL`。
        """
        return {row.organization: row
                for row in self._all(CardOrganizationLogo,
                                     "SELECT * FROM card_organization_logos")}

    # ------------------------------------------------------------ 资产

    def positions(self, *, card_id: int | None = None,
                  account_id: int | None = None,
                  position_type: str | None = None) -> list[AccountPosition]:
        """账户头寸：金额的唯一来源。

        可以按账户查，也可以按卡片查——后者走 `cards.accountId` 找到它归属的账户，
        因为金额从来不在卡上。
        """
        sql = "SELECT p.* FROM account_positions p"
        where = ["p.deletedAt IS NULL"]
        params: list = []
        if card_id is not None:
            sql += " JOIN cards c ON c.accountId = p.accountId AND c.id = ?"
            params.append(card_id)
        if account_id is not None:
            where.append("p.accountId = ?")
            params.append(account_id)
        if position_type is not None:
            where.append("p.positionType = ?")
            params.append(position_type)
        sql += " WHERE " + " AND ".join(where) + " ORDER BY p.positionType, p.currency"
        return self._all(AccountPosition, sql, tuple(params))

    # ------------------------------------------------------- 共享授信

    def credit_limits(self) -> list[BankCreditLimit]:
        return self._all(BankCreditLimit,
                         "SELECT * FROM bank_credit_limits WHERE deletedAt IS NULL "
                         "ORDER BY bankName, currency")

    # -------------------------------------------------------- 贷款投资

    def loans(self, *, include_settled: bool = True) -> list[Loan]:
        # `deletedAt IS NULL` 是必需的：删除改成墓碑之后，不过滤就会把「已删除」
        # 的贷款重新显示出来。
        sql = "SELECT * FROM loans WHERE deletedAt IS NULL"
        if not include_settled:
            sql += " AND settled = 0"
        return self._all(Loan, sql + " ORDER BY createdAt DESC")

    def investments(self, *, include_settled: bool = True) -> list[Investment]:
        sql = "SELECT * FROM investments WHERE deletedAt IS NULL"
        if not include_settled:
            sql += " AND settled = 0"
        return self._all(Investment, sql + " ORDER BY createdAt DESC")

    # ------------------------------------------------------------ 账单

    def statements(self, *, year: str | None = None, card_id: int | None = None
                   ) -> list[CreditCardStatement]:
        sql = "SELECT * FROM credit_card_statements"
        where, params = ["deletedAt IS NULL"], []
        if year:
            where.append("billingMonth LIKE ?")
            params.append(f"{year}-%")
        if card_id is not None:
            where.append("cardId = ?")
            params.append(card_id)
        if where:
            sql += " WHERE " + " AND ".join(where)
        return self._all(CreditCardStatement, sql + " ORDER BY billingMonth DESC, id DESC",
                         tuple(params))

    def statement(self, statement_id: int) -> CreditCardStatement | None:
        return self._one(CreditCardStatement,
                         "SELECT * FROM credit_card_statements "
                         "WHERE id = ? AND deletedAt IS NULL",
                         (statement_id,))

    def billing_years(self) -> list[str]:
        rows = self.conn.execute(
            "SELECT DISTINCT substr(billingMonth, 1, 4) AS y FROM credit_card_statements "
            "WHERE deletedAt IS NULL ORDER BY y DESC"
        )
        return [r[0] for r in rows if r[0]]

    # ------------------------------------------------------- 还款流水

    def payments(self, statement_id: int) -> list[StatementPayment]:
        return self._all(StatementPayment,
                         "SELECT * FROM statement_payments WHERE statementId = ? "
                         "AND deletedAt IS NULL "
                         "ORDER BY paidAt DESC, id DESC", (statement_id,))

    # ------------------------------------------------------- 资金事项

    def financial_events(self) -> list[FinancialEvent]:
        return self._all(FinancialEvent,
                         "SELECT * FROM financial_events WHERE deletedAt IS NULL "
                         "ORDER BY eventDate")

    # --------------------------------------------------------- 银行牌价

    def bank_fx_quotes(self, *, currency_code: str | None = None,
                       quote_type: str | None = None) -> list[BankFxQuote]:
        sql = "SELECT * FROM bank_fx_quotes"
        where, params = [], []
        if currency_code:
            where.append("foreignCurrency = ?")
            params.append(cur.normalize(currency_code))
        if quote_type:
            where.append("quoteType = ?")
            params.append(quote_type)
        if where:
            sql += " WHERE " + " AND ".join(where)
        return self._all(BankFxQuote, sql + " ORDER BY quotedAt DESC", tuple(params))

    def latest_quote(self, currency_code: str, quote_type: str,
                     *, bank_code: str | None = None) -> BankFxQuote | None:
        sql = ("SELECT * FROM bank_fx_quotes WHERE foreignCurrency = ? AND quoteType = ?")
        params: list = [cur.normalize(currency_code), quote_type]
        if bank_code:
            sql += " AND bankCode = ?"
            params.append(bank_code)
        sql += " ORDER BY manual DESC, quotedAt DESC LIMIT 1"
        return self._one(BankFxQuote, sql, tuple(params))

    # --------------------------------------------------- 购汇 / 还款档案

    def fx_profile(self, card_id: int) -> RepaymentFxProfile:
        row = self.conn.execute(
            "SELECT * FROM repayment_fx_profiles WHERE cardId = ? "
            "AND deletedAt IS NULL", (card_id,)
        ).fetchone()
        if row:
            return RepaymentFxProfile.from_row(row)
        return RepaymentFxProfile(cardId=card_id)

    def fx_purchases(self, statement_id: int | None = None) -> list[FxPurchaseRecord]:
        if statement_id is None:
            return self._all(FxPurchaseRecord,
                             "SELECT * FROM fx_purchase_records "
                             "WHERE deletedAt IS NULL ORDER BY purchasedAt DESC")
        return self._all(FxPurchaseRecord,
                         "SELECT * FROM fx_purchase_records WHERE statementId = ? "
                         "AND deletedAt IS NULL "
                         "ORDER BY purchasedAt DESC", (statement_id,))

    def fx_allocations(self, purchase_id: int) -> list[FxPurchaseAllocation]:
        return self._all(FxPurchaseAllocation,
                         "SELECT * FROM fx_purchase_allocations WHERE purchaseId = ? "
                         "AND deletedAt IS NULL "
                         "ORDER BY appliedAt", (purchase_id,))

    def alert_rules(self, statement_id: int) -> list[FxAlertRule]:
        return self._all(FxAlertRule,
                         "SELECT * FROM fx_alert_rules WHERE statementId = ? "
                         "AND deletedAt IS NULL",
                         (statement_id,))

    # ----------------------------------------------------- 卡组织等级

    def card_levels(self) -> dict[str, list[str]]:
        rows = self.conn.execute(
            "SELECT organization, levelName FROM card_organization_levels "
            "ORDER BY organization, sortOrder"
        )
        out: dict[str, list[str]] = {}
        for org, name in rows:
            out.setdefault(org, []).append(name)
        return out

    # ------------------------------------------------------------ 汇总

    def active_cards(self) -> list[Card]:
        return self.cards(include_cancelled=False)

    def cancelled_cards(self) -> list[Card]:
        return self._with_faces(self._all(
            Card,
            "SELECT * FROM cards WHERE lifecycleStatus = ? ORDER BY sortOrder",
            (CANCELLED,)))

    def _position_totals(self, account_type: str, position_type: str,
                         extra_join: str = "", extra_where: str = "") -> dict[str, Decimal]:
        """按币种汇总某类头寸的金额。

        **唯一来源**：任何当前金额都只读 `account_positions` 一次，别处都不算了
        （旧模型要在「卡级余额表」与「统一账户余额表」之间二选一，漏一边就是一整笔
        欠款消失——历史版本为此踩过两次，现在没有第二处可漏）。

        金额列是最小货币单位整数，这里按每行自己的币种换算成主单位 `Decimal`；
        NULL 行跳过（未知不等于 0）。
        """
        sql = ("SELECT p.currency AS currency, p.amountMinor AS amountMinor"
               "  FROM account_positions p"
               "  JOIN financial_accounts a ON a.id = p.accountId"
               f" {extra_join}"
               " WHERE p.deletedAt IS NULL AND a.deletedAt IS NULL"
               "   AND a.accountType = ? AND p.positionType = ?"
               f" {extra_where}")
        out: dict[str, Decimal] = {}
        for row in self.conn.execute(sql, (account_type, position_type)):
            amount = minor_to_decimal(row["amountMinor"], row["currency"])
            if amount is None:
                continue
            code = str(row["currency"])
            out[code] = out.get(code, Decimal(0)) + amount
        return out

    def credit_debt_by_currency(self) -> dict[str, Decimal]:
        """信用卡欠款汇总（按币种分列，不做汇率折算）。

        在贷本金（`LOAN_PRINCIPAL`）**不算**在这里——它是贷款，不是信用卡欠款。
        """
        return self._position_totals(FinancialAccount.TYPE_CREDIT,
                                     AccountPosition.TYPE_DEBT)

    def debit_balance_by_currency(self) -> dict[str, Decimal]:
        """储蓄存款汇总（按币种分列）。"""
        return self._position_totals(FinancialAccount.TYPE_DEPOSIT,
                                     AccountPosition.TYPE_DEPOSIT)

    def loan_principal_by_currency(self) -> dict[str, Decimal]:
        """剩余未还本金（按币种分列），只取**未结清**贷款账户的头寸。

        `loans.originalPrincipalMinor` 是合同上的原始本金，从这里（头寸）读出来的
        才是「还到今天还剩多少」。两者混用会让用户永远看到借款当天的数字。
        """
        return self._position_totals(
            FinancialAccount.TYPE_LOAN, AccountPosition.TYPE_LOAN_PRINCIPAL,
            extra_join="JOIN loans l ON l.accountId = p.accountId",
            extra_where="AND l.deletedAt IS NULL AND l.settled = 0")

    def investment_positions(self) -> dict[tuple[int, str], Decimal]:
        """每个**未赎回**投资账户 × 币种留**一个**金额：有估值取估值，否则取本金。

        返回 `(accountId, currency) → 金额`。成本（`investments.costMinor`）与这里
        的估值/本金**绝不相加**——加起来既不是投入也不是市值。
        """
        sql = ("SELECT p.accountId AS accountId, p.currency AS currency,"
               "       p.positionType AS positionType, p.amountMinor AS amountMinor"
               "  FROM account_positions p"
               "  JOIN financial_accounts a ON a.id = p.accountId"
               "  JOIN investments i ON i.accountId = p.accountId"
               " WHERE p.deletedAt IS NULL AND a.deletedAt IS NULL"
               "   AND i.deletedAt IS NULL AND i.settled = 0"
               "   AND a.accountType = ?"
               "   AND p.positionType IN (?, ?)")
        principals: dict[tuple[int, str], Decimal] = {}
        values: dict[tuple[int, str], Decimal] = {}
        for row in self.conn.execute(sql, (FinancialAccount.TYPE_INVESTMENT,
                                           AccountPosition.TYPE_INVESTMENT_PRINCIPAL,
                                           AccountPosition.TYPE_INVESTMENT_VALUE)):
            amount = minor_to_decimal(row["amountMinor"], row["currency"])
            if amount is None:
                continue
            key = (int(row["accountId"]), str(row["currency"]))
            bucket = (values if row["positionType"] == AccountPosition.TYPE_INVESTMENT_VALUE
                      else principals)
            bucket[key] = bucket.get(key, Decimal(0)) + amount
        merged = dict(principals)
        merged.update(values)
        return merged

    # ------------------------------------------------------------ 账户

    def financial_accounts(self) -> list[FinancialAccount]:
        """全部在用账户（信用卡 / 储蓄 / 贷款 / 投资），按机构名与 id 排序。

        贷款与投资也各有一个账户——它们的剩余本金与当前金额是账户上的头寸。
        """
        return self._all(
            FinancialAccount,
            "SELECT * FROM financial_accounts WHERE deletedAt IS NULL "
            "ORDER BY institutionName, id")

    def credit_accounts(self) -> list[FinancialAccount]:
        """在用的信用卡结算账户。"""
        return self._all(
            FinancialAccount,
            "SELECT * FROM financial_accounts WHERE deletedAt IS NULL "
            "AND status = 'ACTIVE' AND accountType = ? "
            "ORDER BY institutionName, id",
            (FinancialAccount.TYPE_CREDIT,))

    def credit_account(self, account_id: int) -> FinancialAccount | None:
        return self._one(
            FinancialAccount,
            "SELECT * FROM financial_accounts WHERE id = ? AND deletedAt IS NULL",
            (account_id,))

    def account_of_card(self, card_id: int) -> FinancialAccount | None:
        """某张卡所属的**统一结算**账户；按卡管理则返回 None。

        和 Android 的 `unifiedAccountsOf` 是同一个口径。**不能**写成「卡有账户
        就算统一」：每张信用卡都有自己的账户（或没有），那样判定会让每张卡在
        详情页都显示成「归属：某某」，还把卡片自己的账单日/还款日顶掉。

        归属只有一个真相：`cards.accountId`。两张以上卡指向同一个账户 = 多卡合一；
        该行开了统一 mode 时，一张卡在位也算归属（其余成员由 Android 负责加入）。
        """
        card = self.card(card_id)
        if card is None or not card.is_credit:
            return None
        account = self.credit_account(card.accountId) if card.accountId is not None else None
        if account is None:
            return None
        members = [c for c in self.cards() if c.is_credit and c.accountId == account.id]
        if len(members) >= 2:
            return account
        bank = self.bank(account.institutionCode)
        if bank is not None and bank.creditAccountMode == "UNIFIED" and members:
            return account
        return None

    def bank_reward_points(self, bank_code: str | None = None) -> list[BankRewardPoint]:
        """银行积分。不传 `bank_code` 时返回全部银行的积分。"""
        if bank_code:
            return self._all(
                BankRewardPoint,
                "SELECT * FROM bank_reward_points "
                "WHERE bankCode = ? AND deletedAt IS NULL ORDER BY id",
                (bank_code,))
        return self._all(
            BankRewardPoint,
            "SELECT * FROM bank_reward_points WHERE deletedAt IS NULL ORDER BY bankName, id")

    def unsettled_statements(self) -> list[CreditCardStatement]:
        return self._all(
            CreditCardStatement,
            "SELECT * FROM credit_card_statements WHERE status != ? "
            "AND deletedAt IS NULL ORDER BY dueDate",
            (StatementStatus.PAID.value,),
        )

    def statements_due_between(self, start_ms: int, end_ms: int
                               ) -> list[CreditCardStatement]:
        return self._all(
            CreditCardStatement,
            "SELECT * FROM credit_card_statements WHERE status != ? "
            "AND deletedAt IS NULL "
            "AND dueDate >= ? AND dueDate <= ? ORDER BY dueDate",
            (StatementStatus.PAID.value, start_ms, end_ms),
        )

    def paid_total_between(self, start_ms: int, end_ms: int) -> Decimal:
        """区间内的还款流水合计。

        还款金额是最小货币单位整数，**按行自己的币种**换算。这里不按币种分列，
        是因为它只有一个去处：概览页「本月已还」的人民币合计。
        """
        rows = self.conn.execute(
            "SELECT amountMinor, currency FROM statement_payments "
            "WHERE paidAt >= ? AND paidAt <= ? "
            "AND deletedAt IS NULL",
            (start_ms, end_ms),
        )
        total = Decimal(0)
        for row in rows:
            total += minor_to_decimal(row["amountMinor"], row["currency"]) or Decimal(0)
        return total

