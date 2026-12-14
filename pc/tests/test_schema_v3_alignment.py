"""v2 → v3 迁移必须把库对齐到 **Room 期望的结构**，而不只是把版本号改掉。

背景（1.4 的真实线上事故）：v2 的库有一部分表是 PC 端手写 DDL 建的，列默认值与
Room 期望不同——`cards.baseCurrency` 在库里写着 `DEFAULT 'CNY'`、十张表的
`deletedAt` 少了 `DEFAULT NULL`。Room 打开库之后会逐表比对 `TableInfo`，**只要有一张表
不符就整库迁移失败**，用户看到「无法完成数据升级」，而那时旧库还在，App 直接打不开。

所以这里的判据不是「版本号变成了 3」，而是：

1. 迁移出来的结构与本端用 `schema_v3.sql` 新建的库**逐表逐列逐索引完全相同**；
2. 业务数据一条不少，且 `cards.accountId` 这类外键列**没有被重建过程清空**
   （PC 连接开着 `PRAGMA foreign_keys = ON`，重建时的 `DROP TABLE` 会按
   `ON DELETE SET NULL` / `CASCADE` 静默改数据）；
3. 账单主体的回填按统一账户判据走：统一账户的行变 `ACCOUNT`，其余仍是 `CARD`。
"""
from __future__ import annotations

import sqlite3

from cardwallet_pc.data import db as dbmod
from cardwallet_pc.data.migrations import IDENTITY_HASHES, TARGET_VERSION

NOW = 1_760_000_000_000


def _structure(conn: sqlite3.Connection) -> dict[str, dict]:
    """库的可比对结构：每张表的列定义与索引（顺序无关）。"""
    tables = {
        r[0]
        for r in conn.execute(
            "SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%' "
            "AND name <> 'room_master_table'"
        )
    }
    out: dict[str, dict] = {}
    for table in sorted(tables):
        columns = sorted(
            (r[1], (r[2] or "").upper(), bool(r[3]), (r[4] or "").strip(), r[5])
            for r in conn.execute(f"PRAGMA table_info(`{table}`)")
        )
        indices = {}
        for row in conn.execute(f"PRAGMA index_list(`{table}`)"):
            name, unique, origin = row[1], bool(row[2]), row[3]
            if origin != "c":      # 只比显式建的索引，主键/唯一约束不算
                continue
            indices[name] = (
                unique,
                tuple(r[2] for r in conn.execute(f"PRAGMA index_info(`{name}`)")),
            )
        out[table] = {"columns": columns, "indices": indices}
    return out


def _build_v2_database(path: str) -> sqlite3.Connection:
    """按 v2 的建表脚本造一个库——这正是 1.3 交付给用户的库的样子。"""
    conn = sqlite3.connect(path, isolation_level=None)
    for stmt in dbmod.schema_statements(2):
        conn.execute(stmt)
    conn.execute("PRAGMA user_version = 2")
    dbmod.apply_room_identity_hash(conn, 2)
    return conn


def _seed(conn: sqlite3.Connection) -> None:
    """一笔完整的账：账户 + 两张卡 + 头寸 + 一条账单。"""
    conn.execute(
        "INSERT INTO banks (code, displayName, horizontalLogoSvg, smallLogoSvg, brandColor, "
        "createdAt, updatedAt, creditAccountMode) VALUES ('CMB', '招商银行', '', '', '#C7000B', ?, ?, 'UNIFIED')",
        (NOW, NOW),
    )
    conn.execute(
        "INSERT INTO financial_accounts (id, institutionCode, institutionName, name, accountType, "
        "baseCurrency, status, createdAt, updatedAt) "
        "VALUES (1, 'CMB', '招商银行', '招商银行个人消费账户', 'CREDIT', 'CNY', 'ACTIVE', ?, ?)",
        (NOW, NOW),
    )
    for card_id, tail in ((11, '1111'), (12, '9506')):
        conn.execute(
            "INSERT INTO cards (id, institutionCode, institution, cardType, baseCurrency, "
            "sortOrder, createdAt, updatedAt, accountId) VALUES (?, 'CMB', '招商银行', 'CREDIT', "
            "'CNY', 0, ?, ?, 1)",
            (card_id, NOW, NOW),
        )
        conn.execute(
            "INSERT INTO card_faces (id, cardId, cardNumber, cardName, cardOrganization, "
            "cardFaceType, isSupplementary, sortOrder, createdAt, updatedAt) "
            "VALUES (?, ?, ?, '经典白金卡', 'UP', 'STANDARD', 0, 0, ?, ?)",
            (card_id, card_id, tail, NOW, NOW),
        )
    conn.execute(
        "INSERT INTO account_positions (accountId, positionType, currency, amountMinor, "
        "confirmed, label, updatedAt) VALUES (1, 'DEBT', 'CNY', 123456, 1, '', ?)",
        (NOW,),
    )
    conn.execute(
        "INSERT INTO credit_card_statements (id, cardId, accountId, cardNameSnapshot, "
        "institutionSnapshot, cardTailSnapshot, billingMonth, statementDate, currency, "
        "amountMinor, notes, status, dueDate, debtAdjustmentStatus, debtAdjustedAmountMinor, "
        "paidAmountMinor, createdAt, updatedAt) "
        "VALUES (31, 11, 1, '经典白金卡', '招商银行', '1111', '2026-09', ?, 'CNY', 654321, '', "
        "'UNPAID', 0, 'NONE', 0, 0, ?, ?)",
        (NOW, NOW, NOW),
    )


