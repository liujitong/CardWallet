"""卡面渲染：把一张卡的资料画成它真实的样子。

这是 PC 端「只读可视化」的主视觉。渲染规则**逐条移植自 Android 的
`ui/component/BankCardItem.kt`**，那份 Kotlin 是规范的唯一真源——两端看到的
同一张卡必须长得一样，否则「同一个备份在手机和电脑上不一样」会让人怀疑数据。

## 两种卡面

* `CUSTOM`：用户上传/实拍的卡面图，直接铺满，居中裁剪（`ContentScale.Crop`）。
* 其它（`PRESET`，含历史数据里的 `SOLID`）：程序化绘制——
  品牌色渐变 + 左上银行横版 Logo + 中央掩码卡号 + 左下卡种/等级 + 右下卡组织徽章。

## 几处必须照抄、否则会画错的细节

1. **渐变方向是对角线**：Compose 的 `Brush.linearGradient(colors)` 不传端点时
   默认 `Offset.Zero → Offset.Infinite`，而 `Infinite` 解析成绘制区域的右下角。
   所以是**左上到右下**，不是垂直。写成垂直的看起来「差不多」，
   但每一张卡的下半部分都会比手机端亮或暗一档。
2. **文字颜色按 WCAG 相对亮度判定**，不能用 `QColor.lightness()`（HSL）也不能用
   算术平均。反例：浅品牌蓝 `#A0D8EF`，朴素平均得 0.79 → 判成深色字；
   线性化后是 0.31 → 该用白字。同一个品牌色在两端会得出相反的结果。
3. **`#FF4657D8` 这种 8 位十六进制是 `#AARRGGBB`**，Qt 的解析与 Android 的
   `Color.parseColor` 一致，不要「顺手」截成 6 位——截了会变成另一种颜色。
4. **居中裁剪用 `drawPixmap(target, pixmap, source)` 一步到位**。
   先 `scaled()` 再 `drawPixmap()` 是两步重采样，会明显更糊。
5. Logo 的三态回退顺序照抄：BLOB → SVG → 程序化回退。
   解码与 SVG 解析**只在 `set_card()` 里做一次**并缓存——画廊滚动时每帧重新解码
   一张几百 KB 的图会卡出可见的掉帧。

## 与 Android 必然存在的差异（说清楚，不假装能逐像素对齐）

| 项 | 原因 |
| --- | --- |
| 字体度量 | Android 用 Roboto/Noto + sp，Qt 用系统 UI 字体 + px，文本块宽度差几个百分点 |
| 圆角绝对值 | Android 的 20dp 与卡宽无关；这里按 `宽 / 340dp` 等比缩放，只有卡宽恰好 340dp 时完全吻合 |
| 抗锯齿 | Skia 的解析式 AA 与 Qt 的覆盖率 AA 在圆弧上有亚像素差别，肉眼不可见 |
| `CUSTOM` 空底 | Android 用 `surfaceContainerHigh`，本端没有对应角色，退用 `surface_alt` |
"""
from __future__ import annotations

from PySide6.QtCore import QByteArray, QRectF, Qt
from PySide6.QtGui import (
    QColor, QFont, QFontMetricsF, QImage, QLinearGradient, QPainter, QPainterPath,
    QPen, QPixmap,
)
from PySide6.QtSvg import QSvgRenderer
from PySide6.QtWidgets import QSizePolicy, QWidget

from . import theme

#: Android 卡面的参考宽度（dp）。所有 dp 值 × (控件宽 / 340) = 本控件像素。
DP_REF = 340.0
ASPECT_PRESET = 1.586
ASPECT_COMPACT = 2.2
RADIUS_PRESET_DP = 20.0
RADIUS_CUSTOM_DP = 16.0
RADIUS_LOGO_DP = 6.0

