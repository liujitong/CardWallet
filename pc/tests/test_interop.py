"""跨端加密备份互操作：Android ↔ PC 真的交换文件。

**为什么不能只靠「格式文档 + 两端各自的单测」**：那只能证明两边各自实现了
自己理解的格式。要证明兼容，必须 A 端产出文件、B 端去读。本文件就是这个
「真的读对方文件」的环节。

样本的来路（由 `tools/interop_fixture.py` 串起来）：

    pc/tests/fixtures/interop-plain.db          明文夹具（内容确定）
            │
            ├── encrypt(PC)  ──▶ android/app/src/test/resources/pc-generated.cwbackup
            │                    └─ Android 侧 BackupCryptoInteropTest 解密比对
            │
            └── 复制到 android/app/src/test/resources/interop-plain.db
                                 └─ Android 侧加密 ──▶ android/app/build/interop/
                                                        android-generated*.cwbackup
                                                        └─ 本文件解密比对
"""
from __future__ import annotations

import os

import pytest

from cardwallet_pc.sync import crypto

# 与 tools/interop_fixture.py、BackupCryptoInteropTest.kt 三处必须一致
PASSWORD = "interop-test-password"
PLAIN_DB = os.path.join(os.path.dirname(os.path.abspath(__file__)),
                        "fixtures", "interop-plain.db")
ANDROID_INTEROP_DIR = os.path.join(
    os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__)))),
    "android", "app", "build", "interop")
ANDROID_GENERATED = os.path.join(ANDROID_INTEROP_DIR, "android-generated.cwbackup")
ANDROID_GENERATED_CUSTOM = os.path.join(
    ANDROID_INTEROP_DIR, "android-generated-custom-kdf.cwbackup")

_NEED_ANDROID = (
    "尚无 Android 侧产出的样本。先跑：\n"
    "  python tools/interop_fixture.py prepare\n"
    "  cd ../android && gradle :app:testDebugUnitTest "
    "--tests \"*BackupCryptoInteropTest*\""
)


@pytest.fixture(scope="module")
def plain_bytes() -> bytes:
    if not os.path.exists(PLAIN_DB):
        pytest.skip("缺少明文夹具，先跑 python tools/interop_fixture.py prepare")
    with open(PLAIN_DB, "rb") as fh:
        return fh.read()


def test_legacy_database_is_rejected_instead_of_migrated(tmp_path):
    """1 代（v30）的库必须被**拒绝**，而不是被迁移。

    CardWallet 是一条全新的契约：`user_version = 1`，既没有 6→30 的迁移链，也不
    再保留那些历史表。旧库照今天的契约读不出来（有些表根本不存在），所以这里要的
    行为是「明确报错让用户换数据源」——静默迁移只会得到一个「看起来开着、数字
    不对」的库。

    （这条以前拿明文夹具当「旧库」用；夹具现在是 v1，所以这里自己造一个
    `user_version = 30` 的文件，断言就与夹具的版本解耦了。）
    """
    import sqlite3

    from cardwallet_pc.data import db as dbmod

    target = tmp_path / "card_wallet.db"
    conn = sqlite3.connect(str(target))
    conn.execute("CREATE TABLE cards (id INTEGER PRIMARY KEY)")
    conn.execute("PRAGMA user_version = 30")
    conn.commit()
    conn.close()

    assert dbmod.is_sqlite_file(str(target)), "先确认这确实是一个 SQLite 文件"
    assert dbmod.read_user_version(str(target)) != dbmod.TARGET_VERSION
    with pytest.raises(dbmod.UnsupportedDatabaseVersion):
        dbmod.open_database(str(target), backup_dir=str(tmp_path / "b"))


def test_interop_fixture_itself_is_current_contract(plain_bytes, tmp_path):
    """明文夹具必须是**同代**的库：当前版本本身，或本端能迁移上来的旧版。

    夹具是 PC 与 Android **逐字节共享**的那一份（`tools/interop_fixture.py prepare`
    会同时写两端的副本）。升级 `TARGET_VERSION` 时不可能只改 PC 这一份——那样两端
    就不再是同一批字节，跨端「逐字节一致」当场失去意义。所以这里的要求是
    「本端读得懂并经迁移落在当前契约上」，而不是「提交的字节已经是最新版本」：

    * 版本必须在可迁移范围内，跨代或未来版本一律红；
    * 真跑一遍迁移链，`user_version` 与身份哈希都要落在 `TARGET_VERSION`。

    夹具若退化成别的结构（表少了、迁移跑不通），这里同样会红。
    """
    from cardwallet_pc.data import db as dbmod
    from cardwallet_pc.data.migrations import IDENTITY_HASHES, MIGRATABLE_VERSIONS

    target = tmp_path / "fixture.db"
    target.write_bytes(plain_bytes)
    version = dbmod.read_user_version(str(target))
    accepted = set(MIGRATABLE_VERSIONS) | {dbmod.TARGET_VERSION}
    assert version in accepted, (
        f"夹具是 user_version={version}，本端只接受 {sorted(accepted)}："
        f"跨代或未来版本的库读出来会是假数字"
    )

    conn, _info = dbmod.open_database(str(target))
    try:
        assert conn.execute("PRAGMA user_version").fetchone()[0] == dbmod.TARGET_VERSION
        assert conn.execute(
            "SELECT identity_hash FROM room_master_table WHERE id = 42"
        ).fetchone()[0] == IDENTITY_HASHES[dbmod.TARGET_VERSION], (
            "夹具迁移后的身份哈希不对：导入闸门会按本端期望值拒收"
        )
    finally:
        conn.close()


