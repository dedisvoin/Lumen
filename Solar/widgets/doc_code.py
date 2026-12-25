"""Typography, Markdown and code layout shared by documentation popups."""

import html
import re
from math import ceil

from PyQt6.QtCore import QEvent, Qt
from PyQt6.QtGui import (
    QAbstractTextDocumentLayout, QFont, QFontMetrics, QPainter, QPalette,
    QTextDocument, QTextOption,
)
from PyQt6.QtWidgets import QApplication, QLabel, QScrollArea
from PyQt6.Qsci import QsciScintilla

from Solar.constants import UI_FONT_SIZE
from Solar.font_settings import code_font_family, ui_font_family
from Solar.settings_store import app_settings
from Solar.theme_utils import ThemeColors


_VISIBLE_LINES = 11
INLINE_CODE = re.compile(r"`([^`\n]+)`")


def doc_ui_font() -> QFont:
    return QFont(ui_font_family(), app_settings().get_int("general.ui_font_size", UI_FONT_SIZE))


def doc_code_font() -> QFont:
    """Keep examples and signatures at the document size regardless of editor zoom."""
    font = doc_ui_font()
    font.setFamily(code_font_family())
    return font


def code_span(content: str, style: str = "") -> str:
    # Inline code inherits the paragraph size to keep the line spacing stable.
    family = code_font_family().replace("\\", "\\\\").replace("'", "\\'")
    return f'<span style="font-family:\'{html.escape(family)}\';{style}">{content}</span>'


def inline_markdown(escaped: str, theme: ThemeColors | None, link_color: str) -> str:
    """Render already escaped Markdown, keeping literal code out of emphasis rules."""
    hidden = []

    def stash(fragment):
        hidden.append(fragment)
        return f"\x00{len(hidden) - 1}\x00"

    def code(match):
        fg, bg = "#cdd6f4", "#404255"
        if theme:
            ink, paper = theme.doc_inline_colors
            fg, bg = ink.name(), paper.name()
        return stash(code_span(f"&nbsp;{match[1]}&nbsp;",
                               f"color:{fg};background-color:{bg};"))

    text = INLINE_CODE.sub(code, escaped.replace("\x00", ""))
    text = re.sub(r"\[([^\]]+)\]\(([^)]+)\)", lambda m: stash(
        f'<span style="color:{link_color};text-decoration:underline;">{m[1]}</span>'), text)
    text = re.sub(r"\*\*([^*]+)\*\*", r"<b>\1</b>", text)
    text = re.sub(r"(?<!\*)\*([^*\n]+)\*(?!\*)", r"<i>\1</i>", text)
    # A link label may itself contain a code span.
    for _ in range(2):
        text = re.sub(r"\x00(\d+)\x00", lambda m: hidden[int(m[1])], text)
    return text


class DocLabel(QLabel):
    """Keep long inline identifiers readable without inserting breaks in HTML."""

    def __init__(self, parent=None):
        super().__init__(parent)
        self.setMinimumWidth(1)
        self._wrapped = None

    def _document(self, width):
        # QLabel's wordWrap alone clips a word wider than the whole viewport.
        if width <= 0 or self.minimumSizeHint().width() <= width:
            return None
        if self._wrapped is None:
            self._wrapped = QTextDocument(self)
            self._wrapped.setDocumentMargin(0)
            option = self._wrapped.defaultTextOption()
            option.setWrapMode(QTextOption.WrapMode.WrapAtWordBoundaryOrAnywhere)
            self._wrapped.setDefaultTextOption(option)
            self._wrapped.setDefaultFont(self.font())
            self._wrapped.setHtml(self.text())
        if self._wrapped.textWidth() != width:
            self._wrapped.setTextWidth(width)
        return self._wrapped

    def heightForWidth(self, width):
        doc = self._document(width)
        return ceil(doc.size().height()) if doc else super().heightForWidth(width)

    def paintEvent(self, event):
        doc = self._document(self.width())
        if not doc:
            return super().paintEvent(event)
        context = QAbstractTextDocumentLayout.PaintContext()
        palette = self.palette()
        palette.setColor(QPalette.ColorRole.Text, palette.color(self.foregroundRole()))
        context.palette = palette
        painter = QPainter(self)
        doc.documentLayout().draw(painter, context)
        painter.end()


def code_width(view: QsciScintilla) -> int:
    # SCI_GETSCROLLWIDTH is the previous scroll range (initially 2000),
    # not a measurement of the current text.
    lexer = view.lexer()
    fm = QFontMetrics(lexer.font(0) if lexer is not None else view.font())
    width = 0
    for line in view.text().splitlines():
        if line:
            text = line.expandtabs(view.tabWidth())
            width = max(width, fm.horizontalAdvance(text),
                        view.SendScintilla(view.SCI_TEXTWIDTH, 0, text.encode("utf-8")))
    gutter = (view.verticalScrollBar().sizeHint().width()
              if view.lines() > _VISIBLE_LINES else 0)
    return max(220, width + 16) + gutter


def size_code(view: QsciScintilla, available: int, natural: int):
    lines = max(1, view.lines())
    line_height = view.SendScintilla(view.SCI_TEXTHEIGHT, 0) or view.fontMetrics().height()
    vertical = lines > _VISIBLE_LINES
    horizontal = natural > available
    gutter = view.verticalScrollBar().sizeHint().width() if vertical else 0
    height = min(lines, _VISIBLE_LINES) * line_height + 8
    if horizontal:
        height += view.horizontalScrollBar().sizeHint().height()
    view.SendScintilla(view.SCI_SETSCROLLWIDTH, natural - gutter)
    view.SendScintilla(view.SCI_SETVSCROLLBAR, int(vertical))
    view.SendScintilla(view.SCI_SETHSCROLLBAR, int(horizontal))
    view.setFixedSize(min(available, natural), height)


def forward_doc_wheel(obj, event, area: QScrollArea) -> bool:
    """Keep scrolling the document at either end of a nested code view."""
    if event.type() != QEvent.Type.Wheel:
        return False
    if event.modifiers() & Qt.KeyboardModifier.ControlModifier:
        return True
    delta = event.pixelDelta().y() or event.angleDelta().y()
    if not delta or event.modifiers() & Qt.KeyboardModifier.ShiftModifier:
        return False
    bar = obj.parentWidget().verticalScrollBar()
    if (delta > 0 and bar.value() > bar.minimum()
            or delta < 0 and bar.value() < bar.maximum()):
        return False
    QApplication.sendEvent(area.viewport(), event)
    return True
