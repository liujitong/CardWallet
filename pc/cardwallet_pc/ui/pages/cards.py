"""卡包页：以**真实卡面**上下排列的只读画廊。

这是 PC 端「全方位展示」的主视觉。每张卡按它在手机上的样子画出来
（实拍卡面 / 品牌色渐变 + 银行 Logo + 卡组织徽章），点开看大图与账户明细。

## 为什么不是表格

3.x 这里是一张 10 列的 QTableWidget。10 列文字是「看数据」的做法，而这次的目标
是「看卡」——把卡号、等级、账单日塞进表格，反而把卡本身缩成了几行字。
搜索框保留了，它解决的是「我有 20 张卡，怎么找到那一张」。

## 为什么是单列（2026-09-22 用户拍板）

4.x 这里是一个按视口宽度算列数的 QGridLayout（每格约 200pt、最少 3 列）。
用户反馈的是三个具体毛病：**卡面大小不一、卡面失真、要横向拖动才能看全**。
根因不是列数算错了，而是「一格 = 视口宽度 ÷ 列数」这件事本身：
调窗口时列数跳变 → 每格宽度跳变 → 卡面高度跟着跳；而 `QGridLayout` 里
还残留着旧列数留下的 stretch，格子宽度并不相等（`_relayout` 的注释记过这个坑）。

所以改成**单列上下结构、卡面铺满行宽**：一张卡一行，宽度恒定等于视口宽度，
卡面按 1.586 的固定比例等比算出高度（`CardFaceWidget.heightForWidth`），
既不会失真，也不会被截断，更没有横向滚动。窗口宽度一变，行宽跟着变，
Qt 自己会把纵向列表重算一遍——不再需要手动重排，也就没有重排顺序那类坑。
"""
from __future__ import annotations

from decimal import Decimal

from PySide6.QtCore import Qt
from PySide6.QtWidgets import (
    QCheckBox, QDialog, QGridLayout, QHBoxLayout, QLabel, QLineEdit,
    QScrollArea, QSizePolicy, QVBoxLayout, QWidget,
)

from ...domain.models import AccountPosition, CardType
from ...domain.money import format_amount, format_debt_display
from ..cardface import CardFaceWidget
from ..common import (
    Badge, Card, lifecycle_badge, make_table, set_row, fx_rate_map,
)
from .base import BasePage


