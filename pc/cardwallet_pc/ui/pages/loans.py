"""贷款页：未结清/已结清贷款的**只读**清单。

两列金额说的是两件事，**不能合并**：

* 「原始本金」来自 `loans`：签合同时借了多少（条款）；
* 「剩余本金」来自 `account_positions`：还到今天还欠多少（头寸）。

写路径（新增/编辑/结清/删除）随 PC 端的编辑能力一起删除——手机是唯一能记账的端。
"""
from __future__ import annotations

import time
from decimal import Decimal

from PySide6.QtWidgets import QCheckBox, QHBoxLayout, QWidget

from ...domain.models import AccountPosition
from ...domain.money import format_amount
from ..cardface import BankLogoLockup
from ..common import Card, make_table, set_row
from .base import BasePage


def _remaining_principal(repo) -> dict[int, Decimal]:
    """贷款账户 → 剩余未还本金（`LOAN_PRINCIPAL` 头寸），按账户 id 索引。"""
    positions = repo.positions(position_type=AccountPosition.TYPE_LOAN_PRINCIPAL)
    out: dict[int, Decimal] = {}
    for pos in positions:
        if pos.amount is None:
            continue
        out[pos.accountId] = out.get(pos.accountId, Decimal(0)) + pos.amount
    return out


class LoansPage(BasePage):
    title = "贷款"
    subtitle = "剩余本金计入负债。结清后保留记录但不参与净资产计算。"

    COLUMNS = ["银行", "原始本金", "剩余本金", "币种", "用途", "到期日", "状态", "备注"]

    def build(self) -> None:
        self.show_settled = QCheckBox("显示已结清")
        self.show_settled.setChecked(True)
        self.show_settled.toggled.connect(self._fill)
        self.add_action(self.show_settled)

        self.banks_card = Card("按机构", subtitle="未结清剩余本金")
        self.banks_row = QWidget(self.banks_card)
        self.banks_layout = QHBoxLayout(self.banks_row)
        self.banks_layout.setContentsMargins(0, 0, 0, 0)
        self.banks_layout.setSpacing(10)
        self.banks_card.add(self.banks_row)
        self.add(self.banks_card)

        card = Card("贷款列表")
        self.table = make_table(self.COLUMNS, stretch_col=7)
        self.table.setMinimumHeight(320)
        card.add(self.table)
        self.add(card)

        self.total = Card("合计")
        self.total_label = self.total.add(self.muted("—"))
        self.add(self.total)
        self.add_stretch()

    def refresh(self) -> None:
        self._rows = self.repo.loans(include_settled=True)
        self._remaining = _remaining_principal(self.repo)
        self._banks = {bank.displayName: bank for bank in self.repo.banks()}
        self._fill()

    def _visible(self):
        include = (self.show_settled.isChecked()
                   if hasattr(self, "show_settled") else True)
        return [ln for ln in getattr(self, "_rows", []) if include or not ln.is_settled]

    def _fill(self) -> None:
        if not hasattr(self, "table"):
            return
        rows = self._visible()
        self.table.setSortingEnabled(False)
        self.table.setRowCount(0)
        totals: dict[str, Decimal] = {}
        by_bank: dict[str, Decimal] = {}
        remaining_by_account = getattr(self, "_remaining", {})
        for loan in rows:
            row = self.table.rowCount()
            self.table.insertRow(row)
            due = (time.strftime("%Y-%m-%d", time.localtime(loan.dueDate / 1000))
                   if loan.dueDate else "—")
            # 还没有头寸（手机端没录过当前欠款）时显示「—」而不是 0：
            # 0 会被读成「这笔贷款已经还清」。
            remaining = (remaining_by_account.get(loan.accountId)
                         if loan.accountId is not None else None)
            set_row(self.table, row, [
                loan.bankName,
                (format_amount(loan.originalPrincipal, currency=loan.currency), True),
                (format_amount(remaining, currency=loan.currency) if remaining is not None
                 else "—", True),
                loan.currency,
                loan.purpose or "—",
                due,
                "已结清" if loan.is_settled else "未结清",
                loan.notes or "",
            ])
            if loan.is_settled or remaining is None:
                continue
            totals[loan.currency] = totals.get(loan.currency, Decimal(0)) + remaining
            by_bank[loan.bankName] = by_bank.get(loan.bankName, Decimal(0)) + remaining
        self.table.setSortingEnabled(True)
        if totals:
            self.total_label.setText("未结清剩余本金：" + "　".join(
                format_amount(v, currency=k) for k, v in sorted(totals.items())))
        else:
            self.total_label.setText("暂无未结清贷款。")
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
            lockup.setToolTip(f"{bank_name}　未结清 {format_amount(amount)}")
            self.banks_layout.addWidget(lockup)
        self.banks_layout.addStretch(1)
