"""SQLite 连接与版本守卫。

CardWallet 的契约在最新的 `sql/schema_v{N}.sql`：既是建库脚本也是唯一的结构真相
（Android 由同一份契约生成自己的 Room 库，`tools/check_schema_parity.py` 核对）。

两条硬约束：

1. **跨代一律拒绝**。更早版本的库（v6~v30）一个字节都不读：那些表已经不存在，
   读出来的数字会是假的。v1/v2（CardWallet 旧版）则走 [`migrate_to_target`]——
   同代内的迁移链（删汇率缓存、账单主体显式化）。
2. **取回备份前先留副本**。恢复是有风险的一次性替换，见
   [`make_safety_backup`]——其中的 WAL checkpoint 是必须的，少了它备份会丢失
   还没落盘的最新改动，而那份备份恰恰是用户唯一能退回去的东西。
"""
from __future__ import annotations

import os
import shutil
import sqlite3
import time

from .migrations import (
    IDENTITY_HASHES,
    LEGACY_MAX_VERSION,
    MIGRATABLE_VERSIONS,
    MIN_VERSION,
    STEPS,
    TARGET_VERSION,
)

# CardWallet 的库文件**换名**：与 Android 的 `DATABASE_NAME` 一致。
# 换了名，本端就绝不会打开更早实现留下的那个 `card_wallet.db`
# （结构完全不同，读出来的数字会是假的），也不会在它上面跑任何迁移。
# 旧库原样留在用户那里，想继续用就去手机端导出新备份。
APP_DATABASE_NAME = "card_wallet2.db"
LEGACY_DATABASE_NAME = "card_wallet.db"
SQL_DIR = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "sql")


class DatabaseError(RuntimeError):
    pass


class UnsupportedDatabaseVersion(DatabaseError):
    """`user_version` 不是本端支持的版本：拒绝打开。"""


# ------------------------------------------------------------------ schema

def schema_statements(version: int = TARGET_VERSION) -> list[str]:
    """读取 `schema_v{version}.sql` 里的可执行语句（去掉注释与 PRAGMA 行）。

    **必须先逐行剥注释、再按 `;` 切语句**，顺序不能反：注释里出现分号时
    （「迁移：DROP TABLE a; DROP TABLE b」这种给人看的说明），先切会把注释的
    后半段当成一条真正的语句，建库于是报 `no such table`——那条语句压根不该执行。

    [version] 默认当前版本；测试与夹具工具用它读历史版本的契约（造一个 v1 库
    来跑迁移链）。
    """
    path = os.path.join(SQL_DIR, f"schema_v{version}.sql")
    with open(path, encoding="utf-8") as fh:
        raw = fh.read()
    code = "\n".join(
        line for line in raw.splitlines() if not line.strip().startswith("--")
    )
    stmts: list[str] = []
    for block in code.split(";"):
        stmt = block.strip()
        if not stmt or stmt.upper().startswith("PRAGMA"):
            continue
        stmts.append(stmt)
    return stmts


def create_schema(conn: sqlite3.Connection) -> None:
    for stmt in schema_statements():
        conn.execute(stmt)
    conn.execute(f"PRAGMA user_version = {TARGET_VERSION}")
    apply_room_identity_hash(conn, TARGET_VERSION)


def apply_room_identity_hash(conn: sqlite3.Connection, version: int) -> None:
    """把 `room_master_table.identity_hash` 写成 [version] 的值——Room 的
    `setupQueries` 在 Android 侧做的正是这件事（建库后、以及每次迁移成功后各一次）。

    PC 端不做这一步的后果不是「少一张表」：导入闸门（Android `validateAndReplace`）
    先校验 `user_version`、再校验身份哈希，哈希还是旧版本的值时，
    **结构完全正确的库也会被拒**。值只有一个来源：KSP 导出的 schema JSON，
    见 [IDENTITY_HASHES]。
    """
    conn.execute(
        "CREATE TABLE IF NOT EXISTS room_master_table "
        "(id INTEGER PRIMARY KEY,identity_hash TEXT)"
    )
    conn.execute(
        "INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, ?)",
        (IDENTITY_HASHES[version],),
    )