#: 卡组织徽章的回退配色与文字，照抄 `BankCardItem.kt` 的 `defaultBgColor` / `defaultText`。
_ORG_COLORS = {
    "UNIONPAY": "#D32F2F",
    "VISA": "#1A1F71",
    "MASTERCARD": "#EB001B",
    "AMEX": "#006FCF",
    "JCB": "#0E4C96",
}
_ORG_TEXT = {
    "UNIONPAY": "银联",
    "VISA": "VISA",
    "MASTERCARD": "MC",
    "AMEX": "AMEX",
    "JCB": "JCB",
    "OTHER": "",
}

#: 等级代码 → 中文名，照抄 `CardFormatter.levelDisplayName`。
_LEVEL_NAMES = {
    "STANDARD": "普卡",
    "GOLD": "金卡",
    "PLATINUM": "白金卡",
    "TITANIUM": "钛金卡",
    "DIAMOND": "钻石卡",
    "INFINITE": "无限卡",
    "SIGNATURE": "签名卡",
    "WORLD": "世界卡",
    "WORLD_ELITE": "世界精英卡",
    "CENTURION": "百夫长黑金卡",
    "BUSINESS_GOLD": "商务金卡",
    "BUSINESS_PLATINUM": "商务白金卡",
}


# ────────────────────────────── 纯函数（与 Kotlin 一一对应） ──────────────


def mask_card_number(number: str) -> str:
    """掩码卡号，每 4 位一组。照抄 `CardFormatter.maskCardNumber`。

    注意与 `Card.masked_number`（返回 `"****1234"`）**不是一回事**：
    卡面上要的是 `"6222 **** **** 1234"` 这种形式。卡号为空时返回空串，
    卡面上就什么都不画（而不是显示「未填写卡号」）。
    """
    cleaned = "".join(number.split())
    if len(cleaned) <= 8:
        return cleaned
    masked = cleaned[:4] + "*" * (len(cleaned) - 8) + cleaned[-4:]
    return " ".join(masked[i:i + 4] for i in range(0, len(masked), 4))


def luminance(color: QColor) -> float:
    """WCAG 相对亮度。Compose 的 `Color.luminance()` 用的是同一个公式。"""
    def linearize(value: float) -> float:
        return value / 12.92 if value <= 0.03928 else ((value + 0.055) / 1.055) ** 2.4

    return (0.2126 * linearize(color.redF())
            + 0.7152 * linearize(color.greenF())
            + 0.0722 * linearize(color.blueF()))


def level_display_name(level: str | None) -> str:
    """等级中文名。认不出来就原样返回——不猜。"""
    text = (level or "").strip()
    return _LEVEL_NAMES.get(text, text)


def _brand_color(bank) -> QColor:
    """银行品牌色。取不到就用 Android 的兜底蓝（`#FF4657D8` 去 alpha）。"""
    raw = (getattr(bank, "brandColor", "") or "").strip()
    color = QColor(raw) if raw else QColor()
    return color if color.isValid() else QColor("#4657D8")


def _alpha(color: QColor, factor: float) -> QColor:
    out = QColor(color)
    out.setAlphaF(max(0.0, min(1.0, factor)))
    return out


def _darken(color: QColor) -> QColor:
    """Android 的第二档渐变：R×0.62 / G×0.62 / B×0.72。"""
    return QColor.fromRgbF(
        min(1.0, color.redF() * 0.62),
        min(1.0, color.greenF() * 0.62),
        min(1.0, color.blueF() * 0.72),
    )


def _short_name(display_name: str) -> str:
    return display_name[2:] if display_name.startswith("中国") else display_name


def _first_char(display_name: str) -> str:
    """回退 Logo 圆里的那个字。照抄 Kotlin 的 `drop(2).take(1).ifEmpty { take(1) }`。

    所以「招商银行」圈里是「商」、「中国银行」圈里是「银」。看着有点怪，
    但两端要一致——**不要**「修正」它。
    """
    if display_name.startswith("中国") and len(display_name) > 2:
        return display_name[2]
    return display_name[:1]


