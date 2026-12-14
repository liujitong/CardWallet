"""导航图标：内联 SVG path，用 QtSvg 直接栅格化成 QPixmap。

## 为什么不用图标字体或位图

* 位图要为每个尺寸、每种颜色各存一份，主题一换就全废；
* 图标字体要额外打包字体文件（单文件 exe 每 MB 都要算）；
* 而 **QtSvg 本来就得留着**——银行横版 Logo 与卡组织 Logo 大量以 SVG 文本存在
  数据库里（`banks.horizontalLogoSvg` / `card_organization_logos.svgData`），
  卡面渲染离不开它。图标因此是白捡的，不增加任何依赖。

## 颜色为什么要烘进 pixmap

QSS **不能给 QIcon 重新着色**。所以颜色在生成 `QPixmap` 时就填好，
并且用 `addPixmap(pm, Normal, On)` 一次给两个状态：
`QStyledItemDelegate` 按 `state = selected ? On : Off` 取图标，
选中项因此自动变成强调色，不需要在 `navigate()` 里手动换一套图标。
"""
from __future__ import annotations

from functools import lru_cache

from PySide6.QtCore import QByteArray, Qt
from PySide6.QtGui import QIcon, QPainter, QPixmap
from PySide6.QtSvg import QSvgRenderer

#: Material Symbols 风格的单色 path，viewBox 统一 0 0 24 24。
_PATHS: dict[str, str] = {
    "overview": "M4 13h6V4H4v9Zm0 7h6v-5H4v5Zm10 0h6V11h-6v9Zm0-16v5h6V4h-6Z",
    "cards": "M20 4H4a2 2 0 0 0-2 2v12a2 2 0 0 0 2 2h16a2 2 0 0 0 2-2V6a2 2 0 0 0-2-2Zm0 4H4V6h16v2Z",
    "assets": "M12 2 2 7l10 5 10-5-10-5Zm0 9L2 16l10 5 10-5-10-5Z",
    "rates": (
        "M3.5 16.5 9 11l3.5 3.5L20 7l1.4 1.4L12.5 17.5 9 14l-4.1 4.1-1.4-1.6Z"
        "M3 20h2v1H3v-1Zm4 0h2v1H7v-1Zm4 0h2v1h-2v-1Zm4 0h2v1h-2v-1Zm4 0h2v1h-2v-1Z"
    ),
    "statements": "M6 2h9l5 5v15H6V2Zm3 10h8v2H9v-2Zm0 4h8v2H9v-2Z",
    "loans": (
        "M12 2a10 10 0 1 0 0 20 10 10 0 0 0 0-20Zm1 15h-2v-1.2c-1.5-.3-2.4-1.2-2.4-2.6h2c0 "
        ".6.6 1 1.4 1 .8 0 1.3-.3 1.3-.8 0-.5-.4-.7-1.7-1-1.6-.4-2.9-.9-2.9-2.6 0-1.3.9-2.2 "
        "2.3-2.5V6h2v1.3c1.4.3 2.2 1.2 2.2 2.4h-2c0-.5-.5-.9-1.2-.9-.7 0-1.2.3-1.2.7 0 "
        ".5.5.6 1.7.9 1.7.4 2.9 1 2.9 2.7 0 1.4-1 2.3-2.4 2.6V17Z"
    ),
    "investments": "M3 17l6-6 4 4 8-8-1.4-1.4L13 12.2l-4-4L2 15l1 2Z",
    "calendar": (
        "M7 2v2H5a2 2 0 0 0-2 2v14a2 2 0 0 0 2 2h14a2 2 0 0 0 2-2V6a2 2 0 0 0-2-2h-2V2h-2v2H9V2H7Z"
        "m12 8v10H5V10h14Z"
    ),
    "todos": "M9 16.2 4.8 12l-1.4 1.4L9 19 21 7l-1.4-1.4L9 16.2Z",
    "settings": (
        "M12 8a4 4 0 1 0 0 8 4 4 0 0 0 0-8Zm9.4 4-.1 1.2 2 1.5-2 3.4-2.3-.9-1 .6-.3 2.5h-3.9l-.3-2.5-1-.6"
        "-2.3.9-2-3.4 2-1.5L9.1 12l-.1-1.2-2-1.5 2-3.4 2.3.9 1-.6.3-2.5h3.9l.3 2.5 1 .6 2.3-.9 2 3.4-2 1.5.1 1.2Z"
    ),
}

_SVG_TEMPLATE = (
    '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24">'
    '<path fill="{color}" d="{path}"/></svg>'
)


def available() -> bool:
    """画一个最小图形来确认 QtSvg 真的能用。

    自检靠它给出证据：SVG 渲染缺了不会报错，只会让卡面上的银行 Logo
    静默退化成「品牌色色块 + 首字」——正是最难被发现的那类打包问题。
    """
    probe = QSvgRenderer(QByteArray(
        b'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 8 8">'
        b'<path d="M0 0h8v8H0z"/></svg>'))
    return probe.isValid()


@lru_cache(maxsize=64)
def icon(key: str, color: str, selected_color: str, size: int = 20) -> QIcon:
    """取一个导航图标。颜色进缓存键，切主题后自然生成新的一批。"""
    path = _PATHS.get(key)
    if path is None:
        return QIcon()

    def _pixmap(fill: str) -> QPixmap:
        pixmap = QPixmap(size, size)
        pixmap.fill(Qt.transparent)
        painter = QPainter(pixmap)
        QSvgRenderer(QByteArray(
            _SVG_TEMPLATE.format(color=fill, path=path).encode("utf-8")
        )).render(painter)
        painter.end()
        return pixmap

    result = QIcon()
    result.addPixmap(_pixmap(color), QIcon.Normal, QIcon.Off)
    result.addPixmap(_pixmap(selected_color), QIcon.Normal, QIcon.On)
    return result