def migrate_to_target(conn: sqlite3.Connection, from_version: int) -> list[str]:
    """把 [from_version] 的库升级到 [TARGET_VERSION]，返回每一步的说明。

    只接受**同代内**的升级（v1 → v2 删汇率缓存、v2 → v3 账单主体显式化）。
    更早版本的 v6~v30 在这里同样拒绝——那不是运行时的迁移链能处理的事，
    迁移链。每一步都在同一个事务里，中途失败整体回滚，不会留下「表删了一半、
    版本号没动」的库。

    迁移成功后**必须**把身份哈希更新成目标版本的值（[apply_room_identity_hash]）：
    Room 在 Android 侧会自动做，PC 侧手写迁移不做就会顶着旧哈希交付。
    """
    if from_version == TARGET_VERSION:
        return []
    if from_version not in MIGRATABLE_VERSIONS:
        raise UnsupportedDatabaseVersion(
            f"数据库版本 {from_version} 不在可迁移范围（{MIGRATABLE_VERSIONS}）内；"
            f"更早版本（v6~v{LEGACY_MAX_VERSION}）的库结构已经完全不同，本端不读取。"
        )
    applied: list[str] = []
    # 迁移里有整表重建（DROP TABLE + 改名）。PC 端连接开着 `PRAGMA foreign_keys = ON`
    # （见 [connect]），外键一旦生效，`DROP TABLE financial_accounts` 会按
    # `ON DELETE CASCADE` 把 `account_positions` 的行一起删掉、按 `ON DELETE SET NULL`
    # 把 `cards.accountId` 清空——账目静默消失。SQLite 不允许在事务里改这个开关，
    # 所以必须在 BEGIN 之前关掉、COMMIT 之后再打开。
    conn.execute("PRAGMA foreign_keys = OFF")
    try:
        conn.execute("BEGIN IMMEDIATE")
        try:
            for step in STEPS:
                if step["from"] < from_version:
                    continue
                for stmt in step["sql"]:
                    conn.execute(stmt)
                conn.execute(f"PRAGMA user_version = {step['to']}")
                applied.append(str(step["description"]))
            apply_room_identity_hash(conn, TARGET_VERSION)
            conn.execute("COMMIT")
        except Exception:
            conn.execute("ROLLBACK")
            raise
        violations = conn.execute("PRAGMA foreign_key_check").fetchall()
        if violations:
            raise DatabaseError(
                f"迁移后外键校验失败（{len(violations)} 处）：{violations[:5]}"
            )
    finally:
        conn.execute("PRAGMA foreign_keys = ON")
    return applied


# --------------------------------------------------------------- utilities

def read_user_version(path: str) -> int:
    """只读地读版本号，绝不修改文件。"""
    conn = sqlite3.connect(f"file:{path}?mode=ro", uri=True)
    try:
        return int(conn.execute("PRAGMA user_version").fetchone()[0])
    finally:
        conn.close()


def is_sqlite_file(path: str) -> bool:
    """比对 SQLite 文件头魔数（与 Android `SqliteFileHeader.kt` 同源）。"""
    try:
        with open(path, "rb") as fh:
            return fh.read(16) == b"SQLite format 3\x00"
    except OSError:
        return False


def _timestamp_slug() -> str:
    return time.strftime("%Y%m%d-%H%M%S")


def make_safety_backup(path: str, backup_dir: str, tag: str = "pre-restore") -> str | None:
    """替换数据库前的安全副本。文件不存在时返回 None。

    **必须先把 WAL 落盘再复制。** 库跑在 WAL 模式下，上一个会话「已经提交但还没
    checkpoint」的事务只存在于 `-wal` 文件里；只 `copy2` 主库文件会得到一份**少了
    最新改动**的副本。而这份副本恰恰是用户替换出问题时唯一能退回去的东西——
    少了数据的备份比没有备份更危险，因为它看起来是好的。

    先 `wal_checkpoint(TRUNCATE)`，主库文件自身就是完整状态，再复制。
    """
    if not os.path.exists(path):
        return None
    os.makedirs(backup_dir, exist_ok=True)
    try:
        checkpoint(path)
    except Exception:  # noqa: BLE001 - 库损坏时仍要尽量留一份副本
        pass
    dest = os.path.join(backup_dir, f"{tag}-{_timestamp_slug()}.db")
    shutil.copy2(path, dest)
    return dest


def connect(path: str, *, read_only: bool = False) -> sqlite3.Connection:
    if read_only:
        conn = sqlite3.connect(f"file:{path}?mode=ro", uri=True, isolation_level=None)
    else:
        os.makedirs(os.path.dirname(os.path.abspath(path)) or ".", exist_ok=True)
        conn = sqlite3.connect(path, isolation_level=None)
    conn.row_factory = sqlite3.Row
    conn.execute("PRAGMA foreign_keys = ON")
    # `journal_mode` 要**改文件头**，不是连接级设置：只读打开别人给的库时执行它
    # 会直接抛 `attempt to write a readonly database`，而读写打开则会把一个
    # DELETE 模式的库切成 WAL 并长出 `-wal`/`-shm` —— 那份库若已发布过 sha256，
    # 哈希当场失效，而且它不再是「不依赖旁文件」的独立库（2026-10-14 实测踩到）。
    # PC 端对用户的库**只读**，所以只读打开时一步都不许写。
    if not read_only:
        conn.execute("PRAGMA journal_mode = WAL")
    conn.execute("PRAGMA busy_timeout = 5000")
    return conn


