"""轻量 Qt 图表；不引入 Matplotlib/Pandas，保持 PC 安装包体积。

颜色一律从 `theme.current()` 取：这些控件用 QPainter 上色，QSS 管不到它们，
硬编码的浅色在深色模式下会变成一块块刺眼的补丁。
"""
from __future__ import annotations

from PySide6.QtCore import QRectF, Qt
from PySide6.QtGui import QColor, QFontMetrics, QPainter, QPainterPath, QPen
from PySide6.QtWidgets import QWidget

from . import cardface, theme


class MonthlyBarChart(QWidget):
    def __init__(self, parent=None):
        super().__init__(parent)
        self.values: list[tuple[str, float]] = []
        self.setMinimumHeight(210)
        self.setAccessibleName("历月账单金额柱状图")

    def set_values(self, values) -> None:
        self.values = [(str(label), float(value)) for label, value in values]
        self.update()

    def paintEvent(self, _event) -> None:  # noqa: N802
        palette = theme.current()
        p = QPainter(self)
        p.setRenderHint(QPainter.Antialiasing)
        rect = self.rect().adjusted(42, 16, -16, -34)
        if not self.values or max((v for _, v in self.values), default=0) <= 0:
            p.setPen(QColor(palette.text_muted))
            p.drawText(self.rect(), Qt.AlignCenter, "暂无账单数据")
            return
        maximum = max(v for _, v in self.values)
        slot = rect.width() / len(self.values)
        bar_w = max(12.0, slot * .56)
        p.setPen(QPen(QColor(palette.outline_variant), 1))
        p.drawLine(rect.bottomLeft(), rect.bottomRight())
        fm = QFontMetrics(p.font())
        for i, (label, value) in enumerate(self.values):
            height = rect.height() * value / maximum
            x = rect.left() + i * slot + (slot - bar_w) / 2
            bar = QRectF(x, rect.bottom() - height, bar_w, height)
            p.setBrush(QColor(palette.chart_1))
            p.setPen(Qt.NoPen)
            p.drawRoundedRect(bar, 4, 4)
            p.setPen(QColor(palette.text_muted))
            p.drawText(QRectF(rect.left() + i * slot, rect.bottom() + 6, slot, 20),
                       Qt.AlignHCenter | Qt.AlignTop, label[-5:])
            amount = f"{value / 10000:.1f}万" if value >= 10000 else f"{value:.0f}"
            p.drawText(QRectF(x - slot * .2, max(0, bar.top() - fm.height() - 2),
                              bar_w + slot * .4, fm.height()), Qt.AlignCenter, amount)


class BalancePieChart(QWidget):
    def __init__(self, parent=None):
        super().__init__(parent)
        self.assets = 0.0
        self.liabilities = 0.0
        self.setMinimumHeight(210)
        self.setAccessibleName("资产与负债占比饼图")

    def set_values(self, assets, liabilities) -> None:
        self.assets, self.liabilities = max(0.0, float(assets)), max(0.0, float(liabilities))
        self.update()

    def paintEvent(self, _event) -> None:  # noqa: N802
        palette = theme.current()
        p = QPainter(self)
        p.setRenderHint(QPainter.Antialiasing)
        total = self.assets + self.liabilities
        if total <= 0:
            p.setPen(QColor(palette.text_muted))
            p.drawText(self.rect(), Qt.AlignCenter, "暂无资产负债数据")
            return
        side = min(self.height() - 34, self.width() * .55)
        pie = QRectF(16, 16, side, side)
        asset_span = int(5760 * self.assets / total)
        p.setPen(Qt.NoPen)
        p.setBrush(QColor(palette.success))
        p.drawPie(pie, 90 * 16, -asset_span)
        p.setBrush(QColor(palette.danger))
        p.drawPie(pie, 90 * 16 - asset_span, -(5760 - asset_span))
        x = pie.right() + 18
        p.setPen(QColor(palette.success))
        p.drawText(QRectF(x, 45, self.width() - x, 28), Qt.AlignLeft,
                   f"资产 {self.assets / total:.1%}")
        p.setPen(QColor(palette.danger))
        p.drawText(QRectF(x, 82, self.width() - x, 28), Qt.AlignLeft,
                   f"负债 {self.liabilities / total:.1%}")


