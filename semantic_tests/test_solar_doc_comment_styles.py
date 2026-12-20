"""
Подсветка doc-комментариев Lumen в Solar.

Канон: ``//?`` и ``/*? ... ?*/`` — оба стиля QuestionComment.
Обычные ``//``, ``/* ... */`` и legacy ``//!`` — обычный Comment.
"""

import os
import sys
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")

from PyQt6.QtWidgets import QApplication  # noqa: E402
from PyQt6.Qsci import QsciScintilla  # noqa: E402

from Solar.lexers.lumen.lumen_lang import LumenLangLexer  # noqa: E402
from Solar.semantic_lexer import (  # noqa: E402
    SemanticLexer, _STYLE_COMMENT, _STYLE_COMMENT_QUESTION,
)
from Solar.scintilla_constants import SCI_COLOURISE, SCI_GETSTYLEAT  # noqa: E402

SOURCE = """//? line doc
//! legacy doc
/*? block doc */
/* plain block */
let x = 1;
"""

LINE_DOC = "//? line doc"
BANG_DOC = "//! legacy doc"
BLOCK_DOC = "/*? block doc */"
PLAIN_BLOCK = "/* plain block */"


def _positions():
    out = {}
    off = 0
    for line, name in ((LINE_DOC, "line"), (BANG_DOC, "bang"),
                       (BLOCK_DOC, "block"), (PLAIN_BLOCK, "plain")):
        out[name] = off
        off += len(line) + 1
    return out


def _style_at(editor, pos):
    return editor.SendScintilla(SCI_GETSTYLEAT, pos)


class SolarDocCommentStyleTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.app = QApplication.instance() or QApplication([])

    def _make(self, lexer):
        editor = QsciScintilla()
        editor.setLexer(lexer)
        editor.setText(SOURCE)
        editor.SendScintilla(SCI_COLOURISE, 0, len(SOURCE))
        return editor

    def test_lumen_lang_lexer_styles(self):
        editor = QsciScintilla()
        editor.setLexer(LumenLangLexer(editor))
        editor.setText(SOURCE)
        editor.SendScintilla(SCI_COLOURISE, 0, len(SOURCE))

        p = _positions()
        self.assertEqual(_style_at(editor, p["line"]),
                         LumenLangLexer.STYLE_COMMENT_QUESTION)
        self.assertEqual(_style_at(editor, p["block"]),
                         LumenLangLexer.STYLE_COMMENT_QUESTION)
        self.assertEqual(_style_at(editor, p["bang"]),
                         LumenLangLexer.STYLE_COMMENT)
        self.assertEqual(_style_at(editor, p["plain"]),
                         LumenLangLexer.STYLE_COMMENT)

    def test_semantic_lexer_fallback_styles(self):
        editor = QsciScintilla()
        editor.setLexer(SemanticLexer(editor, language="lumenlang"))
        editor.setText(SOURCE)
        editor.SendScintilla(SCI_COLOURISE, 0, len(SOURCE))

        p = _positions()
        self.assertEqual(_style_at(editor, p["line"]), _STYLE_COMMENT_QUESTION)
        self.assertEqual(_style_at(editor, p["block"]), _STYLE_COMMENT_QUESTION)
        self.assertEqual(_style_at(editor, p["bang"]), _STYLE_COMMENT)
        self.assertEqual(_style_at(editor, p["plain"]), _STYLE_COMMENT)

    def test_semantic_comment_span_does_not_override_doc_style(self):
        """Сервер присылает все комментарии как comment — doc-стиль должен выжить."""
        editor = QsciScintilla()
        lexer = SemanticLexer(editor, language="lumenlang")
        editor.setLexer(lexer)
        editor.setText(SOURCE)
        p = _positions()
        lexer.set_spans([
            (p["line"], len(LINE_DOC), _STYLE_COMMENT),
            (p["block"], len(BLOCK_DOC), _STYLE_COMMENT),
            (p["bang"], len(BANG_DOC), _STYLE_COMMENT),
            (p["plain"], len(PLAIN_BLOCK), _STYLE_COMMENT),
        ])
        editor.SendScintilla(SCI_COLOURISE, 0, len(SOURCE))

        self.assertEqual(_style_at(editor, p["line"]), _STYLE_COMMENT_QUESTION)
        self.assertEqual(_style_at(editor, p["block"]), _STYLE_COMMENT_QUESTION)
        self.assertEqual(_style_at(editor, p["bang"]), _STYLE_COMMENT)
        self.assertEqual(_style_at(editor, p["plain"]), _STYLE_COMMENT)


if __name__ == "__main__":
    unittest.main()