def test_pc_creates_a_database_the_other_end_can_read(tmp_path):
    """PC 自己建的库必须是 CardWallet 契约（`TARGET_VERSION`）且能读出卡片。"""
    from cardwallet_pc.data import db as dbmod
    from cardwallet_pc.data.repositories import Repository

    conn, info = dbmod.open_database(str(tmp_path / "pc-built.db"))
    try:
        assert info["action"] == "created"
        assert info["to"] == dbmod.TARGET_VERSION
        assert Repository(conn).cards() == []
    finally:
        conn.close()


def test_pc_decrypts_android_generated_backup(plain_bytes):
    """**核心**：PC 能读懂 Android 产出的备份，且内容逐字节一致。"""
    if not os.path.exists(ANDROID_GENERATED):
        pytest.skip(_NEED_ANDROID)
    with open(ANDROID_GENERATED, "rb") as fh:
        blob = fh.read()

    header = crypto.read_header(blob)
    assert header["magic"] == "CWBACKUP3"
    assert header["iterations"] == 210_000
    assert crypto.decrypt_bytes(blob, PASSWORD) == plain_bytes


def test_pc_honours_iteration_count_from_android_file(plain_bytes):
    """Android 用非默认迭代次数写的文件，PC 要按文件头记的值算，不能硬编码。"""
    if not os.path.exists(ANDROID_GENERATED_CUSTOM):
        pytest.skip(_NEED_ANDROID)
    with open(ANDROID_GENERATED_CUSTOM, "rb") as fh:
        blob = fh.read()

    assert crypto.read_header(blob)["iterations"] == 150_000
    assert crypto.decrypt_bytes(blob, PASSWORD) == plain_bytes
    # 顺带确认这不是「碰巧能解」：把头里的迭代次数改成 200000（0x00030D40），
    # 派生出的密钥就不同了，GCM 标签校验必须失败。
    tampered = blob[:9] + b"\x00\x03\x0d\x40" + blob[13:]
    assert crypto.read_header(tampered)["iterations"] == 200_000
    with pytest.raises(crypto.BackupCryptoError):
        crypto.decrypt_bytes(tampered, PASSWORD)


def test_decrypted_android_backup_is_a_sqlite_file(tmp_path, plain_bytes):
    """解出来的东西要是一个能认出来的 SQLite 库，不只是一堆相等的字节。

    夹具本身是旧版本的库（见 [`test_legacy_fixture_is_rejected_instead_of_migrated`]），
    所以这里验证的是「文件层面真的还原了」——文件头、magic、加密信封内容一致，
    至于里面的结构能不能被本端读出来，取决于对方给的是不是 CardWallet 的库。
    """
    if not os.path.exists(ANDROID_GENERATED):
        pytest.skip(_NEED_ANDROID)
    from cardwallet_pc.data import db as dbmod

    out = tmp_path / "from-android.db"
    crypto.decrypt_file(ANDROID_GENERATED, str(out), PASSWORD)

    assert dbmod.is_sqlite_file(str(out)), "解密结果必须是 SQLite 文件"
    with open(out, "rb") as fh:
        assert fh.read() == plain_bytes


def test_wrong_password_on_android_file_is_rejected(plain_bytes):
    if not os.path.exists(ANDROID_GENERATED):
        pytest.skip(_NEED_ANDROID)
    with open(ANDROID_GENERATED, "rb") as fh:
        blob = fh.read()
    with pytest.raises(crypto.BackupCryptoError):
        crypto.decrypt_bytes(blob, "definitely-not-the-password")


# ==================================================== 增量段的跨端互操作
#
# 备份格式（CWBACKUP3）早就有这一节；增量段一直空着。段比备份更容易出错：
# 除了加密信封，还有一层两端各自解释的 JSON 结构（数字类型、base64 编码、
# base/payload/changedFields 的嵌套形状）。
#
# 期望值只写一份（`android/app/src/test/resources/segment-expectations.json`），
# PC 与 Android 各自去满足它——各写各的断言，很可能两边都写错了却仍然「通过」。
#
# 夹具由 `tools/segment_fixture.py` 串起来：
#   prepare → pc-generated.cwchange 给 Android
#   Android 测试 → android-generated.cwchange 给 PC
#   verify  → 本文件

SEGMENT_EXPECTATIONS = os.path.join(
    os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__)))),
    "android", "app", "src", "test", "resources", "segment-expectations.json")
PC_SEGMENT = os.path.join(os.path.dirname(os.path.abspath(__file__)),
                          "fixtures", "pc-generated.cwchange")
ANDROID_SEGMENT = os.path.join(
    os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__)))),
    "android", "app", "build", "interop", "android-generated.cwchange")

