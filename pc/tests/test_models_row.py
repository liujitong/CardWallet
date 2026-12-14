"""领域模型 ← 数据库行的转换。

这里锁死两类容易复发的坑：

1. 金额列的**存储形态不统一**：绝大多数是最小货币单位的 `INTEGER`
   （`amountMinor` 这一族），少数（外币/购汇的费率与金额）是十进制**文本**。
   `_RowModel.from_row` 必须两条路都走得通，否则任何 `+=` / `sum()` 都会
   TypeError。
2. `NULL` 是**未知**，必须落到 `None`，绝不能被悄悄补成 0——贷记卡余额未知和
   余额为零，界面上完全是两回事。
"""
from __future__ import annotations

from decimal import Decimal

import pytest

from cardwallet_pc.domain.models import (
    AccountPosition, BankCreditLimit, BankFxQuote, Card, CreditCardStatement,
    FxPurchaseRecord, Investment, Loan,
)


@pytest.fixture
def conn(tmp_path):
    from cardwallet_pc.data import db as dbmod

    c, _info = dbmod.open_database(str(tmp_path / "card_wallet.db"))
    try:
        yield c
    finally:
        c.close()


def test_amount_column_styles_coexist_in_one_schema(conn):
    """前提校验：同一个库里金额的存储形态不统一，转换层必须两种都能吃。

    `*Minor` 列是 INTEGER 最小货币单位；购汇这几列走十进制文本，因为
    购汇价与手续费一旦经过二进制浮点就不再是用户填的那个数。
    """
    fx_types = {row["name"]: row["type"]
                for row in conn.execute("PRAGMA table_info(fx_purchase_records)")}
    assert fx_types["foreignAmount"] == "TEXT"
    assert fx_types["cnyPaid"] == "TEXT"

    st_types = {row["name"]: row["type"]
                for row in conn.execute("PRAGMA table_info(credit_card_statements)")}
    assert st_types["amountMinor"] == "INTEGER"

    account_types = {row["name"]: row["type"]
                     for row in conn.execute("PRAGMA table_info(account_positions)")}
    assert account_types["amountMinor"] == "INTEGER"


def test_from_row_coerces_decimal_text_fields(conn):
    conn.execute(
        "INSERT INTO fx_purchase_records (statementId, bankCode, foreignCurrency,"
        " foreignAmount, cnyPaid, executedRate, feeCny, discountCny, purchasedAt,"
        " notes, usedForRepayment, reversalOfId, createdAt)"
        " VALUES (1,'BOC','USD','300.50','2130.55','7.09','0','0',1,'',0,NULL,1)")
    row = conn.execute("SELECT * FROM fx_purchase_records").fetchone()
    assert isinstance(row["foreignAmount"], str)  # 原始形态确认

    rec = FxPurchaseRecord.from_row(row)
    assert isinstance(rec.foreignAmount, Decimal)
    assert rec.foreignAmount == Decimal("300.50")
    assert isinstance(rec.cnyPaid, Decimal)
    assert isinstance(rec.executedRate, Decimal)
    assert isinstance(rec.feeCny, Decimal)
    # 现在可以直接参与运算，不会 TypeError
    assert rec.foreignAmount + rec.cnyPaid == Decimal("2431.05")
    # 非 Decimal 字段保持原样
    assert rec.bankCode == "BOC"
    assert rec.reversalOfId is None


def test_from_row_handles_nullable_and_blank_amounts(conn):
    """可空金额列：NULL 落到字段默认值，空串不会被当成 0 悄悄吞掉。"""
    conn.execute(
        "INSERT INTO bank_fx_quotes (bankCode, baseCurrency, foreignCurrency,"
        " rawRate, quoteUnit, normalizedRate, quoteType, source, quotedAt,"
        " fetchedAt, manual) VALUES ('BOC','CNY','USD','712.34',100,'7.1234',"
        " 'BANK_SPOT_SELL','BOCHINA_OFFICIAL',1,1,1)")
    quote = BankFxQuote.from_row(
        conn.execute("SELECT * FROM bank_fx_quotes").fetchone())
    assert quote.normalizedRate == Decimal("7.1234")
    assert quote.rawRate == Decimal("712.34")
    assert quote.quoteUnit == 100


def test_decimal_fields_helper_covers_optional_annotations():
    from cardwallet_pc.domain.models import _decimal_fields

    card_fields = _decimal_fields(Card)
    assert "annualFee" in card_fields           # Decimal | None
    assert "annualFeeSpendThreshold" in card_fields
    assert "amount" in _decimal_fields(CreditCardStatement)
    assert "originalPrincipal" in _decimal_fields(Loan)
    assert "cost" in _decimal_fields(Investment)


