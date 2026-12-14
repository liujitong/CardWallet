"""页面注册表：key → (标题, 类)。主窗口与跨页跳转都按 key 定位。

4.0 起 PC 端是**只读的可视化客户端**：手机是唯一能写数据的端，这里只负责把
备份里的数据看明白。因此删掉了三个纯录入页面（外币还款助手、基础资料与服务、
截图导入），并把设置页收成「数据源」。
"""
from __future__ import annotations

from .assets import AssetsPage
from .calendar import CalendarPage
from .cards import CardsPage
from .investments import InvestmentsPage
from .loans import LoansPage
from .overview import OverviewPage
from .rates import RatesPage
from .settings import SettingsPage
from .statements import StatementsPage
from .todos import TodosPage

# 顺序即左侧导航顺序
PAGES = [
    ("overview", "概览", OverviewPage),
    ("cards", "卡包", CardsPage),
    ("assets", "资产", AssetsPage),
    ("rates", "汇率走势", RatesPage),
    ("statements", "信用卡账单", StatementsPage),
    ("loans", "贷款", LoansPage),
    ("investments", "投资", InvestmentsPage),
    ("calendar", "财务日历", CalendarPage),
    ("todos", "待办", TodosPage),
    # key 刻意仍叫 "settings"：`prefs.last_page` 把这个字符串持久化在
    # settings.json 里，改成 "data" 会让老用户上次停留的分区静默失效。
    # 只改标题，不改 key，成本为零。
    ("settings", "数据源", SettingsPage),
]

PAGE_KEYS = [key for key, _, _ in PAGES]
PAGE_TITLES = {key: title for key, title, _ in PAGES}

__all__ = ["PAGES", "PAGE_KEYS", "PAGE_TITLES"]
