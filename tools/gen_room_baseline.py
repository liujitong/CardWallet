"""从 Room 导出的 schema JSON 生成权威 DDL，并可对某个真实库做结构比对。

Room 打开库之后会用 `TableInfo` 逐表比对「列名 / 类型 / notNull / 默认值 / 主键 / 索引」，
任一表不符就整库迁移失败（用户看到「无法完成数据升级 / Migration didn't properly handle」）。
所以 PC 端建库的 DDL 必须与 Room 的 `createSql` **逐字一致**，不能手写。

用法：
    python tools/gen_room_baseline.py                 # 打印规范 DDL
    python tools/gen_room_baseline.py --diff <db>     # 与某个库比对，列出不一致（退出码 1 = 不一致）
    python tools/gen_room_baseline.py --write         # 生成 pc/.../schema_vN.sql 与 RoomBaseline.kt

权威来源只有一个：`android/app/schemas/<db>/<version>.json`（KSP 从实体生成）。本脚本不猜结构。
"""

from __future__ import annotations

import argparse
import json
import re
import sqlite3
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SCHEMA_DIR = ROOT / "android/app/schemas/xyz.mlxkj.cradwallet.data.database.AppDatabase"
KOTLIN_BASELINE = ROOT / "android/app/src/main/java/xyz/mlxkj/cradwallet/data/database/RoomBaseline.kt"
PC_SQL_DIR = ROOT / "pc/cardwallet_pc/sql"

# 这些表的结构在 v2 时代由 PC 端手写 DDL 建成，与 Room 期望存在默认值 / notNull 差异。
# 迁移 2→3 要把它们按规范 DDL 重建一次；清单由 `--diff <v2库>` 实测得出（见 tools/CHANGELOG 说明）。
LEGACY_TABLES = (
    "cards",
    "financial_accounts",
    "account_positions",
    "bank_credit_limits",
    "bank_reward_points",
    "statement_payments",
    "repayment_fx_profiles",
    "fx_purchase_records",
    "fx_purchase_allocations",
    "fx_alert_rules",
    "loans",
    "investments",
    "financial_events",
    "credit_card_statements",
)


# --------------------------------------------------------------------------- #
# Room 导出的 schema
# --------------------------------------------------------------------------- #
def load_schema(version: int) -> dict:
    path = SCHEMA_DIR / f"{version}.json"
    if not path.exists():
        raise SystemExit(f"找不到 Room 导出的 schema：{path}")
    return json.loads(path.read_text(encoding="utf-8"))["database"]


def expand(sql: str, table: str) -> str:
    return sql.replace("${TABLE_NAME}", table).strip()


def table_ddl(entity: dict) -> str:
    return expand(entity["createSql"], entity["tableName"])


def index_ddls(entity: dict) -> list[str]:
    return [expand(i["createSql"], entity["tableName"]) for i in entity.get("indices", [])]


def create_stmt(ddl: str, table: str) -> str:
    """去掉 `IF NOT EXISTS`：PC 建库与迁移重建都不该静默跳过已存在的表。"""
    out = ddl.replace("CREATE TABLE IF NOT EXISTS", "CREATE TABLE", 1)
    if out == ddl:
        raise SystemExit(f"无法识别的建表语句：{ddl[:80]}")
    return out


def columns_of(entity: dict) -> list[str]:
    return [f["columnName"] for f in entity["fields"]]


# --------------------------------------------------------------------------- #
# 与真实库比对
# --------------------------------------------------------------------------- #
def db_columns(conn: sqlite3.Connection, table: str) -> dict[str, dict]:
    return {
        r[1]: {"notnull": bool(r[3]), "dflt": r[4]}
        for r in conn.execute(f"PRAGMA table_info(`{table}`)").fetchall()
    }


def db_indexes(conn: sqlite3.Connection, table: str) -> dict[str, dict]:
    out = {}
    for r in conn.execute(f"PRAGMA index_list(`{table}`)").fetchall():
        name, unique, origin = r[1], bool(r[2]), r[3]
        cols = [c[2] for c in conn.execute(f"PRAGMA index_info(`{name}`)").fetchall()]
        out[name] = {"unique": unique, "origin": origin, "columns": cols}
    return out


def db_foreign_keys(conn: sqlite3.Connection, table: str) -> list[str]:
    rows = conn.execute(f"PRAGMA foreign_key_list(`{table}`)").fetchall()
    # id, seq, table, from, to, on_update, on_delete, match
    return sorted(
        f"{r[3]}->{r[2]}.{r[4]} {r[5]}/{r[6]}" for r in rows
    )


def norm_default(value: str | None) -> str:
    return (value or "").strip()


