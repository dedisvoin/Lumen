"""Navigation glyphs and live type samples for the Solar settings tab."""

from PyQt6.QtCore import Qt, QRectF
from PyQt6.QtGui import QColor, QFont, QFontMetrics, QIcon, QPainter, QPen, QPixmap
from PyQt6.QtSvg import QSvgRenderer
from PyQt6.QtWidgets import QPushButton, QWidget

from Solar.theme_utils import _wcag_contrast


_PATHS = {
    "general": "M3 6h4m4 0h10M3 12h10m4 0h4M3 18h4m4 0h10 M7 4h4v4H7z M13 10h4v4h-4z M7 16h4v4H7z",
    "editor": "M8 6l-6 6 6 6m8-12 6 6-6 6m-2-15-4 18",
    "view": "M3 4h18v16H3z M3 9h18M10 9v11",
    "themes": "M12 3a9 9 0 1 0 0 18c3 0-1-5 3-5h2a5 5 0 0 0 5-5c0-4-5-8-10-8z M7 12v.6M10 8v.6M15 8v.6M18 11v.6",
    "autosave": "M4 4h12l4 4v12H4z M8 4v6h7V4M8 20v-6h8v6",
    "terminal": "M2 5h20v14H2z M6 9l3 3-3 3m6 0h5",
    "shortcuts": "M2 5h20v14H2zM6 9h.1m3.9 0h.1m3.9 0h.1m3.9 0h.1M6 12h.1m3.9 0h.1m3.9 0h.1m3.9 0h.1M8 15h8",
    "about": "M21 12a9 9 0 1 1-18 0 9 9 0 1 1 18 0M12 11v5m0-9v.4",
    "lsp.general": "M3 4h18v6H3zM3 14h18v6H3zM7 7h1m-1 10h1",
    "language": "M15 5h4v14h-4M9 5H5v14h4",
    "search": "M17 10a7 7 0 1 1-14 0 7 7 0 1 1 14 0M15 15l6 6",
    "clear": "M6 6l12 12M6 18L18 6",
    "reset": "M4 11a8 8 0 1 1 2 7M4 5v6h6",
    "apply": "M4 12l5 5L20 6",
}


def icon(key, color, selected=None):
    """Render the same stroke weight at small, fractional and high DPI sizes."""
    result = QIcon()
    path = _PATHS.get(key, _PATHS["language"])
    for mode, ink in ((QIcon.Mode.Normal, color), (QIcon.Mode.Selected, selected or color)):
        svg = (f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24">'
               f'<path d="{path}" fill="none" stroke="{ink}" stroke-width="1.8" '
               'stroke-linecap="round" stroke-linejoin="round"/></svg>')
        renderer = QSvgRenderer(svg.encode())
        for size in (16, 20, 24, 32, 48):
            pix = QPixmap(size, size)
            pix.fill(Qt.GlobalColor.transparent)
            painter = QPainter(pix)
            renderer.render(painter)
            painter.end()
            result.addPixmap(pix, mode)
    return result


def mix(a, b, weight):
    a, b = QColor(a), QColor(b)
    return QColor(*(round(x + (y - x) * weight)
                    for x, y in zip(a.getRgb()[:3], b.getRgb()[:3]))).name()


def readable(ink, bg):
    """Keep the original hue when a theme's accent is too faint for text."""
    paper = QColor(bg)
    end = max(("#ffffff", "#000000"), key=lambda c: _wcag_contrast(QColor(c), paper))
    for step in range(21):
        color = mix(ink, end, step / 20)
        if _wcag_contrast(QColor(color), paper) >= 4.5:
            return color
    return end


class ThemeLink(QPushButton):
    """A shortcut to Themes with actual colours from the selected theme."""

    def __init__(self):
        super().__init__("Color theme")
        self.setObjectName("themeLink")
        self.name = ""
        self.swatches = []

    def set_theme(self, name, theme):
        self.name = name
        self.setAccessibleName(f"Color theme: {name}")
        self.setToolTip(f"Choose a theme · {name}")
        colors = theme.get("colors", {})
        terminal = theme.get("terminal", {})
        self.swatches = [QColor(c) for c in (
            colors.get("accent"), terminal.get("blue"), terminal.get("magenta"),
            colors.get("error"), colors.get("warning"), colors.get("foreground"),
        ) if c]
        self.update()

    def paintEvent(self, event):
        super().paintEvent(event)
        p = QPainter(self)
        p.setRenderHint(QPainter.RenderHint.Antialiasing)
        ink = self.palette().buttonText().color()
        p.setPen(QPen(ink, 1.5))
        y = self.height() // 2
        x = self.width() - 23
        p.drawLine(x, y - 4, x + 4, y)
        p.drawLine(x, y + 4, x + 4, y)
        right = x - 12
        left = self.fontMetrics().horizontalAdvance(self.text()) + 50
        if self.width() > 425:
            p.setPen(Qt.PenStyle.NoPen)
            for color in reversed(self.swatches):
                p.setBrush(color)
                p.drawEllipse(right - 12, y - 6, 12, 12)
                right -= 16
            right -= 8
        p.setPen(ink)
        p.drawText(left, 0, right - left, self.height(),
                   Qt.AlignmentFlag.AlignRight | Qt.AlignmentFlag.AlignVCenter,
                   p.fontMetrics().elidedText(self.name, Qt.TextElideMode.ElideRight, right - left))
        p.end()


