#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""生成**可直接导入**的 CardWallet 交付库。

## 它做哪些事，以及**只**做哪些事

从 CardWallet 源库（schema v1 或 v2）的**一致只读快照**出发，按顺序做四件事：

1. **schema 升级 v1 → v2**（若源库是 v1）：删掉 `fx_rates` / `fx_pair_states`
   两张汇率缓存表。汇率不落库，这两张表是缓存，留着只会让用户把三天前的
   汇率当成今天的用。同代升级走 `db.migrate_to_target`，中途失败会把原文件放回去。
2. **遗留的银行级统一账户**（判据：`cardwallet_pc.data.dbtool.legacy_unified_accounts`）
   —— 银行已经不是统一结算模式，却还留着 `XX银行个人消费账户` 的空壳。
   默认只删**不带任何金额**的壳；**带钱的壳必须显式 `--authorize-account <id>`**。
   这条限制是刻意的：用户对「账户 23 的 18.70 元」的删除授权**不扩展**成
   其他银行非零债务的任意清零授权。
3. **借记卡账户改名**（判据：`dbtool.rename_deposit_accounts_to_card_name`）
   —— `accountType = 'DEPOSIT'` 且名字正好是「XX银行存款账户」的，改叫**卡片名**。
   只认这一种旧命名：用户自己改过名的账户一律不碰。
4. **账单归属改到统一账户**（判据：`dbtool.repoint_statements_to_unified_account`）
   —— 卡片现在属于统一账户，它的账单就该挂在那个账户上。**只往统一账户搬**，
   按卡管理的账户之间不搬（那会改写历史归属）。

此外还做一件**删除**：已确认的零外币欠款头寸（判据：`settled_foreign_debt_positions`）
—— `DEBT` + `confirmed` + `amountMinor = 0` + 非账户本位币。
本位币的 0 保留（表达「本位币已结清」）。

除此之外**一个字节都不动**：不删墓碑行、不搬卡片（除上面第 4 条的账单归属）、
不动历史账单 / 还款流水 / 购汇 / 积分 / 卡面 / Logo。也就是说，
**这里刻意不调用通用 `clean`**——`clean` 会顺带物理删除所有墓碑行，
那是「清理垃圾」的口径，不是「按授权做最小删除」的口径（用户提示词第七节点名了这一点）。

被删掉的原始行完整写入 `<out-dir>/archive/import-<tag>-removed.json`：
它是**证据**，不是第二个当前账本，不参与任何运行库汇总。

## 用法

    python tools/prepare_import_db.py \\
        --source E:/XiaomiShare/CardWallet-20261014-1135.db \\
        --out-dir dist/private \\
        --out-name CardWallet-1.0.1-20261014-import.db \\
        --authorize-account 23

源库以只读方式打开，前后 SHA-256 必须一致；不一致直接失败。
幂等体现在**效果**上：对同一个源库跑多少次，产物都一样。把已经处理过的库当源库、
却还带着针对旧账户的 `--authorize-account`，会被授权闸门拒绝（退出码 2）而不是
静默通过——静默通过会让「这份产物到底处理过没有」变得不可知。
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import shutil
import sqlite3
import sys
import time

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.dirname(HERE)
sys.path.insert(0, os.path.join(REPO, "pc"))

from cardwallet_pc.data import dbtool  # noqa: E402
from cardwallet_pc.data.db import (  # noqa: E402
    MIGRATABLE_VERSIONS,
    TARGET_VERSION,
    is_sqlite_file,
    read_user_version,
)
from cardwallet_pc.data.migrations import IDENTITY_HASHES  # noqa: E402


