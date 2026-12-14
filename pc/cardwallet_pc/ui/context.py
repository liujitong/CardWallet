"""应用上下文：数据目录、数据库连接、仓储、云备份管理器与界面偏好。

界面各页面只通过这里拿数据，不自己开连接。

## 4.0：这是一个只读客户端

手机是唯一能写数据的端。这里因此只保留**读路径**与**取回备份**：
`CloudBackupManager`（坚果云下载 / 本地文件解密 → 校验 → 原子替换本地库）。
原来的同步协调器、冲突队列与自动同步闸门随跨端同步一起删除。

## 1.3：汇率只实时获取，不再落库

汇率缓存表（`fx_rates` / `fx_pair_states`）随 schema v2 一起删除。汇率现在只有
内存一份（`AppContext.live_rates`），由后台线程按需拉取；取不到就是「缺汇率」，
界面上明确说明，**绝不用旧值冒充**，更绝不按 1:1 折算。
"""
from __future__ import annotations

import json
import os
import sys
import time
from dataclasses import dataclass, field

from PySide6.QtCore import QObject, QThread, Signal

from ..data import db as dbmod
from ..data.repositories import Repository
from ..domain.live_rates import LiveRate, fetch_live_rates
from ..domain.rates import (
    ActivePair, ExchangeRateProvider, FxRuntimeStatus, FxSettings,
)
from ..sync import credentials as creds_mod
from ..sync.manager import CloudBackupManager
from ..sync.webdav import WebDavSettings

APP_NAME = "CardWallet"
DEFAULT_WEBDAV_SERVER = "https://dav.jianguoyun.com/dav/"
DEFAULT_WEBDAV_FOLDER = "CardWallet/Backups"

#: 置 1 时**一律不请求实时汇率**（测试、离线自检、CI 用）。
#:
#: 与当年 `CARDWALLET_DISABLE_AUTO_SYNC` 同一个思路：进程级开关，默认不开。
#: 少了它，跑一次界面冒烟测试就会真去连 exchangerate.dev——既慢又把匿名额度
#: 烧在机器人身上。
LIVE_RATES_DISABLED_ENV = "CARDWALLET_DISABLE_LIVE_RATES"


def live_rates_enabled() -> bool:
    """当前环境是否允许请求实时汇率。"""
    return os.environ.get(LIVE_RATES_DISABLED_ENV, "").strip() not in ("1", "true", "TRUE")


def default_data_dir() -> str:
    """数据只放在 PC 程序运行目录，禁止回退到 AppData 或用户主目录。

    ## 为什么冻结后要用 `sys.executable` 而不是 `sys.argv[0]`

    3.1.2 起 PC 端改为 **one-file** 打包，这时程序里有**两套**"目录"，极易写错：

    * `sys._MEIPASS` —— `%TEMP%\\_MEIxxxx`，**每次启动不同、退出即删**。
      那是 PyInstaller 解包运行时的地方，往里写数据等于一退出就丢。
    * **exe 所在目录** —— 用户把 .exe 放在哪就在哪。这才是用户数据该待的地方。

    `sys.executable` 在冻结态下**始终**是那个 .exe 的真实绝对路径；
    而 `sys.argv[0]` 取决于调用方式（相对路径、快捷方式、从别的 cwd 启动），
    可能只是个相对名，`abspath` 之后会指到当前工作目录上去——
    于是"数据在哪"会随"从哪儿双击"而变。开发态没有 `sys.frozen`，
    继续用 `sys.argv[0]`（这时它就是被执行的脚本路径）。
    """
    if getattr(sys, "frozen", False):
        base = os.path.dirname(os.path.abspath(sys.executable))
    else:
        base = os.path.dirname(os.path.abspath(sys.argv[0]))
    return os.path.join(base, "CardWalletData")


class _RateWorker(QThread):
    """后台拉一次实时汇率。**异常绝不逃逸到界面线程**——网络栈什么都能抛。"""

    done = Signal(object)
    failed = Signal(str)

    def __init__(self, job, parent=None):
        super().__init__(parent)
        self._job = job

    def run(self) -> None:  # noqa: D102
        try:
            self.done.emit(self._job())
        except Exception as exc:  # noqa: BLE001
            self.failed.emit(f"汇率请求异常：{exc}")


