"""Regression tests for the documentation panels, using real Qt layouts."""
import os
import unittest
from unittest.mock import patch

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")

from PyQt6 import sip
from PyQt6.QtCore import QPoint, QPointF, Qt
from PyQt6.QtGui import QColor, QFont, QTextDocument, QWheelEvent
from PyQt6.QtTest import QTest
from PyQt6.QtWidgets import QApplication, QScrollArea
from PyQt6.Qsci import QsciScintilla

from Solar.resources import solar_path
from Solar.theme_manager import ThemeManager
from Solar.theme_utils import ThemeColors, _wcag_contrast
from Solar.widgets.hover_popup import HoverPopup
from Solar.widgets.signature_popup import SignaturePopup


class DocPopupTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.app = QApplication.instance() or QApplication([])
        cls.theme = ThemeManager(str(solar_path("themes")))

    def setUp(self):
        self.editor = QsciScintilla()
        self.editor.theme_manager = self.theme
        self.editor.language_id = "lumenlang"
        self.addCleanup(sip.delete, self.editor)
        self.popup = HoverPopup(self.editor)
        self.popup.apply_theme(self.theme.current_theme)

    def show_doc(self, text, completion=False):
        popup = self.popup
        popup.set_content(text)
        show = popup.show_next_to if completion else popup.show_at
        show(QPoint(15, 15))
        for _ in range(3):
            self.app.processEvents()
        return [popup._layout.itemAt(i).widget()
                for i in range(popup._layout.count())]

    def test_long_code_stays_inside_viewport(self):
        for completion in (False, True):
            with self.subTest(completion=completion):
                block = '```lumen\nlet name = "' + "x" * 160 + '";\n```'
                widgets = self.show_doc("\n\n".join([block] * 30), completion)
                area = self.popup._scroll
                bar = area.verticalScrollBar()
                self.assertGreater(bar.maximum(), 0)
                self.assertGreater(bar.width(), 0)
                self.assertLessEqual(area.viewport().width() + bar.width(), area.width())
                for widget in widgets:
                    self.assertLess(widget.geometry().right(), area.viewport().width())
                    self.assertIsInstance(widget, QScrollArea)
                    self.assertGreater(widget.horizontalScrollBar().maximum(), 0)
                bar.setValue(bar.maximum())
                self.assertEqual(self.popup._wrap.geometry().bottom(),
                                 area.viewport().height() - 1)

    def test_same_language_examples_and_repeated_layout(self):
        doc = "```py\nfoo()\n```\n\nSecond\n```python\nbar()\n```"
        for _ in range(3):
            views = [w for w in self.show_doc(doc) if isinstance(w, QsciScintilla)]
            self.assertEqual([v.text() for v in views], ["foo()", "bar()"])
            self.assertLess(self.popup._card.width(), 500)
            self.assertFalse(any(v.horizontalScrollBar().isVisible() for v in views))

    def test_drag_scrollbar_beside_wide_examples(self):
        self.show_doc(("```lumen\n" + "x" * 200 + "\n```\n\n") * 30)
        bar = self.popup._scroll.verticalScrollBar()
        start = QPoint(bar.width() // 2, 15)
        end = QPoint(start.x(), bar.height() // 2)
        QTest.mousePress(bar, Qt.MouseButton.LeftButton, pos=start)
        QTest.mouseMove(bar, end)
        QTest.mouseRelease(bar, Qt.MouseButton.LeftButton, pos=end)
        self.assertGreater(bar.value(), 0)
        self.assertEqual(self.popup._wrap.y(), -bar.value())

    def assert_frame_intact(self, card, scroll, edges):
        bar = scroll.verticalScrollBar()
        self.assertGreater(bar.maximum(), 43)
        def border_strip(edge, position):
            bar.setValue(position)
            self.app.processEvents()
            image = card.grab().toImage()
            # Compare the same pixels at each scroll position. Fractional
            # DPI blends the shadow into some parts of the outline.
            scale = image.devicePixelRatio()
            y = 0 if edge == "top" else int(card.height() * scale) - 1
            return image.copy(0, y, image.width(), 1)

        for edge in edges:
            baseline = border_strip(edge, 0 if edge == "top" else bar.maximum())
            self.assertEqual(border_strip(edge, 43), baseline,
                             f"Code covered the {edge} border")

    def test_scrolled_examples_leave_hover_frame_intact(self):
        for language, completion in (("lumen", False), ("python", True)):
            with self.subTest(language=language):
                block = f"```{language}\n" + "foo(1)\n" * 10 + "```\n\n"
                self.show_doc(block * 6, completion)
                self.assert_frame_intact(self.popup._card, self.popup._scroll,
                                         ("top", "bottom"))

    def test_scrolled_examples_leave_signature_frame_intact(self):
        popup = SignaturePopup(self.editor)
        popup.apply_theme(self.theme.current_theme)
        block = "```python\n" + "foo(1)\n" * 9 + "```\n\n"
        popup.set_signatures([{"label": "f(a)", "doc": block * 5}], 0, 0)
        popup.show_at_caret(self.editor)
        self.assert_frame_intact(popup, popup._doc_scroll, ("bottom",))

    def test_transition_is_clipped_to_new_document(self):
        self.show_doc("```lumen\n" + "let x = 1;\n" * 30 + "```")
        self.show_doc("Short")
        viewport = self.popup._scroll.viewport()
        overlay = self.popup._wipe
        self.assertIsNotNone(overlay)
        self.assertEqual(overlay.mapTo(self.popup, QPoint()),
                         viewport.mapTo(self.popup, QPoint()))
        self.assertEqual(overlay.size(), viewport.size())

    def test_new_document_starts_at_top(self):
        doc = "\n\n".join(["Paragraph"] * 100)
        self.show_doc(doc)
        bar = self.popup._scroll.verticalScrollBar()
        self.assertGreater(bar.maximum(), 0)
        bar.setValue(bar.maximum())
        self.show_doc("Another\n\n" + doc, completion=True)
        self.assertEqual(bar.value(), 0)
        self.show_doc("Short")
        self.assertEqual(self.popup._scroll.viewport().height(), self.popup._wrap.height())

    def test_wheel_over_code_scrolls_document(self):
        for language in ("lumen", "python"):
            with self.subTest(language=language):
                block = f"```{language}\n" + "x" * 200 + "\n```"
                view = self.show_doc(block + "\n\n" + "Paragraph\n\n" * 80)[0]
                event = QWheelEvent(QPointF(5, 5), QPointF(20, 20), QPoint(),
                                    QPoint(0, -120), Qt.MouseButton.NoButton,
                                    Qt.KeyboardModifier.NoModifier,
                                    Qt.ScrollPhase.ScrollUpdate, False)
                self.app.sendEvent(view.viewport(), event)
                self.assertGreater(self.popup._scroll.verticalScrollBar().value(), 0)
                self.assertEqual(view.horizontalScrollBar().value(), 0)

    def test_long_inline_identifier_wraps(self):
        label, = self.show_doc("`" + "identifier" * 50 + "`")
        self.assertGreater(label.height(), 3 * label.fontMetrics().height())
        self.assertLess(label.geometry().right(), self.popup._scroll.viewport().width())

    def test_document_fonts_and_inline_markup(self):
        fonts = {"general.ui_font_family": "Segoe UI",
                 "editor.code_font_family": "Cascadia Mono"}
        with patch("Solar.font_settings.app_settings") as settings:
            settings.return_value.get_str.side_effect = lambda key, default: fonts.get(key, default)
            self.editor.setFont(QFont("Cascadia Mono", 13))
            text = "Call `Time::get(a < b && c)` here."
            label, block, py = self.show_doc(
                text + "\n\n```lm\nlet a = 1;\n```\n\n```py\nfoo()\n```")
            self.assertEqual(block.widget().font().family(), "Cascadia Mono")
            self.assertEqual(py.lexer().font(0).family(), "Cascadia Mono")
            sig = SignaturePopup(self.editor)
            sig.apply_theme(self.theme.current_theme)
            sig.set_signatures([{"label": "f(a)", "doc": text}], 0, 0)
            self.assertEqual(sig._label.font().family(), "Cascadia Mono")
            for paragraph in (label, sig._doc_layout.itemAt(0).widget()):
                self.assertEqual(paragraph.font().family(), "Segoe UI")
                doc = QTextDocument()
                doc.setDefaultFont(paragraph.font())
                doc.setHtml(paragraph.text())
                self.assertIn("Time::get(a < b && c)", doc.toPlainText())
                self.assertNotIn("`", doc.toPlainText())
                fmt = doc.find("Time::get").charFormat()
                self.assertEqual(fmt.font().family(), "Cascadia Mono")
                expected = self.theme.themes[self.theme.current_theme]["colors"]
                self.assertEqual(fmt.background().color().name(),
                                 expected["doc_inline_code_background"])

    def test_code_uses_document_size_independent_of_editor_zoom(self):
        sig = SignaturePopup(self.editor)
        sig.apply_theme(self.theme.current_theme)
        example = "```py\nfoo()\n```"
        for size in (13, 26):
            with self.subTest(editor_size=size):
                self.editor.setFont(QFont("Consolas", size))
                label, lumen, py = self.show_doc(
                    "Example\n\n```lm\nlet a = 1;\n```\n\n" + example)
                sig.set_signatures([{"label": "f(a)", "doc": example}], 0, 0)
                for font in (lumen.widget().font(), py.lexer().font(0),
                             sig._label.font(), sig._doc_code_views[0].lexer().font(0)):
                    self.assertEqual(font.pointSize(), label.font().pointSize())
                self.assertEqual(self.editor.font().pointSize(), size)

    def test_inline_code_contrast_and_fallback(self):
        for name, theme in self.theme.themes.items():
            with self.subTest(theme=name):
                tc = ThemeColors.from_theme_manager(self.theme, name)
                fg, bg = tc.doc_inline_colors
                self.assertEqual(bg, QColor(theme["colors"]["doc_inline_code_background"]))
                self.assertGreaterEqual(_wcag_contrast(fg, bg), 4.5)
                self.assertNotEqual(bg, tc.shade(105))
        tc = ThemeColors.from_theme_manager(self.theme, "missing")
        self.assertNotEqual(tc.doc_inline_colors[1], tc.shade(105))

    def test_change_theme_with_open_document(self):
        self.show_doc("## Use `get`\n\n- `Time::get()`: returns `a ** b`")
        name = next(n for n, data in self.theme.themes.items()
                    if data["colors"]["doc_inline_code_background"]
                    != self.popup._tc.doc_inline_code_background)
        self.popup.apply_theme(name)
        self.app.processEvents()
        for i in range(2):
            widget = self.popup._layout.itemAt(i).widget()
            self.assertIn(self.popup._tc.doc_inline_code_background, widget.text())
        self.assertIn("Time::get()", widget.text())
        self.assertIn("a ** b", widget.text())

    def test_signature_docs_visible_on_first_show(self):
        popup = SignaturePopup(self.editor)
        popup.apply_theme(self.theme.current_theme)
        popup.set_signatures([{"label": "foo(a)", "doc": "```py\nfoo(1)\n```"}], 0, 0)
        popup.show_at_caret(self.editor)
        self.app.processEvents()
        view, = popup._doc_code_views
        self.assertGreaterEqual(popup._doc_scroll.viewport().height(), view.height())
        self.assertLessEqual(view.geometry().right(), popup._doc_scroll.viewport().width())
        self.assertFalse(view.horizontalScrollBar().isVisible())

    def test_switch_signatures_while_visible(self):
        popup = SignaturePopup(self.editor)
        popup.apply_theme(self.theme.current_theme)
        doc = "Paragraph\n\n" * 60 + "```py\n" + "x" * 200 + "\n```"
        for text in ("short", doc, "", doc, "short"):
            popup.set_signatures([{"label": "f(a)", "doc": text}], 0, 0)
            popup.show_at_caret(self.editor)
            self.app.processEvents()
            area = popup._doc_scroll
            self.assertEqual(area.isVisible(), bool(text))
            if text == doc:
                view, = popup._doc_code_views
                self.assertLess(view.geometry().right(), area.viewport().width())
                self.assertTrue(view.horizontalScrollBar().isVisible())
                self.assertGreater(area.verticalScrollBar().maximum(), 0)
            elif text:
                self.assertEqual(area.verticalScrollBar().maximum(), 0)
