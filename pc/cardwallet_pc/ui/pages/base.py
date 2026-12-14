"""页面基类：统一标题栏、滚动内容区、刷新钩子。

页面数据一律通过 `self.repo` 读取；写操作完成后调用 `self.ctx.notify_changed()`，
主窗口会把信号广播给所有页面重新拉数。

## 后台任务

网络/长任务一律走 `self._run(job, message, on_done=...)`：它在 `Worker` 线程里跑
`job`，完成后在**界面线程**回调 `on_done(payload)`。各页自己另起线程是老问题——
每页一套线程管理，就会出现「有的页转圈有的页不转」「异常把线程静默杀死」。
"""
from __future__ import annotations

from PySide6.QtCore import Qt, QThread, Signal
from PySide6.QtWidgets import (
    QApplication, QHBoxLayout, QLabel, QScrollArea, QVBoxLayout, QWidget,
)

from ..common import error, toast


class Worker(QThread):
    """把 `fn()` 丢到后台线程跑。异常**绝不逃逸到界面线程**。

    `done(ok, message, payload)`：失败时 `ok=False` 且 `message` 已经是给人看的
    一句话；成功时 `message` 固定为 "完成"（调用方用自己的提示语覆盖它）。
    """

    done = Signal(bool, str, object)

    def __init__(self, fn, parent=None):
        super().__init__(parent)
        self.fn = fn

    def run(self) -> None:  # noqa: D102
        try:
            payload = self.fn()
        except Exception as exc:  # noqa: BLE001 - 兜底，别让线程静默死掉
            self.done.emit(False, f"{type(exc).__name__}: {exc}", None)
        else:
            self.done.emit(True, "完成", payload)


class BasePage(QWidget):
    title = "页面"
    subtitle = ""

    def __init__(self, ctx, parent: QWidget | None = None):
        super().__init__(parent)
        self.ctx = ctx
        self._built = False

        root = QVBoxLayout(self)
        root.setContentsMargins(18, 16, 18, 16)
        root.setSpacing(12)

        head = QHBoxLayout()
        head.setSpacing(10)
        title_box = QVBoxLayout()
        title_box.setSpacing(2)
        self.title_label = QLabel(self.title, self)
        self.title_label.setObjectName("PageTitle")
        title_box.addWidget(self.title_label)
        # 无障碍：整页作为一个区域朗读，名字就是分区名
        self.setAccessibleName(self.title)
        if self.subtitle:
            self.sub_label = QLabel(self.subtitle, self)
            self.sub_label.setObjectName("Muted")
            self.sub_label.setWordWrap(True)
            title_box.addWidget(self.sub_label)
        head.addLayout(title_box)
        head.addStretch(1)
        self.actions = QHBoxLayout()
        self.actions.setSpacing(6)
        head.addLayout(self.actions)
        root.addLayout(head)

        self.scroll = QScrollArea(self)
        self.scroll.setWidgetResizable(True)
        self.scroll.setFrameShape(QScrollArea.NoFrame)
        self.content = QWidget(self.scroll)
        self.content_layout = QVBoxLayout(self.content)
        self.content_layout.setContentsMargins(0, 0, 0, 0)
        self.content_layout.setSpacing(12)
        self.scroll.setWidget(self.content)
        root.addWidget(self.scroll, 1)

    # -------------------------------------------------------------- 生命周期

    @property
    def repo(self):
        return self.ctx.repo

    def add_action(self, widget: QWidget) -> QWidget:
        self.actions.addWidget(widget)
        return widget

    def build(self) -> None:  # pragma: no cover - 子类实现
        """首次显示前构建控件。只调用一次。"""

    def refresh(self) -> None:
        """重新拉取数据。默认什么都不做。"""

    def on_show(self) -> None:
        """切到本页时触发。默认等价于 refresh。"""
        self.refresh()

    def restyle(self) -> None:
        """切主题后重刷内联颜色。

        QSS 能覆盖绝大多数控件，但**写进 widget 级 `setStyleSheet` 的颜色不会**
        （widget 级优先于 app 级）。徽标、指标块、图表都是那样上色的，所以由主窗口
        在切主题后统一调到这里，逐个子控件问一遍「你有没有需要重刷的颜色」。
        这也比让每个控件自己监听 `StyleChange` 安全：在 `StyleChange` 处理函数里
        再 `setStyleSheet` 会再次触发 `StyleChange`。
        """
        for widget in self.findChildren(QWidget):
            hook = getattr(widget, "restyle", None)
            if callable(hook):
                hook()
        hook = getattr(self, "_restyle_own", None)
        if callable(hook):
            hook()

    def ensure_built(self) -> None:
        if not self._built:
            self._built = True
            self.build()

    # ------------------------------------------------------------ 后台任务

    def _run(self, job, message: str, on_done=None) -> None:
        """在后台线程跑 `job`，完成后在界面线程回调 `on_done(payload)`。

        失败只弹一句人话，**不把 traceback 甩给用户**；成功时若调用方没给
        `on_done`，就用 `message` 当 toast。等待光标由这里统一接管，各页不用
        再各自 `setOverrideCursor`——漏一处就是「点了没反应」。
        """
        QApplication.setOverrideCursor(Qt.WaitCursor)
        self._worker = Worker(job, self)
        self._pending_message = message

        def finished(ok, text, payload):
            QApplication.restoreOverrideCursor()
            if not ok:
                error(self, text)
                return
            if on_done is not None:
                on_done(payload)
                return
            # 没有回调时把 job 的返回值当提示语——后台任务常返回一句比
            # 「正在…」更具体的结论（例如「连接成功，远端目录已就绪」）。
            toast(self, payload if isinstance(payload, str) and payload else message,
                  tone="success")

        self._worker.done.connect(finished)
        self._worker.start()

    def showEvent(self, event) -> None:  # noqa: N802 - Qt 命名
        super().showEvent(event)

    def add(self, widget: QWidget, stretch: int = 0) -> QWidget:
        self.content_layout.addWidget(widget, stretch)
        return widget

    def add_stretch(self) -> None:
        self.content_layout.addStretch(1)

    def clear_content(self) -> None:
        while self.content_layout.count():
            item = self.content_layout.takeAt(0)
            widget = item.widget()
            if widget is not None:
                widget.setParent(None)
                widget.deleteLater()

    @staticmethod
    def muted(text: str, parent: QWidget | None = None) -> QLabel:
        label = QLabel(text, parent)
        label.setObjectName("Muted")
        label.setWordWrap(True)
        label.setTextInteractionFlags(Qt.TextSelectableByMouse)
        return label

    @staticmethod
    def empty_hint(text: str) -> QLabel:
        label = QLabel(text)
        label.setObjectName("Muted")
        label.setAlignment(Qt.AlignCenter)
        label.setMinimumHeight(80)
        label.setWordWrap(True)
        return label


class PlaceholderPage(BasePage):
    """尚未实现的页面：明确说明现状，绝不假装有功能。"""

    def __init__(self, ctx, title: str, note: str, parent: QWidget | None = None):
        self.title = title
        self.subtitle = ""
        self._note = note
        super().__init__(ctx, parent)

    def build(self) -> None:
        self.add(self.empty_hint(self._note))
