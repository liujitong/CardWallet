"""信用卡账单页：按 年 → 月 → 条目 组织，展示账单详情、还款流水与购汇记录。

只读。账单主体由 `subjectType` 决定：`ACCOUNT` 是账户级账单（主体是账户，成员卡
注销不改写历史），`CARD` 是出账当时的**卡片快照**（机构/卡名/尾号），改卡片资料
不会影响已出账单——这正是快照的意义。详情里那张小卡面由快照字段合成。

注意：快照表里**没有** `cardFaceType` / `cardFaceImage`，所以这里固定按 PRESET
绘制。想看实拍卡面请到「卡包」页。这是刻意的，不是遗漏。
"""
from __future__ import annotations

import datetime as _dt
from decimal import Decimal

from PySide6.QtCore import Qt
from PySide6.QtWidgets import (
    QCheckBox, QHeaderView, QLabel, QSplitter, QTreeWidget, QTreeWidgetItem,
)

from ...domain.models import CreditCardStatement
from ...domain.money import format_amount, format_debt_display
from .. import theme
from ..cardface import CardFaceWidget
from ..common import Card as CardBox, make_table, set_row
from .base import BasePage


def _fmt_date(ms: int | None) -> str:
    if not ms:
        return "—"
    return _dt.datetime.fromtimestamp(ms / 1000).strftime("%Y-%m-%d")


