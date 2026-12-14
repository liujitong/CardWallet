"""界面通用组件：卡片容器、指标块、金额标签、表格助手、提示条。"""
from __future__ import annotations

from decimal import Decimal

from PySide6.QtCore import Qt, QTimer
from PySide6.QtGui import QColor, QFont
from PySide6.QtWidgets import (
    QAbstractItemView, QFrame, QGridLayout, QHBoxLayout, QHeaderView, QLabel,
    QMessageBox, QPushButton, QSizePolicy, QTableWidget, QVBoxLayout, QWidget,
)

from ..domain.money import format_amount, format_debt_display, to_decimal
from ..domain.models import CardLifecycle, StatementStatus
from . import theme

# 金额正负的中文习惯：欠款/支出用暖色（红），结余/资产用绿。
# 注意这与「股票涨红跌绿」无关，是负债语义色。


def _tones() -> dict[str, tuple[str, str]]:
    """徽标/提示条的（底, 字）配色。

    **每次现取**当前调色板，不写成类常量：深色模式下浅底色会变成一块块补丁。
    """
    p = theme.current()
    return {
        "danger": (p.danger_container, p.danger),
        "warning": (p.surface_container_high, p.warning),
        "success": (p.surface_container_high, p.success),
        "neutral": (p.surface_container_high, p.text_muted),
    }


def money_text(value, *, currency: str = "CNY", liability: bool = False) -> str:
    if liability:
        return format_debt_display(value, currency=currency)
    return format_amount(value, currency=currency)


class Card(QFrame):
    """带标题的内容卡片。"""

    def __init__(self, title: str = "", *, subtitle: str = "", parent: QWidget | None = None):
        super().__init__(parent)
        self.setObjectName("Card")
        outer = QVBoxLayout(self)
        outer.setContentsMargins(14, 12, 14, 14)
        outer.setSpacing(10)

        self.header = QWidget(self)
        self.header.setObjectName("CardHeader")
        head = QHBoxLayout(self.header)
        head.setContentsMargins(0, 0, 0, 0)
        head.setSpacing(8)
        self.title_label = QLabel(title, self.header)
        self.title_label.setObjectName("CardTitle")
        head.addWidget(self.title_label)
        if subtitle:
            sub = QLabel(subtitle, self.header)
            sub.setObjectName("Muted")
            head.addWidget(sub)
        head.addStretch(1)
        self.header_layout = head
        outer.addWidget(self.header)

        self.body = QWidget(self)
        self.body_layout = QVBoxLayout(self.body)
        self.body_layout.setContentsMargins(0, 0, 0, 0)
        self.body_layout.setSpacing(8)
        outer.addWidget(self.body)
        self._outer = outer

    def add(self, widget: QWidget) -> QWidget:
        self.body_layout.addWidget(widget)
        return widget

    def add_layout(self, layout) -> None:
        """接受 QLayout 或 QWidget。

        调用方经常把「一行控件」写成带自身布局的 QWidget（如 `_payment_actions()`），
        这里统一兜住——否则 Qt 会以 `addLayout(QWidget)` 报 TypeError。
        """
        if isinstance(layout, QWidget):
            self.body_layout.addWidget(layout)
        else:
            self.body_layout.addLayout(layout)

    def add_header_widget(self, widget: QWidget) -> QWidget:
        self.header_layout.addWidget(widget)
        return widget

    def hide_title(self) -> None:
        self.header.hide()


