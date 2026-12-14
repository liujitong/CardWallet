"""资产页：只读汇总。

按需求，资产页**不直接修改来源数据**——它只是视图。4.0 起 PC 端整体只读，
所以「跳转到来源页编辑」变成了「跳转到来源页看详情」。
"""
from __future__ import annotations

from decimal import Decimal

from PySide6.QtWidgets import QCheckBox, QTableWidget

from ...domain import analytics
from ...domain.models import CardType
from ...domain.money import format_amount, format_debt_display
from .. import theme
from ..charts import HBarChart
from ..common import Card, Tile, button, fx_rate_map, grid, make_table, set_row, toast
from .base import BasePage


class AssetsPage(BasePage):
    title = "资产"
    subtitle = "汇总展示。要修改金额请在手机端操作，改完重新上传备份。"

    COLUMNS = ["机构", "名称", "尾号", "类型", "币种", "金额", "折人民币", "说明"]

    def build(self) -> None:
        self.add_action(button("刷新", on_click=self.refresh))
        self.add_action(button("跳转到来源", on_click=self._goto_source, primary=True))

        self.tiles = {
            "assets": Tile("资产合计", "—"),
            "liab": Tile("负债合计", "—"),
            "net": Tile("净资产", "—"),
        }
        self.add(grid(list(self.tiles.values()), columns=3))

        self.rate_note = self.add(self.muted(""))

        # 资产构成：把每一家机构的 Logo 与金额放在同一行，一眼看出钱主要在哪几家。
        self.by_bank_card = Card("资产构成（按机构）",
                                 subtitle="只含借记余额，按估值汇率折人民币")
        self.by_bank_chart = HBarChart(self.by_bank_card)
        self.by_bank_card.add(self.by_bank_chart)
        self.add(self.by_bank_card)

        summary = Card("按币种小计", subtitle="同币种直接相加，不折算")
        self.summary_table = make_table(["币种", "借记余额", "信用卡欠款"], stretch_col=0)
        self.summary_table.setMinimumHeight(150)
        summary.add(self.summary_table)
        self.add(summary)

        self.only_unconfirmed = QCheckBox("只看已确认记录")
        self.only_unconfirmed.toggled.connect(self._fill)
        self.add_action(self.only_unconfirmed)

        # 银行积分：属于**银行级**数据（同银行多张卡可能共用），
        # 与是否启用统一账户无关，所以单独一块只读展示，不挂在卡片上。
        self.points_card = Card("银行积分", subtitle="按银行归集，只读")
        self.points_table = make_table(["银行", "积分名称", "数量"], stretch_col=0)
        self.points_table.setMinimumHeight(110)
        self.points_card.add(self.points_table)
        self.add(self.points_card)

        detail = Card("明细", subtitle="双击跳到来源页")
        self.table = make_table(self.COLUMNS, stretch_col=1)
        self.table.setMinimumHeight(280)
        self.table.doubleClicked.connect(lambda *_: self._goto_source())
        detail.add(self.table)
        self.add(detail)
        self.add_stretch()

    # ------------------------------------------------------------------

    def refresh(self) -> None:
        rates = fx_rate_map(self.repo, self.ctx.live_rates_map())
        ov = analytics.build_overview(self.repo, rates)
        self._rates = rates
        self._banks = {bank.displayName: bank for bank in self.repo.banks()}
        self.tiles["assets"].set_value(format_amount(ov.assets_cny), tone="success")
        self.tiles["liab"].set_value(format_debt_display(ov.liabilities_cny), tone="danger")
        self.tiles["net"].set_value(
            format_amount(ov.net_worth_cny),
            tone="success" if ov.net_worth_cny >= 0 else "danger")

        if ov.missing_rates:
            self.rate_note.setText(
                "⚠ 缺少估值中间价的币种未计入合计：" + "、".join(ov.missing_rates))
        else:
            self.rate_note.setText("全部币种均已按估值中间价折算成人民币。")

        self._lines = analytics.asset_lines(self.repo, rates)
        self._fill()

    def _visible(self):
        lines = getattr(self, "_lines", [])
        if getattr(self, "only_unconfirmed", None) and self.only_unconfirmed.isChecked():
            # 确认状态是**头寸**的属性，按账户 id 查（一行可能对应多张共用账户的卡）。
            confirmed = {p.accountId: p.is_confirmed for p in self.repo.positions()}
            lines = [line for line in lines
                     if line.source != "card" or confirmed.get(line.account_id, True)]
        return lines

    def _fill(self) -> None:
        if not hasattr(self, "table"):
            return
        lines = self._visible()
        palette = theme.current()

        totals = analytics.totals_by_currency(lines)
        self.summary_table.setSortingEnabled(False)
        self.summary_table.setRowCount(0)
        for code, bucket in sorted(totals.items()):
            row = self.summary_table.rowCount()
            self.summary_table.insertRow(row)
            set_row(self.summary_table, row, [
                code,
                (format_amount(bucket["debit"], currency=code), True),
                (format_debt_display(bucket["credit"], currency=code), True),
            ])
        self.summary_table.setSortingEnabled(True)

        self.table.setSortingEnabled(False)
        self.table.setRowCount(0)
        for line in lines:
            row = self.table.rowCount()
            self.table.insertRow(row)
            liability = line.kind == CardType.CREDIT.value
            # 欠款行金额与折人民币同用负债口径（负数），两列不能一个负一个正
            fmt = format_debt_display if liability else format_amount
            set_row(self.table, row, [
                line.institution or "—",
                line.card_name or "—",
                ("****" + line.card_tail) if line.card_tail else "—",
                "欠款" if liability else "余额",
                line.currency,
                (fmt(line.amount, currency=line.currency), True),
                (fmt(line.converted) if line.converted is not None else "缺汇率",
                 True, None if line.converted is not None else palette.warning, ""),
                line.note,
            ])
        self.table.setSortingEnabled(True)

        self._fill_points()
        self._fill_by_bank(lines)

    def _fill_points(self) -> None:
        """银行积分：没有就整块隐藏，不留一个空表占地方。"""
        points = self.repo.bank_reward_points() if hasattr(self, "points_table") else []
        self.points_card.setVisible(bool(points))
        if not points:
            return
        self.points_table.setSortingEnabled(False)
        self.points_table.setRowCount(0)
        for point in points:
            row = self.points_table.rowCount()
            self.points_table.insertRow(row)
            set_row(self.points_table, row, [
                point.bankName or "—", point.name, f"{point.amount:,}",
            ])
        self.points_table.setSortingEnabled(True)

    def _fill_by_bank(self, lines) -> None:
        """按机构汇总借记余额。缺汇率的行不计入（宁可少算也不估算）。"""
        by_bank: dict[str, Decimal] = {}
        for line in lines:
            if line.kind == CardType.CREDIT.value or line.converted is None:
                continue
            key = line.institution or "未标注机构"
            by_bank[key] = by_bank.get(key, Decimal(0)) + line.converted
        if not by_bank:
            self.by_bank_card.setVisible(False)
            return
        self.by_bank_card.setVisible(True)
        self.by_bank_chart.set_values([
            (name, self._banks.get(name), amount, format_amount(amount))
            for name, amount in sorted(by_bank.items(), key=lambda kv: -kv[1])
        ])

    def _goto_source(self) -> None:
        row = self.table.currentRow()
        lines = self._visible()
        if not (0 <= row < len(lines)) or not self.table.selectionModel().hasSelection():
            toast(self, "请先选中一行", tone="warning")
            return
        line = lines[row]
        navigate = getattr(self.ctx, "navigate", None)
        if navigate is None:
            toast(self, "当前窗口不支持跳转", tone="warning")
            return
        page = {"card": "cards", "loan": "loans", "investment": "investments"}[line.source]
        navigate(page, ref_id=line.ref_id)