def diff_database(conn: sqlite3.Connection, db: dict) -> dict[str, list[str]]:
    problems: dict[str, list[str]] = {}
    existing = {
        r[0]
        for r in conn.execute(
            "SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'"
        )
    }
    for entity in db["entities"]:
        table = entity["tableName"]
        if table not in existing:
            problems[table] = ["表不存在"]
            continue
        issues: list[str] = []
        actual = db_columns(conn, table)
        expected = {f["columnName"]: f for f in entity["fields"]}
        for name, field in expected.items():
            got = actual.get(name)
            if got is None:
                issues.append(f"{name}: 缺列")
                continue
            # Room 只在「非空」时写 `"notNull": true`，可空列整个键都不出现。
            want_not_null = bool(field.get("notNull", False))
            if got["notnull"] != want_not_null and field.get("primaryKeyPosition", 0) == 0:
                issues.append(f"{name}: notNull 期望 {want_not_null} 实际 {got['notnull']}")
            want_default = norm_default(field.get("defaultValue"))
            if norm_default(got["dflt"]) != want_default:
                issues.append(f"{name}: 默认值 期望 {want_default!r} 实际 {norm_default(got['dflt'])!r}")
        for name in actual:
            if name not in expected:
                issues.append(f"{name}: 多余列")

        actual_idx = {k: v for k, v in db_indexes(conn, table).items() if v["origin"] == "c"}
        expected_idx = {
            i["name"]: {"unique": "UNIQUE INDEX" in i["createSql"].upper(), "columns": i["columnNames"]}
            for i in entity.get("indices", [])
        }
        for name, want in expected_idx.items():
            got = actual_idx.get(name)
            if got is None:
                issues.append(f"缺索引 {name} {want['columns']}")
            elif got["columns"] != want["columns"] or got["unique"] != want["unique"]:
                issues.append(f"索引 {name} 定义不符：实际 {got['columns']} unique={got['unique']}")
        for name in actual_idx:
            if name not in expected_idx:
                issues.append(f"多余索引 {name} {actual_idx[name]['columns']}")

        want_fks = sorted(
            f"{col}->{fk['table']}.{ref} {fk.get('onUpdate', 'NO ACTION')}/{fk.get('onDelete', 'NO ACTION')}"
            for fk in entity.get("foreignKeys", [])
            for col, ref in zip(fk["columns"], fk["referencedColumns"])
        )
        got_fks = db_foreign_keys(conn, table)
        if want_fks != got_fks:
            issues.append(f"外键不符：期望 {want_fks} 实际 {got_fks}")

        if issues:
            problems[table] = issues
    return problems


# --------------------------------------------------------------------------- #
# 输出
# --------------------------------------------------------------------------- #
def emit_schema_sql(db: dict) -> str:
    lines = [
        f"-- CardWallet v{db['version']} 权威结构",
        "--",
        "-- 由 `python tools/gen_room_baseline.py --write` 从 KSP 导出的",
        f"-- `android/app/schemas/.../{db['version']}.json` 生成，**不要手改**。",
        "--",
        "-- Room 打开库时逐表比对列的默认值 / notNull / 索引，任何差异都会导致",
        "-- 「Migration didn't properly handle」，所以这里的字面量必须与 `createSql` 逐字一致。",
        "--",
        f"-- identityHash = {db['identityHash']}",
        "",
        f"PRAGMA user_version = {db['version']};",
        "",
    ]
    for entity in db["entities"]:
        lines.append(f"-- {entity['tableName']}")
        lines.append(create_stmt(table_ddl(entity), entity["tableName"]) + ";")
        lines.extend(idx + ";" for idx in index_ddls(entity))
        lines.append("")
    lines.append("-- `room_master_table` 不写在这里：PC 建库由 db.create_schema() 调")
    lines.append("-- apply_room_identity_hash() 写入，值同样来自 IDENTITY_HASHES，避免两处重复。")
    return "\n".join(lines) + "\n"