class Tile(QFrame):
    """指标块：一个大数字 + 一行说明，可带副标题。"""

    def __init__(self, caption: str, value: str = "—", *, note: str = "",
                 parent: QWidget | None = None):
        super().__init__(parent)
        self.setObjectName("Tile")
        layout = QVBoxLayout(self)
        layout.setContentsMargins(14, 12, 14, 12)
        layout.setSpacing(4)
        self.caption = QLabel(caption, self)
        self.caption.setObjectName("TileCaption")
        self.value = QLabel(value, self)
        self.value.setObjectName("TileValue")
        self.value.setTextInteractionFlags(Qt.TextSelectableByMouse)
        self.note = QLabel(note, self)
        self.note.setObjectName("Muted")
        self.note.setWordWrap(True)
        layout.addWidget(self.caption)
        layout.addWidget(self.value)
        layout.addWidget(self.note)
        self.setSizePolicy(QSizePolicy.Preferred, QSizePolicy.Preferred)
        # 无障碍：指标块是「标题 + 数值 + 说明」的复合体，读屏要一次听全，
        # 否则用户只会听到一个孤零零的数字，不知道它是什么。
        self.setAccessibleName(caption)
        self._sync_accessible()

    def _sync_accessible(self) -> None:
        parts = [self.caption.text(), self.value.text()]
        note = self.note.text()
        if note:
            parts.append(note)
        self.setAccessibleDescription("　".join(parts))

    def set_value(self, text: str, *, tone: str = "") -> None:
        self._tone = tone
        self.value.setText(text)
        self._apply_tone()
        self._sync_accessible()

    def _apply_tone(self) -> None:
        palette = theme.current()
        color = {"danger": palette.danger, "success": palette.success,
                 "warning": palette.warning}.get(getattr(self, "_tone", ""))
        self.value.setStyleSheet(f"color: {color};" if color else "")

    def restyle(self) -> None:
        """切主题后重刷内联颜色。由主窗口经 `BasePage.restyle()` 调用。"""
        self._apply_tone()

    def set_note(self, text: str) -> None:
        self.note.setText(text)
        self.note.setVisible(bool(text))
        self._sync_accessible()


class Badge(QLabel):
    """状态徽标：已还清/未还/已注销等。"""

    def __init__(self, text: str = "", tone: str = "neutral", parent: QWidget | None = None):
        super().__init__(text, parent)
        self.setObjectName("Badge")
        self.setAlignment(Qt.AlignCenter)
        self._tone = tone
        self.set_tone(tone)

    def set_tone(self, tone: str) -> None:
        self._tone = tone
        self.restyle()

    def restyle(self) -> None:
        """切主题后重刷配色。"""
        bg, fg = _tones().get(self._tone, _tones()["neutral"])
        self.setStyleSheet(
            f"background: {bg}; color: {fg}; border-radius: 8px; padding: 2px 8px;"
        )


def status_badge(statement) -> Badge:
    mapping = {
        StatementStatus.PAID.value: ("已还清", "success"),
        StatementStatus.PARTIAL.value: ("部分还款", "warning"),
        StatementStatus.UNPAID.value: ("未还", "danger"),
    }
    text, tone = mapping.get(statement.status, (statement.status, "neutral"))
    return Badge(text, tone)


def lifecycle_badge(card) -> Badge:
    if card.lifecycleStatus == CardLifecycle.CANCELLED.value:
        return Badge("已注销", "neutral")
    return Badge("使用中", "success")


class MoneyLabel(QLabel):
    """金额标签，支持「欠款负数展示」与多币种。"""

    def __init__(self, value=None, *, currency: str = "CNY", liability: bool = False,
                 parent: QWidget | None = None):
        super().__init__(parent)
        self._currency = currency
        self._liability = liability
        self.setAlignment(Qt.AlignRight | Qt.AlignVCenter)
        self.set_value(value)

    def set_value(self, value, *, currency: str | None = None,
                  liability: bool | None = None) -> None:
        if currency is not None:
            self._currency = currency
        if liability is not None:
            self._liability = liability
        self.setText(money_text(value, currency=self._currency,
                                liability=self._liability))