class _Sprite:
    """一个已解码的 Logo 素材：位图 / SVG / 程序化回退三态之一。

    构造时就把字节解完（`set_card` 里做一次），`paint` 只负责画。
    """

    __slots__ = ("_pixmap", "_renderer", "_size", "_text", "_color")

    def __init__(self, image_data, svg_text: str, *, fallback_text: str = "",
                 fallback_color: QColor | None = None) -> None:
        self._pixmap: QPixmap | None = None
        self._renderer: QSvgRenderer | None = None
        self._size = None
        self._text = fallback_text
        self._color = fallback_color or QColor("#888888")

        if image_data:
            pixmap = QPixmap()
            if pixmap.loadFromData(bytes(image_data)) and not pixmap.isNull():
                self._pixmap = pixmap
                self._size = pixmap.size()
                return
        if svg_text and svg_text.strip():
            renderer = QSvgRenderer(QByteArray(svg_text.encode("utf-8")))
            if renderer.isValid():
                self._renderer = renderer
                self._size = renderer.defaultSize()
                return

    @property
    def valid(self) -> bool:
        return self._pixmap is not None or self._renderer is not None

    def natural_ratio(self) -> float:
        """宽高比。回退态返回 0，由调用方自行决定尺寸。"""
        if self._size is None or self._size.height() <= 0:
            return 0.0
        return self._size.width() / self._size.height()

    def paint(self, painter: QPainter, rect: QRectF) -> None:
        """按 `ContentScale.Fit` 的语义画进 `rect`（保持比例、居中）。"""
        if self._pixmap is not None:
            painter.drawPixmap(rect, self._pixmap, QRectF(self._pixmap.rect()))
        elif self._renderer is not None:
            self._renderer.render(painter, rect)