def emit_kotlin(db: dict) -> str:
    lines = [
        "package xyz.mlxkj.cradwallet.data.database",
        "",
        "/**",
        " * **自动生成，不要手改。**",
        " *",
        " * 来源：`android/app/schemas/xyz.mlxkj.cradwallet.data.database.AppDatabase/"
        f"{db['version']}.json` 的 `createSql`，",
        " * 生成命令 `python tools/gen_room_baseline.py --write`。",
        " *",
        " * ## 为什么需要这份拷贝",
        " *",
        " * v2 及更早的库有一部分表是 PC 端手写 DDL 建的，列默认值 / notNull 与 Room 期望不同。",
        " * Room 打开库后会逐表比对 `TableInfo`，任何差异都会让整库迁移失败（用户看到",
        " * 「无法完成数据升级」），所以 2→3 迁移要把这些表按规范 DDL 重建一次。",
        " *",
        " * `RoomBaselineTest` 会核对本文件与导出的 schema 是否同步——改实体后必须重新生成。",
        " */",
        "internal object RoomBaseline {",
        f"    const val VERSION = {db['version']}",
        "",
        "    /** 需要重建的表 → 规范建表语句（不含 `IF NOT EXISTS`）。 */",
        "    val CREATE_TABLES: Map<String, String> = linkedMapOf(",
    ]
    for entity in db["entities"]:
        table = entity["tableName"]
        if table not in LEGACY_TABLES:
            continue
        lines.append(f'        "{table}" to DDL_{table.upper()},')
    lines.append("    )")
    lines.append("")
    lines.append("    /** 重建后要补回来的索引（原索引随旧表 DROP 一起消失）。 */")
    lines.append("    val CREATE_INDICES: Map<String, List<String>> = linkedMapOf(")
    for entity in db["entities"]:
        table = entity["tableName"]
        if table not in LEGACY_TABLES:
            continue
        idxs = index_ddls(entity)
        if not idxs:
            lines.append(f'        "{table}" to emptyList(),')
            continue
        lines.append(f'        "{table}" to listOf(')
        lines.extend(f'            """{idx}""",' for idx in idxs)
        lines.append("        ),")
    lines.append("    )")
    lines.append("}")
    lines.append("")
    lines.append("// ---- 规范建表语句（逐字来自 Room 导出的 schema） ----")
    for entity in db["entities"]:
        table = entity["tableName"]
        if table not in LEGACY_TABLES:
            continue
        lines.append("")
        lines.append(f"private const val DDL_{table.upper()} =")
        lines.append(f'    """{create_stmt(table_ddl(entity), table)}"""')
    return "\n".join(lines) + "\n"


def emit_migration_sql(db: dict, from_version: int) -> str:
    """v{from_version} → v{version} 的变更脚本（纯 SQL，可单独对交付库运行）。

    与 Android 的 `MIGRATE_2_TO_3` 做同样的事，只是把「求列交集」提前算好写死：
    纯 SQL 里没法在运行时读 `PRAGMA table_info` 再拼语句。
    """
    target = db["version"]
    lines = [
        f"-- CardWallet 数据库变更脚本：v{from_version} → v{target}",
        "--",
        "-- 由 `python tools/gen_room_baseline.py --write` 生成，**不要手改**。",
        "-- 对交付库运行一次即可；Android 打开旧库时会自动执行等价迁移",
        "-- （`data/database/AppDatabase.kt` 的 `MIGRATE_2_TO_3`），不需要手工跑这个脚本。",
        "--",
        "-- 做两件事：",
        "--   1. 把 14 张「v2 时代由 PC 手写 DDL 建成」的表按 Room 期望的结构重建",
        "--      （列默认值 / notNull 对齐）——不做这一步，Room 打开库时会报",
        "--      「Migration didn't properly handle」，用户升级后直接进不去；",
        "--   2. 账单主体显式化：`credit_card_statements` 新增 `subjectType`，",
        "--      `cardId` 放开可空，账户级账单从此不再依赖某张卡是否还在。",
        "--",
        "-- 全部在**一个事务**里完成；外键在 SQLite 里默认不启用（Room 也不启用），",
        "-- 因此重建时的 DROP TABLE 不会触发级联删除。",
        "",
        "BEGIN IMMEDIATE;",
        "",
        "-- ① 备份各表的自增游标：重建空表会丢掉 sqlite_sequence 里的行，",
        "--    删过的最大 id 会被新行重新用上，而别处正是靠 id 指向这些行。",
        "--    按表名取 MAX：有的库（一次性转换工具建的）在这张表里留下了同名的重复行，",
        "--    而 SQLite 对重复行的行为是未定义的，顺手收敛成一行。",
        "DROP TABLE IF EXISTS `_cardwallet_v3_seq`;",
        "CREATE TABLE `_cardwallet_v3_seq` (`name` TEXT PRIMARY KEY NOT NULL, `seq` INTEGER NOT NULL);",
        "INSERT OR REPLACE INTO `_cardwallet_v3_seq` (`name`, `seq`) "
        "SELECT `name`, MAX(`seq`) FROM `sqlite_sequence` GROUP BY `name`;",
        "",
    ]
    for entity in db["entities"]:
        table = entity["tableName"]
        if table not in LEGACY_TABLES:
            continue
        tmp = f"_cardwallet_v3_{table}"
        canonical = columns_of(entity)
        copy_cols = [c for c in canonical if _column_exists_in_from_version(entity, c, from_version)]
        column_list = ", ".join(f"`{c}`" for c in copy_cols)
        lines.append(f"-- ② 重建 {table}（拷贝 {len(copy_cols)} 列）")
        lines.append(
            create_stmt(table_ddl(entity), table).replace(
                f"CREATE TABLE `{table}`", f"CREATE TABLE `{tmp}`", 1
            )
            + ";"
        )
        lines.append(f"INSERT INTO `{tmp}` ({column_list}) SELECT {column_list} FROM `{table}`;")
        lines.append(f"DROP TABLE `{table}`;")
        lines.append(f"ALTER TABLE `{tmp}` RENAME TO `{table}`;")
        lines.extend(idx + ";" for idx in index_ddls(entity))
        lines.append("")

    lines.append("-- ③ 账单主体：账户当前算统一账户的行标 ACCOUNT，其余标 CARD。")
    lines.append("--    判据与 Android `UNIFIED_CREDIT_ACCOUNT_IDS_SQL`、仓储 `unifiedAccountsOf` 同一套。")
    lines.append(
        """UPDATE `credit_card_statements`
SET `subjectType` = CASE WHEN `accountId` IN (
    SELECT a.id FROM financial_accounts a
    WHERE a.deletedAt IS NULL AND a.status = 'ACTIVE' AND a.accountType = 'CREDIT'
      AND (
        (SELECT COUNT(*) FROM cards c
          WHERE c.accountId = a.id AND c.cardType = 'CREDIT' AND c.deletedAt IS NULL) >= 2
        OR (
          a.institutionCode IN (SELECT b.code FROM banks b WHERE b.creditAccountMode = 'UNIFIED')
          AND (SELECT COUNT(*) FROM cards c
                WHERE c.accountId = a.id AND c.cardType = 'CREDIT' AND c.deletedAt IS NULL) >= 1
        )
      )
) THEN 'ACCOUNT' ELSE 'CARD' END;"""
    )
    lines.append("")
    lines.append("-- ④ 恢复自增游标：整表重写一遍（顺带把同名重复行收敛成一行）。")
    lines.append("DELETE FROM `sqlite_sequence`;")
    lines.append(
        "INSERT INTO `sqlite_sequence` (`name`, `seq`)\n"
        "SELECT `name`, MAX(`seq`) FROM `_cardwallet_v3_seq` GROUP BY `name`;"
    )
    lines.append("DROP TABLE `_cardwallet_v3_seq`;")
    lines.append("")
    lines.append(f"PRAGMA user_version = {target};")
    lines.append(
        "INSERT OR REPLACE INTO `room_master_table` (`id`, `identity_hash`) "
        f"VALUES (42, '{db['identityHash']}');"
    )
    lines.append("")
    lines.append("COMMIT;")
    return "\n".join(lines) + "\n"