def make_table(headers: list[str], *, stretch_col: int = -1,
               sortable: bool = True, accessible_name: str = "") -> QTableWidget:
    table = QTableWidget(0, len(headers))
    table.setHorizontalHeaderLabels(headers)
    # M3 的数据表不用斑马纹：它会盖掉行底线，而行底线才是 M3 的分隔手段。
    table.setAlternatingRowColors(False)
    table.setSelectionBehavior(QAbstractItemView.SelectRows)
    table.setSelectionMode(QAbstractItemView.SingleSelection)
    table.setEditTriggers(QAbstractItemView.NoEditTriggers)
    table.verticalHeader().setVisible(False)
    table.setWordWrap(False)
    if sortable:
        table.setSortingEnabled(True)
    # 无障碍：读屏软件靠这个名字区分满屏的「表格」。列名是最有信息量的描述。
    table.setAccessibleName(accessible_name or ("表格：" + "、".join(headers)))
    table.setAccessibleDescription(f"共 {len(headers)} 列。表头：" + "、".join(headers))
    header = table.horizontalHeader()
    header.setSectionResizeMode(QHeaderView.ResizeToContents)
    if 0 <= stretch_col < len(headers):
        header.setSectionResizeMode(stretch_col, QHeaderView.Stretch)
    return table


def readonly_item(text: str, *, align_right: bool = False, tooltip: str = "",
                  color: str | None = None):
    from PySide6.QtWidgets import QTableWidgetItem

    item = QTableWidgetItem(text)
    if align_right:
        item.setTextAlignment(Qt.AlignRight | Qt.AlignVCenter)
    if tooltip:
        item.setToolTip(tooltip)
    if color:
        item.setForeground(QColor(color))
    item.setFlags(Qt.ItemIsEnabled | Qt.ItemIsSelectable)
    return item


def set_row(table: QTableWidget, row: int, values: list) -> None:
    """values 元素可以是 str，也可以是 (text, align_right, color, tooltip)。"""
    for col, raw in enumerate(values):
        if isinstance(raw, tuple):
            text, align_right, color, tooltip = (list(raw) + [None] * 4)[:4]
            item = readonly_item(str(text), align_right=bool(align_right),
                                 tooltip=tooltip or "", color=color)
        else:
            item = readonly_item(str(raw))
        table.setItem(row, col, item)


def button(text: str, *, primary: bool = False, danger: bool = False,
           on_click=None, tooltip: str = "", accessible_name: str = "") -> QPushButton:
    btn = QPushButton(text)
    if primary:
        btn.setObjectName("Primary")
    elif danger:
        btn.setObjectName("Danger")
    if tooltip:
        btn.setToolTip(tooltip)
    # 无障碍：危险操作要让读屏用户也听得出后果，不能只靠红色
    btn.setAccessibleName(accessible_name or text)
    if danger:
        btn.setAccessibleDescription(f"危险操作：{text}")
    if on_click is not None:
        btn.clicked.connect(on_click)
    return btn


def row_actions(*buttons: QPushButton) -> QWidget:
    holder = QWidget()
    layout = QHBoxLayout(holder)
    layout.setContentsMargins(0, 0, 0, 0)
    layout.setSpacing(6)
    for btn in buttons:
        layout.addWidget(btn)
    layout.addStretch(1)
    return holder