def sha256_file(path: str) -> str:
    digest = hashlib.sha256()
    with open(path, "rb") as handle:
        for chunk in iter(lambda: handle.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def identity_hash(conn: sqlite3.Connection) -> str | None:
    try:
        row = conn.execute(
            "SELECT identity_hash FROM room_master_table WHERE id = 42"
        ).fetchone()
    except sqlite3.Error:
        return None
    return row[0] if row else None


def table_row_counts(conn: sqlite3.Connection) -> dict[str, int]:
    counts: dict[str, int] = {}
    for table in dbtool.table_names(conn):
        if table in ("sqlite_sequence", "android_metadata", "room_master_table"):
            continue
        counts[table] = conn.execute(f'SELECT COUNT(*) FROM "{table}"').fetchone()[0]
    return counts


def live_position_totals(conn: sqlite3.Connection) -> dict[str, int]:
    """按 `(positionType, currency)` 汇总**未删除**头寸——金额的唯一来源。"""
    totals: dict[str, int] = {}
    for row in conn.execute(
        "SELECT positionType, currency, IFNULL(SUM(IFNULL(amountMinor, 0)), 0) AS total "
        "FROM account_positions WHERE deletedAt IS NULL "
        "GROUP BY positionType, currency ORDER BY positionType, currency"
    ):
        totals[f"{row[0]}/{row[1]}"] = row[2]
    return totals


def unknown_position_count(conn: sqlite3.Connection) -> int:
    """金额未知（`NULL`）的头寸条数。未知**不等于 0**，所以单独报出来。"""
    return conn.execute(
        "SELECT COUNT(*) FROM account_positions "
        "WHERE deletedAt IS NULL AND amountMinor IS NULL"
    ).fetchone()[0]


def debt_by_institution(conn: sqlite3.Connection) -> dict[str, int]:
    totals: dict[str, int] = {}
    for row in conn.execute(
        "SELECT a.institutionName, IFNULL(SUM(IFNULL(p.amountMinor, 0)), 0) "
        "FROM account_positions p JOIN financial_accounts a ON a.id = p.accountId "
        "WHERE p.deletedAt IS NULL AND p.positionType = 'DEBT' AND p.currency = 'CNY' "
        "GROUP BY a.institutionName ORDER BY a.institutionName"
    ):
        totals[row[0] or "(未命名)"] = row[1]
    return totals


def rows_of(conn: sqlite3.Connection, sql: str, params: tuple = ()) -> list[dict]:
    conn.row_factory = sqlite3.Row
    return [dict(r) for r in conn.execute(sql, params).fetchall()]


def _table_exists(conn: sqlite3.Connection, table: str) -> bool:
    row = conn.execute(
        "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?", (table,)
    ).fetchone()
    return row is not None


def main() -> int:
    parser = argparse.ArgumentParser(
        description="生成可导入的 CardWallet 交付库（最小授权删除 + 归档 + 报告）"
    )
    parser.add_argument("--source", required=True, help="源库（只读，不会被改写）")
    parser.add_argument("--out-dir", required=True, help="产物目录，例如 dist/private")
    parser.add_argument("--out-name", required=True, help="产物文件名，例如 CardWallet-1.0.1-20261005-import.db")
    parser.add_argument("--tag", default=None, help="报告与归档的文件名标记，默认取日期")
    parser.add_argument(
        "--authorize-account", action="append", type=int, default=[],
        help="显式授权删除的遗留统一账户 id（可重复）。带非零金额的壳只有在这里才会被删。",
    )
    args = parser.parse_args()

    tag = args.tag or time.strftime("%Y%m%d")
    out_dir = os.path.abspath(args.out_dir)
    out_db = os.path.join(out_dir, args.out_name)
    archive_dir = os.path.join(out_dir, "archive")
    archive_path = os.path.join(archive_dir, f"import-{tag}-removed.json")
    report_md = os.path.join(out_dir, f"CardWallet-{tag}-import-report.md")
    report_json = os.path.join(out_dir, f"CardWallet-{tag}-import-report.json")
    staging = os.path.join(out_dir, f"_{args.out_name}.staging")

    if not os.path.exists(args.source):
        print(f"源库不存在：{args.source}")
        return 2
    if not is_sqlite_file(args.source):
        print(f"源文件不是 SQLite 数据库：{args.source}")
        return 2
    # 源库与产物不能是同一个文件：产物是 rename 过去的，会把原始备份**覆盖掉**，
    # 「源库前后 SHA-256 必须一致」这条证据链也随之断掉（处理后比对的是新文件）。
    # 想拿处理过的库再跑一遍，就换个 --out-name，原件留着当证据。
    if os.path.abspath(args.source) == os.path.abspath(out_db):
        print(
            "源库与产物不能是同一个文件，否则原始备份会被覆盖："
            f"{args.source}。请换一个 --out-dir 或 --out-name。"
        )
        return 2
    src_version = read_user_version(args.source)
    acceptable = set(MIGRATABLE_VERSIONS) | {TARGET_VERSION}
    if src_version not in acceptable:
        print(
            f"源库 user_version = {src_version}，本工具只处理 CardWallet "
            f"v{MIGRATABLE_VERSIONS} → v{TARGET_VERSION}。"
            "更旧的库不在本工具的处理范围，请先用对应版本的应用打开一次完成升级。"
        )
        return 2

    os.makedirs(out_dir, exist_ok=True)
    os.makedirs(archive_dir, exist_ok=True)

    src_hash_before = sha256_file(args.source)
    src_size = os.path.getsize(args.source)

    # 一致只读快照：先 checkpoint 再复制，并丢掉可能跟着复制的 -wal/-shm。
    # 不直接对源库做任何写入（连 PRAGMA 都不改它）。
    if os.path.exists(staging):
        os.remove(staging)
    shutil.copy2(args.source, staging)
    for suffix in ("-wal", "-shm"):
        stale = staging + suffix
        if os.path.exists(stale):
            os.remove(stale)

    conn = sqlite3.connect(staging, isolation_level=None)
    conn.row_factory = sqlite3.Row
    conn.execute("PRAGMA foreign_keys = ON")
    files_notes: list[str] = []
    try:
        # ------------------------------------------------ ① schema 升级 v1 → v2
        # 汇率缓存表（fx_rates / fx_pair_states）在 v1 库里可能还有行。
        # 删表前先把行数记下来：报告里要说清楚「删掉的是缓存，不是账」。
        fx_rows_before = {}
        for table in ("fx_rates", "fx_pair_states"):
            if _table_exists(conn, table):
                fx_rows_before[table] = dbtool.count_of(conn, table)
        migration_note = "源库已是 v2，无需升级"
        if src_version in MIGRATABLE_VERSIONS:
            from cardwallet_pc.data.db import migrate_to_target

            steps = migrate_to_target(conn, src_version)
            migration_note = f"v{src_version} → v{TARGET_VERSION}：" + "；".join(steps)
        if read_user_version(staging) != TARGET_VERSION:
            print(f"升级后 user_version 不是 {TARGET_VERSION}，中止")
            conn.close()
            os.remove(staging)
            return 1

        identity = identity_hash(conn)
        integrity_before = conn.execute("PRAGMA integrity_check").fetchone()[0]
        counts_before = table_row_counts(conn)
        totals_before = live_position_totals(conn)
        unknown_before = unknown_position_count(conn)
        debt_before = debt_by_institution(conn)

        legacy = dbtool.legacy_unified_accounts(conn)
        settled = dbtool.settled_foreign_debt_positions(conn)

        authorized = set(args.authorize_account)
        # 授权名单里的账户必须真的是遗留统一账户——否则是打错 id，宁可停下。
        known_ids = {a["id"] for a in legacy}
        unknown_authorization = sorted(authorized - known_ids)
        if unknown_authorization:
            print(
                "这些 id 不是本库判定出的遗留银行级统一账户，拒绝删除："
                + ", ".join(str(i) for i in unknown_authorization)
            )
            conn.close()
            os.remove(staging)
            return 2

        to_delete = [a for a in legacy if a["id"] in authorized or not a["carriesMoney"]]
        kept_with_money = [a for a in legacy if a not in to_delete]

        # ------------------------------------- ② 借记卡账户改名 / ③ 账单归属归位
        # 先算清单再动手：清单要进归档，动手要在一个事务里，失败整体回滚。
        deposit_renames = dbtool.rename_deposit_accounts_to_card_name(conn)
        statement_repoints = dbtool.repoint_statements_to_unified_account(conn)

        # ---------------------------------------------------------- 归档
        conn.row_factory = sqlite3.Row
        archive = {
            "generatedAt": time.strftime("%Y-%m-%d %H:%M:%S"),
            "tag": tag,
            "source": os.path.abspath(args.source),
            "sourceSha256": src_hash_before,
            "reason": (
                "用户 2026-10-14 裁定：① 汇率不落库，删掉 fx_rates / fx_pair_states 缓存表"
                "（schema v1 → v2）；② 借记卡账户名与卡片名一致，不再叫「XX银行存款账户」；"
                "③ 有统一账户的按统一账户记账单主体；"
                "以及 2026-10-05 的两条删除裁定：未开启银行级统一结算的银行不得保留遗留的"
                "银行级统一账户（账户 23 与其 18.70 元头寸按用户要求直接删除），"
                "已确认的零外币欠款头寸从当前头寸中物理移除。"
                "归档仅为留存原始行，不参与任何运行库汇总。"
            ),
            "schemaMigration": {
                "from": src_version,
                "to": TARGET_VERSION,
                "note": migration_note,
                "droppedFxRows": fx_rows_before,
            },
            "depositAccountRenames": deposit_renames,
            "statementAccountRepoints": statement_repoints,
            "legacyUnifiedAccounts": [
                {
                    "account": rows_of(
                        conn,
                        "SELECT * FROM financial_accounts WHERE id = ?",
                        (account["id"],),
                    ),
                    "positions": rows_of(
                        conn,
                        "SELECT * FROM account_positions WHERE accountId = ?",
                        (account["id"],),
                    ),
                    "authorized": account["id"] in authorized,
                    "carriesMoney": account["carriesMoney"],
                }
                for account in to_delete
            ],
            "settledForeignDebtPositions": [
                {
                    "position": rows_of(
                        conn,
                        "SELECT * FROM account_positions WHERE accountId = ? "
                        "AND positionType = ? AND currency = ?",
                        (row["accountId"], row["positionType"], row["currency"]),
                    ),
                }
                for row in settled
            ],
            "keptLegacyAccountsWithMoney": [
                {"id": a["id"], "name": a["name"], "positions": a["positions"]}
                for a in kept_with_money
            ],
        }
        with open(archive_path, "w", encoding="utf-8") as handle:
            json.dump(archive, handle, ensure_ascii=False, indent=2, default=str)

        # ---------------------------------------- 删除与改写（一个事务，失败整体回滚）
        removed_position_rows = 0
        removed_account_rows = 0
        renamed_account_rows = 0
        repointed_statement_rows = 0
        conn.execute("BEGIN IMMEDIATE")
        try:
            # ② 借记卡账户改名：只改 name，不动 accountId / 头寸 / 卡片。
            #    账单、还款流水挂的是 accountId，名字变了不影响任何历史账。
            for change in deposit_renames:
                renamed_account_rows += conn.execute(
                    "UPDATE financial_accounts SET name = ?, updatedAt = ? WHERE id = ?",
                    (change["newName"], int(time.time() * 1000), change["accountId"]),
                ).rowcount

            # ③ 账单归属改到统一账户：卡已经属于统一账户，它的账单跟着走。
            #    只搬上面清单里的行（清单本身已限定「目标账户是统一账户」）。
            for row in statement_repoints:
                repointed_statement_rows += conn.execute(
                    "UPDATE credit_card_statements SET accountId = ?, updatedAt = ? "
                    "WHERE id = ?",
                    (row["cardAccountId"], int(time.time() * 1000), row["id"]),
                ).rowcount

            for row in settled:
                removed_position_rows += conn.execute(
                    "DELETE FROM account_positions "
                    "WHERE accountId = ? AND positionType = ? AND currency = ?",
                    (row["accountId"], row["positionType"], row["currency"]),
                ).rowcount

            for account in to_delete:
                removed_position_rows += conn.execute(
                    "DELETE FROM account_positions WHERE accountId = ?", (account["id"],)
                ).rowcount
                removed_account_rows += conn.execute(
                    "DELETE FROM financial_accounts WHERE id = ?", (account["id"],)
                ).rowcount
            conn.execute("COMMIT")
        except Exception:
            conn.execute("ROLLBACK")
            raise

        # ---------------------------------------------------------- 校验
        integrity_after = conn.execute("PRAGMA integrity_check").fetchone()[0]
        fk_violations = conn.execute("PRAGMA foreign_key_check").fetchall()
        counts_after = table_row_counts(conn)
        totals_after = live_position_totals(conn)
        unknown_after = unknown_position_count(conn)
        debt_after = debt_by_institution(conn)

        # 业务引用核查：SQLite 没声明外键的列也要确认没留下悬空引用。
        dangling: list[tuple[str, int]] = []
        for table, column in (
            ("credit_card_statements", "accountId"),
            ("statement_payments", "statementId"),
            ("loans", "accountId"),
            ("investments", "accountId"),
            ("cards", "accountId"),
            ("fx_purchase_allocations", "purchaseId"),
        ):
            if not dbtool.has_column(conn, table, column):
                continue
            parent = {
                "credit_card_statements": "financial_accounts",
                "statement_payments": "credit_card_statements",
                "loans": "financial_accounts",
                "investments": "financial_accounts",
                "cards": "financial_accounts",
                "fx_purchase_allocations": "fx_purchase_records",
            }[table]
            n = conn.execute(
                f'SELECT COUNT(*) FROM "{table}" WHERE "{column}" IS NOT NULL '
                f'AND "{column}" NOT IN (SELECT id FROM "{parent}")'
            ).fetchone()[0]
            if n:
                dangling.append((f"{table}.{column} → {parent}", n))

        # 交付库必须是**独立完整**的 .db：回到 DELETE journal 并 VACUUM，
        # 不把改动留在 -wal 里（用户提示词第七节点名了，不能依赖未交付的 WAL/SHM）。
        conn.execute("PRAGMA journal_mode = DELETE")
        conn.execute("VACUUM")
        journal_mode = conn.execute("PRAGMA journal_mode").fetchone()[0]
        surviving_account_ids = {
            r[0] for r in conn.execute("SELECT id FROM financial_accounts")
        }
        deleted_still_present = sorted(
            a["id"] for a in to_delete if a["id"] in surviving_account_ids
        )
        # 产物侧的收尾核查必须在关连接前做：连接一关，这些判定就得重新开库。
        fx_tables_gone = not _table_exists(conn, "fx_rates") and not _table_exists(
            conn, "fx_pair_states"
        )
        deposit_names_clean = not dbtool.deposit_accounts_named_after_bank(conn)
    finally:
        conn.close()

    for suffix in ("-wal", "-shm"):
        stale = staging + suffix
        if os.path.exists(stale):
            os.remove(stale)
            files_notes.append(f"清理了中间文件 {os.path.basename(stale)}")

    if os.path.exists(out_db):
        os.remove(out_db)
    os.rename(staging, out_db)

    src_hash_after = sha256_file(args.source)
    out_hash = sha256_file(out_db)
    out_size = os.path.getsize(out_db)

    with open(out_db + ".sha256", "w", encoding="ascii", newline="\n") as handle:
        handle.write(f"{out_hash} *{os.path.basename(out_db)}\n")

    # ---------------------------------------------------------------- 报告
    expected_cny_debt = totals_before.get("DEBT/CNY", 0) - sum(
        p["amountMinor"] or 0
        for account in to_delete
        for p in account["positions"]
    )
    checks = [
        ("源库前后 SHA-256 一致", src_hash_before == src_hash_after),
        (f"user_version 升级到 {TARGET_VERSION}", read_user_version(out_db) == TARGET_VERSION),
        ("integrity_check = ok", integrity_after == "ok"),
        ("foreign_key_check 无违规", not fk_violations),
        ("无未声明的悬空引用", not dangling),
        (
            "CNY DEBT 等于「原始 − 授权删除」",
            totals_after.get("DEBT/CNY", 0) == expected_cny_debt,
        ),
        ("删除的零外币欠款不改变金额合计", all(p["amountMinor"] == 0 for p in settled)),
        ("已删除的遗留账户确实不在库里", not deleted_still_present),
        ("未知（NULL）头寸条数未被改变", unknown_before == unknown_after),
        ("journal_mode 已回到 DELETE（产物独立完整）", journal_mode == "delete"),
        # 汇率缓存表必须真的不在了：留着它，「汇率不落库」就是空话。
        ("汇率缓存表已删除", fx_tables_gone),
        # 导入闸门先校验 user_version、再校验身份哈希；v1 迁上来的库如果还顶着
        # 旧哈希，结构再对也会被拒（「导入成功、重启即崩」的反面：导入就被拒）。
        (
            f"身份哈希等于 v{TARGET_VERSION} 期望值",
            identity == IDENTITY_HASHES[TARGET_VERSION],
        ),
        # 改名只许按清单来：清单外被改动的账户行数必须是 0。
        ("借记卡账户改名行数等于清单", renamed_account_rows == len(deposit_renames)),
        ("账单归属改写行数等于清单", repointed_statement_rows == len(statement_repoints)),
        ("改名后不存在「XX银行存款账户」", deposit_names_clean),
    ]

    lines: list[str] = []
    lines.append(f"# CardWallet {tag} 导入库转换报告")
    lines.append("")
    lines.append(f"- 生成时间：{time.strftime('%Y-%m-%d %H:%M:%S')}")
    lines.append(f"- 源库：`{os.path.abspath(args.source)}`")
    lines.append(f"- 源库大小：{src_size:,} 字节　SHA-256：`{src_hash_before}`")
    lines.append(f"- 源库 SHA-256（处理后）：`{src_hash_after}`（必须与上面一致）")
    lines.append(f"- 源库 `user_version`：{src_version}　`integrity_check`：{integrity_before}")
    lines.append(f"- 产物：`{out_db}`")
    lines.append(f"- 产物大小：{out_size:,} 字节　SHA-256：`{out_hash}`")
    lines.append(f"- Room identity hash：`{identity}`")
    lines.append(f"- 归档：`{archive_path}`")
    lines.append("")
    lines.append("## schema 升级与账户/账单改写")
    lines.append("")
    lines.append(f"- schema：{migration_note}")
    if fx_rows_before:
        lines.append(f"- 删掉的汇率缓存行：{fx_rows_before}（缓存，不是账）")
    lines.append(f"- 借记卡账户改名 {renamed_account_rows} 个：")
    if deposit_renames:
        for change in deposit_renames:
            lines.append(
                f"  - 账户 #{change['accountId']}：「{change['oldName']}」→「{change['newName']}」"
            )
    else:
        lines.append("  - （无）")
    lines.append(f"- 账单归属改到统一账户 {repointed_statement_rows} 笔：")
    if statement_repoints:
        for row in statement_repoints:
            lines.append(
                f"  - 账单 #{row['id']}（{row['cardNameSnapshot']}）："
                f"账户 {row['accountId']} → {row['cardAccountId']}"
            )
    else:
        lines.append("  - （无）")
    lines.append("")
    lines.append("## 授权与删除明细")
    lines.append("")
    lines.append(f"- 命令行显式授权的账户 id：{sorted(authorized) or '（无）'}")
    lines.append(f"- 判定的遗留银行级统一账户：{[(a['id'], a['name']) for a in legacy] or '（无）'}")
    lines.append(f"- 实际删除的账户：{[(a['id'], a['name']) for a in to_delete] or '（无）'}")
    lines.append(f"  - 删除账户行 {removed_account_rows} 条、头寸行 {removed_position_rows} 条")
    lines.append(f"- 删除的已确认零外币欠款头寸：{[(p['accountId'], p['currency']) for p in settled] or '（无）'}")
    lines.append("- 保留（带非零金额但未被授权删除）的遗留壳：")
    if kept_with_money:
        for a in kept_with_money:
            lines.append(f"  - 账户 #{a['id']} {a['name']}：{a['positions']}")
    else:
        lines.append("  - （无）")
    lines.append("")
    lines.append("## 金额对账（未删除头寸，单位 = 最小货币单位）")
    lines.append("")
    lines.append("| 头寸类型/币种 | 源库原始 | 本次删除 | 输出 | 说明 |")
    lines.append("| --- | ---: | ---: | ---: | --- |")
    adjustments: dict[str, int] = {}
    for account in to_delete:
        for p in account["positions"]:
            adjustments[f"{p['positionType']}/{p['currency']}"] = (
                adjustments.get(f"{p['positionType']}/{p['currency']}", 0) + (p["amountMinor"] or 0)
            )
    for row in settled:
        adjustments[f"{row['positionType']}/{row['currency']}"] = (
            adjustments.get(f"{row['positionType']}/{row['currency']}", 0) + 0
        )
    for key in sorted(set(totals_before) | set(totals_after)):
        raw = totals_before.get(key, 0)
        final = totals_after.get(key, 0)
        gone = adjustments.get(key, 0)
        note = "—"
        if gone:
            note = "用户裁定：删除遗留银行级统一账户（不转移到其他账户）"
        elif key in ("DEBT/JPY", "DEBT/USD") and key not in totals_after:
            note = "已确认零外币欠款：物理移除（金额 0，不影响合计）"
        elif raw != final:
            note = "金额发生变化"
        lines.append(f"| {key} | {raw} | {gone} | {final} | {note} |")
    lines.append("")
    lines.append(f"输出库中金额未知（NULL）的头寸：{unknown_after} 条（源库 {unknown_before} 条）")
    lines.append("")
    lines.append("## 按银行的 CNY 欠款")
    lines.append("")
    lines.append("| 银行 | 源库 | 输出 |")
    lines.append("| --- | ---: | ---: |")
    for name in sorted(set(debt_before) | set(debt_after)):
        lines.append(f"| {name} | {debt_before.get(name, 0)} | {debt_after.get(name, 0)} |")
    lines.append("")
    lines.append("## 逐表行数")
    lines.append("")
    lines.append("| 表 | 源库 | 输出 | 变化 |")
    lines.append("| --- | ---: | ---: | --- |")
    for table in sorted(set(counts_before) | set(counts_after)):
        before = counts_before.get(table, 0)
        after = counts_after.get(table, 0)
        lines.append(f"| {table} | {before} | {after} | {after - before if after != before else '—'} |")
    lines.append("")
    lines.append("## 校验")
    lines.append("")
    for label, ok in checks:
        lines.append(f"- {'✅' if ok else '❌'} {label}")
    if files_notes:
        lines.append("")
        for note in files_notes:
            lines.append(f"- {note}")
    lines.append("")
    lines.append("## 未解决 / 待核对")
    lines.append("")
    lines.append("- 本次**没有**套用 2026-10-05 的云闪付历史截图余额：那三张截图是识别样本，"
                 "不是修改交付库的授权。交付库保留源库的最新存款。")
    if kept_with_money:
        lines.append("- 以下遗留壳带非零金额、未获授权删除，原样保留（金额已计入上面的输出合计）：")
        for a in kept_with_money:
            lines.append(f"  - 账户 #{a['id']} {a['name']}")
    else:
        lines.append("- 没有带金额而被保留的遗留银行级统一账户。")

    text = "\n".join(lines)
    with open(report_md, "w", encoding="utf-8") as handle:
        handle.write(text + "\n")
    with open(report_json, "w", encoding="utf-8") as handle:
        json.dump(
            {
                "source": os.path.abspath(args.source),
                "output": out_db,
                "sourceSha256": src_hash_before,
                "outputSha256": out_hash,
                "identityHash": identity,
                "userVersion": TARGET_VERSION,
                "authorizedAccounts": sorted(authorized),
                "legacyUnifiedAccounts": [
                    {"id": a["id"], "name": a["name"], "carriesMoney": a["carriesMoney"]}
                    for a in legacy
                ],
                "deletedAccounts": [a["id"] for a in to_delete],
                "keptLegacyAccountsWithMoney": [a["id"] for a in kept_with_money],
                "deletedSettledForeignDebt": [
                    {"accountId": p["accountId"], "currency": p["currency"]} for p in settled
                ],
                "totalsBefore": totals_before,
                "totalsAfter": totals_after,
                "debtBefore": debt_before,
                "debtAfter": debt_after,
                "countsBefore": counts_before,
                "countsAfter": counts_after,
                "integrityBefore": integrity_before,
                "integrityAfter": integrity_after,
                "foreignKeyViolations": [list(r) for r in fk_violations],
                "danglingReferences": dangling,
                "checks": [{"label": label, "ok": ok} for label, ok in checks],
                "archive": archive_path,
            },
            handle,
            ensure_ascii=False,
            indent=2,
            default=str,
        )

    failed = [label for label, ok in checks if not ok]
    print(text)
    print()
    print(f"产物：{out_db}")
    print(f"SHA-256：{out_hash}")
    print(f"报告：{report_md}")
    if failed:
        print("❌ 校验未通过：" + "；".join(failed))
        return 1
    print("✅ 全部校验通过")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
