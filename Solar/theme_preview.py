"""
ThemePreview — настоящее превью темы: read-only редактор кода на QScintilla.

Текст менять нельзя (setReadOnly + NoFocus + без drop), но подсветка,
номера строк, fold-маржин, caret-line, выделение и индикаторы ошибок
рисуются реальным редактором на палитре выбранной темы. Обновляется
через set_theme(name).

Структура как у попапа автодополнения (CompletionPopup): внешний QFrame
с рамкой и скруглением, нарисованными честно через QSS по всему окну,
а внутри — редактор с отступом _MARGIN. Содержимое никогда не заходит
в зону скругления, поэтому никакая маска не нужна и углы плавные.
"""

from typing import Optional

from PyQt6.QtCore import QEvent, QPoint, QRect, QRectF, Qt, QTimer
from PyQt6.QtGui import QColor, QFont, QFontMetrics, QGuiApplication, QPainter
from PyQt6.QtWidgets import QComboBox, QFrame, QMenu, QVBoxLayout, QWidget
from PyQt6.Qsci import QsciScintilla

from Solar.constants import (
    CODE_FONT_SIZE, DEFAULT_TAB_WIDTH, FOLD_ICON_SIZE,
)
from Solar.font_settings import code_font_family
from Solar.lexer_manager import LexerManager
from Solar.lexers.lumen.lumen_lang import LumenLangLexer
from Solar.scintilla_constants import (
    SCI_SETHSCROLLBAR, SCI_SETVSCROLLBAR, SCI_TEXTHEIGHT,
    SCI_SETXOFFSET, SCI_GOTOPOS,
    SCI_INDICSETSTYLE, SCI_INDICSETFORE, SCI_INDICSETUNDER,
    SCI_SETINDICATORCURRENT, SCI_INDICATORFILLRANGE,
    SCI_INDICATORCLEARRANGE,
    INDIC_SQUIGGLE,
)
from Solar.theme_manager import ThemeManager
from Solar.theme_utils import ThemeColors
from Solar.text_utils import rgb_int

# Размер шрифта превью: настоящий CODE_FONT_SIZE (20) слишком крупный
_PREVIEW_FONT_SIZE = 10

_PREVIEW_SOURCE = """# Theme preview
import os
import re

class Config:
    \"\"\"Editor colors, syntax, errors.\"\"\"
    def __init__(self, path):
        self.path = path
        self._cache = {}

    @staticmethod
    def _read(path: str) -> str:
        with open(path, "r") as f:
            return f.read().strip()

    def load(self, path):
        ok = True
        data = self._read(path)  # cached
        print(f"loaded {len(data)} bytes")
        return data if ok else []
"""

# Номера индикаторов для волн ошибок/предупреждений (standalone, не конфликтуют)
_ERR_IND = 5
_WARN_IND = 6


class _PreviewScintilla(QsciScintilla):
    """QsciScintilla без зума: превью всегда должно показывать шрифт
    темы как есть, поэтому Ctrl+колесо, пич-жест тачпада и программный
    zoom (zoomIn/zoomOut/zoomTo) отключены."""

    def wheelEvent(self, event):
        if event.modifiers() & Qt.KeyboardModifier.ControlModifier:
            event.ignore()
            return
        super().wheelEvent(event)

    def zoomIn(self, *_):
        pass

    def zoomOut(self, *_):
        pass

    def zoomTo(self, *_):
        pass


