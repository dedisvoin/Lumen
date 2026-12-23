"""
Theme Manager — загрузка тем из JSON-файлов и применение к редактору/лексеру.
"""

import json
from math import ceil
from pathlib import Path
from typing import Dict, Optional, List, Any

from PyQt6.QtCore import Qt, QPointF
from PyQt6.QtGui import (
    QFont, QColor, QImage, QPainter, QPen,
)
from PyQt6.Qsci import (
    QsciScintilla, QsciLexer,
    QsciLexerCPP, QsciLexerPython,
    QsciLexerJava, QsciLexerJavaScript, QsciLexerXML, QsciLexerYAML,
    QsciLexerSQL, QsciLexerMarkdown, QsciLexerBash, QsciLexerLua,
    QsciLexerRuby,
)

from Solar.constants import (
    CODE_FONT_SIZE, DEFAULT_THEME, FALLBACK_BG, FALLBACK_FG, FOLD_ICON_SIZE,
    DEFAULT_TAB_WIDTH, EDITOR_BG_DARKEN,
)
from Solar.font_settings import code_font_family

# Красный по умолчанию для НЕпарной скобки (если в теме нет
# brace_mismatch_background)
_BRACE_MISMATCH_BG = "#ff4d4d"

# ----------------------------------------------------------------------
# Глобальный маппинг стилей для встроенных лексеров
# ----------------------------------------------------------------------
def _c_opt(klass, name: str, fallback: int) -> int:
    return getattr(klass, name, fallback)

STYLE_MAP: Dict[Any, Dict[str, int]] = {
    QsciLexerCPP: {
        "default": 0,
        "keyword": QsciLexerCPP.Keyword,
        "string": QsciLexerCPP.DoubleQuotedString,
        "string_char": QsciLexerCPP.SingleQuotedString,
        "number": QsciLexerCPP.Number,
        "comment": QsciLexerCPP.Comment,
        "commentline": QsciLexerCPP.CommentLine,
        "commentdoc": QsciLexerCPP.CommentDoc,
        "commentlinedoc": _c_opt(QsciLexerCPP, 'CommentLineDoc', 23),
        "preprocessor": QsciLexerCPP.PreProcessor,
        "operator": QsciLexerCPP.Operator,
    },
    QsciLexerPython: {
        "default": 0,
        "keyword": QsciLexerPython.Keyword,
        "type": getattr(QsciLexerPython, "HighlightedIdentifier", 14),
        "string": QsciLexerPython.DoubleQuotedString,
        "string_single": QsciLexerPython.SingleQuotedString,
        "string_triple": QsciLexerPython.TripleSingleQuotedString,
        "string_tripledouble": QsciLexerPython.TripleDoubleQuotedString,
        "number": QsciLexerPython.Number,
        "comment": QsciLexerPython.Comment,
        "commentblock": QsciLexerPython.CommentBlock,
        "class_name": QsciLexerPython.ClassName,
        "function_name": QsciLexerPython.FunctionMethodName,
        "operator": QsciLexerPython.Operator,
    },
    QsciLexerJava: {
        "default": 0,
        "keyword": QsciLexerJava.Keyword,
        "string": QsciLexerJava.DoubleQuotedString,
        "number": QsciLexerJava.Number,
        "comment": QsciLexerJava.Comment,
    },
    QsciLexerJavaScript: {
        "default": 0,
        "keyword": QsciLexerJavaScript.Keyword,
        "string": QsciLexerJavaScript.DoubleQuotedString,
        "number": QsciLexerJavaScript.Number,
        "comment": QsciLexerJavaScript.Comment,
    },
    QsciLexerXML: {
        "default": 0,
        "string": QsciLexerXML.HTMLDoubleQuotedString,
        "comment": QsciLexerXML.HTMLComment,
    },
    QsciLexerYAML: {
        "default": QsciLexerYAML.Default,
    },
    QsciLexerSQL: {
        "default": 0,
        "keyword": QsciLexerSQL.Keyword,
        "string": QsciLexerSQL.DoubleQuotedString,
        "number": QsciLexerSQL.Number,
        "comment": QsciLexerSQL.Comment,
    },
    QsciLexerMarkdown: {
        "default": QsciLexerMarkdown.Default,
    },
    QsciLexerBash: {
        "default": 0,
        "keyword": QsciLexerBash.Keyword,
        "string": QsciLexerBash.DoubleQuotedString,
        "comment": QsciLexerBash.Comment,
    },
    QsciLexerLua: {
        "default": 0,
        "keyword": QsciLexerLua.Keyword,
        "string": QsciLexerLua.String,
        "number": QsciLexerLua.Number,
        "comment": QsciLexerLua.Comment,
    },
    QsciLexerRuby: {
        "default": 0,
        "keyword": QsciLexerRuby.Keyword,
        "string": QsciLexerRuby.DoubleQuotedString,
        "comment": QsciLexerRuby.Comment,
    },
}


