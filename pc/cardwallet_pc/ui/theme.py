"""Material 3 设计令牌与全局样式表。

界面只用这里的语义色，不散落硬编码十六进制——深色模式才能一键切换。

## 为什么是「派生属性」而不是再加一堆字段

[Palette] 的 16 个字段被 `common.py`、`charts.py` 和全部页面共用，动一个就是几十处
改动。M3 需要的额外角色（`surface_container` / `outline_variant` / `primary_container`
之类）因此都用**从既有字段算出来的属性**给出，而不是新增字段：
浅色与深色两套调色板各自只有一处定义，颜色关系不可能漂移。

## 为什么 `current()` 必须存在

`Badge` 的浅色底、`Tile` 的数值色、`charts.py` 的九个颜色、`calendar.py` 的三处
日期底色，都写在**控件的 `setStyleSheet` 里**——它们拿不到 `palette(mode)` 的返回值，
只能在切主题时被动重取。`current()` 就是那个「当前是哪套调色板」的单一来源，
没有它这些位置只能硬编码，深色模式下会变成一块块浅色补丁。

## 与 Android 端的关系

配色语义与 Android 的 `ui/theme/Color.kt` 对齐（冷暖调子不同，但
「欠款=红 / 结清=绿 / 主色=靛蓝」这套语义一致），这样同一个备份在两端看起来是
同一个应用。
"""
from __future__ import annotations

from dataclasses import dataclass


def _mix(a: str, b: str, t: float) -> str:
    """把 `a` 按比例 `t` 混向 `b`（t=0 得 a，t=1 得 b）。

    只做十六进制字符串运算，`theme.py` 因此保持**零 Qt 依赖**——
    它可以被数据层与测试直接 import，不必先有 QApplication。
    """
    pa = [int(a[i:i + 2], 16) for i in (1, 3, 5)]
    pb = [int(b[i:i + 2], 16) for i in (1, 3, 5)]
    return "#" + "".join(f"{round(x + (y - x) * t):02x}" for x, y in zip(pa, pb))


@dataclass(frozen=True)
class Palette:
    name: str
    window: str
    surface: str
    surface_alt: str
    border: str
    text: str
    text_muted: str
    primary: str
    primary_text: str
    accent: str
    danger: str          # 欠款/逾期
    warning: str
    success: str         # 结清/资产
    chart_1: str
    chart_2: str
    chart_3: str
    chart_4: str

    # ─── M3 角色（全部从上面 16 个字段派生，不新增定义） ───

    @property
    def surface_container(self) -> str:
        """比 surface 低一档的容器色：卡片内嵌区块、表格头、导航底色。"""
        return self.surface_alt

    @property
    def surface_container_high(self) -> str:
        """再高一档：悬停态、需要从周围浮起来的区块。"""
        return _mix(self.surface, self.text, 0.06)

    @property
    def on_surface_variant(self) -> str:
        """次要文字（M3 命名，等价于既有 `text_muted`）。"""
        return self.text_muted

    @property
    def outline(self) -> str:
        """明显描边（输入框、获得焦点的容器）。"""
        return self.border

    @property
    def outline_variant(self) -> str:
        """更淡的分隔线：表格行底线、卡片描边。用太深会显得脏。"""
        return _mix(self.border, self.surface, 0.45)

    @property
    def primary_container(self) -> str:
        """选中/悬停底色。M3 的选中态是**淡色底 + 原色字**，不是反白。"""
        return _mix(self.primary, self.surface, 0.88)

    @property
    def danger_container(self) -> str:
        return _mix(self.danger, self.surface, 0.88)

    @property
    def primary_hover(self) -> str:
        """主按钮悬停。复用既有的 accent，不再手写一个新蓝。"""
        return self.accent


