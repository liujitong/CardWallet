"""概览页：净资产、信用卡待还、未来 7 天应还、本月已还、贷款与投资。

顶部有一段**真实卡面**的横向卡片条——它是「一打开就看到自己的卡」这件事在 PC 上的
落点，也和卡包页的画廊呼应。
"""
from __future__ import annotations

from PySide6.QtWidgets import QHBoxLayout, QLabel, QWidget

from ...domain import analytics
from ...domain.money import format_amount, format_debt_display
from .. import theme
from ..cardface import CardFaceWidget
from ..common import Card, Tile, button, fx_rate_map, grid, make_table, set_row
from ..charts import BalancePieChart, MonthlyBarChart
from .base import BasePage

#: 概览页卡片条最多展示几张。再多就把版面挤没了——想看全部去卡包页。
STRIP_LIMIT = 4


class OverviewPage(BasePage):
    title = "概览"
    subtitle = "所有金额按当前可用汇率折算为人民币；缺汇率的币种单独列出，不做估算。"

    def build(self) -> None:
        self.add_action(button("刷新", on_click=self.refresh))

        self.strip_card = Card("我的卡片", subtitle="按真实卡面展示；完整卡册见「卡包」")
        self.strip_row = QWidget(self.strip_card)
        self.strip_layout = QHBoxLayout(self.strip_row)
        self.strip_layout.setContentsMargins(0, 0, 0, 0)
        self.strip_layout.setSpacing(14)
        self.strip_card.add(self.strip_row)
        self.add(self.strip_card)

        self.tiles = {
            "net": Tile("净资产", "—", note="资产 − 负债", ),
            "debt": Tile("信用卡待还", "—", note="按币种折算合计，不含贷款"),
            "due7": Tile("未来 7 天应还", "—", note="含逾期未还"),
            "paid": Tile("本月已还", "—", note="本月还款流水合计"),
            "loan": Tile("贷款余额", "—", note="未结清贷款"),
            "invest": Tile("投资余额", "—", note="未结清投资"),
        }
        self.add(grid(list(self.tiles.values()), columns=3))

        self.rate_note = QLabel("", self)
        self.rate_note.setObjectName("Muted")
        self.rate_note.setWordWrap(True)
        self.add(self.rate_note)

        visual = QHBoxLayout()
        bills = Card("历月账单", subtitle="最近 12 个月，按估值汇率折人民币")
        self.monthly_chart = MonthlyBarChart(self)
        bills.add(self.monthly_chart)
        balance = Card("资产 / 负债占比", subtitle="当前确认金额，缺汇率项目不计入")
        self.balance_chart = BalancePieChart(self)
        balance.add(self.balance_chart)
        visual.addWidget(bills, 3)
        visual.addWidget(balance, 2)
        visual_holder = QWidget(self)
        visual_holder.setLayout(visual)
        self.add(visual_holder)

        due_card = Card("未来 7 天应还明细", subtitle="按到期日升序，逾期置顶")
        self.due_table = make_table(
            ["到期日", "机构", "卡片", "卡号", "币种", "应还", "折人民币", "剩余天数"],
            stretch_col=2,
        )
        self.due_table.setMinimumHeight(180)
        due_card.add(self.due_table)
        self.add(due_card)

        group = QHBoxLayout()
        group.setSpacing(12)

        self.debit_card = Card("借记余额（按币种）")
        self.debit_table = make_table(["币种", "余额", "折人民币"], stretch_col=0)
        self.debit_table.setMinimumHeight(150)
        self.debit_card.add(self.debit_table)

        self.credit_card = Card("信用卡欠款（按币种）")
        self.credit_table = make_table(["币种", "欠款", "折人民币"], stretch_col=0)
        self.credit_table.setMinimumHeight(150)
        self.credit_card.add(self.credit_table)

        group.addWidget(self.debit_card, 1)
        group.addWidget(self.credit_card, 1)
        holder = QWidget()
        holder.setLayout(group)
        self.add(holder)

        self.stats_card = Card("卡包概况")
        self.stats_label = self.stats_card.add(self.muted("—"))
        self.add(self.stats_card)
        self.add_stretch()

    # ------------------------------------------------------------------

    def refresh(self) -> None:
        repo = self.repo
        rates = fx_rate_map(repo, self.ctx.live_rates_map())
        ov = analytics.build_overview(repo, rates)

        self.tiles["net"].set_value(
            format_amount(ov.net_worth_cny),
            tone="success" if ov.net_worth_cny >= 0 else "danger",
        )
        # 注意口径：这里是**信用卡欠款**，不是总负债。
        # `ov.liabilities_cny` = 信用卡欠款 + 未结清贷款，用它会让一笔房贷
        # 出现在"信用卡待还"里，数字凭空大出一截（下方饼图用的才是总负债）。
        self.tiles["debt"].set_value(
            format_debt_display(ov.credit_debt_cny), tone="danger")
        self.tiles["due7"].set_value(format_amount(ov.due_7_cny))
        self.tiles["due7"].set_note(
            f"逾期 {len(ov.overdue_items)} 笔 · 近期 {len(ov.due_items)} 笔")
        self.tiles["paid"].set_value(format_amount(ov.paid_this_month_cny))
        self.tiles["loan"].set_value(format_debt_display(ov.loan_total_cny), tone="danger")
        self.tiles["invest"].set_value(format_amount(ov.investment_total_cny), tone="success")

        month_totals = {}
        for statement in repo.statements():
            rate = rates.get(statement.currency)
            if statement.currency == "CNY":
                rate = 1
            if rate is None:
                continue
            month_totals[statement.billingMonth] = month_totals.get(statement.billingMonth, 0) \
                + float(statement.amount) * float(rate)
        self.monthly_chart.set_values(sorted(month_totals.items())[-12:])
        self.balance_chart.set_values(ov.assets_cny, ov.liabilities_cny)

        if ov.missing_rates:
            missing = "、".join(ov.missing_rates)
            detail = ""
            if self.ctx.live_rates_errors:
                detail = "（" + "；".join(self.ctx.live_rates_errors[:3]) + "）"
            elif self.ctx.live_rates_unsupported:
                detail = "（数据源不提供：" + "、".join(
                    self.ctx.live_rates_unsupported[:5]) + "）"
            self.rate_note.setText(
                "⚠ 以下币种未取到实时汇率，未计入折算合计：" + missing + detail
                + "。可到「汇率走势」页重新获取，币种缺失时折算会明确留空、"
                  "不会按 1:1 计算。"
            )
            self.rate_note.show()
        else:
            self.rate_note.setText(
                "汇率来源：exchangerate.dev 实时获取（内存缓存，不落库）；"
                "该币种没有实时汇率时，回退到本机银行牌价里的估值中间价。"
            )

        palette = theme.current()
        rows = list(ov.overdue_items) + list(ov.due_items)
        self.due_table.setSortingEnabled(False)
        self.due_table.setRowCount(0)
        for item in rows:
            st = item.statement
            row = self.due_table.rowCount()
            self.due_table.insertRow(row)
            import time as _t
            due = _t.strftime("%Y-%m-%d", _t.localtime(st.dueDate / 1000)) if st.dueDate else "—"
            days = "已逾期 %d 天" % (-item.days_left) if item.days_left < 0 else \
                ("今天" if item.days_left == 0 else f"{item.days_left} 天")
            set_row(self.due_table, row, [
                due,
                st.institutionSnapshot,
                st.cardNameSnapshot,
                ("****" + st.cardTailSnapshot) if st.cardTailSnapshot else "—",
                st.currency,
                (format_amount(st.outstanding, currency=st.currency), True,
                 palette.danger if item.overdue else None, "尚未还清的部分"),
                (format_amount(item.cny_amount) if item.cny_amount is not None else "缺汇率",
                 True, None, ""),
                (days, False, palette.danger if item.overdue else None, ""),
            ])
        self.due_table.setSortingEnabled(True)

        self._fill_currency_table(self.debit_table, ov.debit_balance, liability=False)
        self._fill_currency_table(self.credit_table, ov.credit_debt, liability=True)

        self._fill_card_strip()
        text = (f"使用中 {ov.cards_active} 张"
                f" · 已注销 {ov.cards_cancelled} 张"
                f" · 未结清账单 {ov.unsettled_count} 笔")
        if ov.unsettled_foreign:
            text += f"（其中外币 {ov.unsettled_foreign} 笔）"
        self.stats_label.setText(text)

    @staticmethod
    def _fill_currency_table(table, rows, *, liability: bool) -> None:
        table.setSortingEnabled(False)
        table.setRowCount(0)
        # 欠款行的两列都要按负数展示：金额列和折人民币列口径不同会
        # 出现「欠款 -9.69 美元、折人民币却是正数」的自相矛盾。
        fmt = format_debt_display if liability else format_amount
        for item in rows:
            row = table.rowCount()
            table.insertRow(row)
            converted = (fmt(item.converted) if item.converted is not None
                         else "缺汇率")
            set_row(table, row, [
                item.currency,
                (fmt(item.amount, currency=item.currency), True),
                (converted, True),
            ])
        table.setSortingEnabled(True)

    def _fill_card_strip(self) -> None:
        while self.strip_layout.count():
            item = self.strip_layout.takeAt(0)
            widget = item.widget()
            if widget is not None:
                widget.setParent(None)
                widget.deleteLater()
        cards = self.repo.cards(include_cancelled=False)[:STRIP_LIMIT]
        self.strip_card.setVisible(bool(cards))
        if not cards:
            return
        banks = {bank.displayName: bank for bank in self.repo.banks()}
        logos = self.repo.card_org_logos()
        for card in cards:
            face = CardFaceWidget(self.strip_row, compact=True)
            face.setMinimumWidth(190)
            face.setToolTip(f"{card.institution} · {card.cardName}")
            face.set_card(card, bank=banks.get(card.institution),
                          org_logo=logos.get(card.cardOrganization))
            self.strip_layout.addWidget(face)
        self.strip_layout.addStretch(1)

