"""v3 账单主体：`subjectType` 的默认值、v2 → v3 回填、以及「账户级账单不跟卡走」。

1.4 修的是「统一账户的账单挂在写入当时 id 最小的成员卡上，那张卡注销后整段账户
历史显示『卡片已注销』」。修法是把账单主体显式化：`subjectType = 'ACCOUNT'` 的
主体是 `accountId`，`cardId` 只是出账卡留痕（可空）；`'CARD'` 的主体才是 `cardId`。

这里钉住三件事：

* 新库的列默认值与可空性（Room 导出的 DDL 等价物，`cardId` 必须能 NULL）；
* v2 旧数据回填：统一账户的行变 `ACCOUNT`，其余仍是 `CARD`，金额与快照一条不变；
* `dbtool` 里所有「账单跟卡走」的查询/更新都不许碰 `ACCOUNT` 行。
"""
from __future__ import annotations

import sqlite3

from cardwallet_pc.data import db as dbmod
from cardwallet_pc.data import dbtool
from cardwallet_pc.data.migrations import IDENTITY_HASHES, TARGET_VERSION
from cardwallet_pc.domain.models import CreditCardStatement

NOW = 1_760_000_000_000

_STATEMENT_DEFAULTS = {
    "cardId": None,
    "accountId": 1,
    "cardNameSnapshot": "经典白金卡",
    "institutionSnapshot": "招商银行",
    "cardTailSnapshot": "8888",
    "billingMonth": "2026-09",
    "statementDate": NOW,
    "currency": "CNY",
    "amountMinor": 123456,
    "notes": "",
    "status": "UNPAID",
    "dueDate": 0,
    "paidAt": None,
    "debtAdjustmentStatus": "NONE",
    "debtAdjustedAmountMinor": 0,
    "paidAmountMinor": 0,
    "minimumPaymentMinor": None,
    "createdAt": NOW,
    "updatedAt": NOW,
    "deletedAt": None,
}


def _insert_statement(conn: sqlite3.Connection, *, subject_type: str | None = None,
                      **overrides) -> None:
    """插一条账单。`subject_type=None` 时不写该列（v2 的库里还没有它）。"""
    data = dict(_STATEMENT_DEFAULTS)
    data.update(overrides)
    if subject_type is not None:
        data["subjectType"] = subject_type
    columns = ", ".join(f"`{name}`" for name in data)
    marks = ", ".join("?" for _ in data)
    conn.execute(
        f"INSERT INTO credit_card_statements ({columns}) VALUES ({marks})",
        tuple(data.values()),
    )


def _insert_bank(conn: sqlite3.Connection, code: str, mode: str) -> None:
    conn.execute(
        "INSERT INTO banks (code, displayName, horizontalLogoSvg, smallLogoSvg, "
        "brandColor, createdAt, updatedAt, creditAccountMode) "
        "VALUES (?, ?, '', '', '#666666', ?, ?, ?)",
        (code, code, NOW, NOW, mode),
    )


def _insert_account(conn: sqlite3.Connection, account_id: int, code: str, name: str) -> None:
    conn.execute(
        "INSERT INTO financial_accounts (id, institutionCode, institutionName, name, "
        "accountType, baseCurrency, status, createdAt, updatedAt) "
        "VALUES (?, ?, ?, ?, 'CREDIT', 'CNY', 'ACTIVE', ?, ?)",
        (account_id, code, name, name, NOW, NOW),
    )


def _insert_card(conn: sqlite3.Connection, card_id: int, account_id: int) -> None:
    conn.execute(
        "INSERT INTO cards (id, institutionCode, institution, cardType, baseCurrency, "
        "annualFeeCycleStartMonth, annualFeeWaiverOperator, lifecycleStatus, sortOrder, "
        "createdAt, updatedAt, accountId) "
        "VALUES (?, 'CMB', '招商银行', 'CREDIT', 'CNY', 1, 'AND', 'ACTIVE', 0, ?, ?, ?)",
        (card_id, NOW, NOW, account_id),
    )


def _open(tmp_path, name: str) -> sqlite3.Connection:
    conn = sqlite3.connect(str(tmp_path / name), isolation_level=None)
    conn.row_factory = sqlite3.Row
    return conn


# ------------------------------------------------------------------ 新库契约

def test_v3_defaults_to_card_and_allows_null_card_id(tmp_path):
    """`subjectType` 默认 `'CARD'`；`cardId` 可 NULL（账户级账单没有出账卡）。"""
    conn = _open(tmp_path, "v3.db")
    try:
        dbmod.create_schema(conn)
        assert dbmod.read_user_version(str(tmp_path / "v3.db")) == TARGET_VERSION

        _insert_statement(conn, accountId=1)          # 不写 subjectType，走默认值
        row = conn.execute(
            "SELECT cardId, subjectType FROM credit_card_statements").fetchone()
        assert row["cardId"] is None, "v3 的 cardId 必须可空"
        assert row["subjectType"] == "CARD"

        # 账户级账单：cardId 为空也能记账。
        _insert_statement(conn, subject_type="ACCOUNT", cardId=None, accountId=1,
                          billingMonth="2026-08")
        rows = conn.execute(
            "SELECT cardId, subjectType FROM credit_card_statements ORDER BY id").fetchall()
        assert [(r["cardId"], r["subjectType"]) for r in rows] == [
            (None, "CARD"), (None, "ACCOUNT")]

        # 模型层必须吃得下 NULL cardId，并且主体判定只看 subjectType。
        model = CreditCardStatement.from_row(
            conn.execute(
                "SELECT * FROM credit_card_statements WHERE subjectType = 'ACCOUNT'"
            ).fetchone())
        assert model.cardId is None
        assert model.is_account_level is True
    finally:
        conn.close()


