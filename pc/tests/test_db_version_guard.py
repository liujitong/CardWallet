"""开库守卫：同代可迁移，跨代一律拒绝。

这两条是新契约最容易被人误改的地方：

1. 看见旧库就顺手加一条迁移 —— 那些表已经不存在，迁移只会得到一个
   「能打开、数字不对」的库；
2. 把版本检查写成「只拦更高的版本」—— 那等于允许用 v1 的读法去读 v30 的库
   （v30 是**旧**库，数字上比 1 大而已）。
"""
from __future__ import annotations

import sqlite3

import pytest

from cardwallet_pc.data import db as dbmod
from cardwallet_pc.data.migrations import (
    LEGACY_MAX_VERSION,
    MIGRATABLE_VERSIONS,
    MIN_VERSION,
    TARGET_VERSION,
)


@pytest.mark.parametrize("version", [6, 20, 29, 30])
def test_更早版本的旧库一律拒绝(tmp_path, version):
    path = str(tmp_path / "old.db")
    conn = sqlite3.connect(path)
    conn.execute("CREATE TABLE t (id INTEGER)")
    conn.execute(f"PRAGMA user_version = {version}")
    conn.close()

    with pytest.raises(dbmod.UnsupportedDatabaseVersion) as exc:
        dbmod.open_database(path)
    # 旧库的版本号虽然比 1 大，但它是**老**库：文案必须说清「换一份新备份」，
    # 而不是让用户去升级 PC 端。
    message = str(exc.value)
    assert "旧数据库" in message
    assert "新备份" in message
    assert "升级" not in message


def test_空版本号的库一律拒绝(tmp_path):
    """`user_version = 0` 不是任何一个合法版本的库，别当成 v1 放进去迁移。"""
    path = str(tmp_path / "zero.db")
    conn = sqlite3.connect(path)
    conn.execute("CREATE TABLE t (id INTEGER)")
    conn.execute("PRAGMA user_version = 0")
    conn.close()

    with pytest.raises(dbmod.UnsupportedDatabaseVersion):
        dbmod.open_database(path)


def test_v1_库允许打开并自动迁移到目标版本(tmp_path):
    """同代旧版（CardWallet 1.2）放行，打开即跑完整条迁移链。"""
    from cardwallet_pc.data.migrations import STEPS

    # 可迁移的源版本由 STEPS 推导：同代内每一版的起点都在里面，且链条首尾相连。
    assert MIGRATABLE_VERSIONS == tuple(range(MIN_VERSION, TARGET_VERSION)), \
        "可迁移的源版本只能由 STEPS 推导出来"
    assert STEPS[0]["from"] == MIN_VERSION and STEPS[-1]["to"] == TARGET_VERSION
    for previous, step in zip(STEPS, STEPS[1:]):
        assert step["from"] == previous["to"], "迁移链必须首尾相接"

    path = str(tmp_path / "v1.db")
    conn = sqlite3.connect(path, isolation_level=None)
    # 按真实 v1 契约建库：v2→v3 的账单回填要读 cards / banks，缺表就迁移不了。
    for stmt in dbmod.schema_statements(1):
        conn.execute(stmt)
    conn.execute(
        "INSERT INTO fx_rates (base, quote, date, rate, source, fetchedAt) "
        "VALUES ('USD','CNY','2026-01-01',7.1,'TEST',1)")
    conn.execute(
        "INSERT INTO fx_pair_states (base, quote, coveredUntil, lastAttemptAt, "
        "lastSuccessAt, updatedAt) VALUES ('USD','CNY','2026-12-31',1,1,1)")
    conn.execute("PRAGMA user_version = 1")
    conn.close()

    opened, info = dbmod.open_database(path)
    try:
        assert info["action"] == "migrated"
        assert info["from"] == MIN_VERSION and info["to"] == TARGET_VERSION
        tables = {row[0] for row in opened.execute(
            "SELECT name FROM sqlite_master WHERE type='table'")}
        assert "cards" in tables, "迁移只删汇率缓存，不能碰业务表"
        assert "fx_rates" not in tables
        assert "fx_pair_states" not in tables
    finally:
        opened.close()


def test_newer_databases_are_rejected(tmp_path):
    path = str(tmp_path / "future.db")
    conn = sqlite3.connect(path)
    conn.execute("CREATE TABLE t (id INTEGER)")
    conn.execute(f"PRAGMA user_version = {LEGACY_MAX_VERSION + 1}")
    conn.close()

    with pytest.raises(dbmod.UnsupportedDatabaseVersion) as exc:
        dbmod.open_database(path)
    assert "请升级 PC 端" in str(exc.value)


