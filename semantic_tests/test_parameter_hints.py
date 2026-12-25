"""Parameter names are display-only LSP hints, anchored at argument starts."""
import os
import unittest

from semantic_tests.test_flow_analysis import analyze


class ParameterHints(unittest.TestCase):
    def type_hints(self, src):
        hints = []
        analyze(src, hints=hints)
        return [(h["position"]["line"], h["position"]["character"], h["label"])
                for h in hints if h["kind"] == 1]

    def test_generic_arguments(self):
        src = ('fn identity[T](value: T) -> T : ret value;\n'
               'let x = identity(42);\nlet y = identity("Hello");')
        self.assertEqual(self.type_hints(src), [(1, 16, '[i64]'), (2, 16, '[str]')])

    def test_generic_order_and_explicit(self):
        src = ('fn pair[A, B](x: B, y: A) -> A : ret y;\n'
               'pair(1, "x");\npair(:y = true, :x = 2);\npair:[str, i64](1, "x");')
        self.assertEqual(self.type_hints(src), [(1, 4, '[str, i64]'), (2, 4, '[bool, i64]')])

    def test_auto_return(self):
        head = 'fn sum(a: i64, b: i64) -> auto'
        self.assertEqual(self.type_hints(head + ' : { ret a + b; }'), [(0, len(head), ' ≡ i64')])

    def test_return_paths(self):
        src = ('fn f(b: bool) -> auto : { if (b) { ret 1; } ret "x"; }\n'
               'fn g() -> auto : { ret true; ret 1; }\n'
               'fn h() -> auto : { 42 }')
        self.assertEqual([x[2] for x in self.type_hints(src)], [' ≡ i64 | str', ' ≡ bool', ' ≡ i64'])

    def test_no_unknown_types(self):
        src = ('fn f(a) -> auto : ret a;\nfn g() -> i64 : ret 1;\n'
               'fn same[T](a: T, b: T) -> T : ret a;\nsame(1, "s");')
        self.assertEqual(self.type_hints(src), [])

    def check(self, source, expected):
        hints = []
        analyze(source, hints=hints)
        args = [h for h in hints if h['kind'] == 2]
        self.assertEqual([(h['position']['line'], h['position']['character'], h['label'])
                          for h in args], expected)
        for h in args:
            self.assertTrue(h.get('paddingRight'))
            self.assertFalse(h.get('paddingLeft'))
        return hints

    def test_sum(self):
        self.check('fn sum(a, b) -> auto : ret a + b;\n\n\noutln sum(10, 20);',
                   [(3, 10, 'a:'), (3, 14, 'b:')])

    def test_utf16(self):
        self.check('fn sum(a, b) -> auto : ret a + b;\nsum("🙂", 2);',
                   [(1, 4, 'a:'), (1, 10, 'b:')])

    def test_solar(self):
        os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
        from PyQt6.QtWidgets import QApplication
        from PyQt6.Qsci import QsciScintilla
        from PyQt6.QtGui import QImage, QPainter
        from Solar.widgets.code_editor import LspEditorBridge

        app = QApplication.instance() or QApplication([])
        editor = QsciScintilla()
        editor.setUtf8(True)
        bridge = LspEditorBridge(editor)
        for line, display in [('outln sum(10, 20);', 'outln sum(a: 10, b: 20);'),
                              ('let x = identity(42);', 'let x = identity[i64](value: 42);'),
                              ('let y = identity("Hello");', 'let y = identity[str](value: "Hello");'),
                              ('fn add(a: i64, b: i64) -> auto : { ret a + b; }',
                               'fn add(a: i64, b: i64) -> auto ≡ i64 : { ret a + b; }'),
                              ('outln sum("Иван", 20); // тест', 'outln sum(a: "Иван", b: 20); // тест')]:
            src = ('fn sum(a, b) -> auto : ret a + b; '
                   'fn identity[T](value: T) -> T : ret value;\n' + line)
            editor.setText(src)
            hints = []
            analyze(src, hints=hints)
            bridge._on_inlay_hints(bridge._inlay_req, hints)
            image = QImage(800, 120, QImage.Format.Format_ARGB32)
            with QPainter(image) as painter:
                width = bridge._overlay._paint_line_hints(
                    painter, editor, 1, bridge._overlay._inlay_hints, 22)
                self.assertGreater(width, 0)
            rendered = src.encode()
            for pos, label in reversed(bridge._overlay._inlay_hints):
                self.assertGreater(bridge._overlay._ctrl_shift(editor, 1, pos), 0)
                rendered = rendered[:pos] + label.encode() + rendered[pos:]
            self.assertEqual(rendered.decode().splitlines()[1], display)
            self.assertEqual(editor.text(), src)
        editor.deleteLater()
        app.processEvents()

    def test_nested_and_multiline(self):
        self.check('fn sum(a, b) -> auto : ret a + b;\n'
                   'outln sum(sum(1, 2),\n    -(3 + 4));',
                   [(1, 10, 'a:'), (1, 14, 'a:'), (1, 17, 'b:'), (2, 4, 'b:')])

    def test_named_and_default(self):
        self.check('fn add(x, y = 2) -> auto : ret x + y;\n'
                   'add(1);\nadd(1, :y = 3);\nadd(:x = 1, :y = 2);',
                   [(1, 4, 'x:'), (2, 4, 'x:')])

    def test_overload(self):
        self.check('fn f(number: i64) : {}\nfn f(text: str) : {}\n'
                   'f("hi"); f(42);', [(2, 2, 'text:'), (2, 11, 'number:')])

    def test_method(self):
        self.check('struct S { fn add(ref self, delta) : {} }\n'
                   'let s = S{};\ns.add(5);', [(2, 6, 'delta:')])

    def test_type_hints_survive(self):
        hints = self.check('fn f(value) -> i64 : ret 1;\nlet n: auto = f(5);',
                           [(1, 16, 'value:')])
        self.assertTrue(any(h['kind'] == 1 for h in hints))

    def test_no_guess(self):
        self.check('fn f(n: i64) : {}\nfn f(s: str) : {}\nf(true); unknown(1);', [])