class TypeSample(QWidget):
    """Paint the chosen typeface locally without changing QApplication's font."""

    def __init__(self, code=False):
        super().__init__()
        self.code = code
        self.setAccessibleName("Code preview" if code else "Interface font preview")
        self.sample = QFont()
        self.spacing = 0

    def refresh(self, family, size, spacing, bg, fg, accent, muted):
        self.sample = QFont(family, size)
        self.spacing = spacing
        self.bg, self.fg, self.accent, self.muted = bg, fg, accent, muted
        h = QFontMetrics(self.sample).height()
        self.setFixedHeight(36 + h * 3 + spacing * 2 if self.code else max(128, 48 + h * 2))
        self.update()

    def paintEvent(self, event):
        p = QPainter(self)
        p.setRenderHint(QPainter.RenderHint.Antialiasing)
        r = QRectF(self.rect()).adjusted(.5, .5, -.5, -.5)
        p.setPen(QColor(mix(self.bg, self.accent, .24)))
        p.setBrush(QColor(mix(self.bg, self.accent, .05)))
        p.drawRoundedRect(r, 10, 10)
        p.setFont(self.sample)
        fm = p.fontMetrics()
        if self.code:
            lines = (("fn", " sum(a, b) -> auto : {"), ("    ret", " a + b;"), ("", "}"))
            if fm.horizontalAdvance("fn sum(a, b) -> auto : {") + 65 > self.width():
                lines = (("let", " a = 1;"), ("let", " b = 2;"), ("outln", " a + b;"))
            for i, parts in enumerate(lines):
                y = 18 + fm.ascent() + i * (fm.height() + self.spacing)
                p.setPen(QColor(self.muted))
                p.drawText(16, y, str(i + 1))
                x = 32 + fm.horizontalAdvance("1")
                p.setPen(QColor(self.accent))
                p.drawText(x, y, parts[0])
                p.setPen(QColor(self.fg))
                x += fm.horizontalAdvance(parts[0])
                p.drawText(x, y, fm.elidedText(parts[1], Qt.TextElideMode.ElideRight,
                                               self.width() - x - 12))
        else:
            # Fine solar arcs and typesetting guides are decorative, not a bitmap.
            p.setBrush(Qt.BrushStyle.NoBrush)
            p.setPen(QPen(QColor(mix(self.bg, self.accent, .16)), 1))
            p.save()
            p.setClipRect(r.adjusted(8, 1, -2, -1))
            for radius in range(38, min(160, self.width() // 3), 9):
                p.drawEllipse(QRectF(r.right() - radius + 16, r.bottom() - radius + 12,
                                     radius * 2, radius * 2))
            p.restore()
            x = 18
            if self.width() >= 410:
                big = QFont(self.sample)
                big.setPixelSize(60)
                p.setFont(big)
                width = p.fontMetrics().horizontalAdvance("Aa")
                y = self.height() // 2 + p.fontMetrics().capHeight() // 2
                for line in (y, y - p.fontMetrics().capHeight(), y - p.fontMetrics().xHeight()):
                    p.drawLine(x, line, x + width + 10, line)
                p.setPen(QColor(self.accent))
                p.drawText(x + 5, y, "Aa")
                x += width + 38
            p.setFont(self.sample)
            p.setPen(QColor(self.fg))
            y = self.height() // 2 - fm.descent() - 3
            width = self.width() - x - 24
            p.drawText(x, y, fm.elidedText(self.sample.family() + f"  ·  {self.sample.pointSize()} pt",
                                          Qt.TextElideMode.ElideRight, width))
            p.setPen(QColor(self.muted))
            p.drawText(x, y + fm.height() + 6, fm.elidedText(
                "Aa Bb Cc   Аа Бб Вв   0123456789   & @ #", Qt.TextElideMode.ElideRight, width))
        p.end()