class CardFaceWidget(QWidget):
    """一张卡的卡面。全部在 `paintEvent` 里画，没有子控件、没有 QLayout。

    刻意不用 QLabel + 富文本拼卡面：HTML 富文本的行高、字距、颜色都无法精确控制，
    而且 `letter-spacing` 在 QLabel 里根本不生效（卡号的 2sp 字距就做不出来）。
    """

    def __init__(self, parent: QWidget | None = None, *, compact: bool = False) -> None:
        super().__init__(parent)
        self._compact = compact
        self._aspect = ASPECT_COMPACT if compact else ASPECT_PRESET
        self._card = None
        self._bank = None
        self._face_pixmap: QPixmap | None = None
        self._bank_logo: _Sprite | None = None
        self._org_logo: _Sprite | None = None
        policy = QSizePolicy(QSizePolicy.Preferred, QSizePolicy.Preferred)
        policy.setHeightForWidth(True)
        self.setSizePolicy(policy)

    # ------------------------------------------------------------ 数据

    def set_card(self, card, *, bank=None, org_logo=None) -> None:
        """唯一的入口。解码图片与解析 SVG 都在这里做一次，`paintEvent` 里零解析。"""
        self._card = card
        self._bank = bank
        self._face_pixmap = None
        self._bank_logo = None
        self._org_logo = None

        raw = getattr(card, "cardFaceImage", None)
        # 用 `is not None` 而不是真值判断：空 BLOB（b""）在 Kotlin 里 `!= null`
        # 成立因而走 CUSTOM 分支并落到「空底」回退；Python 里 b"" 是 falsy，
        # 真值判断会错误地掉进 PRESET 分支，两端就不一样了。
        if raw is not None:
            image = QImage()
            if image.loadFromData(bytes(raw)) and not image.isNull():
                # 源图四角被烤成纯黑的（见 strip_baked_black_corners）在此一并净掉，
                # 仍然只在解码时做一次，paintEvent 保持零处理。
                self._face_pixmap = QPixmap.fromImage(strip_baked_black_corners(image))

        if bank is not None:
            self._bank_logo = _Sprite(
                getattr(bank, "horizontalLogoData", None),
                getattr(bank, "horizontalLogoSvg", "") or "",
                fallback_text=getattr(bank, "displayName", "") or "",
                fallback_color=_brand_color(bank),
            )
        if org_logo is not None:
            self._org_logo = _Sprite(
                getattr(org_logo, "imageData", None),
                getattr(org_logo, "svgData", "") or "",
            )
        self.update()

    def hasHeightForWidth(self) -> bool:  # noqa: N802 - Qt 命名
        return True

    def restyle(self) -> None:
        """切主题后重绘。`CUSTOM` 空底与 `PRESET` 的字色都取自当前调色板。"""
        self.update()

    def heightForWidth(self, width: int) -> int:  # noqa: N802 - Qt 命名
        return max(1, round(width / self._aspect))

    # ------------------------------------------------------------ 绘制

    def paintEvent(self, _event) -> None:  # noqa: N802 - Qt 命名
        card = self._card
        if card is None:
            return
        painter = QPainter(self)
        painter.setRenderHints(QPainter.Antialiasing
                               | QPainter.SmoothPixmapTransform
                               | QPainter.TextAntialiasing)
        rect = QRectF(self.rect())
        scale = rect.width() / DP_REF
        if getattr(card, "cardFaceType", "") == "CUSTOM" and card.cardFaceImage is not None:
            self._paint_custom(painter, rect, scale)
        else:
            self._paint_preset(painter, rect, scale)
        painter.end()

    def _paint_custom(self, painter: QPainter, rect: QRectF, scale: float) -> None:
        radius = RADIUS_CUSTOM_DP * scale
        path = QPainterPath()
        path.addRoundedRect(rect, radius, radius)
        painter.setClipPath(path)
        if self._face_pixmap is None:
            # Android 用的是 surfaceContainerHigh，本端没有对应角色，退用 surface_alt
            painter.fillRect(rect, QColor(theme.current().surface_alt))
            return
        source = _center_crop(self._face_pixmap, rect)
        painter.drawPixmap(rect, self._face_pixmap, source)

    def _paint_preset(self, painter: QPainter, rect: QRectF, scale: float) -> None:
        card = self._card
        compact = self._compact
        radius = RADIUS_PRESET_DP * scale
        path = QPainterPath()
        path.addRoundedRect(rect, radius, radius)
        painter.setClipPath(path)

        brand = _brand_color(self._bank)
        gradient = QLinearGradient(rect.topLeft(), rect.bottomRight())
        first = _alpha(brand, brand.alphaF() if brand.alphaF() < 1.0 else 0.96)
        gradient.setColorAt(0.0, first)
        gradient.setColorAt(1.0, _darken(brand))
        painter.fillRect(rect, gradient)

        # 1dp 白色 18% 描边。Compose 的 border 画在形状边界内侧，这里把路径内缩
        # 半个笔宽，否则会被上面的 clip 吃掉一半。
        half = scale / 2.0
        border = QPainterPath()
        border.addRoundedRect(rect.adjusted(half, half, -half, -half),
                             max(0.0, radius - half), max(0.0, radius - half))
        painter.setPen(QPen(QColor(255, 255, 255, 46), scale))
        painter.setBrush(Qt.NoBrush)
        painter.drawPath(border)

        foreground = QColor(255, 255, 255) if luminance(brand) < 0.56 else QColor("#151821")
        pad = (14.0 if compact else 20.0) * scale

        top_bottom = self._paint_bank_logo(painter, rect, scale, pad)
        bottom_top = self._paint_bottom_row(painter, rect, scale, pad, foreground)

        if not compact:
            self._paint_card_number(painter, rect, scale, top_bottom, bottom_top,
                                    foreground)

    def _paint_bank_logo(self, painter: QPainter, rect: QRectF, scale: float,
                         pad: float) -> float:
        """左上角的银行横版 Logo（白底圆角小牌）。返回它的底边 y。"""
        sprite = self._bank_logo
        if self._bank is None:
            return rect.top() + pad
        logo_h = (28.0 if self._compact else 36.0) * scale
        pill_pad_h = 8.0 * scale
        pill_pad_v = 3.0 * scale

        content_w = 0.0
        fallback = None
        if sprite is not None and sprite.valid:
            ratio = sprite.natural_ratio()
            content_w = logo_h * ratio if ratio > 0 else logo_h
        elif sprite is not None:
            fallback = self._font(scale, 10 if self._compact else 12, QFont.Bold)
            text = _short_name(getattr(self._bank, "displayName", "") or "")
            metrics = QFontMetricsF(fallback)
            circle = (18.0 if self._compact else 24.0) * scale
            content_w = (circle + 6.0 * scale + metrics.horizontalAdvance(text)
                         + 16.0 * scale)
        else:
            return rect.top() + pad

        pill = QRectF(rect.left() + pad, rect.top() + pad,
                      content_w + 2 * pill_pad_h, logo_h + 2 * pill_pad_v)
        painter.setPen(Qt.NoPen)
        painter.setBrush(_alpha(QColor(255, 255, 255), 0.92))
        pill_path = QPainterPath()
        pill_path.addRoundedRect(pill, 8.0 * scale, 8.0 * scale)
        painter.drawPath(pill_path)

        inner = QRectF(pill.left() + pill_pad_h, pill.top() + pill_pad_v,
                       content_w, logo_h)
        if fallback is not None:
            self._paint_logo_fallback(painter, inner, scale, fallback)
        else:
            # Fit：保持比例、在 inner 内居中
            painter.save()
            painter.setClipRect(inner)
            fitted = _fit_rect(inner, sprite.natural_ratio() or 1.0)
            sprite.paint(painter, fitted)
            painter.restore()
        return pill.bottom()

    def _paint_logo_fallback(self, painter: QPainter, area: QRectF, scale: float,
                             font: QFont) -> None:
        """回退 Logo：品牌色圆角底 + 白色 20% 圆内嵌首字 + 白色粗体银行名。"""
        brand = _brand_color(self._bank)
        background = QPainterPath()
        background.addRoundedRect(area, RADIUS_LOGO_DP * scale, RADIUS_LOGO_DP * scale)
        painter.setPen(Qt.NoPen)
        painter.setBrush(brand)
        painter.drawPath(background)

        display_name = getattr(self._bank, "displayName", "") or ""
        circle_size = (18.0 if self._compact else 24.0) * scale
        circle = QRectF(area.left() + 8.0 * scale,
                        area.center().y() - circle_size / 2,
                        circle_size, circle_size)
        painter.setBrush(_alpha(QColor(255, 255, 255), 0.20))
        painter.drawEllipse(circle)

        char_font = self._font(scale, 10 if self._compact else 13, QFont.Bold)
        painter.setFont(char_font)
        painter.setPen(QColor(255, 255, 255))
        painter.drawText(circle, Qt.AlignCenter, _first_char(display_name))

        painter.setFont(font)
        text_rect = QRectF(circle.right() + 6.0 * scale, area.top(),
                           area.width() - (circle.width() + 14.0 * scale),
                           area.height())
        metrics = QFontMetricsF(font)
        text = metrics.elidedText(_short_name(display_name), Qt.ElideRight,
                                  text_rect.width())
        painter.drawText(text_rect, Qt.AlignVCenter | Qt.AlignLeft, text)

    def _paint_card_number(self, painter: QPainter, rect: QRectF, scale: float,
                           top_bottom: float, bottom_top: float,
                           foreground: QColor) -> None:
        number = mask_card_number(getattr(self._card, "cardNumber", "") or "")
        if not number:
            return
        font = self._font(scale, 18, QFont.Medium)
        font.setLetterSpacing(QFont.AbsoluteSpacing, 2.0 * scale)
        painter.setFont(font)
        painter.setPen(_alpha(foreground, 0.90))
        band = QRectF(rect.left(), top_bottom, rect.width(),
                      max(0.0, bottom_top - top_bottom))
        painter.drawText(band, Qt.AlignVCenter | Qt.AlignLeft, number)

    def _paint_bottom_row(self, painter: QPainter, rect: QRectF, scale: float,
                          pad: float, foreground: QColor) -> float:
        """左下「卡种 + 等级」与右下「卡组织徽章」。返回这一行的顶边 y。"""
        card = self._card
        name_font = self._font(scale, 11 if self._compact else 12, QFont.Normal)
        level_font = self._font(scale, 10, QFont.Normal)
        name_metrics = QFontMetricsF(name_font)

        level_text = level_display_name(getattr(card, "cardLevel", None))
        line_h = name_metrics.height() + (level_font.pixelSize() + 3 * scale
                                         if level_text else 0)
        bottom = rect.bottom() - pad
        top = bottom - line_h

        badge_rect = self._org_badge_rect(painter, rect, scale, pad, bottom)
        available = rect.width() - 2 * pad - (
            (badge_rect.width() + 8 * scale) if badge_rect is not None else 0)
        if self._compact:
            available -= name_metrics.horizontalAdvance("**** 0000") + 8 * scale
        available = max(0.0, available)

        painter.setFont(name_font)
        painter.setPen(_alpha(foreground, 0.90))
        painter.drawText(
            QRectF(rect.left() + pad, top, available, name_metrics.height()),
            Qt.AlignVCenter | Qt.AlignLeft,
            name_metrics.elidedText(getattr(card, "cardName", "") or "",
                                    Qt.ElideRight, available))

        if level_text:
            painter.setFont(level_font)
            painter.setPen(_alpha(foreground, 0.72))
            painter.drawText(
                QRectF(rect.left() + pad, top + name_metrics.height(), available,
                       level_font.pixelSize() + 3 * scale),
                Qt.AlignVCenter | Qt.AlignLeft,
                QFontMetricsF(level_font).elidedText(level_text, Qt.ElideRight, available))

        if badge_rect is not None:
            painter.save()
            painter.setClipRect(badge_rect)
            self._paint_org_logo(painter, badge_rect, scale)
            painter.restore()

        if self._compact:
            font = self._font(scale, 12, QFont.Medium)
            painter.setFont(font)
            painter.setPen(_alpha(foreground, 0.80))
            tail = getattr(card, "cardNumber", "") or ""
            text = f"**** {tail[-4:]}" if len(tail) >= 4 else ""
            if text:
                right = (badge_rect.left() - 8 * scale) if badge_rect is not None \
                    else rect.right() - pad
                metrics = QFontMetricsF(font)
                width = metrics.horizontalAdvance(text)
                painter.drawText(QRectF(right - width, bottom - metrics.height(),
                                        width, metrics.height()),
                                 Qt.AlignVCenter | Qt.AlignLeft, text)
        return top

    def _org_badge_rect(self, painter: QPainter, rect: QRectF, scale: float,
                        pad: float, bottom: float) -> QRectF | None:
        """右下角卡组织徽章的位置与尺寸。`widthIn(min=32, max=48)`，高度 20dp。"""
        organization = getattr(self._card, "cardOrganization", "") or ""
        sprite = self._org_logo
        height = 20.0 * scale
        if sprite is not None and sprite.valid:
            ratio = sprite.natural_ratio()
            width = min(max(height * ratio, 32.0 * scale), 48.0 * scale)
        else:
            text = _ORG_TEXT.get(organization, "")
            if not text:
                return None
            font = self._font(scale, 10, QFont.Bold)
            width = QFontMetricsF(font).horizontalAdvance(text) + 16.0 * scale
            height = QFontMetricsF(font).height() + 6.0 * scale
        return QRectF(rect.right() - pad - width, bottom - height, width, height)

    def _paint_org_logo(self, painter: QPainter, area: QRectF, scale: float) -> None:
        organization = getattr(self._card, "cardOrganization", "") or ""
        sprite = self._org_logo
        if sprite is not None and sprite.valid:
            sprite.paint(painter, _fit_rect(area, sprite.natural_ratio() or 1.0))
            return
        text = _ORG_TEXT.get(organization, "")
        if not text:
            return
        color = QColor(_ORG_COLORS.get(organization, "#000000"))
        if not color.isValid():
            color = QColor("#000000")
        path = QPainterPath()
        path.addRoundedRect(area, 4.0 * scale, 4.0 * scale)
        painter.setPen(Qt.NoPen)
        painter.setBrush(_alpha(color, 0.90))
        painter.drawPath(path)
        font = self._font(scale, 10, QFont.Bold)
        painter.setFont(font)
        painter.setPen(QColor(255, 255, 255))
        painter.drawText(area, Qt.AlignCenter, text)

    @staticmethod
    def _font(scale: float, pixel_size: float, weight) -> QFont:
        font = QFont()
        font.setPixelSize(max(6, round(pixel_size * scale)))
        font.setWeight(weight)
        return font


