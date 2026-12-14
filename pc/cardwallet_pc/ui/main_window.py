"""主窗口：Material 风格的导航外壳 + 9 个业务页面。

## 导航只有一条路径

3.x 里这里是**双壳**：能装上 `qfluentwidgets` 就用它的 `NavigationInterface`，
装不上就退回原生 `QListWidget`。两条路径的选中行为还不一样（Fluent 的
`setCurrentItem` 不发 `onClick`，原生 `setCurrentRow` 会发 `currentRowChanged`），
于是每个动作都要在两边各写一遍。

4.0 删掉了 `qfluentwidgets`（它是 GPLv3，而且「装不上就静默降级」意味着
打包漏收依赖时界面会悄悄变朴素、不报错）。原生 `QListWidget` 那条降级路径
**扶正为唯一路径**——它本来就写好了、能跑，且样式完全由 `theme.py` 的 QSS 控制。
"""
from __future__ import annotations

import os

from PySide6.QtCore import QSize, Qt
from PySide6.QtGui import QAction, QKeySequence
from PySide6.QtWidgets import (
    QAbstractItemView, QApplication, QLabel, QListWidget, QListWidgetItem,
    QMainWindow, QSplitter, QStackedWidget, QToolBar, QVBoxLayout, QWidget,
)

from .. import __version__
from . import icons, theme
from .common import toast
from .context import AppContext
from .pages import PAGES, PAGE_KEYS, PAGE_TITLES


