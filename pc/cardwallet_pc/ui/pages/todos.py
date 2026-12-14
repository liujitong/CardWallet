"""待办页：派生的账单/购汇提醒 + 手工财务事项（**只读**）。

提醒本身是实时派生的，手工事项的增删改随 PC 端的编辑能力一起删除。
"""
from __future__ import annotations

from PySide6.QtWidgets import QCheckBox

from ...domain import analytics
from .. import theme
from ..common import Card, button, make_table, set_row
from .base import BasePage


class TodosPage(BasePage):
    title = "待办"
    subtitle = "提醒由账单与购汇状态实时派生；手工事项在手机端维护。"

    COLUMNS = ["级别", "事项", "说明", "来源"]

    def build(self) -> None:
        self.only_urgent = QCheckBox("只看逾期/临近")
        self.only_urgent.toggled.connect(self._fill)
        self.add_action(self.only_urgent)
        self.add_action(button("刷新", on_click=self.refresh))

        card = Card("待办清单", subtitle="双击事项行可跳到对应页面")
        self.table = make_table(self.COLUMNS, stretch_col=1)
        self.table.setMinimumHeight(380)
        self.table.doubleClicked.connect(lambda *_: self._open_target())
        card.add(self.table)
        self.add(card)
        self.add_stretch()

    def refresh(self) -> None:
        self._items = analytics.build_todos(self.repo)
        self._fill()

    def _visible(self):
        items = getattr(self, "_items", [])
        if getattr(self, "only_urgent", None) and self.only_urgent.isChecked():
            items = [i for i in items if i.severity in ("danger", "warning")]
        return items

    def _fill(self) -> None:
        if not hasattr(self, "table"):
            return
        items = self._visible()
        palette = theme.current()
        tones = {"danger": palette.danger, "warning": palette.warning,
                 "neutral": palette.text_muted}
        self.table.setSortingEnabled(False)
        self.table.setRowCount(0)
        for item in items:
            row = self.table.rowCount()
            self.table.insertRow(row)
            label = {"danger": "严重", "warning": "注意"}.get(item.severity, "一般")
            source = {"statements": "账单", "fx": "外币购汇",
                      "todos": "手工事项"}.get(item.target, item.target or "—")
            set_row(self.table, row, [
                (label, False, tones.get(item.severity), ""),
                item.title,
                item.detail,
                source,
            ])
        self.table.setSortingEnabled(True)

    # ------------------------------------------------------------------

    def _open_target(self) -> None:
        row = self.table.currentRow()
        items = self._visible()
        if not (0 <= row < len(items)) or not self.table.selectionModel().hasSelection():
            return
        item = items[row]
        navigate = getattr(self.ctx, "navigate", None)
        if navigate is None:
            return
        navigate(item.target or "todos", ref_id=item.ref_id)
