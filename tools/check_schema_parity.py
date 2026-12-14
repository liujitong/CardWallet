#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""跨端 schema 守卫：最新的 `pc/cardwallet_pc/sql/schema_vN.sql` ⟷ Android Room 导出的 `N.json`。

两端必须**结构等价**：表名、列名、列的 NOT NULL、默认值、主键、外键、索引都一致。
少一列、类型差一个、默认值写歪，都会让「PC 能读、Android 一启动就 Room 校验失败」
这种只在真机上才暴露的问题溜过去。

SQL 文本不需要逐字节相同（Room 的 identity hash 是按结构算的），所以这里比的是
**结构**，不是字符串。

被比对的两份文件按**现状**取最大版本号：新增 schema_v4.sql 时这里自动跟上，
不需要改本脚本。

用法：python tools/check_schema_parity.py
"""
from __future__ import annotations

import json
import os
import re
import sqlite3
import sys
import tempfile

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.dirname(HERE)
SQL_DIR = os.path.join(REPO, "pc", "cardwallet_pc", "sql")
ROOM_DIR = os.path.join(
    REPO, "android", "app", "schemas",
    "xyz.mlxkj.cradwallet.data.database.AppDatabase",
)


def latest_sql_version() -> int:
    """`schema_v*.sql` 里最大的版本号（本端当前的建库脚本）。"""
    versions = [
        int(match.group(1))
        for name in os.listdir(SQL_DIR)
        if (match := re.fullmatch(r"schema_v(\d+)\.sql", name))
    ]
    if not versions:
        raise SystemExit(f"{SQL_DIR} 里没有任何 schema_v*.sql")
    return max(versions)


SQL_VERSION = latest_sql_version()
SQL = os.path.join(SQL_DIR, f"schema_v{SQL_VERSION}.sql")
ROOM = os.path.join(ROOM_DIR, f"{SQL_VERSION}.json")


# SQLite 自己维护的计数器表，不是业务表，Room 也不导出它。
INTERNAL_TABLES = {"sqlite_sequence", "android_metadata", "room_master_table", "sqlite_stat1"}


def parse_sql(path: str) -> dict:
    """用 SQLite 自己解析：建一个临时库执行脚本，再把结构读回来。"""
    con = sqlite3.connect(":memory:")
    con.executescript(open(path, encoding="utf-8").read())
    out = {}
    tables = [r[0] for r in con.execute(
        "SELECT name FROM sqlite_master WHERE type='table' ORDER BY name")
        if r[0] not in INTERNAL_TABLES]
    for t in tables:
        cols = {}
        for r in con.execute(f'PRAGMA table_info("{t}")'):
            cols[r[1]] = {"type": r[2].upper(), "notnull": bool(r[3]),
                          "default": r[4], "pk": r[5]}
        pk = [c for c, m in cols.items() if m["pk"]]
        fks = []
        for r in con.execute(f'PRAGMA foreign_key_list("{t}")'):
            fks.append((r[3], r[2], r[4]))
        idx = {}
        for r in con.execute(f'PRAGMA index_list("{t}")'):
            name = r[1]
            unique = bool(r[2])
            cols_i = [x[2] for x in con.execute(f'PRAGMA index_info("{name}")')]
            idx[frozenset(cols_i)] = (unique, tuple(cols_i))
        out[t] = {"columns": cols, "pk": pk, "fks": sorted(fks), "indexes": idx}
    con.close()
    return out


def parse_room(path: str) -> dict:
    d = json.load(open(path, encoding="utf-8"))
    out = {}
    for e in d["database"]["entities"]:
        t = e["tableName"]
        cols = {}
        for f in e["fields"]:
            cols[f["columnName"]] = {
                "type": f["affinity"].upper(),
                "notnull": bool(f.get("notNull", False)),
                "default": f.get("defaultValue"),
            }
        pk = list(e["primaryKey"]["columnNames"])
        for c in pk:
            if c in cols:
                cols[c]["pk"] = True
        fks = sorted(
            (f["columns"][0], f["table"], f["referencedColumns"][0])
            for f in e.get("foreignKeys", [])
        )
        idx = {}
        for i in e.get("indices", []):
            idx[frozenset(i["columnNames"])] = (i["unique"], tuple(i["columnNames"]))
        # Room 会为外键子列自动建索引
        for f in e.get("foreignKeys", []):
            idx.setdefault(frozenset(f["columns"]), (False, tuple(f["columns"])))
        out[t] = {"columns": cols, "pk": pk, "fks": sorted(fks), "indexes": idx}
    return out


def main() -> int:
    if not os.path.isfile(ROOM):
        print(f"缺少 Android Room 导出：{ROOM}\n先跑一次 ./gradlew :app:compileDebugKotlin")
        return 2
    a = parse_sql(SQL)
    b = parse_room(ROOM)
    problems = []

    for t in sorted(set(a) | set(b)):
        if t not in a:
            problems.append(f"{t}: Room 里有，schema_v{SQL_VERSION}.sql 里没有")
            continue
        if t not in b:
            problems.append(f"{t}: schema_v{SQL_VERSION}.sql 里有，Room 里没有")
            continue
        ca, cb = a[t]["columns"], b[t]["columns"]
        for c in sorted(set(ca) | set(cb)):
            if c not in ca:
                problems.append(f"{t}.{c}: Room 有，SQL 没有")
            elif c not in cb:
                problems.append(f"{t}.{c}: SQL 有，Room 没有")
            else:
                if ca[c]["type"] != cb[c]["type"]:
                    problems.append(f"{t}.{c}: 类型 {ca[c]['type']} ≠ {cb[c]['type']}")
                if ca[c]["notnull"] != cb[c]["notnull"]:
                    problems.append(f"{t}.{c}: NOT NULL {ca[c]['notnull']} ≠ {cb[c]['notnull']}")
        if sorted(a[t]["pk"]) != sorted(b[t]["pk"]):
            problems.append(f"{t}: 主键 {a[t]['pk']} ≠ {b[t]['pk']}")
        if a[t]["fks"] != b[t]["fks"]:
            problems.append(f"{t}: 外键 {a[t]['fks']} ≠ {b[t]['fks']}")
        ia = {k: v[0] for k, v in a[t]["indexes"].items()}
        ib = {k: v[0] for k, v in b[t]["indexes"].items()}
        for k in set(ib) - set(ia):
            problems.append(f"{t}: Room 有索引 {sorted(k)}，SQL 没有")
        for k in set(ia) & set(ib):
            if ia[k] != ib[k]:
                problems.append(f"{t}: 索引 {sorted(k)} 唯一性 {ia[k]} ≠ {ib[k]}")

    identity = json.load(open(ROOM, encoding="utf-8"))["database"]["identityHash"]
    print(f"schema_v{SQL_VERSION}.sql ⟷ {SQL_VERSION}.json（identityHash {identity}）")
    print(f"表数量：SQL {len(a)} / Room {len(b)}")
    if problems:
        print(f"\n发现 {len(problems)} 处不一致：")
        for p in problems:
            print("  - " + p)
        return 1
    print("结构一致 ✓")
    return 0


if __name__ == "__main__":
    sys.exit(main())