class MainWindow(QMainWindow):
    def __init__(self, ctx: AppContext):
        super().__init__()
        self.ctx = ctx
        self.setWindowTitle(f"CardWallet（PC）{__version__}")
        self.resize(*(ctx.prefs.window_size or [1180, 780]))
        self.setMinimumSize(900, 620)

        # 跨页跳转：让页面只依赖 ctx，不必知道主窗口长什么样
        ctx.navigate = self.navigate

        splitter = QSplitter(Qt.Horizontal, self)
        splitter.setChildrenCollapsible(False)

        #: 当前分区。刻意自己维护一份：`QListWidget` 的 currentRow 读得到，
        #: 但自己在 `navigate()` 里记一份能让「程序化跳转」与「用户点击」走
        #: 完全相同的状态更新路径，不存在只更新了一半的中间态。
        self._current_key: str | None = None

        self.nav_list = QListWidget(splitter)
        self.nav_list.setObjectName("Nav")
        self.nav_list.setFixedWidth(200)
        self.nav_list.setIconSize(QSize(20, 20))
        self.nav_list.setVerticalScrollMode(QAbstractItemView.ScrollPerPixel)
        self.nav_list.setHorizontalScrollBarPolicy(Qt.ScrollBarAlwaysOff)
        self.nav_list.currentRowChanged.connect(self._on_nav_changed)
        self.nav_widget: QWidget = self.nav_list

        right = QWidget(splitter)
        right_layout = QVBoxLayout(right)
        right_layout.setContentsMargins(0, 0, 0, 0)
        right_layout.setSpacing(0)

        self.banner = QLabel("", right)
        self.banner.setObjectName("Banner")
        self.banner.setWordWrap(True)
        self.banner.hide()
        right_layout.addWidget(self.banner)

        self.stack = QStackedWidget(right)
        right_layout.addWidget(self.stack, 1)

        splitter.addWidget(self.nav_widget)
        splitter.addWidget(right)
        splitter.setStretchFactor(0, 0)
        splitter.setStretchFactor(1, 1)
        self.setCentralWidget(splitter)

        self._pages: dict[str, QWidget] = {}
        for key, title, cls in PAGES:
            item = QListWidgetItem(title, self.nav_list)
            item.setData(Qt.UserRole, key)
            item.setToolTip(title)
            page = cls(ctx, self.stack)
            page.ensure_built()
            self._pages[key] = page
            self.stack.addWidget(page)

        # 键盘导航：Tab 从左侧导航进到页面内容，而不是在导航里绕圈出不去
        QWidget.setTabOrder(self.nav_widget, self.stack)
        self.nav_widget.setAccessibleName("主导航")
        self.nav_widget.setAccessibleDescription(
            "上下方向键切换分区，回车进入。共 " + str(len(PAGES)) + " 个分区。")

        self._build_toolbar()
        self.statusBar().showMessage(self._status_text())

        ctx.databaseChanged.connect(self._refresh_all)
        ctx.modeChanged.connect(self._apply_theme)
        # 实时汇率拉完一轮就重算各页折算：汇率是内存态，页面不重刷就会一直用
        # 启动时的旧结论（或者干脆没有），用户看到的总额对不上「汇率走势」页。
        ctx.liveRatesChanged.connect(self._refresh_all)

        self._apply_theme(ctx.prefs.theme)
        self.navigate(ctx.prefs.last_page if ctx.prefs.last_page in PAGE_KEYS else "overview")

        if ctx.open_info.get("action") == "created":
            self.banner.setText("已新建空数据库。"
                                "请到「数据源」下载手机上传的加密备份，或在手机上导出后"
                                "用「打开本地备份文件…」载入。")
            self.banner.show()

        # 启动即拉一次实时汇率（后台线程，不阻塞界面）。没有外币账户/账单时
        # `active_fx_pairs()` 为空，一次请求都不会发。
        ctx.refresh_live_rates()

    # ------------------------------------------------- 导航状态（对外只读）

    @property
    def nav(self) -> QWidget:
        """导航控件本体。**只用来做尺寸/无障碍这类通用操作**。"""
        return self.nav_widget

    def nav_count(self) -> int:
        """导航项数量。必须等于页面数。"""
        return self.nav_list.count()

    def nav_current_key(self) -> str | None:
        """当前选中的分区 key。取不到返回 None。"""
        return self._current_key

    def nav_current_index(self) -> int:
        """当前选中的分区下标，未选中或取不到返回 -1。"""
        key = self._current_key
        return PAGE_KEYS.index(key) if key in PAGE_KEYS else -1

    # ------------------------------------------------------------------

    def _build_toolbar(self) -> None:
        bar = QToolBar("主工具栏", self)
        bar.setMovable(False)
        self.addToolBar(bar)

        act_reload = QAction("重新载入", self)
        act_reload.setShortcut(QKeySequence("Ctrl+R"))
        act_reload.triggered.connect(self._reload)
        bar.addAction(act_reload)

        act_backup = QAction("本地快照", self)
        act_backup.setShortcut(QKeySequence("Ctrl+B"))
        act_backup.setToolTip("把当前数据库在 backups/ 下复制一份带时间戳的副本")
        act_backup.triggered.connect(self._quick_backup)
        bar.addAction(act_backup)

        act_theme = QAction("切换主题", self)
        act_theme.setShortcut(QKeySequence("Ctrl+D"))
        act_theme.triggered.connect(self._toggle_theme)
        bar.addAction(act_theme)

        act_source = QAction("数据源", self)
        act_source.triggered.connect(lambda: self.navigate("settings"))
        bar.addAction(act_source)

        self.toolbar_status = QLabel("", self)
        self.toolbar_status.setObjectName("Muted")
        bar.addWidget(self.toolbar_status)

    def _status_text(self) -> str:
        info = self.ctx.open_info or {}
        return (f"{os.path.basename(self.ctx.db_path)}　"
                f"user_version={info.get('to', '?')}　"
                f"{os.path.dirname(self.ctx.db_path)}")

    # ------------------------------------------------------------------

    def navigate(self, key: str, ref_id: int | None = None) -> None:
        if key not in self._pages:
            return
        row = PAGE_KEYS.index(key)
        self._current_key = key
        # `setCurrentRow` 会同步发出 `currentRowChanged` 又回到 `_on_nav_changed`，
        # 但那时 `_current_key` 已经等于 key、行号也没变，所以第二次进来会直接
        # 命中下面的早退条件，不会递归。这个前提别改掉。
        if self.nav_list.currentRow() != row:
            self.nav_list.setCurrentRow(row)
        self.stack.setCurrentIndex(row)
        self.ctx.prefs.last_page = key
        try:
            self.ctx.save_prefs()
        except OSError:
            pass
        page = self._pages[key]
        try:
            page.refresh()
            page.on_show()
        except Exception as exc:  # noqa: BLE001 - 单页出错不能拖垮整个窗口
            toast(self, f"「{PAGE_TITLES.get(key, key)}」刷新失败：{exc}", tone="danger")
        if ref_id is not None:
            focus = getattr(page, "focus_ref", None)
            if callable(focus):
                focus(ref_id)

    def _on_nav_changed(self, row: int) -> None:
        if row < 0:
            return
        key = PAGE_KEYS[row]
        if key == self._current_key:
            return
        self.navigate(key)

    def _refresh_all(self) -> None:
        for page in self._pages.values():
            try:
                page.refresh()
            except Exception as exc:  # noqa: BLE001
                toast(self, f"刷新失败：{exc}", tone="danger")
        self.statusBar().showMessage(self._status_text())
        try:
            self.toolbar_status.setText(self._status_text())
        except Exception:  # noqa: BLE001
            pass

    # ------------------------------------------------------------------

    def _apply_theme(self, mode: str) -> None:
        app = QApplication.instance()
        if app is None:
            return
        p = theme.palette(mode)
        # 先告诉 theme 当前是哪套调色板：Badge / Tile / charts / calendar 这些
        # 把颜色写进 widget 级 setStyleSheet 的地方，只能从这里取色。
        theme.set_current(p)
        app.setStyleSheet(theme.stylesheet(p, scale=float(self.ctx.prefs.font_scale or 1.0)))
        # 图标的颜色是烘进 QPixmap 的（QSS 不能给 QIcon 重新着色），必须重建。
        for row, (key, _title, _cls) in enumerate(PAGES):
            item = self.nav_list.item(row)
            if item is not None:
                item.setIcon(icons.icon(key, p.on_surface_variant, p.primary))
        # 写进 widget 级 setStyleSheet 的颜色（徽标、指标块、图表）不会被上面的
        # QSS 覆盖，得让每一页自己重刷一遍。
        for page in self._pages.values():
            hook = getattr(page, "restyle", None)
            if callable(hook):
                try:
                    hook()
                except Exception:  # noqa: BLE001 - 单页重刷失败不该中断切主题
                    pass

    def _toggle_theme(self) -> None:
        self.ctx.prefs.theme = "dark" if self.ctx.prefs.theme != "dark" else "light"
        self.ctx.save_prefs()
        self._apply_theme(self.ctx.prefs.theme)

    def _reload(self) -> None:
        try:
            self.ctx.reopen()
        except Exception as exc:  # noqa: BLE001
            toast(self, f"重新载入失败：{exc}", tone="danger")
            return
        self.banner.hide()
        toast(self, "已重新载入数据库", tone="success")

    def _quick_backup(self) -> None:
        """在本地留一份带时间戳的 SQLite 副本（不含加密，仅防手滑）。"""
        import shutil
        import time

        self.ctx.checkpoint()
        stamp = time.strftime("%Y%m%d-%H%M%S")
        target = os.path.join(self.ctx.backups_dir, f"manual-{stamp}.db")
        try:
            shutil.copy2(self.ctx.db_path, target)
        except OSError as exc:
            toast(self, f"备份失败：{exc}", tone="danger")
            return
        toast(self, f"已备份到 backups/{os.path.basename(target)}", tone="success")

    def closeEvent(self, event) -> None:  # noqa: N802 - Qt 命名
        try:
            self.ctx.prefs.window_size = [self.width(), self.height()]
            self.ctx.save_prefs()
            self.ctx.close()
        except Exception:  # noqa: BLE001
            pass
        super().closeEvent(event)