def _column_exists_in_from_version(entity: dict, column: str, from_version: int) -> bool:
    """该列在 `from_version` 的库里是否存在（v2 只有 credit_card_statements 少了 subjectType）。"""
    added = {
        ("credit_card_statements", "subjectType"): 3,
    }
    added_in = added.get((entity["tableName"], column))
    return added_in is None or added_in <= from_version


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--version", type=int, default=3)
    ap.add_argument("--diff", help="对某个库做结构比对")
    ap.add_argument("--write", action="store_true", help="写入 schema_vN.sql 与 RoomBaseline.kt")
    args = ap.parse_args()

    db = load_schema(args.version)

    if args.diff:
        path = Path(args.diff)
        conn = sqlite3.connect(f"file:{path.as_posix()}?mode=ro", uri=True)
        try:
            problems = diff_database(conn, db)
        finally:
            conn.close()
        if not problems:
            print(f"结构一致：{path}（v{db['version']}）")
            return 0
        print(f"结构不一致：{path}")
        for table, issues in problems.items():
            print(f"  {table}")
            for issue in issues:
                print(f"    - {issue}")
        return 1

    if not args.write:
        print(emit_schema_sql(db))
        return 0

    sql_path = PC_SQL_DIR / f"schema_v{db['version']}.sql"
    sql_path.write_text(emit_schema_sql(db), encoding="utf-8", newline="\n")
    print(f"已写入 {sql_path.relative_to(ROOT)}")

    KOTLIN_BASELINE.write_text(emit_kotlin(db), encoding="utf-8", newline="\n")
    print(f"已写入 {KOTLIN_BASELINE.relative_to(ROOT)}（{len(LEGACY_TABLES)} 张表参与重建）")

    if db["version"] > 1:
        migration_path = PC_SQL_DIR / f"v{db['version'] - 1}_to_v{db['version']}.sql"
        migration_path.write_text(
            emit_migration_sql(db, db["version"] - 1), encoding="utf-8", newline="\n"
        )
        print(f"已写入 {migration_path.relative_to(ROOT)}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
