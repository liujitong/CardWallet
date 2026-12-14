"""pytest 公共夹具：仓库路径、隔离的临时数据库、可复用的连接。"""
from __future__ import annotations

import os
import sqlite3
import sys

import pytest

PC_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
REPO_ROOT = os.path.dirname(PC_ROOT)
ANDROID_ROOT = os.path.join(REPO_ROOT, "android")
ANDROID_TEST_ASSETS = os.path.join(
    ANDROID_ROOT, "app", "src", "androidTest", "assets"
)

#: 测试进程绝不联网。
#:
#: 4.0 起 PC 端只读，没有自动同步；1.3 起汇率改为实时获取，于是**新的一种联网**
#: 出现了：启动即拉 exchangerate.dev。测试进程因此显式关掉实时汇率
#: （`CARDWALLET_DISABLE_LIVE_RATES=1`）——否则跑一次界面冒烟就会真去连接口，
#: 既慢又把匿名额度烧在机器人身上。真实网络的用例一律用假 provider/opener。
os.environ.setdefault("CARDWALLET_DISABLE_LIVE_RATES", "1")

if PC_ROOT not in sys.path:
    sys.path.insert(0, PC_ROOT)


@pytest.fixture(scope="session")
def repo_root() -> str:
    return REPO_ROOT


@pytest.fixture(scope="session")
def android_root() -> str:
    return ANDROID_ROOT


FIXTURES_DIR = os.path.join(PC_ROOT, "tests", "fixtures")


@pytest.fixture(scope="session")
def android_fixtures_dir() -> str:
    """存放跨端互操作样本（Android 侧导出，或用 PC 侧生成后推给 Android）。"""
    os.makedirs(FIXTURES_DIR, exist_ok=True)
    return FIXTURES_DIR


@pytest.fixture(scope="session")
def android_test_assets() -> str:
    if not os.path.isdir(ANDROID_TEST_ASSETS):
        pytest.skip(f"Android 测试资源缺失：{ANDROID_TEST_ASSETS}")
    return ANDROID_TEST_ASSETS


def sqlite_memory() -> sqlite3.Connection:
    conn = sqlite3.connect(":memory:", isolation_level=None)
    conn.row_factory = sqlite3.Row
    return conn


@pytest.fixture
def mem_db():
    conn = sqlite_memory()
    try:
        yield conn
    finally:
        conn.close()


@pytest.fixture
def tmp_db_path(tmp_path):
    return str(tmp_path / "card_wallet.db")


def build_current_db(path: str) -> sqlite3.Connection:
    """建出一个符合当前契约（`user_version = TARGET_VERSION`）的空库并返回连接。

    直接用产品代码的那条路径（`open_database` → `create_schema`），不另外解析
    Room 导出的 JSON，免得测试里的结构与真正读写的那一份悄悄分岔。
    """
    from cardwallet_pc.data import db as dbmod

    conn, _info = dbmod.open_database(path)
    return conn