def check_version(path: str) -> int:
    """开库前的版本守卫：**跨代与未来版本一律拒绝**，只有 v1 交给迁移。

    * v1 / v2（CardWallet 旧版）：同代旧版，交给 [migrate_to_target] 跑完整条
      迁移链即可，账目一个字节都不碰；
    * 更早版本留下的库（2..30）：数字上比 1 大，但它是老库——
      那些表已经不存在，读出来的数字会是假的。正确动作是「换一份新备份」；
    * 未来版本（> `LEGACY_MAX_VERSION` 或 > TARGET）：照今天的契约读不全，
      降级打开会写坏数据。正确动作是「升级 PC 端」。
    """
    version = read_user_version(path)
    if version == TARGET_VERSION:
        return version
    if version in MIGRATABLE_VERSIONS:
        # 同代旧版：允许，由调用方迁移（open_database / 转换工具）。
        return version
    if 1 < version <= LEGACY_MAX_VERSION:
        raise UnsupportedDatabaseVersion(
            f"这是更早版本留下的旧数据库（user_version={version}），"
            f"本端只支持 CardWallet（user_version={TARGET_VERSION}）："
            f"表结构已经完全不同，读出来的数字会是假的。"
            f"请在手机端导出新备份后再打开，已拒绝打开以免误导。"
        )
    raise UnsupportedDatabaseVersion(
        f"数据库版本 {version} 高于本端支持的 {TARGET_VERSION}；"
        f"请升级 PC 端，或改用手机端打开。已拒绝打开以免降级损坏数据。"
    )


# ------------------------------------------------------------------- open

def open_database(path: str, *, backup_dir: str | None = None,
                  allow_create: bool = True,
                  read_only: bool = False) -> tuple[sqlite3.Connection, dict]:
    """打开（必要时新建 / 迁移）数据库，返回连接与本次动作的说明。

    `info` 结构::

        {"action": "created" | "opened" | "migrated" | "opened-readonly",
         "from": int|None, "to": int, "migrated": [步骤说明]}

    [read_only] 用于**查看别人的库**（「设置 → 打开本地数据库文件」、`--db`）：
    一个字节都不准写。除了不碰 `journal_mode`（见 [connect]），也**不自动迁移**——
    迁移是写操作，而用户选的那份文件可能是他唯一的备份。v1 的库因此会被拒绝
    并给出可操作的提示，而不是在用户不知情时被改写。

    `backup_dir` 只为兼容既有调用方保留：同代迁移只删可重建的缓存表，
    开库前不需要额外副本。替换整库（恢复备份）的安全副本由
    `sync/manager.py` 调 [`make_safety_backup`] 自己负责。
    """
    info: dict = {"action": "opened", "from": None, "to": TARGET_VERSION, "migrated": []}

    if read_only:
        if not os.path.exists(path) or os.path.getsize(path) == 0:
            raise DatabaseError(f"数据库不存在：{path}")
        if not is_sqlite_file(path):
            raise DatabaseError(f"不是合法的 SQLite 文件（文件头不匹配）：{path}")
        version = read_user_version(path)
        if version != TARGET_VERSION:
            raise UnsupportedDatabaseVersion(
                f"这份库是版本 {version}，本端只读查看只接受 v{TARGET_VERSION}。"
                + (f"它是同代旧版，请先用 tools/prepare_import_db.py 转换（源库只读、"
                   f"产物写到别处），再打开产物。"
                   if version in MIGRATABLE_VERSIONS else
                   "它不是本端的库，请在手机端导出新备份后再打开。")
                + "已拒绝打开，以免在只读查看时改动你的文件。"
            )
        info["from"] = version
        info["action"] = "opened-readonly"
        return connect(path, read_only=True), info

    if not os.path.exists(path) or os.path.getsize(path) == 0:
        if not allow_create:
            raise DatabaseError(f"数据库不存在：{path}")
        conn = connect(path)
        create_schema(conn)
        info["action"] = "created"
        return conn, info

    if not is_sqlite_file(path):
        raise DatabaseError(f"不是合法的 SQLite 文件（文件头不匹配）：{path}")

    version = check_version(path)
    info["from"] = version
    if version == TARGET_VERSION:
        return connect(path), info

    # v1/v2 → v3：同代升级，先删汇率缓存、再把账单主体显式化。先完整复制再迁移——
    # 迁移中途失败时把原文件放回去，用户手上永远有一份没动过的库。
    guard = path + f".v{version}.before-migrate"
    shutil.copy2(path, guard)
    conn = connect(path)
    try:
        steps = migrate_to_target(conn, version)
    except Exception:
        conn.close()
        for suffix in ("-wal", "-shm"):
            stale = path + suffix
            if os.path.exists(stale):
                os.remove(stale)
        shutil.move(guard, path)
        raise
    conn.close()
    os.remove(guard)
    info["action"] = "migrated"
    info["migrated"] = steps
    return connect(path), info


def checkpoint(path: str) -> None:
    """上传/复制前把 WAL 落盘，保证快照文件自洽。"""
    conn = sqlite3.connect(path, isolation_level=None)
    try:
        conn.execute("PRAGMA wal_checkpoint(TRUNCATE)")
    finally:
        conn.close()