def grid(widgets: list[QWidget], columns: int = 4, *, hgap: int = 12,
         vgap: int = 12) -> QWidget:
    holder = QWidget()
    layout = QGridLayout(holder)
    layout.setContentsMargins(0, 0, 0, 0)
    layout.setHorizontalSpacing(hgap)
    layout.setVerticalSpacing(vgap)
    for index, widget in enumerate(widgets):
        layout.addWidget(widget, index // columns, index % columns)
    for col in range(columns):
        layout.setColumnStretch(col, 1)
    return holder


def hline() -> QFrame:
    line = QFrame()
    line.setFrameShape(QFrame.HLine)
    line.setFrameShadow(QFrame.Plain)
    line.setStyleSheet(f"color: {theme.current().outline_variant};")
    line.setFixedHeight(1)
    return line


# ------------------------------------------------------------------ 提示

def info(parent, text: str, title: str = "提示") -> None:
    QMessageBox.information(parent, title, text)


def warn(parent, text: str, title: str = "注意") -> None:
    QMessageBox.warning(parent, title, text)


def error(parent, text: str, title: str = "出错了") -> None:
    QMessageBox.critical(parent, title, text)


def confirm(parent, text: str, title: str = "请确认") -> bool:
    return QMessageBox.question(
        parent, title, text,
        QMessageBox.Yes | QMessageBox.No, QMessageBox.No,
    ) == QMessageBox.Yes


class Toast(QLabel):
    """右下角浮层提示，3 秒后自动消失。"""

    def __init__(self, parent: QWidget, text: str, *, tone: str = "neutral"):
        super().__init__(parent)
        bg, fg = _tones().get(tone, _tones()["neutral"])
        self.setStyleSheet(
            f"background: {bg}; color: {fg}; border: 1px solid {fg};"
            f"border-radius: 8px; padding: 8px 14px; font-weight: 600;"
        )
        self.setText(text)
        self.setAlignment(Qt.AlignCenter)
        self.adjustSize()
        self.move(max(10, parent.width() - self.width() - 24),
                  max(10, parent.height() - self.height() - 24))
        self.raise_()
        self.show()
        QTimer.singleShot(3000, self.deleteLater)


def toast(parent: QWidget, text: str, *, tone: str = "neutral") -> None:
    Toast(parent.window() if parent else parent, text, tone=tone)


# ------------------------------------------------------------- 汇率折算

def fx_rate_map(repo, live_rates: dict | None = None,
                base: str = "CNY") -> dict[str, Decimal]:
    """取各币种对人民币的最新**估值中间价**，用于把多币种折算成人民币汇总。

    只用估值口径：银行现汇卖出价是「买外币的价」，拿它折算净资产会把成本口径
    混进资产口径里（用户在 2.9 明确要求过两个口径不能混算）。
    返回 {币种: 每一单位外币折多少人民币}；CNY 恒为 1。

    两个来源的**方向相反**，落进同一个 map 前必须都归一到「1 外币折多少 CNY」：

    * 实时汇率（`live_rates`，1.3 起的第一来源）：现场从 exchangerate.dev 拉，
      进程内有效，**不落库**。取不到的币种这里就没有，绝不用旧值冒充；
    * `bank_fx_quotes.normalizedRate`：Android 的中行牌价抓下来就除以报价单位，
      存的就是「1 外币折多少 CNY」（见 `BocSpotSellSource`），直接用；实时汇率
      缺失时它顶上——它记的是「用户自己导进来的银行牌价」，比编一个数强。

    实时汇率内部同样做过一次取倒数（数据源给的是「1 CNY = X 外币」），见
    `domain/live_rates.py`。历史上把 `fx_rates` 的「1 CNY 换多少外币」直接当
    乘数用，于是 2,900 JPY 被乘上 23.21 变成 ¥67,314——汇率显示是对的，
    折算是反的。
    """
    from ..domain.models import FxQuoteType

    rates: dict[str, Decimal] = {base: Decimal(1)}
    for code, rate in (live_rates or {}).items():
        value = to_decimal(rate)
        if value and value > 0:
            rates[code] = value
    rows = repo.conn.execute(
        """SELECT foreignCurrency, normalizedRate, quoteType, quotedAt
           FROM bank_fx_quotes WHERE baseCurrency = ?
           ORDER BY quotedAt DESC""",
        (base,),
    ).fetchall()
    for row in rows:
        code = row["foreignCurrency"]
        if code in rates:
            continue
        if row["quoteType"] != FxQuoteType.VALUATION_MID.value:
            continue
        rate = to_decimal(row["normalizedRate"])
        if rate and rate > 0:
            rates[code] = rate
    return rates


def convert_to_base(amount, currency: str, rates: dict[str, Decimal]) -> Decimal | None:
    """折算成人民币；缺汇率返回 None，由调用方明确提示「未折算」。"""
    value = to_decimal(amount)
    if value is None:
        return None
    if currency == "CNY":
        return value
    rate = rates.get(currency)
    if rate is None:
        return None
    return value * rate


def hero_font(label: QLabel, *, size: int = 26) -> None:
    font = QFont(label.font())
    font.setPointSize(size)
    font.setBold(True)
    label.setFont(font)