LIGHT = Palette(
    name="light",
    window="#f4f5f7",
    surface="#ffffff",
    surface_alt="#fafbfc",
    border="#dfe3e8",
    text="#1f2328",
    text_muted="#6b7280",
    primary="#1f6feb",
    primary_text="#ffffff",
    accent="#0969da",
    danger="#c0392b",
    warning="#b7791f",
    success="#1a7f37",
    chart_1="#1f6feb",
    chart_2="#1a7f37",
    chart_3="#b7791f",
    chart_4="#8250df",
)

DARK = Palette(
    name="dark",
    window="#161b22",
    surface="#1c2128",
    surface_alt="#22272e",
    border="#373e47",
    text="#e6edf3",
    text_muted="#909dab",
    primary="#4184e4",
    primary_text="#ffffff",
    accent="#539bf5",
    danger="#e5534b",
    warning="#c69026",
    success="#57ab5a",
    chart_1="#4184e4",
    chart_2="#57ab5a",
    chart_3="#c69026",
    chart_4="#986ee2",
)

PALETTES = {"light": LIGHT, "dark": DARK}

#: M3 圆角。`pill` 用于按钮与导航项（M3 的按钮是全圆角）。
RADIUS = {"card": 12, "tile": 12, "pill": 22, "input": 4, "badge": 8, "dialog": 16}
#: 8 的倍数间距刻度。写死像素也行，但成体系之后调整整页疏密只需改这里。
GAP = {"xs": 4, "sm": 8, "md": 12, "lg": 16, "xl": 24}

_CURRENT: Palette = LIGHT


def palette(mode: str) -> Palette:
    return PALETTES.get(mode, LIGHT)


def current() -> Palette:
    """当前生效的调色板。给那些必须在 `setStyleSheet` 里取色的控件用。"""
    return _CURRENT


def set_current(p: Palette) -> None:
    """切主题时由主窗口调用，见模块开头的说明。"""
    global _CURRENT
    _CURRENT = p


# ─────────────────────────── 样式表（按部件拆成具名函数，便于单独 diff） ───────


def _base(p: Palette, base: int, small: int) -> str:
    return f"""
QWidget {{
    background: {p.window};
    color: {p.text};
    font-size: {base}px;
}}
QMainWindow, QDialog {{ background: {p.window}; }}

/* 关键的一行：不带 objectName 的裸 QLabel 必须透明，否则卡片换成
   surface_container 填充之后，每个标签都会顶出一块 window 色的砖。 */
QLabel {{ background: transparent; }}
QCheckBox, QRadioButton {{ background: transparent; spacing: 6px; }}
QSplitter::handle {{ background: {p.outline_variant}; }}
QToolTip {{
    background: {p.surface_container_high}; color: {p.text};
    border: 1px solid {p.outline}; padding: 4px 8px;
}}
"""


def _nav(p: Palette) -> str:
    return f"""
/* M3 navigation drawer：胶囊形选中态 + 淡色底 + 原色字 */
QListWidget#Nav {{
    background: {p.surface_container};
    border: none;
    border-right: 1px solid {p.outline_variant};
    outline: 0;
    padding: 12px 10px;
}}
QListWidget#Nav::item {{
    height: 44px;
    margin: 3px 0;
    border-radius: {RADIUS['pill']}px;
    color: {p.on_surface_variant};
}}
QListWidget#Nav::item:hover:!selected {{ background: {p.surface_container_high}; }}
QListWidget#Nav::item:selected {{
    background: {p.primary_container};
    color: {p.primary};
    font-weight: 600;
}}
"""


