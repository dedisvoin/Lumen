"""Общая раскладка для предпросмотра CodeSnap и полноразмерного PNG."""
from itertools import groupby
from math import ceil
from pathlib import Path

from PyQt6.QtCore import QPointF, QRectF, QSize, Qt
from PyQt6.QtGui import (
    QColor, QFont, QFontMetricsF, QImage, QLinearGradient, QPainter,
    QPen, QRadialGradient, QTextCharFormat, QTextLayout, QTextOption,
)

from Solar.font_settings import code_font_family, ui_font_family


BACKDROPS = {
    "Лагуна": ("#a7f1cf", "#4dbec8", "#304eac", "#c5e1ff"),
    "Закат": ("#ffe2a5", "#f78c72", "#943971", "#f9c5e3"),
    "Графит": ("#b0baca", "#68758a", "#273346", "#d0d9e8"),
}


class CodeSnapRenderer:
    BORDER = 44
    PAD = 25
    HEADER = 46

    def __init__(self, data, theme):
        self.theme = theme
        self.title = Path(data.file_path).name if data.file_path else "Untitled"
        self.font = QFont(data.font_family or code_font_family())
        self.font.setPixelSize(18)
        self.font.setStyleHint(QFont.StyleHint.Monospace)
        fm = QFontMetricsF(self.font)
        self.leading = ceil(fm.height() * 1.32)
        option = QTextOption()
        option.setTabStopDistance(fm.horizontalAdvance(" ") * data.tab_width)
        option.setFlags(QTextOption.Flag.IncludeTrailingSpaces)
        option.setTextDirection(Qt.LayoutDirection.LeftToRight)
        formats = {}
        for sid, meta in (data.style_meta or {}).items():
            fmt = QTextCharFormat()
            fmt.setForeground(QColor(meta.get("fg") or theme.fg))
            if meta.get("bold"):
                fmt.setFontWeight(QFont.Weight.Bold)
            fmt.setFontItalic(bool(meta.get("italic")))
            formats[sid] = fmt

        self.lines = []
        offset = 0
        widest = 0
        if data.text.count("\n") > 1200:
            raise ValueError("Для снимка выделите фрагмент поменьше")
        for i, text in enumerate(data.text.split("\n")):
            number = data.line_numbers[i] if data.line_numbers else data.line_from + i + 1
            layout = QTextLayout(text, self.font)
            layout.setTextOption(option)
            # Python считает символы, диапазоны QTextLayout заданы в UTF-16.
            ranges = []
            col = utf16 = 0
            styles = (data.styles or [])[offset:offset + len(text)]
            for sid, run in groupby(styles):
                end = col + sum(1 for _ in run)
                length = len(text[col:end].encode("utf-16-le")) // 2
                if sid in formats:
                    span = QTextLayout.FormatRange()
                    span.start, span.length, span.format = utf16, length, formats[sid]
                    ranges.append(span)
                col, utf16 = end, utf16 + length
            offset += len(text) + 1
            layout.setFormats(ranges)
            layout.setCacheEnabled(True)
            layout.beginLayout()
            line = layout.createLine()
            line.setLineWidth(1_000_000)
            layout.endLayout()
            widest = max(widest, line.naturalTextWidth())
            self.leading = max(self.leading, ceil(line.height()) + 4)
            self.lines.append((str(number), layout))

        self.gutter = ceil(max(fm.horizontalAdvance(n) for n, _ in self.lines)) + 22
        width = max(340, ceil(widest) + self.gutter + 2 * self.PAD + 4)
        height = self.HEADER + 2 * self.PAD + len(self.lines) * self.leading
        self.size = QSize(width + self.BORDER * 2, height + self.BORDER * 2)
        # Не выделяем неограниченный буфер при случайном Ctrl+A.
        for scale in (2, 1):
            w, h = self.size.width() * scale, self.size.height() * scale
            if max(w, h) <= 30000 and w * h <= 32_000_000:
                self.export_size = QSize(w, h)
                break
        else:
            raise ValueError("Для снимка выделите фрагмент поменьше")

    def draw(self, p, colors):
        p.save()
        p.setRenderHint(QPainter.RenderHint.Antialiasing)
        p.setRenderHint(QPainter.RenderHint.TextAntialiasing)
        frame = QRectF(0, 0, self.size.width(), self.size.height())
        gradient = QLinearGradient(frame.topLeft(), frame.bottomRight())
        for stop, color in zip((0, .46, 1), colors):
            gradient.setColorAt(stop, QColor(color))
        p.fillRect(frame, gradient)
        light = QRadialGradient(frame.topRight(), frame.width() * .8)
        light.setColorAt(0, QColor(colors[3]))
        light.setColorAt(1, QColor(255, 255, 255, 0))
        p.fillRect(frame, light)

        b = self.BORDER
        card = frame.adjusted(b, b, -b, -b)
        p.setPen(Qt.PenStyle.NoPen)
        for step in range(48, 0, -1):
            blur = step / 2
            p.setBrush(QColor(13, 19, 40, 1 + (48 - step) // 16))
            p.drawRoundedRect(card.adjusted(-blur, 9 - blur, blur, 9 + blur),
                              15 + blur, 15 + blur)
        p.setBrush(self.theme.editor_bg_color)
        p.setPen(QPen(QColor(255, 255, 255, 90), 1))
        p.drawRoundedRect(card, 15, 15)
        p.setPen(Qt.PenStyle.NoPen)
        for i, color in enumerate(("#ff7169", "#ffc655", "#54d58d")):
            p.setBrush(QColor(color))
            p.drawEllipse(QPointF(b + 23 + i * 17, b + self.HEADER / 2), 5, 5)
        fg = self.theme.fg_color
        title_font = QFont(ui_font_family())
        title_font.setPixelSize(14)
        title_font.setWeight(QFont.Weight.DemiBold)
        p.setFont(title_font)
        p.setPen(fg)
        title = p.fontMetrics().elidedText(self.title, Qt.TextElideMode.ElideMiddle,
                                           int(card.width()) - 148)
        p.drawText(QRectF(b, b, card.width(), self.HEADER), Qt.AlignmentFlag.AlignCenter, title)
        divider = QColor(fg)
        divider.setAlpha(32)
        p.fillRect(QRectF(b, b + self.HEADER, card.width(), 1), divider)

        p.setFont(self.font)
        y = b + self.HEADER + self.PAD
        for number, layout in self.lines:
            p.setPen(QColor(self.theme.muted))
            p.drawText(QRectF(b + self.PAD, y, self.gutter - 22, self.leading),
                       Qt.AlignmentFlag.AlignRight | Qt.AlignmentFlag.AlignVCenter, number)
            p.setPen(fg)
            dy = (self.leading - layout.lineAt(0).height()) / 2
            layout.draw(p, QPointF(b + self.PAD + self.gutter, y + dy))
            y += self.leading
        p.restore()

    def image(self, colors):
        image = QImage(self.export_size, QImage.Format.Format_RGB32)
        if image.isNull():
            raise MemoryError("Недостаточно памяти для снимка")
        scale = self.export_size.width() / self.size.width()
        with QPainter(image) as p:
            p.scale(scale, scale)
            self.draw(p, colors)
        return image