@dataclass
class Preferences:
    theme: str = "light"
    font_scale: float = 1.0
    show_full_card_number: bool = False
    mask_card_number: bool = True
    last_page: str = "overview"
    window_size: list[int] = field(default_factory=lambda: [1180, 780])
    webdav_server: str = DEFAULT_WEBDAV_SERVER
    webdav_folder: str = DEFAULT_WEBDAV_FOLDER
    remember_credentials: bool = True
    #: 最近一次取回的备份名与时间，只用于在「数据源」页告诉用户「你看的是哪一份」。
    last_backup_name: str | None = None
    last_sync_at: str | None = None
    #: 汇率数据源（exchangerate.dev）。`fx_settings` 是 `FxSettings.to_json()` 的结果。
    #: 存成 dict 而不是扁平字段，是为了让 domain 层能自己演进字段而不用改这里。
    fx_settings: dict = field(default_factory=dict)

    def to_json(self) -> dict:
        return {
            "theme": self.theme,
            "font_scale": self.font_scale,
            "show_full_card_number": self.show_full_card_number,
            "mask_card_number": self.mask_card_number,
            "last_page": self.last_page,
            "window_size": self.window_size,
            "webdav_server": self.webdav_server,
            "webdav_folder": self.webdav_folder,
            "remember_credentials": self.remember_credentials,
            "last_backup_name": self.last_backup_name,
            "last_sync_at": self.last_sync_at,
            "fx_settings": self.fx_settings,
        }

    @classmethod
    def from_json(cls, data: dict) -> "Preferences":
        pref = cls()
        for key, value in (data or {}).items():
            if hasattr(pref, key):
                setattr(pref, key, value)
        return pref


