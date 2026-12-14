"""Room 身份哈希：PC 常量、Android 常量、KSP 导出三者必须同源同值。

## 为什么值得一个专门的测试

导入闸门（Android `DatabaseBackup.validateAndReplace`）校验**两件事**：
`user_version` 和 `room_master_table.identity_hash`。PC 端的迁移是手写 SQL，
不像 Android 那样由 Room 框架在迁移后自动更新哈希——漏了这一步，产出的库
「版本对、结构对、数据一条不少，就是导不进去」。而这种不一致在行为测试里
**看不出来**：库照样能开、能读、能算账，只有真的去导入才会被拒。

所以这里把三者钉在一起：

* `IDENTITY_HASHES`（PC 常量）== KSP 导出的 `N.json` 里的 `identityHash`；
* `DatabaseBackup.EXPECTED_IDENTITY_HASH`（Android 常量）== 同一个值；
* `create_schema` / `migrate_to_target` 真的把这个值写进 `room_master_table`。

改了 schema 忘了同步任何一处，这里红。
"""
from __future__ import annotations

import json
import os
import re
import sqlite3

from cardwallet_pc.data import db as dbmod
from cardwallet_pc.data.migrations import IDENTITY_HASHES, STEPS, TARGET_VERSION

PC_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
REPO_ROOT = os.path.dirname(PC_ROOT)
SCHEMAS_DIR = os.path.join(
    REPO_ROOT, "android", "app", "schemas",
    "xyz.mlxkj.cradwallet.data.database.AppDatabase",
)
BACKUP_KT = os.path.join(
    REPO_ROOT, "android", "app", "src", "main", "java", "xyz", "mlxkj",
    "cradwallet", "data", "backup", "DatabaseBackup.kt",
)


def _exported_hashes() -> dict[int, str]:
    """KSP 导出的每个版本的身份哈希（`N.json` 的 `database.identityHash`）。"""
    out: dict[int, str] = {}
    for name in sorted(os.listdir(SCHEMAS_DIR)):
        if not name.endswith(".json"):
            continue
        with open(os.path.join(SCHEMAS_DIR, name), encoding="utf-8") as fh:
            database = json.load(fh)["database"]
        out[int(database["version"])] = database["identityHash"]
    return out


def test_pc_hashes_match_ksp_exports():
    exported = _exported_hashes()
    assert exported, f"没读到任何导出的 schema：{SCHEMAS_DIR}"
    # 字典必须**恰好**覆盖导出目录里的版本：将来导出 v3.json 却忘了补常量，
    # 这里要红——导入闸门会拿着旧哈希把新库拒掉，而那是用户看得见的事故。
    assert set(IDENTITY_HASHES) == set(exported), (
        f"IDENTITY_HASHES 覆盖 {sorted(IDENTITY_HASHES)}，"
        f"KSP 导出却是 {sorted(exported)}"
    )
    for version, digest in exported.items():
        assert IDENTITY_HASHES[version] == digest, (
            f"v{version} 的身份哈希与 KSP 导出不一致"
        )


def test_android_constant_matches_export():
    """Android 的 EXPECTED_IDENTITY_HASH 与 PC 常量、导出文件三方一致。"""
    with open(BACKUP_KT, encoding="utf-8") as fh:
        source = fh.read()
    match = re.search(r'const val EXPECTED_IDENTITY_HASH = "([0-9a-f]+)"', source)
    assert match, "DatabaseBackup.kt 里找不到 EXPECTED_IDENTITY_HASH"
    assert match.group(1) == IDENTITY_HASHES[TARGET_VERSION], (
        "Android 常量与 PC 端 IDENTITY_HASHES 不一致：一端改了另一端没改，"
        "导入闸门会按本端期望值拒掉另一端产出的库"
    )


def test_create_schema_writes_identity_hash(tmp_path):
    """新建库也要写哈希：PC 自建的库同样该能通过 Android 的导入闸门。"""
    conn = sqlite3.connect(str(tmp_path / "fresh.db"))
    try:
        dbmod.create_schema(conn)
        row = conn.execute(
            "SELECT identity_hash FROM room_master_table WHERE id = 42"
        ).fetchone()
        assert row is not None and row[0] == IDENTITY_HASHES[TARGET_VERSION]
    finally:
        conn.close()


def test_migration_updates_identity_hash(tmp_path):
    """同代迁移链跑完必须把身份哈希换到目标版本，否则导入闸门拒收。"""
    path = str(tmp_path / "v1.db")
    conn = sqlite3.connect(path, isolation_level=None)
    try:
        for stmt in dbmod.schema_statements(1):
            conn.execute(stmt)
        conn.execute("PRAGMA user_version = 1")
        dbmod.apply_room_identity_hash(conn, 1)
        assert conn.execute(
            "SELECT identity_hash FROM room_master_table WHERE id = 42"
        ).fetchone()[0] == IDENTITY_HASHES[1], "前置条件：库里先是 v1 的哈希"
        steps = dbmod.migrate_to_target(conn, 1)
    finally:
        conn.close()
    # v1 到目标版本要跑完整条链（v1→v2、v2→v3…）：步数由 STEPS 推导，不写死。
    assert len(steps) == len(STEPS), f"实际跑了 {steps}，STEPS 却是 {len(STEPS)} 步"

    conn = sqlite3.connect(path)
    try:
        assert conn.execute("PRAGMA user_version").fetchone()[0] == TARGET_VERSION
        assert conn.execute(
            "SELECT identity_hash FROM room_master_table WHERE id = 42"
        ).fetchone()[0] == IDENTITY_HASHES[TARGET_VERSION], (
            "迁移后还顶着旧哈希：版本对、结构对，就是导不进去"
        )
        names = {r[0] for r in conn.execute(
            "SELECT name FROM sqlite_master WHERE type = 'table'"
        )}
        assert "fx_rates" not in names and "fx_pair_states" not in names
    finally:
        conn.close()