class HBarChart(QWidget):
    """横向条形图：每行一个机构，左侧是它的银行 Logo，右侧是金额。

    这是「资产构成」的主力视图——把 logo 和金额放在同一行，比一张只有数字的
    表格更能一眼看出「钱主要在哪几家」。

    Logo 走与卡面相同的三态回退（BLOB → SVG → 品牌色文字），所以自带图片的银行
    在这里就是真图标，没图的也不会空一块。
    """

    #: 每行的固定高度（Logo 牌需要 34px 才不会挤）
    ROW_H = 48
    LABEL_W = 150.0
    AMOUNT_W = 110.0
    LOGO_H = 26.0

    def __init__(self, parent=None):
        super().__init__(parent)
        self._rows: list[tuple[str, object, float, str]] = []
        self.setAccessibleName("按机构的资产构成条形图")

    def set_values(self, rows) -> None:
        """rows: [(显示名, Bank|None, 金额, 金额文本)]，调用方已按金额降序排好。

        金额在这里统一转成 `float`：调用方传的是 `Decimal`（`format_amount` 的入参
        就是它），而 `paintEvent` 里要做 `float * Decimal` 的乘法——
        Python 不支持这个组合，会抛 `TypeError`，而 QPainter 的绘制回调里抛异常
        只会让整个控件画不出来（异常在 Qt 的事件循环里被吞成一行 stderr），
        表现为「这一块是空白」。在入口处转一次最省事。
        """
        self._rows = [(name, bank, abs(float(amount)), text)
                      for name, bank, amount, text in rows]
        self.setMinimumHeight(max(120, self.ROW_H * len(self._rows) + 16))
        self.update()

    def restyle(self) -> None:
        self.update()

    def paintEvent(self, _event) -> None:  # noqa: N802
        palette = theme.current()
        p = QPainter(self)
        p.setRenderHint(QPainter.Antialiasing)
        p.setRenderHint(QPainter.SmoothPixmapTransform)
        if not self._rows:
            p.setPen(QColor(palette.text_muted))
            p.drawText(self.rect(), Qt.AlignCenter, "暂无数据")
            return
        maximum = max((abs(amount) for _, _, amount, _ in self._rows), default=0.0) or 1.0
        fm = QFontMetrics(p.font())
        track_left = self.LABEL_W + 10
        track_right = max(track_left + 40, self.width() - self.AMOUNT_W - 10)
        track_w = track_right - track_left
        for index, (name, bank, amount, text) in enumerate(self._rows):
            top = 8.0 + index * self.ROW_H
            row = QRectF(0, top, self.width(), self.ROW_H - 6)
            self._paint_logo(p, row, bank, name, fm)
            width = track_w * abs(amount) / maximum
            bar = QRectF(track_left, row.center().y() - 7, max(2.0, width), 14)
            p.setPen(Qt.NoPen)
            p.setBrush(QColor(palette.chart_1))
            p.drawRoundedRect(bar, 7, 7)
            p.setPen(QColor(palette.text))
            p.drawText(QRectF(track_right + 8, row.top(), self.AMOUNT_W, row.height()),
                       Qt.AlignVCenter | Qt.AlignRight, text)

    def _paint_logo(self, p: QPainter, row: QRectF, bank, name: str,
                    fm: QFontMetrics) -> None:
        """左侧的机构标识：有图就画图（Fit），没图就退回品牌色文字。"""
        area = QRectF(0, row.center().y() - self.LOGO_H / 2, self.LABEL_W, self.LOGO_H)
        sprite = None
        if bank is not None:
            sprite = cardface._Sprite(
                getattr(bank, "horizontalLogoData", None),
                getattr(bank, "horizontalLogoSvg", "") or "",
                fallback_text=getattr(bank, "displayName", "") or "",
                fallback_color=cardface._brand_color(bank))
        if sprite is not None and sprite.valid:
            p.save()
            p.setClipRect(area)
            # 矢量直接按当前尺寸绘制，不做预栅格化——放大不发虚，也不必为每个
            # 尺寸各烘一份位图。
            sprite.paint(p, cardface._fit_rect(area, sprite.natural_ratio() or 1.0))
            p.restore()
            return
        # 回退：品牌色圆角块 + 机构名（与卡面左上角同一套回退逻辑）
        color = cardface._brand_color(bank) if bank is not None else QColor("#888888")
        path = QPainterPath()
        path.addRoundedRect(QRectF(area.left(), area.top(), self.LABEL_W - 6,
                                   area.height()), 6, 6)
        p.setPen(Qt.NoPen)
        p.setBrush(color)
        p.drawPath(path)
        p.setPen(QColor(255, 255, 255))
        p.drawText(QRectF(area.left() + 8, area.top(), self.LABEL_W - 20, area.height()),
                   Qt.AlignVCenter | Qt.AlignLeft,
                   fm.elidedText(name, Qt.ElideRight, int(self.LABEL_W - 22)))