def test_v2_database_becomes_structurally_identical_to_a_fresh_v3_database(tmp_path):
    """迁移后的结构必须与本端 `schema_v3.sql` 建出来的库完全相同（Room 才认）。"""
    merged_path = str(tmp_path / "from_v2.db")
    conn = _build_v2_database(merged_path)
    try:
        _seed(conn)
        dbmod.migrate_to_target(conn, 2)
    finally:
        conn.close()

    fresh_path = str(tmp_path / "fresh_v3.db")
    fresh = sqlite3.connect(fresh_path)
    try:
        dbmod.create_schema(fresh)
        expected = _structure(fresh)
    finally:
        fresh.close()

    conn = sqlite3.connect(merged_path)
    try:
        actual = _structure(conn)
    finally:
        conn.close()

    assert set(actual) == set(expected), (
        f"表集合不同：多出 {sorted(set(actual) - set(expected))}，"
        f"缺少 {sorted(set(expected) - set(actual))}"
    )
    for table in expected:
        assert actual[table]["columns"] == expected[table]["columns"], (
            f"{table} 的列定义与 Room 期望不一致（默认值 / 可空性）："
            f"{actual[table]['columns']} != {expected[table]['columns']}"
        )
        assert actual[table]["indices"] == expected[table]["indices"], (
            f"{table} 的索引不一致：{actual[table]['indices']} != {expected[table]['indices']}"
        )


def test_migration_keeps_money_and_foreign_key_columns(tmp_path):
    """重建 14 张表时不能顺手把外键列清空、也不能丢行。

    PC 连接开着 `PRAGMA foreign_keys = ON`，重建父表（financial_accounts）时若没有
    先关掉外键，`cards.accountId` 会被 `ON DELETE SET NULL` 清空、`account_positions`
    会被 `ON DELETE CASCADE` 删光——账目静默消失，而且没有任何报错。
    """
    path = str(tmp_path / "keep.db")
    conn = _build_v2_database(path)
    try:
        _seed(conn)
        dbmod.migrate_to_target(conn, 2)
    finally:
        conn.close()

    conn = sqlite3.connect(path)
    try:
        assert conn.execute("SELECT accountId FROM cards ORDER BY id").fetchall() == [(1,), (1,)], \
            "卡片归属被重建过程清空了（外键级联）"
        assert conn.execute("SELECT COUNT(*) FROM card_faces").fetchone()[0] == 2, \
            "卡面被级联删除了"
        assert conn.execute(
            "SELECT amountMinor FROM account_positions WHERE positionType = 'DEBT'"
        ).fetchone()[0] == 123456, "头寸金额变了"
        row = conn.execute(
            "SELECT accountId, cardId, subjectType, amountMinor FROM credit_card_statements"
        ).fetchone()
        assert row == (1, 11, "ACCOUNT", 654321), (
            f"账单主体没按统一账户判据回填，或金额被改：{row}"
        )
        assert conn.execute("PRAGMA user_version").fetchone()[0] == TARGET_VERSION
        assert conn.execute(
            "SELECT identity_hash FROM room_master_table WHERE id = 42"
        ).fetchone()[0] == IDENTITY_HASHES[TARGET_VERSION]
        assert conn.execute("PRAGMA foreign_key_check").fetchall() == []
    finally:
        conn.close()
