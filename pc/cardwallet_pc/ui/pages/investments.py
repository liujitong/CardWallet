"""投资页：持有中/已赎回投资的**只读**清单。

两列金额是**两个不同的事实**，不能相加：

* 「投入成本」来自 `investments`：当初投进去多少（条款）；
* 「当前金额」来自 `account_positions`：有 `INVESTMENT_VALUE`（估值）取估值，
  否则取 `INVESTMENT_PRINCIPAL`（本金）——同一笔持仓只显示一笔。

写路径（新增/编辑/赎回/删除）随 PC 端的编辑能力一起删除——手机是唯一能记账的端。
"""
from __future__ import annotations

import time
from decimal import Decimal

from PySide6.QtWidgets import QCheckBox, QHBoxLayout, QWidget

from ...domain.models import AccountPosition
from ...domain.money import format_amount, to_decimal
from ..cardface import BankLogoLockup
from ..common import Card, make_table, set_row
from .base import BasePage


def _current_amounts(repo) -> dict[int, Decimal]:
    """投资账户 → 当前金额：有估值取估值，否则取本金，两者绝不相加。"""
    principals: dict[int, Decimal] = {}
    values: dict[int, Decimal] = {}
    for pos in repo.positions():
        if pos.positionType not in (AccountPosition.TYPE_INVESTMENT_PRINCIPAL,
                                    AccountPosition.TYPE_INVESTMENT_VALUE):
            continue
        amount = to_decimal(pos.amount)
        if amount is None:
            continue
        bucket = (values if pos.positionType == AccountPosition.TYPE_INVESTMENT_VALUE
                  else principals)
        bucket[pos.accountId] = bucket.get(pos.accountId, Decimal(0)) + amount
    merged = dict(principals)
    merged.update(values)
    return merged


class InvestmentsPage(BasePage):
    title = "投资"
    subtitle = "外部资产（理财、基金、存款等），与卡片余额分开统计。"

    COLUMNS = ["银行", "投入成本", "当前金额", "币种", "到期日", "状态", "备注"]

    def build(self) -> None:
        self.show_settled = QCheckBox("显示已赎回")
        self.show_settled.setChecked(True)
        self.show_settled.toggled.connect(self._fill)
        self.add_action(self.show_settled)

        self.banks_card = Card("按机构", subtitle="持有中当前金额")
        self.banks_row = QWidget(self.banks_card)
        self.banks_layout = QHBoxLayout(self.banks_row)
        self.banks_layout.setContentsMargins(0, 0, 0, 0)
        self.banks_layout.setSpacing(10)
        self.banks_card.add(self.banks_row)
        self.add(self.banks_card)

        card = Card("投资列表")
        self.table = make_table(self.COLUMNS, stretch_col=6)
        self.table.setMinimumHeight(320)
        card.add(self.table)
        self.add(card)

        self.total = Card("合计")
        self.total_label = self.total.add(self.muted("—"))
        self.add(self.total)
        self.add_stretch()

    def refresh(self) -> None:
        self._rows = self.repo.investments(include_settled=True)
        self._current = _current_amounts(self.repo)
        self._banks = {bank.displayName: bank for bank in self.repo.banks()}
        self._fill()

    def _visible(self):
        include = (self.show_settled.isChecked()
                   if hasattr(self, "show_settled") else True)
        return [it for it in getattr(self, "_rows", []) if include or not it.is_settled]

    def _fill(self) -> None:
        if not hasattr(self, "table"):
            return
        rows = self._visible()
        self.table.setSortingEnabled(False)
        self.table.setRowCount(0)
        totals: dict[str, Decimal] = {}
        by_bank: dict[str, Decimal] = {}
        current_by_account = getattr(self, "_current", {})
        for item in rows:
            row = self.table.rowCount()
            self.table.insertRow(row)
            maturity = (time.strftime("%Y-%m-%d", time.localtime(item.maturityDate / 1000))
                        if item.maturityDate else "—")
            current = (current_by_account.get(item.accountId)
                       if item.accountId is not None else None)
            set_row(self.table, row, [
                item.bankName,
                (format_amount(item.cost, currency=item.currency), True),
                (format_amount(current, currency=item.currency) if current is not None
                 else "—", True),
                item.currency,
                maturity,
                "已赎回" if item.is_settled else "持有中",
                item.notes or "",
            ])
            if item.is_settled or current is None:
                continue
            totals[item.currency] = totals.get(item.currency, Decimal(0)) + current
            by_bank[item.bankName] = by_bank.get(item.bankName, Decimal(0)) + current
        self.table.setSortingEnabled(True)
        self.total_label.setText(
            "持有中当前金额：" + "　".join(format_amount(v, currency=k)
                                     for k, v in sorted(totals.items()))
            if totals else "暂无持有中的投资。")
        self._fill_bank_row(by_bank)

    def _fill_bank_row(self, by_bank: dict[str, Decimal]) -> None:
        while self.banks_layout.count():
            item = self.banks_layout.takeAt(0)
            widget = item.widget()
            if widget is not None:
                widget.setParent(None)
                widget.deleteLater()
        if not by_bank:
            self.banks_card.setVisible(False)
            return
        self.banks_card.setVisible(True)
        for bank_name, amount in sorted(by_bank.items(), key=lambda kv: -kv[1]):
            lockup = BankLogoLockup(self.banks_row)
            lockup.set_bank(self._banks.get(bank_name))
            lockup.setFixedWidth(150)
            lockup.setToolTip(f"{bank_name}　持有中 {format_amount(amount)}")
            self.banks_layout.addWidget(lockup)
        self.banks_layout.addStretch(1)