def test_not_a_sqlite_file_is_rejected(tmp_path):
    path = str(tmp_path / "garbage.db")
    with open(path, "wb") as fh:
        fh.write(b"not a database at all")
    with pytest.raises(dbmod.DatabaseError):
        dbmod.open_database(path)


def test_created_database_matches_the_schema_contract(tmp_path):
    """建出来的库必须落在 `TARGET_VERSION`，表集合就是 schema_vN.sql 里那套。"""
    path = str(tmp_path / "card_wallet.db")
    conn, info = dbmod.open_database(path)
    try:
        assert info["action"] == "created"
        assert info["from"] is None and info["to"] == TARGET_VERSION
        assert info["migrated"] == []
        assert dbmod.read_user_version(path) == TARGET_VERSION
        tables = {row[0] for row in conn.execute(
            "SELECT name FROM sqlite_master WHERE type='table' "
            "AND name NOT LIKE 'sqlite_%'")}
        # 新契约里**没有**这些历史表（它们在旧结构里才有）
        for gone in ("asset_accounts", "credit_account_balances",
                     "shared_asset_links", "credit_card_account_members",
                     "change_log", "sync_cursor", "migration_conflicts",
                     # 1.3 起汇率不落库：缓存表整体删除
                     "fx_rates", "fx_pair_states"):
            assert gone not in tables, f"{gone} 不该还在"
        for present in ("cards", "card_faces", "financial_accounts",
                        "account_positions", "loans", "investments",
                        "credit_card_statements", "statement_payments"):
            assert present in tables, f"{present} 缺失"
        # 金额列是最小货币单位的整数，不是 REAL / TEXT
        columns = {row[1]: (row[2] or "").upper()
                   for row in conn.execute("PRAGMA table_info(account_positions)")}
        assert columns["amountMinor"] == "INTEGER"
        assert "amount" not in columns
    finally:
        conn.close()


def test_reopening_the_same_file_reports_opened(tmp_path):
    path = str(tmp_path / "card_wallet.db")
    first, created_info = dbmod.open_database(path)
    first.close()
    second, info = dbmod.open_database(path)
    try:
        assert created_info["action"] == "created"
        assert info["action"] == "opened" and info["from"] == TARGET_VERSION
    finally:
        second.close()


# --------------------------------------------------------------------------
# 只读查看：用户挑的那份文件一个字节都不许动
# --------------------------------------------------------------------------

def _journal_mode(path: str) -> str:
    conn = sqlite3.connect(f"file:{path}?mode=ro", uri=True)
    try:
        return conn.execute("PRAGMA journal_mode").fetchone()[0]
    finally:
        conn.close()


def test_read_only_open_does_not_touch_the_file(tmp_path):
    """只读打开不许改 `journal_mode`——它会**写文件头**。

    实测后果（2026-10-14）：用发布版 exe 去「验收」交付库，那一步把 DELETE 模式的
    库切成 WAL 并长出 `-wal`/`-shm`，已发布的 sha256 当场失效，库也不再是
    「不依赖旁文件」的独立库。PC 端对用户的库是只读的，打开看一眼不该有副作用。
    """
    path = str(tmp_path / "delivered.db")
    conn, _info = dbmod.open_database(path)
    conn.execute("PRAGMA journal_mode = DELETE")
    conn.close()
    assert _journal_mode(path) == "delete"

    before = open(path, "rb").read()
    ro, info = dbmod.open_database(path, read_only=True)
    try:
        assert info["action"] == "opened-readonly"
        assert ro.execute("SELECT COUNT(*) FROM sqlite_master").fetchone()[0] > 0
    finally:
        ro.close()

    assert open(path, "rb").read() == before, "只读打开把文件改写了"
    assert _journal_mode(path) == "delete", "只读打开把 journal_mode 换掉了"
    assert not (tmp_path / "delivered.db-wal").exists()


def test_read_only_open_refuses_old_version_instead_of_migrating(tmp_path):
    """v1 的库只读打开时**拒绝**，不为「方便」就地迁移。

    迁移是写操作；用户从文件选择器里挑的那份文件常常是他唯一的备份。
    """
    path = str(tmp_path / "v1.db")
    conn = sqlite3.connect(path, isolation_level=None)
    for stmt in dbmod.schema_statements(1):
        conn.execute(stmt)
    conn.execute("PRAGMA user_version = 1")
    conn.close()
    before = open(path, "rb").read()

    with pytest.raises(dbmod.UnsupportedDatabaseVersion) as exc:
        dbmod.open_database(path, read_only=True)
    message = str(exc.value)
    assert "prepare_import_db" in message, "要给出可操作的下一步，不能只是拒绝"
    assert open(path, "rb").read() == before, "拒绝的同时也不许动文件"