class ThemePreview(QFrame):
    """Превью темы как попап автодополнения: внешний QFrame с рамкой и
    скруглением через QSS, внутри — настоящий read-only редактор."""

    _MARGIN = 4      # отступ содержимого от рамки (зона скругления)
    _RADIUS = 8      # радиус скругления рамки

    def __init__(self, theme_manager: ThemeManager, parent=None):
        super().__init__(parent)
        self._theme_manager = theme_manager
        self._current_theme: Optional[str] = None

        # Рамку и скругление рисует QSS по всему окну (как у попапа)
        self.setAttribute(Qt.WidgetAttribute.WA_StyledBackground, True)
        self.setFrameShape(QFrame.Shape.NoFrame)

        ed = _PreviewScintilla(self)
        ed.setUtf8(True)
        ed.setEolMode(QsciScintilla.EolMode.EolUnix)
        ed.setTabWidth(DEFAULT_TAB_WIDTH)
        ed.setIndentationsUseTabs(False)
        ed.setIndentationGuides(True)
        ed.setWhitespaceVisibility(
            QsciScintilla.WhitespaceVisibility.WsVisible)
        ed.setWhitespaceSize(2)
        ed.setAutoIndent(False)

        # Read-only: текст менять нельзя, фокус не забираем
        ed.setReadOnly(True)
        ed.setCaretWidth(0)
        ed.setCaretLineVisible(True)
        ed.setFocusPolicy(Qt.FocusPolicy.NoFocus)
        ed.setAcceptDrops(False)
        ed.setFrameShape(QsciScintilla.Shape.NoFrame)

        # Маржины как в настоящем редакторе: 2 — номера, 3 — fold
        ed.setMarginType(2, QsciScintilla.MarginType.NumberMargin)
        ed.setMarginLineNumbers(2, True)
        ed.setFolding(QsciScintilla.FoldStyle.CircledTreeFoldStyle, 3)
        ed.setMarginWidth(3, FOLD_ICON_SIZE)

        font = QFont(code_font_family(), _PREVIEW_FONT_SIZE)
        font.setFixedPitch(True)
        ed.setFont(font)
        self._margin_font = QFont(font)
        self._margin_font.setFixedPitch(True)
        ed.setMarginsFont(self._margin_font)
        self.editor = ed
        ed.installEventFilter(self)
        self._lexer = LexerManager(theme_manager).get_lexer("python", ed)
        ed.setLexer(self._lexer)
        self.update_margin_width()

        # Скролл не нужен: весь образец виден сразу
        ed.SendScintilla(SCI_SETVSCROLLBAR, 0)
        ed.SendScintilla(SCI_SETHSCROLLBAR, 0)
        ed.setVerticalScrollBarPolicy(Qt.ScrollBarPolicy.ScrollBarAlwaysOff)
        ed.setHorizontalScrollBarPolicy(Qt.ScrollBarPolicy.ScrollBarAlwaysOff)

        ed.setText(_PREVIEW_SOURCE)
        self._setup_indicator(ed, _ERR_IND)
        self._setup_indicator(ed, _WARN_IND)
        # Код сразу промотан влево до конца
        ed.SendScintilla(SCI_SETXOFFSET, 0)
        ed.SendScintilla(SCI_GOTOPOS, 0)

        rows = len(_PREVIEW_SOURCE.splitlines())
        row_h = QFontMetrics(font).height() + 4
        ed.setFixedHeight(rows * row_h + 6)

        layout = QVBoxLayout(self)
        layout.setContentsMargins(self._MARGIN, self._MARGIN,
                                  self._MARGIN, self._MARGIN)
        layout.setSpacing(0)
        layout.addWidget(ed)

    # ------------------------------------------------------------------
    # Тема
    # ------------------------------------------------------------------
    def set_theme(self, theme_name: str):
        """Применяет тему как к настоящему редактору (лексер + маржины +
        маркеры фолдинга) и рисует демо-индикаторы ошибок."""
        manager = self._theme_manager
        if not hasattr(manager, "apply_theme"):
            return
        theme = manager.themes.get(theme_name)
        if not theme:
            return
        self._current_theme = theme_name

        ed = self.editor
        manager.apply_theme(ed, theme_name, self._lexer, preview=True)

        tc = ThemeColors.from_theme_manager(manager, theme_name)
        self._refresh_fold_icons(tc)

        # Демо: caret-line и выделение
        colors = theme.get("colors", {})
        caret_line = colors.get("caret_line")
        if caret_line:
            caret_color = QColor(caret_line)
        else:
            caret_color = (tc.editor_bg_color.lighter(105) if tc.dark
                           else tc.editor_bg_color.darker(105))
        ed.setCaretLineBackgroundColor(caret_color)
        ed.setCaretLineVisible(True)
        ed.setCursorPosition(16, 0)
        ed.setSelection(15, 8, 15, 12)  # слово "load"
        ed.setSelectionBackgroundColor(
            QColor(colors.get("selection", "#264f78")))

        # Демо-индикаторы: ошибка под "data", предупреждение под "ok"
        self._draw_indicators(ed, colors)

        # Код промотан влево до конца (горизонтальный сдвиг нулевой)
        ed.SendScintilla(SCI_SETXOFFSET, 0)
        ed.SendScintilla(SCI_GOTOPOS, 0)

        # Рамка и фон как у попапа автодополнения: честный QSS по всему
        # окну, без маски. Фон рамки — тот же цвет, что и бумага редактора,
        # поэтому квадратные углы редактора (внутри отступа _MARGIN) не
        # видны, а рамка со скруглением — плавная.
        bg_hex = colors.get("background", "#1e1e2e")
        border = QColor(tc.border)
        self.setStyleSheet(
            f"ThemePreview {{"
            f"  background-color: {bg_hex};"
            f"  border: 0.5px solid {border.name()};"
            f"  border-radius: {self._RADIUS}px;"
            f"}}")

    # ------------------------------------------------------------------
    # Внутреннее
    # ------------------------------------------------------------------
    def _refresh_fold_icons(self, tc: ThemeColors):
        ed = self.editor
        self._theme_manager.apply_fold_icons(
            ed, tc.editor_bg_color, tc.fg_color, ed.SendScintilla(SCI_TEXTHEIGHT, 0),
            dpr=ed.devicePixelRatioF(), width=FOLD_ICON_SIZE)

    def eventFilter(self, source, event):
        if (event.type() == QEvent.Type.DevicePixelRatioChange
                and source is self.editor and self._current_theme):
            self._refresh_fold_icons(ThemeColors.from_theme_manager(
                self._theme_manager, self._current_theme))
        return super().eventFilter(source, event)

    def update_margin_width(self):
        fm = QFontMetrics(self._margin_font)
        self.editor.setMarginWidth(2, fm.horizontalAdvance("9999") + 6)

    @staticmethod
    def _setup_indicator(editor, number: int):
        editor.SendScintilla(SCI_INDICSETSTYLE, number, INDIC_SQUIGGLE)
        editor.SendScintilla(SCI_INDICSETUNDER, number, True)

    def _pos(self, line: int, col: int) -> int:
        return self.editor.positionFromLineIndex(line, col)

    def _draw_indicators(self, editor, colors: dict):
        error = colors.get("error", "#f14c4c")
        warning = colors.get("warning", "#d19a66")

        editor.SendScintilla(SCI_SETINDICATORCURRENT, _ERR_IND)
        editor.SendScintilla(SCI_INDICATORCLEARRANGE, 0, editor.length())
        editor.SendScintilla(SCI_SETINDICATORCURRENT, _WARN_IND)
        editor.SendScintilla(SCI_INDICATORCLEARRANGE, 0, editor.length())
        editor.SendScintilla(SCI_INDICSETFORE, _ERR_IND,
                             rgb_int(QColor(error)))
        editor.SendScintilla(SCI_INDICSETFORE, _WARN_IND,
                             rgb_int(QColor(warning)))

        # "data" на строке 17
        editor.SendScintilla(SCI_SETINDICATORCURRENT, _ERR_IND)
        editor.SendScintilla(SCI_INDICATORFILLRANGE, self._pos(17, 8), 4)
        # "ok" на строке 16
        editor.SendScintilla(SCI_SETINDICATORCURRENT, _WARN_IND)
        editor.SendScintilla(SCI_INDICATORFILLRANGE, self._pos(16, 8), 2)


