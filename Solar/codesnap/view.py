"""Холст CodeSnap. В PNG попадает только содержимое рамки."""
from PyQt6.QtCore import QPointF, QRectF, Qt
from PyQt6.QtGui import QFont, QPainter, QPainterPath, QPen
from PyQt6.QtWidgets import QWidget

from Solar.codesnap.renderer import BACKDROPS, CodeSnapRenderer
from Solar.theme_utils import ThemeColors


class CodeSnapView(QWidget):
    def __init__(self, data=None, theme_manager=None, theme_name=None, parent=None):
        super().__init__(parent)
        self.theme_manager = theme_manager
        self.backdrop = next(iter(BACKDROPS))
        self.theme = ThemeColors.from_theme_manager(theme_manager, theme_name)
        self.setMinimumSize(175, 110)
        self.set_data(data)

    def set_data(self, data, error=""):
        self.data = data
        self.renderer = None
        self.message = error or "Выделите код в редакторе"
        if data and data.text.strip():
            try:
                self.renderer = CodeSnapRenderer(data, self.theme)
            except ValueError as exc:
                self.message = str(exc)
        self.update()

    def set_backdrop(self, name):
        self.backdrop = name
        self.update()

    def paintEvent(self, event):
        with QPainter(self) as p:
            p.setRenderHint(QPainter.RenderHint.Antialiasing)
            p.fillRect(self.rect(), self.theme.editor_bg_color)
            dots = self.theme.fg_color
            dots.setAlpha(25)
            p.setPen(QPen(dots, 1.5, Qt.PenStyle.SolidLine, Qt.PenCapStyle.RoundCap))
            for y in range(12, self.height(), 20):
                p.drawPoints([QPointF(x, y) for x in range(12, self.width(), 20)])
            if not self.renderer:
                from Solar.widgets.file_icons import load_ui_icon
                fg = self.theme.fg_color
                load_ui_icon("camera", fg, 160).paint(
                    p, self.width() // 2 - 18, self.height() // 2 - 44, 36, 36)
                font = QFont(self.font())
                font.setPixelSize(14)
                p.setFont(font)
                p.setPen(fg)
                p.drawText(self.rect().adjusted(12, 42, -12, 0),
                           Qt.AlignmentFlag.AlignCenter | Qt.TextFlag.TextWordWrap,
                           self.message)
                return

            size = self.renderer.size
            scale = min((self.width() - 40) / size.width(),
                        (self.height() - 36) / size.height(), 1.4)
            p.translate((self.width() - size.width() * scale) / 2,
                        (self.height() - size.height() * scale) / 2)
            p.scale(scale, scale)
            mask = QPainterPath()
            mask.addRoundedRect(QRectF(0, 0, size.width(), size.height()), 10, 10)
            p.setClipPath(mask)
            self.renderer.draw(p, BACKDROPS[self.backdrop])
