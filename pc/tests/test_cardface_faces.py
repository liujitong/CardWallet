"""CUSTOM 卡面图的净图处理：烤进源图的黑色圆角底必须抹掉，真黑卡不能误伤。

背景：库里两张真实卡面（邮储绿卡通、招行星巴克）的源图不是透明 PNG，
卡片圆角以外的区域被压成了不透明纯黑，浅色主题下四角露出黑弧。
"""
from __future__ import annotations

from PySide6.QtCore import Qt
from PySide6.QtGui import QColor, QImage, QPainter

from cardwallet_pc.ui.cardface import strip_baked_black_corners


def _image(corner_rgb) -> QImage:
    """100×63 的合成卡面：四角是 `corner_rgb`，中间一块不相连的红色主体。"""
    img = QImage(100, 63, QImage.Format_RGB32)
    img.fill(QColor(*corner_rgb))
    painter = QPainter(img)
    painter.fillRect(8, 8, 84, 47, Qt.red)
    painter.end()
    return img


def test_black_baked_corners_become_transparent():
    img = strip_baked_black_corners(_image((0, 0, 0)))
    for x, y in ((0, 0), (99, 0), (0, 62), (99, 62)):
        assert img.pixelColor(x, y).alpha() == 0, f"({x},{y}) 仍是黑角"
    # 与四角不相连的卡面主体一概不动
    center = img.pixelColor(50, 31)
    assert center.alpha() == 255 and center.red() == 255


def test_dark_gray_and_white_corners_pass_through_untouched():
    # 工行 AMEX 的深灰四角 (38,38,38) 高于阈值：原样返回，一个字节都不碰
    gray = _image((38, 38, 38))
    assert strip_baked_black_corners(gray) is gray
    # 真黑卡（工行奋斗等）的源图四角是白底：同样原样返回
    white = _image((255, 255, 255))
    assert strip_baked_black_corners(white) is white