def _lighten(color: QColor, amount: float = 0.33) -> QColor:
    """Смешивает цвет с белым на amount (0..1) — «фон, но светлее»."""
    return QColor(
        int(color.red() + (255 - color.red()) * amount),
        int(color.green() + (255 - color.green()) * amount),
        int(color.blue() + (255 - color.blue()) * amount),
    )


def _normalize_operator_style(theme: dict):
    """Операторы в тёмных темах — цвет фона, но светлее (без ярких красок).

    Светлые темы не трогаем: там автор темы сам задаёт цвет операторов
    под светлый фон (в Solarized это обычный цвет текста base00).
    Пересчитывается программно из фона темы при загрузке, поэтому работает
    и для всех лексеров. Если у operator задано normalize: false,
    сохраняем явно подобранный цвет.
    """
    colors = theme.get("colors", {})
    styles = theme.get("styles", {})
    bg = colors.get("background")
    operator = styles.get("operator")
    if not bg or not operator or operator.get("normalize") is False:
        return
    bg_color = QColor(bg)
    styles["operator"] = dict(operator)
    if bg_color.lightness() > 128:
        return
    styles["operator"]["color"] = _lighten(bg_color).name()


# ----------------------------------------------------------------------
# Иконки фолдинга
# ----------------------------------------------------------------------
# Маркеры фолдинга Scintilla (25–31) и типы их иконок
FOLD_MARKERS = (
    (25, "closed_connected"),  # SC_MARKNUM_FOLDEREND
    (26, "open_connected"),    # SC_MARKNUM_FOLDEROPENMID
    (27, "midtail"),           # SC_MARKNUM_MIDTAIL
    (28, "tail"),              # SC_MARKNUM_TAIL
    (29, "sub"),               # SC_MARKNUM_SUB
    (30, "closed"),            # SC_MARKNUM_FOLDER
    (31, "open"),              # SC_MARKNUM_FOLDEROPEN
)


def _fold_icon(kind: str, fill: QColor, outline: QColor,
               width: int = FOLD_ICON_SIZE, height: Optional[int] = None,
               dpr: float = 1.0) -> QImage:
    """Рисуем сразу в физических пикселях. Высоту округляем вверх,
    чтобы на дробном масштабе не было разрыва между строками дерева."""
    w = max(1, ceil(width * dpr))
    h = max(1, ceil((height if height is not None else width) * dpr))
    image = QImage(w, h, QImage.Format.Format_RGB32)
    image.fill(fill)

    # У штриха нечётной толщины центр должен лежать посередине пикселя.
    stroke = max(1, round(dpr))
    cx = (w - stroke + 1) // 2 + stroke / 2
    cy = (h - stroke + 1) // 2 + stroke / 2
    p = QPainter(image)
    p.setRenderHint(QPainter.RenderHint.Antialiasing)
    pen = QPen(outline, stroke)
    pen.setCapStyle(Qt.PenCapStyle.FlatCap)
    p.setPen(pen)

    if kind in ("open", "open_connected", "closed_connected", "sub", "tail", "midtail"):
        top = cy if kind == "open" else 0
        bottom = cy if kind == "tail" else h
        p.drawLine(QPointF(cx, top), QPointF(cx, bottom))
    if kind in ("tail", "midtail"):
        p.drawLine(QPointF(cx, cy), QPointF(w, cy))
    elif kind != "sub":
        radius = max(.5, min(width * .40 * dpr, min(w, h) / 2 - stroke))
        p.setBrush(fill)
        pen.setWidthF(1.1 * dpr)
        p.setPen(pen)
        p.drawEllipse(QPointF(cx, cy), radius, radius)
        pen.setWidth(stroke)
        p.setPen(pen)
        arm = max(0, round((radius - stroke) / 2)) + stroke / 2
        if kind.startswith("closed"):
            p.drawLine(QPointF(cx, cy - arm), QPointF(cx, cy + arm))
        p.drawLine(QPointF(cx - arm, cy), QPointF(cx + arm, cy))
    p.end()
    image.setDevicePixelRatio(dpr)
    return image