class BankLogoLockup(QWidget):
    """资产页用的银行标识组合：圆角底板 + 横版 Logo。

    Android 用的是**固定的浅色** `#EFF1F8`（为了让含黑色文字的横版 SVG 在深色
    模式下也清楚）。本端深色模式下改用 `surface_container`，否则深色界面上会出现
    一块刺眼的白。这是刻意的偏差。
    """

    def __init__(self, parent: QWidget | None = None) -> None:
        super().__init__(parent)
        self._bank = None
        self._sprite: _Sprite | None = None
        self.setMinimumHeight(38)

    def set_bank(self, bank) -> None:
        self._bank = bank
        self._sprite = None
        if bank is not None:
            self._sprite = _Sprite(
                getattr(bank, "horizontalLogoData", None),
                getattr(bank, "horizontalLogoSvg", "") or "",
                fallback_text=getattr(bank, "displayName", "") or "",
                fallback_color=_brand_color(bank),
            )
        self.update()

    def restyle(self) -> None:
        self.update()

    def paintEvent(self, _event) -> None:  # noqa: N802 - Qt 命名
        if self._bank is None:
            return
        painter = QPainter(self)
        painter.setRenderHints(QPainter.Antialiasing | QPainter.SmoothPixmapTransform
                               | QPainter.TextAntialiasing)
        rect = QRectF(self.rect())
        palette = theme.current()
        path = QPainterPath()
        path.addRoundedRect(rect, 10, 10)
        painter.setPen(Qt.NoPen)
        painter.setBrush(QColor(palette.surface_container))
        painter.drawPath(path)

        inner = rect.adjusted(10, 7, -10, -7)
        sprite = self._sprite
        if sprite is not None and sprite.valid:
            painter.save()
            painter.setClipRect(inner)
            sprite.paint(painter, _fit_rect(inner, sprite.natural_ratio() or 1.0))
            painter.restore()
            painter.end()
            return
        font = QFont()
        font.setPixelSize(12)
        font.setWeight(QFont.Bold)
        painter.setFont(font)
        painter.setPen(QColor(255, 255, 255))
        brand = QPainterPath()
        brand.addRoundedRect(inner, RADIUS_LOGO_DP, RADIUS_LOGO_DP)
        painter.setBrush(_brand_color(self._bank))
        painter.drawPath(brand)
        display_name = getattr(self._bank, "displayName", "") or ""
        painter.drawText(inner.adjusted(8, 0, -8, 0), Qt.AlignVCenter | Qt.AlignLeft,
                         _short_name(display_name))
        painter.end()