def _buttons(p: Palette) -> str:
    # 焦点态的 2px 描边必须把 padding 减 1px，否则聚焦时按钮会跳一下——
    # 这是 QSS 里最常见的布局抖动。
    return f"""
QPushButton {{
    background: transparent;
    border: 1px solid {p.outline};
    border-radius: {RADIUS['pill']}px;
    padding: 7px 18px;
    color: {p.primary};
    font-weight: 600;
}}
QPushButton:hover {{ background: {p.primary_container}; }}
QPushButton:pressed {{ background: {p.surface_container_high}; }}
QPushButton:focus {{ border: 2px solid {p.primary}; padding: 6px 17px; }}
QPushButton:disabled {{ color: {p.text_muted}; border-color: {p.outline_variant}; }}
QPushButton#Primary {{
    background: {p.primary}; color: {p.primary_text}; border: none;
    padding: 8px 18px;
}}
QPushButton#Primary:hover {{ background: {p.primary_hover}; }}
QPushButton#Primary:disabled {{ background: {p.outline_variant}; color: {p.text_muted}; }}
QPushButton#Danger {{ color: {p.danger}; border-color: {p.danger}; }}
QPushButton#Danger:hover {{ background: {p.danger_container}; }}
"""


def _inputs(p: Palette) -> str:
    return f"""
QLineEdit, QComboBox, QSpinBox, QDoubleSpinBox, QDateEdit, QPlainTextEdit, QTextEdit {{
    background: {p.surface};
    border: 1px solid {p.outline};
    border-radius: {RADIUS['input']}px;
    padding: 6px 10px;
    selection-background-color: {p.primary};
    selection-color: {p.primary_text};
}}
QLineEdit:focus, QComboBox:focus, QSpinBox:focus, QDoubleSpinBox:focus,
QDateEdit:focus, QPlainTextEdit:focus, QTextEdit:focus {{
    border: 2px solid {p.primary};
    padding: 5px 9px;
}}
QComboBox::drop-down {{ border: none; width: 18px; }}
QComboBox QAbstractItemView {{
    background: {p.surface}; border: 1px solid {p.outline};
    selection-background-color: {p.primary}; selection-color: {p.primary_text};
}}
"""


def _tables(p: Palette) -> str:
    # M3 的数据表**不用竖网格线**，靠行底线分隔；选中态是淡色底 + 原色字。
    return f"""
QTableWidget, QTreeWidget {{
    background: {p.surface};
    border: 1px solid {p.outline_variant};
    border-radius: {RADIUS['card']}px;
    gridline-color: transparent;
    outline: 0;
}}
QTableWidget::item, QTreeWidget::item {{
    padding: 6px 8px;
    border-bottom: 1px solid {p.outline_variant};
}}
QTableWidget::item:selected, QTreeWidget::item:selected {{
    background: {p.primary_container}; color: {p.text};
}}
QHeaderView::section {{
    background: {p.surface_container};
    border: none;
    border-bottom: 1px solid {p.outline};
    padding: 10px 8px;
    font-weight: 600;
    color: {p.text_muted};
}}
QTableCornerButton::section {{ background: {p.surface_container}; border: none; }}
"""


def _tabs(p: Palette) -> str:
    return f"""
/* M3 primary tabs：文字 + 3px 指示条。圆角必须为 0，否则指示条看起来是歪的；
   pane 不能有 border-top，否则指示条与它之间会留一条缝。 */
QTabWidget::pane {{ border: none; background: transparent; }}
QTabBar::tab {{
    background: transparent;
    color: {p.on_surface_variant};
    padding: 10px 16px;
    border: none;
    border-bottom: 3px solid transparent;
}}
QTabBar::tab:selected {{
    color: {p.primary};
    border-bottom: 3px solid {p.primary};
    font-weight: 600;
}}
QTabBar::tab:hover:!selected {{ background: {p.primary_container}; }}
"""