class StatementsPage(BasePage):
    title = "信用卡账单"
    subtitle = ("统一账户的账单按账户记账（一个月一条），成员卡注销不改写历史；"
                "按卡管理的账单保存出账时的卡片快照。")

    def build(self) -> None:
        self.only_unsettled = QCheckBox("只看未结清")
        self.only_unsettled.toggled.connect(self.refresh)
        self.add_action(self.only_unsettled)

        splitter = QSplitter(Qt.Horizontal, self)

        tree_card = CardBox("年 / 月 / 条目")
        self.tree = QTreeWidget()
        self.tree.setHeaderLabels(["账单", "金额", "状态"])
        self.tree.setMinimumWidth(360)
        # 第一列必须 Stretch：QTreeWidget 的默认列宽只够放下表头文字（"账单"≈40px），
        # 于是「2026 年」会被截成「2026 ...」、「09 月」变成「...」——树看起来像坏的。
        header = self.tree.header()
        header.setSectionResizeMode(0, QHeaderView.Stretch)
        header.setSectionResizeMode(1, QHeaderView.ResizeToContents)
        header.setSectionResizeMode(2, QHeaderView.ResizeToContents)
        self.tree.itemSelectionChanged.connect(self._show_detail)
        tree_card.body_layout.addWidget(self.tree)
        splitter.addWidget(tree_card)

        detail_card = CardBox("账单详情")
        self.detail_face = CardFaceWidget(self, compact=True)
        self.detail_face.setFixedWidth(210)
        # 没选中账单时整块藏起来。留着它只会显示一个空的灰方块——
        # `paintEvent` 在 `card is None` 时直接返回，不画任何东西。
        self.detail_face.setVisible(False)
        detail_card.add(self.detail_face)
        self.detail_head = QLabel("", self)
        self.detail_head.setObjectName("CardTitle")
        self.detail_head.setWordWrap(True)
        detail_card.add(self.detail_head)
        self.detail_note = QLabel("", self)
        self.detail_note.setObjectName("Muted")
        self.detail_note.setWordWrap(True)
        detail_card.add(self.detail_note)

        detail_card.add(QLabel("还款流水（负数行为冲正记录）", self))
        self.payment_table = make_table(["日期", "金额", "冲减负债", "冲减金额", "备注"],
                                       stretch_col=4)
        self.payment_table.setMinimumHeight(160)
        detail_card.add(self.payment_table)

        detail_card.add(QLabel("购汇记录（外币账单）", self))
        self.fx_table = make_table(["购汇日", "金额", "人民币", "汇率", "核销", "备注"],
                                   stretch_col=5)
        self.fx_table.setMinimumHeight(130)
        detail_card.add(self.fx_table)

        splitter.addWidget(detail_card)
        splitter.setStretchFactor(0, 0)
        splitter.setStretchFactor(1, 1)
        self.add(splitter, 1)

    # ------------------------------------------------------------------

    def refresh(self) -> None:
        only_unsettled = (hasattr(self, "only_unsettled")
                          and self.only_unsettled.isChecked())
        self._banks = {bank.displayName: bank for bank in self.repo.banks()}
        self._statements = self.repo.statements()
        self._build_tree(only_unsettled)

    def _owner_text(self, st) -> str:
        """账单主体：`ACCOUNT` 显示账户名，`CARD` 显示出账时的卡片快照。

        判据只看 `st.subjectType`——账单主体已经写进数据，不再靠
        `repo.account_of_card(st.cardId)` 反推。账户级账单的 `cardId` 只是出账卡
        留痕（可能为空、也可能指向已注销/已解绑的卡），成员卡注销不该让整段账户
        历史变成「卡片已注销」。

        账户名从 `account_of_card` 拿不到时（卡已注销、账单没有出账卡），按
        `st.accountId` 直接查账户；两者都拿不到才退回快照字符串。
        """
        if st.is_account_level:
            account = self.repo.account_of_card(st.cardId) if st.cardId else None
            if account is None:
                account = self.repo.credit_account(st.accountId)
            if account is None:
                account = next((a for a in self.repo.financial_accounts()
                                if a.id == st.accountId), None)
            if account is not None and account.name:
                return f"统一账户：{account.name}"
        return (f"{st.institutionSnapshot} {st.cardNameSnapshot} "
                f"{('****' + st.cardTailSnapshot) if st.cardTailSnapshot else ''}").strip()

    def _build_tree(self, only_unsettled: bool) -> None:
        self.tree.clear()
        years: dict[str, dict[str, list]] = {}
        for st in self._statements:
            if only_unsettled and st.is_settled:
                continue
            year = (st.billingMonth or "未知")[:4]
            month = (st.billingMonth or "未知")[5:7] or "未知"
            years.setdefault(year, {}).setdefault(month, []).append(st)

        for year in sorted(years, reverse=True):
            months = years[year]
            total = sum((st.outstanding for st in
                         [s for lst in months.values() for s in lst]), Decimal(0))
            year_item = QTreeWidgetItem([f"{year} 年", format_amount(total), ""])
            for month in sorted(months, reverse=True):
                items = months[month]
                month_total = sum((st.outstanding for st in items), Decimal(0))
                month_item = QTreeWidgetItem(
                    [f"{int(month):02d} 月" if month.isdigit() else month,
                     format_amount(month_total), ""])
                for st in sorted(items, key=lambda s: s.dueDate or 0):
                    label = (f"{self._owner_text(st)}"
                             f"　到期 {_fmt_date(st.dueDate)}").strip()
                    child = QTreeWidgetItem([
                        label,
                        format_amount(st.outstanding, currency=st.currency),
                        {"PAID": "已还清", "PARTIAL": "部分还款"}.get(st.status, "未还"),
                    ])
                    child.setData(0, Qt.UserRole, st.id)
                    month_item.addChild(child)
                year_item.addChild(month_item)
            self.tree.addTopLevelItem(year_item)
            year_item.setExpanded(True)
        if self.tree.topLevelItemCount() == 0:
            self.tree.addTopLevelItem(QTreeWidgetItem(["暂无账单", "", ""]))

    def _selected(self) -> CreditCardStatement | None:
        item = self.tree.currentItem()
        if item is None:
            return None
        statement_id = item.data(0, Qt.UserRole)
        if statement_id is None:
            return None
        return self.repo.statement(int(statement_id))

    def _snapshot_card(self, st: CreditCardStatement):
        """用账单里的快照字段合成一张「卡」，只为画那面小卡。

        快照表存了机构 / 卡名 / 尾号，**没有** `cardFaceType` 与 `cardFaceImage`，
        所以这里固定走 PRESET（品牌色渐变 + 银行 Logo + 卡组织徽章）。
        想看用户实拍的卡面请去「卡包」页。

        5.0 起卡号/卡名在 `CardFace` 上，所以这里把快照包成**一条卡面**再挂到逻辑卡
        上——卡面渲染器读的是「主卡面」，直接用 `Card(cardName=...)` 会当场 TypeError。
        """
        from ...domain.models import Card as CardModel
        from ...domain.models import CardFace
        return CardModel(
            id=st.cardId or 0,
            institution=st.institutionSnapshot or "",
            faces=[CardFace(
                cardId=st.cardId or 0,
                cardNumber=st.cardTailSnapshot or "",
                cardName=st.cardNameSnapshot or "",
                cardFaceType="PRESET",
            )],
        )

    def _show_detail(self) -> None:
        palette = theme.current()
        st = self._selected()
        self.payment_table.setRowCount(0)
        self.fx_table.setRowCount(0)
        if st is None:
            self.detail_head.setText("未选中账单")
            self.detail_note.setText("在左侧选择一条账单查看详情。")
            self.detail_face.setVisible(False)
            return
        self.detail_face.setVisible(True)

        self.detail_face.set_card(
            self._snapshot_card(st),
            bank=getattr(self, "_banks", {}).get(st.institutionSnapshot))

        # 主体与左侧树同一个口径：统一账户报账户名，按卡管理的报卡片快照。
        self.detail_head.setText(
            f"{self._owner_text(st)} · "
            f"尾号 {st.cardTailSnapshot or '无'}　账单月 {st.billingMonth}")
        self.detail_note.setText(
            f"账单日 {_fmt_date(st.statementDate)}　还款日 {_fmt_date(st.dueDate)}　"
            f"币种 {st.currency}　账单金额 "
            f"{format_debt_display(st.amount, currency=st.currency)}　"
            f"已还 {format_amount(st.paidAmount, currency=st.currency)}　"
            f"未还 {format_amount(st.outstanding, currency=st.currency)}　"
            f"最低还款 {format_amount(st.minimumPayment, currency=st.currency) if st.minimumPayment is not None else '—'}"
            f"　状态 {st.status}"
            + (f"　负债冲减 {st.debtAdjustmentStatus}" if st.debtAdjustmentStatus != "NONE"
               else "")
        )

        for payment in self.repo.payments(st.id):
            row = self.payment_table.rowCount()
            self.payment_table.insertRow(row)
            negative = (payment.amount or Decimal(0)) < 0
            set_row(self.payment_table, row, [
                _fmt_date(payment.paidAt),
                (format_amount(payment.amount, currency=payment.currency), True,
                 palette.danger if negative else None, "冲正记录" if negative else ""),
                "是" if payment.adjustedDebt else "否",
                (format_amount(payment.adjustedAmount, currency=payment.currency), True),
                payment.notes,
            ])

        for record in self.repo.fx_purchases(st.id):
            row = self.fx_table.rowCount()
            self.fx_table.insertRow(row)
            reversal = record.reversalOfId is not None
            set_row(self.fx_table, row, [
                _fmt_date(record.purchasedAt),
                (format_amount(record.foreignAmount, currency=record.foreignCurrency),
                 True, palette.danger if reversal else None, ""),
                (format_amount(record.cnyPaid), True),
                str(record.executedRate),
                "已核销" if record.usedForRepayment else ("—" if reversal else "未核销"),
                record.notes,
            ])

    # ------------------------------------------------------------------