# ────────────────────────────────── 几何辅助 ──────────────────────────────────


def _center_crop(pixmap: QPixmap, target: QRectF) -> QRectF:
    """`ContentScale.Crop` 的源矩形：居中取一块与目标同宽高比的区域。"""
    if pixmap.width() <= 0 or pixmap.height() <= 0 or target.height() <= 0:
        return QRectF(pixmap.rect())
    scale = max(target.width() / pixmap.width(), target.height() / pixmap.height())
    width = target.width() / scale
    height = target.height() / scale
    return QRectF((pixmap.width() - width) / 2.0, (pixmap.height() - height) / 2.0,
                  width, height)


def _fit_rect(area: QRectF, ratio: float) -> QRectF:
    """`ContentScale.Fit`：在 `area` 内保持比例、居中。"""
    if ratio <= 0 or area.height() <= 0:
        return area
    width = area.height() * ratio
    if width > area.width():
        width = area.width()
    height = width / ratio if ratio else area.height()
    return QRectF(area.center().x() - width / 2.0,
                  area.center().y() - height / 2.0, width, height)


# ────────────────────────── CUSTOM 卡面图的净图处理 ──────────────────────────

#: 「烤进图里的黑角」判定阈值。库里真实的坏图（邮储绿卡通、招行星巴克）四角
#: 是不透明纯黑（各通道 ≤ 11）；真黑卡（工行奋斗、招行全币种）四角是白色、
#: 深灰卡（工行 AMEX）四角是 (38,38,38)——都够不着这个阈值，不会被误伤。
_BLACK_CORNER_MAX = 24