class RateLineChart(QWidget):
    """汇率走势折线图：近 N 日的「1 外币 = X 人民币」。

    颜色一律从 `theme.current()` 取（QPainter 上色，QSS 管不到），并且**按涨跌
    着色**：折线在右侧端点比左侧端点高就是涨（红），低就是跌（绿）——与手机端
    财务数字的配色一致，不跟着欧美那一套反着来。
    """

    def __init__(self, parent=None):
        super().__init__(parent)
        self._points: list[tuple[str, float]] = []
        self._unit = ""
        self.setMinimumHeight(210)
        self.setAccessibleName("汇率走势折线图")

    def set_values(self, points, unit: str = "") -> None:
        """points: [(日期 yyyy-MM-dd, 汇率)]，调用方保证按日期升序、已过滤无效值。"""
        self._points = [(str(day), float(value)) for day, value in points]
        self._unit = unit
        self.update()

    def restyle(self) -> None:
        self.update()

    def paintEvent(self, _event) -> None:  # noqa: N802
        palette = theme.current()
        p = QPainter(self)
        p.setRenderHint(QPainter.Antialiasing)
        rect = self.rect().adjusted(52, 16, -16, -34)
        if len(self._points) < 2:
            p.setPen(QColor(palette.text_muted))
            p.drawText(self.rect(), Qt.AlignCenter, "样本不足，无法绘制走势")
            return

        values = [v for _, v in self._points]
        low, high = min(values), max(values)
        # 汇率一天之内几乎不动：不拉开量程的话整条线会贴成一条直线。
        pad = max((high - low) * 0.15, abs(high) * 0.002, 1e-9)
        low, high = low - pad, high + pad
        span = (high - low) or 1.0

        def at(index: int, value: float):
            x = rect.left() + rect.width() * index / (len(self._points) - 1)
            y = rect.bottom() - rect.height() * (value - low) / span
            return x, y

        # 量程参考线（真实最高/最低，不是留白后的边界），让「今天处在什么位置」
        # 一眼可读；标签写的是**真实值**，不会把 padding 当成行情。
        p.setPen(QPen(QColor(palette.outline_variant), 1, Qt.DashLine))
        for level, label in ((max(values), "高"), (min(values), "低")):
            y = rect.bottom() - rect.height() * (level - low) / span
            p.drawLine(int(rect.left()), int(y), int(rect.right()), int(y))
            p.setPen(QColor(palette.text_muted))
            p.drawText(QRectF(0, y - 9, 48, 18), Qt.AlignRight | Qt.AlignVCenter,
                       f"{label} {level:.4f}")
            p.setPen(QPen(QColor(palette.outline_variant), 1, Qt.DashLine))

        rising = values[-1] >= values[0]
        color = QColor(palette.danger if rising else palette.success)
        path = QPainterPath()
        for index, (_, value) in enumerate(self._points):
            x, y = at(index, value)
            if index == 0:
                path.moveTo(x, y)
            else:
                path.lineTo(x, y)
        p.setPen(QPen(color, 2))
        p.setBrush(Qt.NoBrush)
        p.drawPath(path)

        # 末点标注当前值
        x, y = at(len(self._points) - 1, values[-1])
        p.setBrush(color)
        p.setPen(Qt.NoPen)
        p.drawEllipse(QRectF(x - 3.5, y - 3.5, 7, 7))
        fm = QFontMetrics(p.font())
        p.setPen(QColor(palette.text))
        text = f"{values[-1]:.4f}"
        p.drawText(QRectF(min(x + 6, self.width() - fm.horizontalAdvance(text) - 8),
                          max(0, y - fm.height()), fm.horizontalAdvance(text) + 8,
                          fm.height() * 2), Qt.AlignLeft | Qt.AlignVCenter, text)

        # 横轴：只画首末两个日期，中间的不抢戏
        p.setPen(QColor(palette.text_muted))
        for index in (0, len(self._points) - 1):
            day, _ = self._points[index]
            x, _y = at(index, 0)
            width = fm.horizontalAdvance(day) + 6
            left = min(max(0, x - width / 2), self.width() - width)
            p.drawText(QRectF(left, rect.bottom() + 8, width, 20),
                       Qt.AlignHCenter | Qt.AlignTop, day)
