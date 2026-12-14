"""财务日历：按月展示账单日、还款日、到期日与手工事项。"""
from __future__ import annotations

import calendar as _cal
import datetime as _dt
import time

from PySide6.QtCore import Qt
from PySide6.QtWidgets import (
    QFrame, QGridLayout, QHBoxLayout, QLabel, QVBoxLayout, QWidget,
)

from ...domain.money import format_amount
from .. import theme
from ..common import Card, button
from .base import BasePage

WEEKDAYS = ["一", "二", "三", "四", "五", "六", "日"]


class DayCell(QFrame):
    def __init__(self, parent: QWidget | None = None):
        super().__init__(parent)
        self.setFrameShape(QFrame.StyledPanel)
        self.setMinimumHeight(86)
        layout = QVBoxLayout(self)
        layout.setContentsMargins(6, 4, 6, 4)
        layout.setSpacing(1)
        self.day_label = QLabel("", self)
        self.day_label.setObjectName("TileCaption")
        layout.addWidget(self.day_label)
        self.items = QLabel("", self)
        self.items.setWordWrap(True)
        self.items.setAlignment(Qt.AlignTop | Qt.AlignLeft)
        layout.addWidget(self.items, 1)

    def set_day(self, day: int, entries: list[tuple[str, str]], *, today: bool) -> None:
        self.day_label.setText(str(day) if day else "")
        self.items.setText("\n".join(text for text, _ in entries[:4]))
        # 颜色从当前调色板取，否则深色模式下这一格会是浅底上的深色字。
        palette = theme.current()
        color = {"danger": palette.danger, "warning": palette.warning,
                 "success": palette.success}.get(
            entries[0][1] if entries else "", None)
        self.items.setStyleSheet(f"font-size: 11px; color: {color};" if color
                                 else "font-size: 11px;")
        border = (f"2px solid {palette.primary}" if today
                  else f"1px solid {palette.outline_variant}")
        self.setStyleSheet(f"border: {border}; border-radius: 6px;")


class CalendarPage(BasePage):
    title = "财务日历"
    subtitle = "账单日与还款日按卡片设置推算，到期日与事项按实际日期展示。"

    def build(self) -> None:
        self._today = _dt.date.today()
        self._year, self._month = self._today.year, self._today.month

        self.add_action(button("◀ 上月", on_click=lambda: self._shift(-1)))
        self.month_label = QLabel("", self)
        self.month_label.setObjectName("CardTitle")
        self.add_action(self.month_label)
        self.add_action(button("下月 ▶", on_click=lambda: self._shift(1)))
        self.add_action(button("今天", on_click=self._goto_today))

        card = Card("月视图")
        self.grid_holder = QWidget(self)
        self.grid = QGridLayout(self.grid_holder)
        self.grid.setSpacing(4)
        card.add(self.grid_holder)
        self.add(card)

        legend = Card("图例")
        legend.add(self.muted(
            "蓝色边框 = 今天　·　红色 = 账单到期 / 逾期　·　橙色 = 账单日 / 还款日 / 临近事项　·　绿色 = 已完成"))
        self.add(legend)

        self.detail = Card("本月明细")
        self.detail_items = self.detail.add(self.muted(""))
        self.add(self.detail)
        self.add_stretch()

    # ------------------------------------------------------------------

    def refresh(self) -> None:
        self._render()

    def _goto_today(self) -> None:
        self._year, self._month = self._today.year, self._today.month
        self._render()

    def _shift(self, delta: int) -> None:
        month = self._month + delta
        year = self._year
        while month < 1:
            month += 12
            year -= 1
        while month > 12:
            month -= 12
            year += 1
        self._year, self._month = year, month
        self._render()

    # ------------------------------------------------------------------

    def _collect(self) -> dict[int, list[tuple[str, str]]]:
        """返回 {日: [(文案, 色调)]}。只取当月，跨月日期单独处理。"""
        entries: dict[int, list[tuple[str, str]]] = {}
        prefix = f"{self._year:04d}-{self._month:02d}"

        # 账单日 / 还款日（按卡设置，每月固定日期）
        for card in self.repo.active_cards():
            tail = card.masked_number or ""
            for day, kind in ((card.billingDay, "账单日"), (card.repaymentDay, "还款日")):
                if not day:
                    continue
                day = min(day, _cal.monthrange(self._year, self._month)[1])
                entries.setdefault(day, []).append(
                    (f"{kind} {card.institution}{tail}", "warning"))

        # 账单到期日
        for st in self.repo.unsettled_statements():
            if not st.dueDate:
                continue
            dt = _dt.datetime.fromtimestamp(st.dueDate / 1000)
            if f"{dt.year:04d}-{dt.month:02d}" != prefix:
                continue
            overdue = st.dueDate < int(time.time() * 1000)
            entries.setdefault(dt.day, []).append((
                f"应还 {format_amount(st.outstanding, currency=st.currency)} "
                f"{st.institutionSnapshot}{st.cardTailSnapshot}",
                "danger" if overdue else "warning"))

        # 手工事项
        for event in self.repo.financial_events():
            if not event.eventDate:
                continue
            dt = _dt.datetime.fromtimestamp(event.eventDate / 1000)
            if f"{dt.year:04d}-{dt.month:02d}" != prefix:
                continue
            entries.setdefault(dt.day, []).append(
                (event.title, "success" if event.completed else "warning"))
        return entries

    def _render(self) -> None:
        while self.grid.count():
            item = self.grid.takeAt(0)
            widget = item.widget()
            if widget is not None:
                widget.setParent(None)
                widget.deleteLater()

        self.month_label.setText(f"{self._year} 年 {self._month} 月")
        for col, name in enumerate(WEEKDAYS):
            header = QLabel(name, self.grid_holder)
            header.setObjectName("TileCaption")
            header.setAlignment(Qt.AlignCenter)
            self.grid.addWidget(header, 0, col)

        entries = self._collect()
        first_weekday, days_in_month = _cal.monthrange(self._year, self._month)
        row, col = 1, first_weekday  # 周一 = 0
        for day in range(1, days_in_month + 1):
            cell = DayCell(self.grid_holder)
            is_today = (self._today.year == self._year and self._today.month == self._month
                        and self._today.day == day)
            cell.set_day(day, entries.get(day, []), today=is_today)
            self.grid.addWidget(cell, row, col)
            col += 1
            if col > 6:
                col = 0
                row += 1

        summary_lines = []
        for day in sorted(entries):
            for text, tone in entries[day]:
                summary_lines.append(f"{self._month:02d}-{day:02d}　{text}")
        self.detail_items.setText("\n".join(summary_lines) if summary_lines
                                  else "本月暂无账单、还款或事项。")