def _is_opaque_black(color: QColor) -> bool:
    return (color.alpha() >= 200 and color.red() <= _BLACK_CORNER_MAX
            and color.green() <= _BLACK_CORNER_MAX and color.blue() <= _BLACK_CORNER_MAX)


def strip_baked_black_corners(image: QImage) -> QImage:
    """把 CUSTOM 卡面源图里「烤成不透明纯黑的圆角外区域」抹成透明。

    部分卡面网图不是透明 PNG：卡片圆角以外的四角被压成了纯黑，浅色主题下
    卡包画廊与概览卡片条的四角会露出一截黑弧。这里从四个角做洪泛填充，
    只抹掉**与角相连**的近黑像素；卡面设计本身的黑色区域不与四角相连
    （真黑卡的源图四角是白的），一概不动。抹掉后由控件自身的圆角裁剪
    补上干净的角。坏图极少且判定理据见 `_BLACK_CORNER_MAX`，好图只花
    四次取色就原样返回。

    ponytail: 天真启发式——只认「不透明且各通道 ≤24」的黑角，更浅的灰底
    不管，黑弧与卡面衔接处的抗锯齿过渡像素也可能留一圈极淡的边。要放宽
    阈值前先拿库内真实卡面样本逐张过一遍。
    """
    if image.isNull():
        return image
    w, h = image.width(), image.height()
    corners = [(0, 0), (w - 1, 0), (0, h - 1), (w - 1, h - 1)]
    if not any(_is_opaque_black(image.pixelColor(x, y)) for x, y in corners):
        return image

    img = image.convertToFormat(QImage.Format_RGBA8888)
    buf = img.bits()                     # memoryview（format 'B'，可写），长度 w*h*4

    def black(px: int) -> bool:
        off = px * 4
        return (buf[off + 3] >= 200 and buf[off] <= _BLACK_CORNER_MAX
                and buf[off + 1] <= _BLACK_CORNER_MAX
                and buf[off + 2] <= _BLACK_CORNER_MAX)

    seen = bytearray(w * h)
    stack = []
    for x, y in corners:
        px = y * w + x
        if black(px):
            seen[px] = 1
            stack.append(px)
    while stack:
        px = stack.pop()
        buf[px * 4 + 3] = 0              # 只清 alpha；RGB 残值反正不可见
        x, y = px % w, px // w
        for nx, ny in ((x - 1, y), (x + 1, y), (x, y - 1), (x, y + 1)):
            if 0 <= nx < w and 0 <= ny < h:
                n = ny * w + nx
                if not seen[n] and black(n):
                    seen[n] = 1
                    stack.append(n)
    return img
