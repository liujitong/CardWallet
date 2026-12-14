"""汇率走势页：实时汇率 + 近 7/30 日走势，**不落库**。

1.3 起汇率缓存表整体删除，这一页因此只做两件事：

1. 把 `ctx.live_rates` 里的实时报价摆出来（1 外币折多少人民币）；
2. 按需向 exchangerate.dev 拉近 7 / 30 日序列，画成折线并给出百分位结论。

「样本不足」是**允许的结论**：`fx.WINDOW_30_DAY` 要求至少 20 个样本、覆盖 25 天，
不够就明说「历史数据不足」，绝不拿 3 天的数据冒充「近 30 日」。
"""
from __future__ import annotations

from decimal import Decimal

from PySide6.QtCore import Qt
from PySide6.QtWidgets import QComboBox, QHBoxLayout

from ..charts import RateLineChart
from ..common import Card, button
from ...domain import fx
from ...domain.rates import ActivePair
from .base import BasePage

#: 走势窗口。与手机端 `FxRepaymentViewModel` 用的是同一组门槛，两端结论才一致。
WINDOWS = [("近 7 日", 7, fx.WINDOW_7_DAY), ("近 30 日", 30, fx.WINDOW_30_DAY)]
DEFAULT_WINDOW = "近 30 日"