# ------------------------------------------------------- v2 → v3 旧数据回填

def test_v2_to_v3_backfills_subject_type_without_touching_money(tmp_path):
    path = str(tmp_path / "v2.db")
    conn = _open(tmp_path, "v2.db")
    try:
        for stmt in dbmod.schema_statements(2):
            conn.execute(stmt)
        conn.execute("PRAGMA user_version = 2")
        dbmod.apply_room_identity_hash(conn, 2)

        _insert_bank(conn, "CMB", "UNIFIED")      # 一张卡就算统一账户
        _insert_bank(conn, "ICBC", "PER_CARD")
        _insert_account(conn, 1, "CMB", "招商银行个人消费账户")
        _insert_account(conn, 2, "ICBC", "工商银行信用卡账户")
        _insert_card(conn, 10, 1)
        _insert_card(conn, 11, 2)
        # 统一账户的账单：迁移后应标 ACCOUNT。
        _insert_statement(
            conn, cardId=10, accountId=1, billingMonth="2026-09",
            amountMinor=987654, paidAmountMinor=12345,
            debtAdjustedAmountMinor=1000, minimumPaymentMinor=5000,
            cardNameSnapshot="经典白金卡", institutionSnapshot="招商银行",
            cardTailSnapshot="8888", status="PARTIAL", dueDate=NOW + 86400000,
            notes="统一账户账单")
        # 按卡管理的账单：迁移后仍是 CARD。
        _insert_statement(
            conn, cardId=11, accountId=2, billingMonth="2026-08",
            amountMinor=5000, cardNameSnapshot="奋斗卡",
            institutionSnapshot="中国工商银行", cardTailSnapshot="1234")

        before = {
            row["id"]: dict(row)
            for row in conn.execute("SELECT * FROM credit_card_statements ORDER BY id")
        }
        steps = dbmod.migrate_to_target(conn, 2)
        assert len(steps) == 1, f"v2 → v3 只该有一步：{steps}"

        assert conn.execute("PRAGMA user_version").fetchone()[0] == TARGET_VERSION
        assert conn.execute(
            "SELECT identity_hash FROM room_master_table WHERE id = 42"
        ).fetchone()[0] == IDENTITY_HASHES[TARGET_VERSION]

        after = {
            row["id"]: dict(row)
            for row in conn.execute("SELECT * FROM credit_card_statements ORDER BY id")
        }
        assert set(after) == set(before)
        for statement_id, old in before.items():
            new = after[statement_id]
            # 旧列必须逐列原样保留：金额、已还、最低还款、快照、状态、时间戳……
            for column, value in old.items():
                assert new[column] == value, f"账单#{statement_id} 的 {column} 变了"

        assert after[1]["subjectType"] == "ACCOUNT", "统一账户的行必须回填成 ACCOUNT"
        assert after[2]["subjectType"] == "CARD", "按卡管理的行必须保持 CARD"

        model = CreditCardStatement.from_row(
            conn.execute(
                "SELECT * FROM credit_card_statements WHERE id = 1").fetchone())
        assert model.is_account_level is True
    finally:
        conn.close()


# ------------------------------------------------- 账户级账单不跟某张卡搬家

def test_account_level_statements_are_not_moved_or_reported(tmp_path):
    conn = _open(tmp_path, "v3.db")
    try:
        dbmod.create_schema(conn)
        _insert_bank(conn, "CMB", "UNIFIED")
        _insert_bank(conn, "ICBC", "PER_CARD")
        _insert_account(conn, 1, "CMB", "招商银行个人消费账户")   # 统一账户
        _insert_account(conn, 2, "ICBC", "另一张卡的账户")
        _insert_card(conn, 10, 1)
        _insert_card(conn, 11, 2)

        # ACCOUNT 行：cardId 只是出账卡留痕，指向别的账户的卡也不算归属漂移。
        _insert_statement(conn, subject_type="ACCOUNT", cardId=11, accountId=1,
                          billingMonth="2026-09")
        _insert_statement(conn, subject_type="ACCOUNT", cardId=10, accountId=2,
                          billingMonth="2026-08")
        # CARD 行作为对照：同样的形状必须被报出来（证明过滤没有把整张表关掉）。
        _insert_statement(conn, subject_type="CARD", cardId=11, accountId=1,
                          billingMonth="2026-07")
        _insert_statement(conn, subject_type="CARD", cardId=10, accountId=2,
                          billingMonth="2026-06")

        conflicts = dbtool.statement_owner_conflicts(conn)
        assert {row["id"] for row in conflicts} == {3, 4}, \
            "ACCOUNT 行不该被当成账单归属漂移"
        assert all(conn.execute(
            "SELECT subjectType FROM credit_card_statements WHERE id = ?",
            (row["id"],)).fetchone()[0] == "CARD" for row in conflicts)

        repoint = dbtool.repoint_statements_to_unified_account(conn)
        assert {row["id"] for row in repoint} == {4}, \
            "只有 CARD 行会跟着成员卡搬去统一账户"

        # 两个函数都只读，改没改要另外确认：ACCOUNT 行的 accountId 一动不动。
        for statement_id in (1, 2):
            row = conn.execute(
                "SELECT cardId, accountId, subjectType FROM credit_card_statements "
                "WHERE id = ?", (statement_id,)).fetchone()
            assert row["subjectType"] == "ACCOUNT"
            assert row["accountId"] == (1 if statement_id == 1 else 2)
            assert row["cardId"] == (11 if statement_id == 1 else 10)
    finally:
        conn.close()