class CardDetailDialog(QDialog):
    """一张卡的大图 + 账户明细。只读。"""

    def __init__(self, ctx, card, *, bank=None, org_logo=None,
                 parent: QWidget | None = None) -> None:
        super().__init__(parent)
        self.setWindowTitle(f"{card.institution} · {card.cardName}")
        self.setMinimumWidth(520)

        layout = QVBoxLayout(self)
        layout.setContentsMargins(18, 16, 18, 16)
        layout.setSpacing(12)

        face = CardFaceWidget(self)
        face.setFixedHeight(round(460 / 1.586))
        face.set_card(card, bank=bank, org_logo=org_logo)
        layout.addWidget(face)

        # 统一账户的成员卡：欠款、额度、账单日、还款日、账单都由账户管，
        # 卡片这里只显示「归属」，不再重复展示同一份数字。
        account = ctx.repo.account_of_card(card.id) if card.is_credit else None

        rows = [
            ("卡组织", card.cardOrganization or "—"),
            ("卡片等级", card.cardLevel or "—"),
            ("卡类型", "信用卡" if card.is_credit else "借记卡"),
            ("本位币", card.baseCurrency),
        ]
        if account is not None:
            rows.append(("归属", account.name))
            rows.append(("账单日", f"{account.billingDay} 日（统一账户）"
                         if account.billingDay else "未设置（统一账户）"))
            rows.append(("还款日", f"{account.repaymentDay} 日（统一账户）"
                         if account.repaymentDay else "未设置（统一账户）"))
        else:
            rows.append(("账单日", f"{card.billingDay} 日" if card.billingDay else "未设置"))
            rows.append(("还款日", f"{card.repaymentDay} 日" if card.repaymentDay else "未设置"))
        rows += [
            ("年费", format_amount(card.annualFee) if card.annualFee else "—"),
        ]
        # 免年费规则：拼串逻辑收在 `Card.annual_fee_waiver_text` 一处——
        # 结构化门槛优先，没填门槛时退回用户手写的旧文本条件。
        waiver_text = card.annual_fee_waiver_text
        if waiver_text:
            rows.append(("免年费" if card.has_structured_waiver else "免年费条件",
                         waiver_text))
        # 积分是银行级的（`bank_reward_points`），卡上没有单独的一格可显示。
        rows.append(("积分", "已归入银行积分"))
        rows.append(("状态", "使用中" if card.is_active else "已注销"))
        if card.notes:
            rows.append(("备注", card.notes))

        info = Card("卡片信息")
        grid = QGridLayout()
        grid.setHorizontalSpacing(14)
        grid.setVerticalSpacing(6)
        for index, (label, value) in enumerate(rows):
            key = QLabel(label)
            key.setObjectName("Muted")
            val = QLabel(str(value))
            val.setWordWrap(True)
            val.setTextInteractionFlags(Qt.TextSelectableByMouse)
            grid.addWidget(key, index, 0, Qt.AlignTop)
            grid.addWidget(val, index, 1)
        grid.setColumnStretch(1, 1)
        info.add_layout(grid)
        layout.addWidget(info)

        accounts = Card("账户余额与欠款", subtitle="实际修改请在手机上操作")
        table = make_table(["币种", "类型", "金额", "折人民币"], stretch_col=0)
        table.setMinimumHeight(130)
        rates = fx_rate_map(ctx.repo, ctx.live_rates_map())
        rows_data = ctx.repo.positions(card_id=card.id)

        if account is not None:
            # 统一账户：成员卡上不再显示自己的欠款（那会是同一份钱的第二遍），
            # 改成显示账户的共享额度与各币种欠款，并指明去账户看。
            accounts = Card(f"统一账户欠款 · {account.name}",
                            subtitle="共享额度与各币种欠款由账户统一管理，实际修改请在手机上操作")
            limits = [x for x in ctx.repo.credit_limits()
                      if x.bankCode == account.institutionCode]
            for limit in limits:
                row = table.rowCount()
                table.insertRow(row)
                set_row(table, row, [
                    limit.currency, "共享额度",
                    (format_amount(limit.amount, currency=limit.currency), True),
                    ("—", True),
                ])
            for balance in ctx.repo.positions(
                    account_id=account.id,
                    position_type=AccountPosition.TYPE_DEBT):
                row = table.rowCount()
                table.insertRow(row)
                if balance.amount is None:
                    set_row(table, row, [
                        balance.currency, "欠款", ("待配置", True), ("—", True)])
                    continue
                amount = balance.amount
                rate = rates.get(balance.currency)
                converted = (amount if balance.currency == "CNY"
                             else (amount * rate if rate else None))
                set_row(table, row, [
                    balance.currency, "欠款",
                    (format_debt_display(amount, currency=balance.currency), True),
                    (format_debt_display(converted) if converted is not None else "缺汇率", True),
                ])
            layout.addWidget(accounts)
            return
        for acc in rows_data:
            amount = acc.amount or Decimal(0)
            liability = acc.is_debt
            rate = rates.get(acc.currency)
            converted = (amount if acc.currency == "CNY"
                         else (amount * rate if rate else None))
            row = table.rowCount()
            table.insertRow(row)
            # 欠款行两列同用负债口径（负数），不能金额是负、折算是正
            fmt = format_debt_display if liability else format_amount
            set_row(table, row, [
                acc.currency,
                "欠款" if liability else "余额",
                (fmt(amount, currency=acc.currency), True),
                (fmt(converted) if converted is not None else "缺汇率", True),
            ])
        if not rows_data:
            hint = QLabel("这张卡还没有余额/欠款记录。")
            hint.setObjectName("Muted")
            accounts.add(hint)
        else:
            accounts.add(table)
        layout.addWidget(accounts)

        close = QLabel("要修改卡片请在手机端操作，改完重新上传备份。")
        close.setObjectName("Muted")
        close.setWordWrap(True)
        layout.addWidget(close)


class _GalleryCell(QWidget):
    """画廊里的一格：卡面 + 卡名 + 状态 + 金额。整格可点击。"""

    def __init__(self, card, *, bank, org_logo, subtitle: str,
                 on_open, parent: QWidget | None = None) -> None:
        super().__init__(parent)
        self._on_open = on_open
        self.setCursor(Qt.PointingHandCursor)
        self.setToolTip("点击查看卡片详情")

        layout = QVBoxLayout(self)
        layout.setContentsMargins(0, 0, 0, 0)
        layout.setSpacing(7)

        self.face = CardFaceWidget(self)
        # 卡面铺满行宽：横向 Expanding，纵向由 heightForWidth 按 1.586 定高。
        # 不再设 setMinimumWidth——那正是「同一屏里卡面大小不一」的来源之一。
        self.face.setSizePolicy(QSizePolicy.Expanding, QSizePolicy.Fixed)
        self.face.set_card(card, bank=bank, org_logo=org_logo)
        layout.addWidget(self.face)

        head = QHBoxLayout()
        head.setSpacing(6)
        name = QLabel(f"{card.institution} · {card.cardName}")
        name.setObjectName("CardTitle")
        name.setWordWrap(False)
        # 列变窄后长卡名会被截断，悬停给全文
        name.setToolTip(name.text())
        head.addWidget(name, 1)
        head.addWidget(lifecycle_badge(card))
        layout.addLayout(head)

        amount = QLabel(subtitle)
        amount.setObjectName("Muted")
        amount.setTextInteractionFlags(Qt.TextSelectableByMouse)
        layout.addWidget(amount)

    def mouseReleaseEvent(self, event) -> None:  # noqa: N802 - Qt 命名
        if event.button() == Qt.LeftButton:
            self._on_open()
        super().mouseReleaseEvent(event)


