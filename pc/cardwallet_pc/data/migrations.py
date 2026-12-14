"""数据库版本常量与迁移步骤。

CardWallet 的库从 `user_version = 1` 起算，**不继承**任何更早的 6→30 链。

同代迁移目前两步，都只改结构、不改账：

* v1 → v2（1.3 起）：删除汇率缓存表 `fx_rates` / `fx_pair_states`。汇率改为
  exchangerate.dev 实时获取，本机不再留存任何汇率历史——删表不会碰任何账目
  （金额的唯一来源是 `account_positions`）。
* v2 → v3（1.4 起）：**账单主体显式化**。`credit_card_statements` 新增
  `subjectType`（`ACCOUNT` / `CARD`）、`cardId` 放开可空；旧行按「账户当前是否
  算统一账户」回填成 `ACCOUNT`，其余 `CARD`。这一步只重建账单表，金额与快照
  一列不动。
Android 端同步迁移在 `data/database/Migrations.kt`（Room 的 `Migration(1, 2)`
与 `Migration(2, 3)`），两端行为一致：老库打开时自动完成，导入的 v1/v2 备份
由转换工具先迁移再交付。

跨代（更早版本的 v6~v30）仍然**一律拒绝**：那不是运行时的迁移链能处理的事，
运行时的迁移链。版本不匹配的处理见 `data/db.py` 的 [`check_version`]。
"""
from __future__ import annotations

from pathlib import Path

#: 本端当前版本。
TARGET_VERSION = 3

#: 支持从该版本升级上来（v1 是第一条迁移链的起点）。
MIN_VERSION = 1

#: 更早结构留下来的最后一个 `user_version`。它比 1 大，所以「版本更高 = 更新」
#: 这条直觉在跨代时是**反的**：v30 是旧库，而不是未来版本。报错文案要靠它区分
#: 「该升级 PC 端」与「这是旧版备份，请换数据源」。
LEGACY_MAX_VERSION = 30

#: 迁移脚本目录（与 `schema_vN.sql` 同一个目录，打包时一起带上）。
SQL_DIR = Path(__file__).resolve().parent.parent / "sql"


def _load_migration_script(name: str) -> tuple[str, ...]:
    """读取 `sql/<name>` 里的可执行语句。

    **先逐行剥注释、再按 `;` 切**——顺序反过来会把注释里的分号当成语句边界。
    跳过 `BEGIN` / `COMMIT` / `PRAGMA`：事务由 [`migrate_to_target`] 统一管，
    `user_version` 也在那里按步骤写；`room_master_table` 的哈希由
    `db.apply_room_identity_hash` 写，两处都做只会掩盖掉其中一处的漏改。

    手写 DDL 与 Room 期望漂移过一次（v2 的库在 1.4 里打不开），所以这里刻意读
    生成的文件而不是在代码里内联 SQL。
    """
    raw = (SQL_DIR / name).read_text(encoding="utf-8")
    code = "\n".join(line for line in raw.splitlines() if not line.strip().startswith("--"))
    statements: list[str] = []
    for block in code.split(";"):
        stmt = block.strip()
        if not stmt:
            continue
        head = stmt.split(None, 1)[0].upper()
        if head in {"BEGIN", "COMMIT", "PRAGMA"}:
            continue
        if "room_master_table" in stmt:
            continue
        statements.append(stmt)
    return tuple(statements)


STEPS: list[dict] = [
    {
        "from": 1,
        "to": 2,
        # v1 → v2：删掉汇率缓存。两张表都是可重建的派生数据（实时接口随时能再拉），
        # 删它们不碰任何账目；留着一个空表只会让人以为本机还在缓存汇率。
        "description": "删除汇率缓存表 fx_rates / fx_pair_states（汇率改为实时获取）",
        "sql": (
            "DROP TABLE IF EXISTS fx_rates",
            "DROP TABLE IF EXISTS fx_pair_states",
        ),
    },
    {
        "from": 2,
        "to": 3,
        "description": (
            "对齐 Room 结构（14 张表的列默认值 / 可空性）+ 账单主体显式化"
            "（新增 subjectType、cardId 放开可空）"
        ),
        # 语句来自 `sql/v2_to_v3.sql`——那份文件由
        # `python tools/gen_room_baseline.py --write` 从 Room 导出的 schema 生成，
        # **不在代码里手写 DDL**。
        #
        # 为什么要重建 14 张表：v2 时代 PC 端手写 DDL 建的库，列默认值与 Room 期望
        # 不同（`cards.baseCurrency` 多了 `DEFAULT 'CNY'`、十张表的 `deletedAt` 少了
        # `DEFAULT NULL`……）。Room 打开库后逐表比对 `TableInfo`，任何一张表不符就
        # 整库迁移失败，用户看到「无法完成数据升级」——而这个库正是 PC 端自己产出的。
        "sql": _load_migration_script("v2_to_v3.sql"),
    },
]

#: 真的会被同代迁移接受的源版本。**由 STEPS 推导，不手写**：加了新步骤这里自动
#: 跟上（v1/v2 都在里面），也不会出现「写了步骤却忘了放行」这种一半对一半错的中间态。
#:
#: 注意它**不等于**「MIN_VERSION..TARGET_VERSION 全部」：更早结构的 v6~v30
#: 数字上正落在这个区间里，但那是另一套结构，一个字节都不能按当前结构读。
MIGRATABLE_VERSIONS: tuple[int, ...] = tuple(
    sorted({step["from"] for step in STEPS})
)

#: 每个 schema 版本的 Room 身份哈希，与 Android `DatabaseBackup.EXPECTED_IDENTITY_HASH`
#: 同源同值。**只有一个来源**：KSP 导出的
#: `android/app/schemas/xyz.mlxkj.cradwallet.data.database.AppDatabase/<version>.json`
#: 里的 `database.identityHash`。
#:
#: 为什么 PC 端也要有它：Room 在 Android 侧跑完迁移后会**自己**把
#: `room_master_table.identity_hash` 更新成目标版本的值（框架行为，见 schema JSON 的
#: `setupQueries`）；PC 端的迁移是手写 SQL，不做同样的事，迁移出来的库就会顶着
#: 旧版本的身份哈希——而导入闸门（Android `validateAndReplace`）两个都校验，
#: 后果是「`user_version` 对得上、结构哈希对不上 → 导入被拒」。
#: 守卫测试 `tests/test_identity_hash.py` 把这个字典钉在导出文件上：
#: 改了 schema 忘了同步，测试会红。
IDENTITY_HASHES: dict[int, str] = {
    1: "51dcc8928e9cc00ded7c0cd815df87a5",
    2: "d35975756098aa13d864b550194e9a79",
    3: "ee416268651f5aa8a917775aaf9277af",
}

__all__ = [
    "TARGET_VERSION", "MIN_VERSION", "LEGACY_MAX_VERSION",
    "MIGRATABLE_VERSIONS", "STEPS", "IDENTITY_HASHES",
]