def _scroll(p: Palette) -> str:
    # add-page / sub-page 必须显式透明，否则某些平台样式会在槽里画默认底色。
    return f"""
QScrollBar:vertical {{ background: transparent; width: 10px; margin: 0; }}
QScrollBar::handle:vertical {{
    background: {p.outline_variant}; border-radius: 5px; min-height: 30px;
}}
QScrollBar::handle:vertical:hover {{ background: {p.text_muted}; }}
QScrollBar:horizontal {{ background: transparent; height: 10px; margin: 0; }}
QScrollBar::handle:horizontal {{
    background: {p.outline_variant}; border-radius: 5px; min-width: 30px;
}}
QScrollBar::handle:horizontal:hover {{ background: {p.text_muted}; }}
QScrollBar::add-line, QScrollBar::sub-line,
QScrollBar::add-page, QScrollBar::sub-page {{
    background: transparent; height: 0; width: 0; border: none;
}}
"""


def _containers(p: Palette, base: int, small: int) -> str:
    return f"""
QFrame#Card {{
    background: {p.surface};
    border: 1px solid {p.outline_variant};
    border-radius: {RADIUS['card']}px;
}}
QFrame#Tile {{
    background: {p.surface_container};
    border: none;
    border-radius: {RADIUS['tile']}px;
}}
QFrame#CardHeader {{ background: transparent; border: none; }}
QLabel#CardTitle {{ font-size: {base + 1}px; font-weight: 600; }}
QLabel#Muted {{ color: {p.text_muted}; font-size: {small}px; }}
QLabel#TileCaption {{ color: {p.text_muted}; font-size: {small}px; }}
QLabel#TileValue {{ font-size: {max(14, round(base * 1.55))}px; font-weight: 600; }}
QLabel#HeroValue {{ font-size: {max(18, round(base * 2.0))}px; font-weight: 700; }}
QLabel#PageTitle {{ font-size: {max(14, round(base * 1.55))}px; font-weight: 700; }}
QLabel#Badge {{
    border-radius: {RADIUS['badge']}px; padding: 2px 8px;
    font-size: {small}px; font-weight: 600;
}}
QLabel#Danger {{ color: {p.danger}; font-size: {small}px; }}
QLabel#Success {{ color: {p.success}; font-size: {small}px; }}
QLabel#Warning {{ color: {p.warning}; font-size: {small}px; }}
/* 顶部提示条（迁移完成 / 新建空库）。以前是主窗口里 setStyleSheet 拼出来的，
   移进 QSS 之后切主题不必再单独重设一次。 */
QLabel#Banner {{
    background: {p.warning};
    color: {p.surface};
    padding: 9px 16px;
    border: none;
    font-size: {small}px;
}}
QGroupBox {{
    border: 1px solid {p.outline_variant};
    border-radius: {RADIUS['card']}px;
    margin-top: 12px;
    padding-top: 8px;
}}
QGroupBox::title {{ subcontrol-origin: margin; left: 10px; padding: 0 4px; }}
"""


def _misc(p: Palette, small: int) -> str:
    return f"""
QStatusBar {{
    background: {p.surface_container};
    border-top: 1px solid {p.outline_variant};
    color: {p.text_muted};
}}
QToolBar {{
    background: {p.surface_container};
    border-bottom: 1px solid {p.outline_variant};
    spacing: 6px;
    padding: 6px 8px;
}}
QMenuBar, QMenu {{ background: {p.surface}; color: {p.text}; }}
QMenu::item:selected {{ background: {p.primary_container}; color: {p.primary}; }}
QProgressBar {{
    background: {p.surface_container}; border: none;
    border-radius: 5px; text-align: center; height: 8px; font-size: {small}px;
}}
QProgressBar::chunk {{ background: {p.primary}; border-radius: 5px; }}
"""


def stylesheet(p: Palette, *, scale: float = 1.0) -> str:
    """生成全局 QSS。`scale` 是字体缩放系数（无障碍：缩放字体）。"""
    base = max(9, round(13 * scale))
    small = max(8, round(11 * scale))
    return "\n".join((
        _base(p, base, small),
        _nav(p),
        _buttons(p),
        _inputs(p),
        _tables(p),
        _tabs(p),
        _scroll(p),
        _containers(p, base, small),
        _misc(p, small),
    ))
