"""数据库结构比对：判断「迁移得到的库」与「Room 生成的目标 schema」是否等价。

为什么不是文本比对：SQLite 的 `ALTER TABLE ... DROP COLUMN` 会重写表自身的
`CREATE TABLE` 文本，同一张表在 v20 里可能有两种写法却完全等价。因此这里比对的是
**结构**——列名/类型/NOT NULL/默认值/主键位次、外键、索引（含唯一性）。

三处「看起来不同、其实同义」的情况必须归一化，否则会产生假告警：

1. 索引 SQL 的书写差异：``(`a`,`b`)`` 与 ``(`a`, `b`)``、有无反引号；
2. 默认值：`ADD COLUMN x INTEGER DEFAULT NULL` 存成 ``'NULL'``，
   而新建表的「没有 DEFAULT」存成 NULL —— 两者语义相同（都是默认 NULL）；
3. 列顺序：迁移用 `ALTER TABLE ADD COLUMN` 追加的列必然排在末尾，
   而全新安装的目标 schema 里它在中间。Android 端跑同样的迁移也是一样的结果，
   Room 与业务代码一律按列名读写，因此顺序差异不构成兼容性问题，这里不作断言。
"""
from __future__ import annotations

import re

SQLITE_INTERNAL = "sqlite_"


def _norm(sql: str | None) -> str:
    """归一化 SQL 文本：反引号、标点周围的空白都不影响语义。"""
    if not sql:
        return ""
    text = sql.replace("`", "")
    text = re.sub(r"\s+", " ", text)
    text = re.sub(r"\s*([(),])\s*", r"\1", text)
    return text.strip().rstrip(";").strip().lower()


def _norm_default(value):
    """``'NULL'`` 与「无默认值」等价。"""
    if value is None:
        return None
    text = str(value).strip()
    if text.upper() == "NULL":
        return None
    return text


def describe(conn) -> dict:
    tables: dict[str, dict] = {}
    rows = conn.execute(
        "SELECT name, sql FROM sqlite_master WHERE type='table' "
        "AND name NOT LIKE 'sqlite_%' ORDER BY name"
    ).fetchall()
    for name, sql in rows:
        cols = [
            {"name": c[1], "type": (c[2] or "").upper(), "notnull": int(c[3]),
             "default": _norm_default(c[4]), "pk": int(c[5])}
            for c in conn.execute(f"PRAGMA table_info(`{name}`)")
        ]
        fks = [
            {"table": f[2], "from": f[3], "to": f[4], "on_delete": f[6], "on_update": f[5]}
            for f in conn.execute(f"PRAGMA foreign_key_list(`{name}`)")
        ]
        idx_rows = conn.execute(
            "SELECT name, sql FROM sqlite_master WHERE type='index' AND tbl_name=? "
            "AND name NOT LIKE 'sqlite_%' ORDER BY name",
            (name,),
        ).fetchall()
        indexes = {}
        for iname, isql in idx_rows:
            unique = bool(conn.execute(
                "SELECT \"unique\" FROM pragma_index_list(?) WHERE name=?", (name, iname)
            ).fetchone()[0])
            indexes[iname] = {"unique": unique, "sql": _norm(isql)}
        tables[name] = {"columns": cols, "foreign_keys": fks, "indexes": indexes}
    return {
        "tables": tables,
        "user_version": conn.execute("PRAGMA user_version").fetchone()[0],
    }


def _col_tuple(col: dict):
    return (col["name"], col["type"], col["notnull"], col["default"], col["pk"])


def diff(expected: dict, actual: dict, *, label_expected="期望", label_actual="实际") -> list[str]:
    problems: list[str] = []

    if expected["user_version"] != actual["user_version"]:
        problems.append(
            f"user_version：{label_expected} {expected['user_version']} ≠ "
            f"{label_actual} {actual['user_version']}"
        )

    exp_t, act_t = expected["tables"], actual["tables"]
    for missing in sorted(set(exp_t) - set(act_t)):
        problems.append(f"缺少表 {missing}")
    for extra in sorted(set(act_t) - set(exp_t)):
        problems.append(f"多出表 {extra}")

    for name in sorted(set(exp_t) & set(act_t)):
        e, a = exp_t[name], act_t[name]

        e_map = {c["name"]: _col_tuple(c) for c in e["columns"]}
        a_map = {c["name"]: _col_tuple(c) for c in a["columns"]}
        for col in sorted(set(e_map) - set(a_map)):
            problems.append(f"{name}.{col}：缺少列")
        for col in sorted(set(a_map) - set(e_map)):
            problems.append(f"{name}.{col}：多出列")
        for col in sorted(set(e_map) & set(a_map)):
            if e_map[col] != a_map[col]:
                problems.append(f"{name}.{col}：定义不同 期望{e_map[col]} 实际{a_map[col]}")

        if sorted(map(str, e["foreign_keys"])) != sorted(map(str, a["foreign_keys"])):
            problems.append(
                f"{name}：外键不同 期望{e['foreign_keys']} 实际{a['foreign_keys']}"
            )

        for idx in sorted(set(e["indexes"]) - set(a["indexes"])):
            problems.append(f"{name}：缺少索引 {idx}")
        for idx in sorted(set(a["indexes"]) - set(e["indexes"])):
            problems.append(f"{name}：多出索引 {idx}")
        for idx in sorted(set(e["indexes"]) & set(a["indexes"])):
            if e["indexes"][idx] != a["indexes"][idx]:
                problems.append(
                    f"{name}：索引 {idx} 定义不同 "
                    f"期望{e['indexes'][idx]} 实际{a['indexes'][idx]}"
                )
    return problems