class CardsPage(BasePage):
    title = "卡包"
    subtitle = ("按真实卡面平铺展示。自定义卡面、银行标志与卡组织标志都从备份里读出，"
                "与手机上看到的一致。")

    def build(self) -> None:
        self.search = QLineEdit()
        self.search.setPlaceholderText("搜索机构 / 卡名 / 卡号后四位")
        self.search.textChanged.connect(self._fill)
        self.add_action(self.search)

        self.show_cancelled = QCheckBox("显示已注销")
        self.show_cancelled.setChecked(True)
        self.show_cancelled.toggled.connect(self._fill)
        self.add_action(self.show_cancelled)

        self.scroll = QScrollArea(self)
        self.scroll.setWidgetResizable(True)
        self.scroll.setFrameShape(QScrollArea.NoFrame)
        self.gallery_host = QWidget(self.scroll)
        # 单列纵向列表（用户拍板：上下结构、卡面铺满行宽）。
        # 用 QVBoxLayout 而不是「只有一列的 QGridLayout」：纵向布局没有列宽概念，
        # 也就没有「旧列数的 stretch 残留下来、格子宽度不等」那类问题，
        # 更不需要在 resizeEvent 里手工重排。
        self.gallery = QVBoxLayout(self.gallery_host)
        self.gallery.setContentsMargins(0, 0, 0, 0)
        self.gallery.setSpacing(18)
        self.scroll.setWidget(self.gallery_host)
        self.add(self.scroll, 1)

        self._empty = self.empty_hint(
            "还没有卡片。手机端登记后上传备份，这里就会出现。")
        self.add(self._empty)

    # ------------------------------------------------------------------

    def refresh(self) -> None:
        self._rows = self.repo.cards(include_cancelled=True)
        self._banks = {bank.displayName: bank for bank in self.repo.banks()}
        self._logos = self.repo.card_org_logos()
        self._fill()

    def _visible_rows(self):
        keyword = (self.search.text() if hasattr(self, "search") else "").strip().lower()
        include_cancelled = (self.show_cancelled.isChecked()
                            if hasattr(self, "show_cancelled") else True)
        out = []
        for card in getattr(self, "_rows", []):
            if not include_cancelled and not card.is_active:
                continue
            if keyword:
                haystack = " ".join([
                    card.institution, card.cardName, card.cardNumber,
                    card.tail, card.cardOrganization, card.cardLevel or "",
                ]).lower()
                if keyword not in haystack:
                    continue
            out.append(card)
        return out

    def _fill(self) -> None:
        if not hasattr(self, "gallery"):
            return
        while self.gallery.count():
            item = self.gallery.takeAt(0)
            widget = item.widget()
            if widget is not None:
                widget.setParent(None)
                widget.deleteLater()

        rates = None
        cards = self._visible_rows()
        self._empty.setVisible(not cards)
        self.scroll.setVisible(bool(cards))
        for card in cards:
            if rates is None:
                rates = fx_rate_map(self.repo, self.ctx.live_rates_map())
            bank = self._banks.get(card.institution)
            org_logo = self._logos.get(card.cardOrganization)
            self.gallery.addWidget(
                _GalleryCell(card, bank=bank, org_logo=org_logo,
                             subtitle=self._subtitle(card, rates),
                             on_open=lambda c=card, b=bank, o=org_logo:
                             self._open_detail(c, b, o),
                             parent=self.gallery_host))
        # 末尾留一段弹性空白：卡少的时候它们贴顶排，不会被纵向摊开成「拉长的卡」。
        self.gallery.addStretch(1)

    def _subtitle(self, card, rates) -> str:
        accounts = self.repo.positions(card_id=card.id)
        if not accounts:
            return "暂无余额或欠款记录"
        parts = []
        for acc in accounts[:2]:
            amount = acc.amount or Decimal(0)
            if acc.is_debt:
                parts.append(f"待还 {format_debt_display(amount, currency=acc.currency)}")
            else:
                parts.append(f"余额 {format_amount(amount, currency=acc.currency)}")
        if len(accounts) > 2:
            parts.append(f"另有 {len(accounts) - 2} 个币种")
        return "　".join(parts)

    def _open_detail(self, card, bank, org_logo) -> None:
        CardDetailDialog(self.ctx, card, bank=bank, org_logo=org_logo,
                         parent=self).exec()
