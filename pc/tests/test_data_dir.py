"""`default_data_dir()` 的落点规则。

**为什么值得单独钉死**：3.1.2 起 PC 端改成 one-file 打包，程序里出现了
两套"目录"——`%TEMP%\\_MEIxxxx`（解包目录，退出即删）和 exe 所在目录
（用户数据该待的地方）。写错哪个都不会报错：

* 写成 `_MEIPASS` → 用户数据一关程序就没了，而且**当场看不出来**；
* 沿用 `sys.argv[0]` → 数据目录会随"从哪儿双击/当前工作目录"而变，
  于是"我的数据去哪了"取决于启动方式。

所以这里用 monkeypatch 假装自己是冻结进程，把两条都钉住。
"""
from __future__ import annotations

import os
import sys

import pytest

from cardwallet_pc.ui.context import default_data_dir


@pytest.fixture()
def frozen(monkeypatch):
    """假装自己是 PyInstaller 冻结出来的进程。"""
    monkeypatch.setattr(sys, "frozen", True, raising=False)
    return monkeypatch


def test_冻结后数据目录紧邻exe(frozen, tmp_path):
    """exe 在 <tmp>/App/CardWallet.exe → 数据在 <tmp>/App/CardWalletData。"""
    app_dir = tmp_path / "App"
    app_dir.mkdir()
    exe = app_dir / "CardWallet.exe"
    exe.write_bytes(b"MZ")
    frozen.setattr(sys, "executable", str(exe))

    got = default_data_dir()
    assert got == str(app_dir / "CardWalletData")


def test_冻结后不受当前工作目录影响(frozen, tmp_path, monkeypatch):
    """同一个 exe，从不同 cwd 启动，数据目录必须完全一样。"""
    app_dir = tmp_path / "App"
    app_dir.mkdir()
    exe = app_dir / "CardWallet.exe"
    exe.write_bytes(b"MZ")
    frozen.setattr(sys, "executable", str(exe))

    elsewhere = tmp_path / "elsewhere"
    elsewhere.mkdir()
    monkeypatch.chdir(elsewhere)
    first = default_data_dir()

    deeper = elsewhere / "a" / "b"
    deeper.mkdir(parents=True)
    monkeypatch.chdir(deeper)
    second = default_data_dir()

    assert first == second == str(app_dir / "CardWalletData")
    # 而且绝不能落在当前工作目录里
    assert not first.startswith(str(elsewhere))


def test_冻结后不使用_MEIPASS(frozen, tmp_path):
    """`_MEIPASS` 是解包目录、退出即删；往里建数据目录等于丢数据。"""
    app_dir = tmp_path / "App"
    app_dir.mkdir()
    exe = app_dir / "CardWallet.exe"
    exe.write_bytes(b"MZ")
    frozen.setattr(sys, "executable", str(exe))
    meipass = tmp_path / "_MEI123456"
    meipass.mkdir()
    frozen.setattr(sys, "_MEIPASS", str(meipass), raising=False)
    # 故意把 argv[0] 指向解包目录内部，模拟"PyInstaller 改了 argv[0]"
    frozen.setattr(sys, "argv", [str(meipass / "CardWallet.exe")])

    got = default_data_dir()
    assert str(meipass) not in got
    assert got == str(app_dir / "CardWalletData")


def test_开发态用脚本路径(tmp_path, monkeypatch):
    """没冻结时按被执行的脚本走（这时 argv[0] 就是脚本路径）。"""
    monkeypatch.delattr(sys, "frozen", raising=False)
    script = tmp_path / "pc" / "pc_launcher.py"
    script.parent.mkdir()
    script.write_text("", encoding="utf-8")
    monkeypatch.setattr(sys, "argv", [str(script)])

    assert default_data_dir() == str(script.parent / "CardWalletData")


def test_目录名固定叫CardWalletData(tmp_path, frozen):
    """名字是契约的一部分：打包脚本、README、用户手册都按这个名字说话。"""
    exe = tmp_path / "CardWallet.exe"
    exe.write_bytes(b"MZ")
    frozen.setattr(sys, "executable", str(exe))
    assert os.path.basename(default_data_dir()) == "CardWalletData"