class AppContext(QObject):
    """全局单例（每个进程一个）。`databaseChanged` 用于页面刷新。"""

    databaseChanged = Signal()
    modeChanged = Signal(str)
    #: 汇率的运行状态变了（后台线程拉取完成 / 配置被改）。
    #:
    #: `FxRuntimeStatus` 是后台线程写的，而界面如果只在 `refresh()` 里重读一次，
    #: 别的页面触发的刷新就不会反映回来——「后台拉取成功了，界面还显示失败」
    #: 正是这么来的。用信号把结论推给界面，而不是让界面去轮询。
    fxStatusChanged = Signal()
    #: 实时汇率更新了一轮（进程内生效，不落库）。概览/资产/汇率走势页据此重算。
    liveRatesChanged = Signal()

    def __init__(self, data_dir: str | None = None):
        super().__init__()
        self.data_dir = data_dir or default_data_dir()
        self.backups_dir = os.path.join(self.data_dir, "backups")
        self.work_dir = os.path.join(self.data_dir, "work")
        self.db_path = os.path.join(self.data_dir, dbmod.APP_DATABASE_NAME)
        for path in (self.data_dir, self.backups_dir, self.work_dir):
            os.makedirs(path, exist_ok=True)

        self.prefs = self._load_prefs()
        self.conn = None
        self.repo: Repository | None = None
        self.open_info: dict = {}
        #: 当前打开的那份库是不是**别人的文件**（只读查看）。
        #: 只读时连 `checkpoint` 都不能跑——它要写 WAL。
        self.read_only = False
        #: 汇率请求的最近结果，只用于界面展示，不落盘。
        self.fx_status = FxRuntimeStatus()
        #: 实时汇率（{币种: LiveRate}，方向「1 外币 = X CNY」）。**只在内存里**，
        #: 重启后重新拉；拿不到的币种不在这个字典里，调用方必须显式处理缺失。
        self.live_rates: dict[str, LiveRate] = {}
        #: 最近一次实时拉取的结论（哪些币种失败 / 数据源不提供），只用于界面说明。
        self.live_rates_errors: list[str] = []
        self.live_rates_unsupported: list[str] = []
        self.manager = CloudBackupManager(self.db_path, self.data_dir)
        self.open_database()

    # ------------------------------------------------------------ 设置

    @property
    def prefs_path(self) -> str:
        return os.path.join(self.data_dir, "settings.json")

    def _load_prefs(self) -> Preferences:
        try:
            with open(self.prefs_path, encoding="utf-8") as fh:
                return Preferences.from_json(json.load(fh))
        except (OSError, ValueError):
            return Preferences()

    def save_prefs(self) -> None:
        tmp = self.prefs_path + ".tmp"
        with open(tmp, "w", encoding="utf-8") as fh:
            json.dump(self.prefs.to_json(), fh, ensure_ascii=False, indent=2)
        os.replace(tmp, self.prefs_path)

    # ------------------------------------------------------------ 数据库

    def open_database(self, path: str | None = None, *, read_only: bool = False) -> dict:
        """打开（必要时创建/迁移）数据库；已有连接先干净关闭。

        [read_only] = True 用于「设置 → 打开本地数据库文件」与 `--db`：
        用户挑的那份文件一个字节都不许动（见 `data.db.connect` 里
        `journal_mode` 那条注释）。本机自己的库仍按读写打开。
        """
        target = path or self.db_path
        if self.conn is not None:
            try:
                self.conn.close()
            except Exception:  # noqa: BLE001
                pass
            self.conn = None
        conn, info = dbmod.open_database(target, backup_dir=self.backups_dir,
                                         read_only=read_only)
        self.conn = conn
        self.repo = Repository(conn)
        self.db_path = target
        self.read_only = bool(read_only)
        self.open_info = info
        self.manager.db_path = target
        self.databaseChanged.emit()
        return info

    def reopen(self) -> dict:
        # 只读打开的库重新载入时**仍然只读**——否则「刷新一下」就把用户那份
        # 备份的 journal_mode 改掉了，而他自己完全不知情。
        if self.read_only:
            return self.open_database(self.db_path, read_only=True)
        dbmod.checkpoint(self.db_path)
        return self.open_database(self.db_path)

    def close(self) -> None:
        if self.conn is not None:
            if not self.read_only:
                try:
                    dbmod.checkpoint(self.db_path)
                except Exception:  # noqa: BLE001
                    pass
            try:
                self.conn.close()
            except Exception:  # noqa: BLE001
                pass
            self.conn = None

    def checkpoint(self) -> None:
        """复制/读取快照前把 WAL 落盘，保证快照自洽。

        只读打开的那份库**不落盘**：checkpoint 是写操作，而那份文件是用户的。
        """
        if self.read_only:
            return
        try:
            dbmod.checkpoint(self.db_path)
        except Exception:  # noqa: BLE001
            pass

    def notify_changed(self) -> None:
        self.databaseChanged.emit()

    # ------------------------------------------------------- 坚果云 WebDAV

    def sync_settings(self) -> WebDavSettings:
        """WebDAV 设置（含凭据）。凭据只从系统钥匙串读，绝不落盘。"""
        creds = creds_mod.CredentialStore().load()
        return WebDavSettings(
            server_url=creds.server_url or self.prefs.webdav_server,
            remote_folder=creds.remote_folder or self.prefs.webdav_folder,
            username=creds.username, app_password=creds.app_password)

    def webdav_settings(self, *, username: str = "", app_password: str = "") -> WebDavSettings:
        """不含凭据的草稿（界面表单用）。"""
        return WebDavSettings(
            server_url=self.prefs.webdav_server,
            remote_folder=self.prefs.webdav_folder,
            username=username,
            app_password=app_password,
        )

    def mark_synced(self, backup_name: str) -> None:
        """记下「当前展示的是哪一份备份、什么时候取回来的」。"""
        self.prefs.last_backup_name = backup_name
        self.prefs.last_sync_at = time.strftime("%Y-%m-%d %H:%M:%S")
        self.save_prefs()

    def last_sync_marker(self) -> tuple[str | None, str | None]:
        return self.prefs.last_backup_name, self.prefs.last_sync_at

    # ------------------------------------------------------------ 汇率

    def fx_settings(self) -> FxSettings:
        """当前汇率数据源配置。读不到就用默认值（启用 + 匿名额度）。"""
        try:
            return FxSettings.from_json(self.prefs.fx_settings)
        except Exception:  # noqa: BLE001 - 配置坏了不能连带界面起不来
            return FxSettings()

    def save_fx_settings(self, settings: FxSettings) -> None:
        self.prefs.fx_settings = settings.to_json()
        self.save_prefs()
        # 配置变了，上一次的结论就不再代表当前配置。不清掉的话，刚把新 Key 填好的
        # 用户会看到上一轮的「API Key 无效」——一条与他此刻状态无关的旧消息。
        self.fx_status.clear()
        self.fxStatusChanged.emit()

    def fx_provider(self) -> ExchangeRateProvider:
        """按当前配置造一个 provider。每次现造，配置改了立刻生效。

        当前环境禁用实时汇率时（`CARDWALLET_DISABLE_LIVE_RATES=1`）返回一个
        `enabled=False` 的 provider：它所有请求都会短路过，**一个字节都不会发出去**。
        """
        settings = self.fx_settings()
        if not live_rates_enabled():
            settings.enabled = False
        return ExchangeRateProvider(settings, status=self.fx_status)

    def live_rates_enabled(self) -> bool:
        """当前环境是否允许请求实时汇率（界面据此说明「为什么没有汇率」）。"""
        return live_rates_enabled()

    # -------------------------------------------------- 实时汇率（不落库）

    def fx_rate_for(self, currency: str) -> LiveRate | None:
        """某个币种的实时汇率（1 外币 = X CNY）。没有就是没有，不猜。"""
        code = (currency or "").strip().upper()
        if code == "CNY":
            return None
        return self.live_rates.get(code)

    def live_rates_map(self) -> dict[str, float]:
        """`{币种: 1 外币折多少 CNY}`，给折算用的浮点视图。CNY 恒为 1。"""
        out = {"CNY": 1.0}
        for code, live in self.live_rates.items():
            if live.rate > 0:
                out[code] = float(live.rate)
        return out

    def refresh_live_rates(self, pairs: list[ActivePair] | None = None,
                           *, wait: bool = False) -> None:
        """实时拉取汇率（后台线程），完成后发 `liveRatesChanged`。

        汇率**只进内存**：不写库、不写 settings.json，进程退出即丢，下次重拉。
        `wait=True` 时在当前线程同步跑完（测试与启动预热用，不依赖事件循环）。
        """
        pairs = self.active_fx_pairs() if pairs is None else list(pairs)
        if not pairs:
            # 没有外币账户/账单：清掉陈旧结论，但不当成错误。
            self.live_rates = {}
            self.live_rates_errors = []
            self.live_rates_unsupported = []
            self.liveRatesChanged.emit()
            return
        if not live_rates_enabled():
            # 测试/离线环境：一次请求都不发，也不留「失败」的假结论。
            self.live_rates = {}
            self.live_rates_errors = []
            self.live_rates_unsupported = []
            self.liveRatesChanged.emit()
            return

        provider = self.fx_provider()

        def job():
            return fetch_live_rates(provider, pairs)

        def done(result):
            # **只保留这一轮真的拿到的币种**：拿不到就当没有，让界面明说「缺汇率」。
            # 若还留着上一次的价，用户会把 3 天前的汇率当成今天的用。
            self.live_rates = dict(result.rates)
            self.live_rates_errors = list(result.errors)
            self.live_rates_unsupported = list(result.unsupported)
            self.liveRatesChanged.emit()
            self.fxStatusChanged.emit()

        if wait:
            try:
                done(job())
            except Exception as exc:  # noqa: BLE001 - 网络栈的异常形态太多了
                self.live_rates_errors = [f"汇率请求异常：{exc}"]
                self.liveRatesChanged.emit()
            return

        worker = _RateWorker(job, self)
        worker.done.connect(done)
        worker.failed.connect(self._on_rate_worker_failed)
        # **必须自己留着引用**：QThread 没有父对象持有时会被垃圾回收，
        # 表现为「点了刷新什么都没发生」——线程还没跑完就没了。
        self._rate_worker = worker
        worker.start()

    def _on_rate_worker_failed(self, reason: str) -> None:
        self.live_rates_errors = [reason]
        self.liveRatesChanged.emit()
        self.fxStatusChanged.emit()

    def active_fx_pairs(self) -> list[ActivePair]:
        """当前库里「需要汇率」的币种对 = 人民币 ↔ 所有外币账户/账单的币种。

        从数据推而不是让用户手填：用户不会记得自己有哪些外币。人民币对人民币
        不产生请求（同币种恒为 1，provider 里已经有短路）。
        """
        try:
            rows = self.conn.execute(
                "SELECT DISTINCT currency FROM account_positions "
                "WHERE currency IS NOT NULL AND currency <> '' "
                # 已删除的头寸不该再产生汇率请求
                "AND deletedAt IS NULL").fetchall()
            currencies = {str(r[0]).strip().upper() for r in rows}
            rows = self.conn.execute(
                "SELECT DISTINCT currency FROM credit_card_statements "
                "WHERE currency IS NOT NULL AND currency <> '' "
                "AND deletedAt IS NULL").fetchall()
            currencies |= {str(r[0]).strip().upper() for r in rows}
        except Exception:  # noqa: BLE001 - 老版本库可能没有这些表
            return []
        base = "CNY"
        pairs = []
        for code in sorted(currencies):
            if code and code != base:
                pairs.append(ActivePair(currency=code, base_currency=base))
        return pairs


__all__ = ["AppContext", "Preferences", "default_data_dir", "APP_NAME"]