_SAMPLE = """// Weekly schedule
fn hours(days: i64, daily: i64) -> i64 : {
    ret days * daily;
}

const let limit: i64 = 40;
let project = "Solar";
let total = hours(5, 6);

out project, " / ", total;
outln " hours";
if (total < limit) {
    out "Free hours: ";
    outln limit - total;
} else {
    outln "Schedule full";
}"""


class ThemePreviewPopup(QWidget):
    """Плашка рядом с открытым меню или списком тем. Не забирает ввод."""

    _HEADER = 40
    _GAP = 8
    _PREFERRED_WIDTH = 480

    def __init__(self, manager: ThemeManager, owner: QMenu | QComboBox):
        super().__init__(owner, Qt.WindowType.ToolTip |
                         Qt.WindowType.FramelessWindowHint |
                         Qt.WindowType.WindowDoesNotAcceptFocus |
                         Qt.WindowType.WindowTransparentForInput)
        self.setAttribute(Qt.WidgetAttribute.WA_ShowWithoutActivating)
        self.setAttribute(Qt.WidgetAttribute.WA_TransparentForMouseEvents)
        self.setAttribute(Qt.WidgetAttribute.WA_TranslucentBackground)
        self._manager = manager
        self._name = ""
        self._owner = owner
        if isinstance(owner, QMenu):
            owner.hovered.connect(self._menu_hovered)
            owner.aboutToHide.connect(self.hide)
            owner.installEventFilter(self)
        else:
            owner.highlighted.connect(self._combo_highlighted)
            owner.view().installEventFilter(self)

        ed = _PreviewScintilla(self)
        ed.setFrameShape(QFrame.Shape.NoFrame)
        ed.setFocusPolicy(Qt.FocusPolicy.NoFocus)
        ed.setAcceptDrops(False)
        ed.setVerticalScrollBarPolicy(Qt.ScrollBarPolicy.ScrollBarAlwaysOff)
        ed.setHorizontalScrollBarPolicy(Qt.ScrollBarPolicy.ScrollBarAlwaysOff)
        ed.setMarginWidth(1, 0)
        ed.setMarginLineNumbers(0, True)
        ed.setMarginWidth(0, 27)
        ed.SendScintilla(SCI_SETVSCROLLBAR, 0)
        ed.SendScintilla(SCI_SETHSCROLLBAR, 0)
        ed.setMarginsFont(QFont(code_font_family(), 9))
        ed.setCaretWidth(0)
        ed.setCaretLineVisible(True)
        ed.SendScintilla(ed.SCI_SETCARETLINEVISIBLEALWAYS, 1)
        ed.SendScintilla(ed.SCI_SETMARGINLEFT, 0, 10)
        ed.SendScintilla(ed.SCI_SETEXTRAASCENT, 2)
        ed.SendScintilla(ed.SCI_SETEXTRADESCENT, 2)
        ed._font_size = _PREVIEW_FONT_SIZE
        self._lexer = LumenLangLexer(ed)
        ed.setLexer(self._lexer)
        ed.setText(_SAMPLE)
        ed.setCursorPosition(7, 0)
        ed.setReadOnly(True)
        self.editor = ed

    def eventFilter(self, source, event):
        if event.type() in (QEvent.Type.Hide, QEvent.Type.Leave):
            self.hide()
        elif event.type() in (QEvent.Type.Show, QEvent.Type.Enter):
            # При возврате на ту же строку Qt не повторяет highlighted.
            if isinstance(self._owner, QComboBox):
                row = source.currentIndex().row()
                self._combo_highlighted(row if row >= 0 else self._owner.currentIndex())
            elif source.activeAction() is not None:
                self._menu_hovered(source.activeAction())
        return False

    def _menu_hovered(self, action):
        menu = self._owner
        if menu.isVisible():
            self._show_theme(action.text(), menu, menu.actionGeometry(action))

    def _combo_highlighted(self, row):
        combo = self._owner
        view = combo.view()
        if view.isVisible():
            index = combo.model().index(row, combo.modelColumn())
            self._show_theme(combo.itemText(row), view.viewport(), view.visualRect(index))

    def _show_theme(self, name: str, source: QWidget, item: QRect):
        if name not in self._manager.themes or not item.isValid():
            self.hide()
            return
        if name != self._name:
            self._name = name
            self._colors = ThemeColors.from_theme_manager(self._manager, name)
            ed = self.editor
            self._manager.apply_theme(ed, name, self._lexer, preview=True)
            # CodeEditor использует отдельный фон области кода и номеров.
            paper = self._colors.editor_bg_color
            ed.setPaper(paper)
            ed.setMarginsBackgroundColor(paper)
            self._lexer.setDefaultPaper(paper)
            self._lexer.setPaper(paper, -1)
            metrics = QFontMetrics(self._lexer.font(self._lexer.STYLE_DEFAULT))
            code_width = max(map(metrics.horizontalAdvance, _SAMPLE.splitlines()))
            self._preferred_width = max(self._PREFERRED_WIDTH, code_width + 76)
            self.update()

        anchor = source.mapToGlobal(item.center())
        screen = QGuiApplication.screenAt(anchor) or source.screen()
        bounds = screen.availableGeometry()
        frame = source.window().frameGeometry()
        right_space = bounds.right() - frame.right() - self._GAP
        left_space = frame.left() - bounds.left() - self._GAP
        width = min(self._preferred_width, max(left_space, right_space), bounds.width())
        if width < 180:
            self.hide()
            return
        ed = self.editor
        ed.setWrapMode(QsciScintilla.WrapMode.WrapWord if width < self._preferred_width
                       else QsciScintilla.WrapMode.WrapNone)
        ed.setGeometry(6, self._HEADER + 6, width - 12, ed.height())
        rows = sum(ed.SendScintilla(ed.SCI_WRAPCOUNT, i) for i in range(ed.lines()))
        height = min(ed.SendScintilla(SCI_TEXTHEIGHT, 0) * rows,
                     bounds.height() - self._HEADER - 16)
        ed.resize(width - 12, height)
        ed.setFirstVisibleLine(0)
        ed.SendScintilla(SCI_SETXOFFSET, 0)
        self.resize(width, self._HEADER + height + 16)
        if right_space >= width:
            x = frame.right() + 1 + self._GAP
        else:
            x = frame.left() - width - self._GAP
        y = anchor.y() - self.height() // 2
        self.move(max(bounds.left(), min(x, bounds.right() - self.width() + 1)),
                  max(bounds.top(), min(y, bounds.bottom() - self.height() + 1)))
        if not self.isVisible():
            self.show()
            # Qt finalizes menu geometry and Scintilla's wrap counts on show.
            QTimer.singleShot(0, self._refresh_position)

    def _refresh_position(self):
        if not self.isVisible():
            return
        if isinstance(self._owner, QMenu):
            action = self._owner.activeAction()
            if action is not None:
                self._menu_hovered(action)
        else:
            row = self._owner.view().currentIndex().row()
            if row >= 0:
                self._combo_highlighted(row)

    def paintEvent(self, event):
        tc = self._colors
        painter = QPainter(self)
        painter.setRenderHint(QPainter.RenderHint.Antialiasing)
        painter.setBrush(tc.editor_bg_color)
        painter.setPen(QColor(tc.border))
        painter.drawRoundedRect(QRectF(self.rect()).adjusted(.5, .5, -.5, -.5), 10, 10)
        painter.drawLine(1, self._HEADER, self.width() - 2, self._HEADER)
        font = QFont(self.font())
        font.setPixelSize(14)
        font.setWeight(QFont.Weight.DemiBold)
        painter.setFont(font)
        painter.setPen(tc.fg_color)
        title = QRect(15, 0, self.width() - 118, self._HEADER)
        text = painter.fontMetrics().elidedText(
            self._name, Qt.TextElideMode.ElideRight, title.width())
        painter.drawText(title, Qt.AlignmentFlag.AlignVCenter, text)
        lexer = self._lexer
        painter.setPen(Qt.PenStyle.NoPen)
        for i, style in enumerate((lexer.STYLE_KEYWORD, lexer.STYLE_FUNCTION,
                                   lexer.STYLE_TYPE, lexer.STYLE_STRING, lexer.STYLE_NUMBER)):
            painter.setBrush(lexer.color(style))
            painter.drawEllipse(QPoint(self.width() - 84 + 16 * i, self._HEADER // 2), 5, 5)
        painter.end()