# ----------------------------------------------------------------------
# ThemeManager
# ----------------------------------------------------------------------
class ThemeManager:
    """Загружает темы из *.json и применяет их к редакторам."""

    def __init__(self, themes_dir: str):
        self.themes_dir = Path(themes_dir)
        self.themes: Dict[str, dict] = {}
        self.current_theme = DEFAULT_THEME
        self.load_themes()

    def load_themes(self):
        """Загружает все *.json из self.themes_dir в self.themes."""
        self.themes.clear()
        if not self.themes_dir.exists():
            return
        for json_file in self.themes_dir.glob("*.json"):
            try:
                with open(json_file, "r", encoding="utf-8") as f:
                    data = json.load(f)
                    name = data.get("name", json_file.stem)
                    _normalize_operator_style(data)
                    self.themes[name] = data
            except Exception:
                pass

    def get_theme_names(self) -> List[str]:
        return list(self.themes.keys())

    def apply_fold_icons(self, editor: QsciScintilla, fill: QColor,
                         outline: QColor, line_height: int = 12,
                         dpr: float = 1.0, width: int = FOLD_ICON_SIZE):
        """Заменяет встроенные маркеры фолдинга на отрисованные иконки."""
        width = max(1, int(width))
        height = max(1, int(line_height))
        # Qt рисует QImage с учётом DPR, а Scintilla вычисляет положение
        # маркера отдельно, используя масштаб RGBA в процентах.
        scale = max(100, round(dpr * 100))
        editor.SendScintilla(editor.SCI_RGBAIMAGESETSCALE, scale)
        try:
            for marker_id, kind in FOLD_MARKERS:
                image = _fold_icon(kind, fill, outline, width, height, scale / 100)
                editor.markerDefine(image, marker_id)
        finally:
            # Настройка общая для последующих маркеров и автодополнения.
            editor.SendScintilla(editor.SCI_RGBAIMAGESETSCALE, 100)

    def apply_theme(self, editor: QsciScintilla, theme_name: str,
                    lexer: Optional[QsciLexer] = None, *, preview: bool = False):
        """Применяет палитру. Превью не меняет тему для остальных редакторов."""
        theme = self.themes.get(theme_name)
        if not theme:
            return
        if not preview:
            self.current_theme = theme_name
        colors = theme.get("colors", {})
        styles = theme.get("styles", {})

        # Общие настройки редактора
        if "foreground" in colors:
            editor.setColor(QColor(colors["foreground"]))
        if "background" in colors:
            editor.setPaper(QColor(colors["background"]))
        if "caret" in colors:
            editor.setCaretForegroundColor(QColor(colors["caret"]))
        if "caret_line" in colors:
            editor.setCaretLineBackgroundColor(QColor(colors["caret_line"]))
        if "selection" in colors:
            editor.setSelectionBackgroundColor(QColor(colors["selection"]))
        if "margin_foreground" in colors:
            editor.setMarginsForegroundColor(QColor(colors["margin_foreground"]))
        if "margin_background" in colors:
            editor.setMarginsBackgroundColor(QColor(colors["margin_background"]))
        if "folding_foreground" in colors and "folding_background" in colors:
            bg_editor = QColor(colors.get("background", FALLBACK_BG))
            # Как в TwistLang: оба аргумента setFoldMarginColors ОДИНАКОВЫЕ (цвет фона).
            #   fore → SCI_SETFOLDMARGINHICOLOUR — рамки/линии сворачивания
            #   back → SCI_SETFOLDMARGINCOLOUR  — вся заливка fold margin
            # Когда оба цвета совпадают — рамки невидимы, видна только сплошная заливка.
            editor.setFoldMarginColors(bg_editor, bg_editor)

            # Сами значки задаём через apply_fold_icons, когда известны
            # высота строки, масштаб экрана и фон области кода.

        # Подсветка парных скобок (включена setBraceMatching в CodeEditor)
        # Пара подсвечивается фоном чуть светлее selection — чтобы отличать
        # её от реального выделения текста.
        if "brace_match_background" in colors:
            match_bg = QColor(colors["brace_match_background"])
        elif "selection" in colors:
            match_bg = _lighten(QColor(colors["selection"]), 0.18)
        else:
            match_bg = QColor(colors.get("background", FALLBACK_BG))
        editor.setMatchedBraceBackgroundColor(match_bg)
        editor.setMatchedBraceForegroundColor(QColor(colors.get(
            "brace_match_foreground", colors.get("foreground", FALLBACK_FG))))

        editor.setUnmatchedBraceBackgroundColor(QColor(colors.get(
            "brace_mismatch_background", _BRACE_MISMATCH_BG)))
        editor.setUnmatchedBraceForegroundColor(QColor(colors.get(
            "brace_mismatch_foreground", colors.get("foreground", FALLBACK_FG))))

        # Применяем стили к лексеру, если он есть
        if lexer is not None:
            # Если это кастомный лексер с методом set_theme
            if hasattr(lexer, "set_theme"):
                lexer.set_theme(theme)
                return

            # Для встроенных лексеров используем STYLE_MAP
            lexer_class = type(lexer)
            style_map = STYLE_MAP.get(lexer_class)
            if style_map is None:
                for base_cls, mapped in STYLE_MAP.items():
                    try:
                        if isinstance(lexer, base_cls):
                            style_map = mapped
                            break
                    except Exception:
                        continue
            if style_map is None:
                return

            # Задаём шрифт и цвета по умолчанию — семейство из настроек.
            # Размер — из редактора (_font_size, зум), а не из темы: смена
            # палитры не должна пересоздавать шрифты встроенных лексеров.
            default_style = styles.get("default", {})
            cur_size = editor.font().pointSize()
            size = (cur_size if cur_size and cur_size > 0
                    else default_style.get("size", CODE_FONT_SIZE))
            default_font = QFont(code_font_family(), size)
            default_font.setFixedPitch(True)
            default_font.setBold(default_style.get("bold", False))
            default_font.setItalic(default_style.get("italic", False))
            lexer.setDefaultFont(default_font)
            if "color" in default_style:
                lexer.setDefaultColor(QColor(default_style["color"]))
            if "background" in default_style:
                lexer.setDefaultPaper(QColor(default_style["background"]))

            # 1) Шрифт code_font_family() + фон из default-стиля для ВСЕХ стилей лексера
            default_bg = default_style.get("background")
            default_bg_color = QColor(default_bg) if default_bg else None
            for sid in range(128):
                if not lexer.description(sid):
                    continue
                # Принудительно code_font_family() + цвета по умолчанию для каждого стиля
                lexer.setFont(default_font, sid)
                if "color" in default_style:
                    lexer.setColor(QColor(default_style["color"]), sid)
                if default_bg_color:
                    lexer.setPaper(default_bg_color, sid)

            # 2) Цвета/шрифты из STYLE_MAP + фоны ТОЛЬКО если явно указаны
            for style_key, style_id in style_map.items():
                style_data = styles.get(style_key)
                if not style_data:
                    continue
                if "color" in style_data:
                    lexer.setColor(QColor(style_data["color"]), style_id)
                if "background" in style_data:
                    lexer.setPaper(QColor(style_data["background"]), style_id)

                font = QFont(code_font_family(), size)
                font.setFixedPitch(True)
                font.setBold(style_data.get("bold", False))
                font.setItalic(style_data.get("italic", False))
                font.setUnderline(style_data.get("underline", False))
                lexer.setFont(font, style_id)