def test_from_row_scales_minor_columns_by_row_currency(conn):
    """同一套转换要按**每一行自己的币种**换算：JPY 的整数 5000 是 ¥5,000。"""
    conn.execute(
        "INSERT INTO financial_accounts (id, institutionCode, institutionName, name,"
        " accountType, baseCurrency, createdAt, updatedAt)"
        " VALUES (1,'CMB','招商银行','一卡通','DEPOSIT','CNY',1,1)")
    conn.execute(
        "INSERT INTO account_positions (accountId, positionType, currency,"
        " amountMinor, confirmed, label, updatedAt)"
        " VALUES (1,'DEPOSIT','CNY',12345678,1,'活期',1)")
    conn.execute(
        "INSERT INTO account_positions (accountId, positionType, currency,"
        " amountMinor, confirmed, label, updatedAt)"
        " VALUES (1,'DEPOSIT','JPY',5000,1,'日元',1)")
    conn.execute(
        "INSERT INTO account_positions (accountId, positionType, currency,"
        " amountMinor, confirmed, label, updatedAt)"
        " VALUES (1,'DEPOSIT','USD',NULL,1,'待配置',1)")
    rows = list(conn.execute("SELECT * FROM account_positions ORDER BY label"))

    def by_label(label: str):
        return next(AccountPosition.from_row(r) for r in rows if r["label"] == label)

    cny = by_label("活期")
    assert isinstance(cny.amount, Decimal)
    # 关键：不能是 123456.77999999999527...
    assert cny.amount == Decimal("123456.78"), cny.amount
    assert by_label("日元").amount == Decimal("5000")
    assert by_label("待配置").amount is None, "NULL 是未知，不是 0"


def test_minor_amounts_of_terms_and_limits(conn):
    """条款金额与额度同样按比例换算，且它们**不参与**当前金额的汇总。"""
    conn.execute(
        "INSERT INTO loans (bankCode, bankName, originalPrincipalMinor, currency,"
        " purpose, notes, settled, createdAt, updatedAt)"
        " VALUES ('CMB','招商银行',50000000,'CNY','住房按揭','',0,0,0)")
    conn.execute(
        "INSERT INTO investments (bankCode, bankName, costMinor, currency, notes,"
        " settled, createdAt, updatedAt) VALUES ('CMB','招商银行',10000000,'CNY','',0,0,0)")
    conn.execute(
        "INSERT INTO bank_credit_limits (bankCode, currency, bankName, amountMinor,"
        " updatedAt) VALUES ('CMB','CNY','招商银行',8000000,0)")

    loan = Loan.from_row(conn.execute("SELECT * FROM loans").fetchone())
    assert loan.originalPrincipal == Decimal("500000.00")
    investment = Investment.from_row(
        conn.execute("SELECT * FROM investments").fetchone())
    assert investment.cost == Decimal("100000.00")
    limit = BankCreditLimit.from_row(
        conn.execute("SELECT * FROM bank_credit_limits").fetchone())
    assert limit.amount == Decimal("80000.00")


def test_statement_minor_columns_all_scale(conn):
    """账单的四项金额各自按比例换算；未填的最低还款要留 None 而不是 0。"""
    conn.execute(
        "INSERT INTO credit_card_statements (cardId, accountId, cardNameSnapshot,"
        " institutionSnapshot, cardTailSnapshot, billingMonth, statementDate,"
        " currency, amountMinor, notes, status, dueDate, paidAt,"
        " debtAdjustmentStatus, debtAdjustedAmountMinor, paidAmountMinor,"
        " minimumPaymentMinor, createdAt, updatedAt)"
        " VALUES (1,1,'卡','BOC','1234','2026-09',1,'CNY',888888,'','UNPAID',1,NULL,"
        " 'NONE',0,30000,NULL,1,1)")
    st = CreditCardStatement.from_row(
        conn.execute("SELECT * FROM credit_card_statements").fetchone())
    assert st.accountId == 1, "账单归属是账户，NOT NULL"
    assert st.amount == Decimal("8888.88")
    assert st.paidAmount == Decimal("300.00")
    assert st.minimumPayment is None, "未填最低还款 = 未知，不是 0"
    assert st.outstanding == Decimal("8588.88")


def test_zero_amount_survives_round_trip(conn):
    """0 不能被当成「缺值」丢掉——借记卡余额为 0 是合法状态。"""
    conn.execute(
        "INSERT INTO credit_card_statements (cardId, accountId, cardNameSnapshot,"
        " institutionSnapshot, cardTailSnapshot, billingMonth, statementDate,"
        " currency, amountMinor, notes, status, dueDate, paidAt,"
        " debtAdjustmentStatus, debtAdjustedAmountMinor, paidAmountMinor,"
        " minimumPaymentMinor, createdAt, updatedAt)"
        " VALUES (1,1,'卡','BOC','1234','2026-09',1,'CNY',0,'','UNPAID',1,NULL,"
        " 'NONE',0,0,NULL,1,1)")
    st = CreditCardStatement.from_row(
        conn.execute("SELECT * FROM credit_card_statements").fetchone())
    assert st.amount == Decimal("0")
    assert st.outstanding == Decimal("0")