class RatesPage(BasePage):
    """实时汇率与走势。只读：没有任何写操作，也不写任何缓存表。"""

    title = "汇率走势"
    subtitle = "实时汇率来自 exchangerate.dev，只在本机内存中保留，不写入数据库"

    def __init__(self, ctx, parent=None):
        self._window = DEFAULT_WINDOW
        self._series: list[tuple[str, Decimal]] = []
        super().__init__(ctx, parent)

    # ------------------------------------------------------------------

    def build(self) -> None:
        top = QHBoxLayout()
        self.window_combo = QComboBox(self)
        for label, _days, _rule in WINDOWS:
            self.window_combo.addItem(label)
        self.window_combo.setCurrentText(self._window)
        self.window_combo.currentTextChanged.connect(self._on_window_changed)
        top.addWidget(self.window_combo)

        self.currency_combo = QComboBox(self)
        self.currency_combo.currentTextChanged.connect(self._on_currency_changed)
        top.addWidget(self.currency_combo)
        top.addStretch(1)
        top.addWidget(button("重新获取", on_click=self._fetch_now))
        self.add_layout(top)

        self.chart_card = Card("走势")
        self.chart = RateLineChart(self.chart_card)
        self.chart_card.add(self.chart)
        self.add(self.chart_card)

        self.analysis_card = Card("结论")
        self.analysis_label = self.analysis_card.add(self.muted("—"))
        self.add(self.analysis_card)

        self.live_card = Card("实时汇率")
        self.live_label = self.live_card.add(self.muted("—"))
        self.add(self.live_card)

        self.note = self.muted(
            "汇率方向统一为「1 外币 = X 人民币」。取不到时不猜、不按 1:1 折算，"
            "相关合计会明确留空并提示缺哪种币种。")
        self.add(self.note)
        self.add_stretch()

        self.ctx.liveRatesChanged.connect(self._on_live_rates_changed)

    def add_layout(self, layout) -> None:
        self.content_layout.addLayout(layout)

    # ------------------------------------------------------------------

    def _pairs(self) -> list[ActivePair]:
        return self.ctx.active_fx_pairs()

    def _currencies(self) -> list[str]:
        return sorted(self.ctx.live_rates) or [p.currency for p in self._pairs()]

    def _on_window_changed(self, text: str) -> None:
        self._window = text
        self._load_series()

    def _on_currency_changed(self, text: str) -> None:
        self._load_series()

    def _on_live_rates_changed(self) -> None:
        self.refresh()

    # ------------------------------------------------------------------

    def refresh(self) -> None:
        """只负责**显示**：把已有的实时汇率与序列画出来。

        **不在这里触发拉取**——`liveRatesChanged` 会广播给所有页面，本页再拉一次
        就成了「刷新→拉取→广播→刷新→拉取」的死循环（2026-10-14 实测炸过）。
        拉取只由「重新获取」按钮与启动预热发起。
        """
        self._sync_currency_combo()
        self._fill_live()
        self._load_series()

    def on_show(self) -> None:
        self.refresh()

    def _fetch_now(self) -> None:
        """「重新获取」：拉一次实时汇率，结果经 `liveRatesChanged` 回来重画。"""
        pairs = self._pairs()
        if not pairs:
            self._fill_live()
            return
        self.ctx.refresh_live_rates(pairs)

    # ------------------------------------------------------------------

    def _sync_currency_combo(self) -> None:
        codes = self._currencies()
        current = self.currency_combo.currentText()
        self.currency_combo.blockSignals(True)
        self.currency_combo.clear()
        self.currency_combo.addItems(codes)
        if current in codes:
            self.currency_combo.setCurrentText(current)
        self.currency_combo.blockSignals(False)

    # ------------------------------------------------------------------

    def _fill_live(self) -> None:
        if not self.ctx.live_rates:
            if self.ctx.live_rates_unsupported:
                self.live_label.setText(
                    "数据源不提供这些币种：" + "、".join(self.ctx.live_rates_unsupported[:6]))
            elif self.ctx.live_rates_errors:
                self.live_label.setText(
                    "未获取到实时汇率：" + "；".join(self.ctx.live_rates_errors[:3]))
            else:
                self.live_label.setText("尚未获取实时汇率，可点右上角「重新获取」。")
            return
        lines = []
        for code in sorted(self.ctx.live_rates):
            live = self.ctx.live_rates[code]
            lines.append(f"1 {code} = {live.rate.normalize()} CNY（{live.as_of}）")
        text = "　｜　".join(lines)
        if self.ctx.live_rates_errors:
            text += "\n部分币种未获取：" + "；".join(self.ctx.live_rates_errors[:3])
        self.live_label.setText(text)

    def _load_series(self) -> None:
        """拉当前币种的走势序列（后台线程），回来后画图 + 出结论。"""
        code = self.currency_combo.currentText()
        if not code:
            self._series = []
            self.chart.set_values([])
            self.analysis_label.setText("本机没有外币账户或外币账单，暂无汇率可看。")
            return
        label, days, rule = next((w for w in WINDOWS if w[0] == self._window), WINDOWS[-1])
        pair = ActivePair(currency=code, base_currency="CNY")

        def job():
            from ...domain.live_rates import fetch_rate_series

            if not self.ctx.live_rates_enabled():
                return []
            return fetch_rate_series(self.ctx.fx_provider(), pair, days)

        def done(series):
            self._series = [(str(day), value) for day, value in series]
            self.chart.set_values(self._series)
            self._fill_analysis(label, days, rule)

        self._run(job, "走势已获取", on_done=done)

    def _fill_analysis(self, label: str, days: int, rule) -> None:
        code = self.currency_combo.currentText()
        live = self.ctx.live_rates.get(code)
        current = live.rate if live is not None else None
        if current is None and self._series:
            current = self._series[-1][1]
        if current is None:
            self.analysis_label.setText(f"{label}：尚未获取到 {code} 的汇率。")
            return
        # 用「当前实时价」当比较基准：没有实时价时才退到序列最后一天，
        # 并在文案里说明，绝不假装那是今天的价。
        basis = "实时" if live is not None else "序列末日"
        analysis = fx.analysis_from_series(current, self._series, Decimal(1), rule)
        if not analysis.sufficient:
            self.analysis_label.setText(
                f"{label}：样本不足（{analysis.sample_count} 个），"
                f"不足 {rule.minimum_samples} 个不出结论。")
            return
        self.analysis_label.setText(
            f"{label}（基准：{basis} {current.normalize()}）："
            f"当前{analysis.label}，处于 {analysis.sample_count} 个样本的第 "
            f"{analysis.percentile} 百分位；"
            f"区间 {analysis.minimum.normalize()} ~ {analysis.maximum.normalize()}，"
            f"均值 {analysis.average.normalize()}。")

    def _restyle_own(self) -> None:
        self.chart.restyle()


__all__ = ["RatesPage"]
