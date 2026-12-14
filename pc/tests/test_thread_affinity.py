"""后台线程与 SQLite 连接：线程亲和性回归。

## 为什么要专门钉这一组

`sqlite3` 连接会记住创建它的线程（默认 `check_same_thread=True`），在另一个线程里
执行语句就抛：

```
ProgrammingError: SQLite objects created in a thread can only be used in that same thread.
```

这个错误有个很坏的性质：**窗口能正常打开、所有常规路径都跑通，只有真的点到那个
后台按钮才炸**。所以常规冒烟测试完全盖不到它。

2026-09-16 的线上表现就是这样：设置页「拉取本机所需币种」把界面线程的 `ctx.conn`
交给了 `Worker(QThread)`，用户点一下就必然收到上面那条报错。

修法是「每条线程一条自己的连接」，**不是** `check_same_thread=False`——那只是把
一次明确报错换成更难查的并发交错。

## 1.3 起汇率不落库之后

汇率改成了「后台线程拉取 → 只进内存」，于是这条亲和性风险的**另一半**也有了新
形态：后台任务**根本不该碰数据库**。因此下面除了继续钉住「界面连接不能跨线程用」，
还钉住「实时汇率拉取全程不执行任何 SQL」——真写了库，说明又有人把汇率塞回了
`fx_rates`（那张表在 schema v2 里已经不存在）。
"""
from __future__ import annotations

import os
import sqlite3
import threading

import pytest

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")

pytest.importorskip("PySide6", reason="PC 端上下文依赖 PySide6")


def _ctx(tmp_path):
    from PySide6.QtWidgets import QApplication

    from cardwallet_pc.ui.context import AppContext

    QApplication.instance() or QApplication([])
    return AppContext(data_dir=str(tmp_path / "CardWallet"))


def _in_thread(fn) -> dict:
    """在**另一个**线程里跑 fn，把结果或异常带回来。"""
    box: dict = {}

    def runner() -> None:
        try:
            box["result"] = fn()
        except BaseException as exc:  # noqa: BLE001 - 测试要看到原样异常
            box["error"] = exc

    thread = threading.Thread(target=runner)
    thread.start()
    thread.join(timeout=30)
    assert not thread.is_alive(), "后台线程没有在 30 秒内结束"
    return box


# --------------------------------------------------------------------- 风险

def test_界面线程的连接不能跨线程使用(tmp_path):
    """先把「为什么不能偷懒」钉住。

    这条用例断言的是**危险本身**。如果哪天有人为了图省事给 `connect()` 加上
    `check_same_thread=False`，这条会变红——那正是提醒他去想清楚：绕过检查不等于
    解决问题，只等于把报错变成偶尔写坏数据。
    """
    ctx = _ctx(tmp_path)
    try:
        box = _in_thread(lambda: ctx.conn.execute("SELECT 1").fetchone())
        assert isinstance(box.get("error"), sqlite3.ProgrammingError), (
            "界面线程的连接竟然能在别的线程里用——线程亲和保护失效了，"
            f"实际结果：{box!r}"
        )
    finally:
        ctx.close()


# ------------------------------------------------------- 实时汇率（不落库）

def test_实时汇率在后台线程拉取且不碰数据库(tmp_path, monkeypatch):
    """后台线程拉汇率：能拿到结果，且**一条 SQL 都不执行**。

    用假 provider 替掉网络，其余（线程、内存落点、信号）全是真实代码。
    """
    from cardwallet_pc.domain.live_rates import LiveRate, LiveRateResult
    from cardwallet_pc.domain.rates import ActivePair, RateQuote

    ctx = _ctx(tmp_path)

    class _StubProvider:
        def rate(self, frm, to, as_of=None):
            # 1 CNY = 7.1 USD → 1 USD = 1/7.1 CNY（方向由 live_rates 负责）
            return RateQuote(frm, to, 7.1, "2026-10-14", "stub")

    try:
        executed: list[str] = []

        class _Spy:
            """包住界面线程的连接，记录有没有人在后台线程里用它。"""

            def execute(self, *args, **kwargs):
                executed.append(str(args[:1]))
                raise AssertionError("实时汇率不该执行任何 SQL")

        monkeypatch.setattr(ctx, "conn", _Spy())
        # 没有外币账户时 `active_fx_pairs` 会走 conn，这里直接给币种对。
        pairs = [ActivePair(currency="USD", base_currency="CNY")]

        box = _in_thread(lambda: _fetch(ctx, _StubProvider(), pairs))
        assert "error" not in box, f"后台线程拉汇率失败：{box.get('error')!r}"
        result = box["result"]
        assert isinstance(result, LiveRateResult)
        assert "USD" in result.rates and not executed, (
            "实时汇率拉取过程中执行了 SQL——汇率又被打回数据库里了")
        assert result.rates["USD"].currency == "USD"
    finally:
        ctx.close()


def _fetch(ctx, provider, pairs):
    """照抄 `AppContext.refresh_live_rates` 的后台部分（不带 Qt 事件循环）。"""
    from cardwallet_pc.domain.live_rates import fetch_live_rates

    return fetch_live_rates(provider, pairs)


def test_实时汇率结果写进内存并发信号(tmp_path, monkeypatch):
    """`refresh_live_rates(wait=True)` 把结果落进 `ctx.live_rates` 并广播信号。"""
    from cardwallet_pc.domain.rates import ActivePair, RateQuote

    # conftest 全局关了实时汇率（测试不联网）；这条要验的正是拉取链路本身，
    # 所以只在这一个用例里把它打开，并用假 provider 替掉网络。
    monkeypatch.setenv("CARDWALLET_DISABLE_LIVE_RATES", "0")

    ctx = _ctx(tmp_path)

    class _StubProvider:
        def rate(self, frm, to, as_of=None):
            return RateQuote(frm, to, 7.1, "2026-10-14", "stub")

    seen: list[int] = []
    ctx.liveRatesChanged.connect(lambda: seen.append(len(ctx.live_rates)))
    try:
        monkeypatch.setattr(ctx, "fx_provider", lambda: _StubProvider())
        monkeypatch.setattr(ctx, "active_fx_pairs",
                            lambda: [ActivePair(currency="USD", base_currency="CNY")])
        ctx.refresh_live_rates(wait=True)

        assert set(ctx.live_rates) == {"USD"}
        # 1/7.1 取倒数：方向必须是「1 外币 = X CNY」
        assert abs(float(ctx.live_rates["USD"].rate) - 1 / 7.1) < 1e-9
        assert seen, "liveRatesChanged 没有发出来，界面不会重算折算"
    finally:
        ctx.close()


def test_v2_库里没有汇率缓存表(tmp_path):
    """schema v2 起 `fx_rates` / `fx_pair_states` 必须不存在。

    这是「不再缓存汇率」在结构上的证据：表没了，想缓存也写不进去。
    """
    ctx = _ctx(tmp_path)
    try:
        names = {row[0] for row in ctx.conn.execute(
            "SELECT name FROM sqlite_master WHERE type = 'table'")}
        assert "fx_rates" not in names, "fx_rates 又回来了"
        assert "fx_pair_states" not in names, "fx_pair_states 又回来了"
    finally:
        ctx.close()
