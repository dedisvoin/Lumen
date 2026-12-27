"""Semicolons terminate statements. Only value blocks can have a tail."""
import os
import subprocess
import tempfile
import unittest
from pathlib import Path

from semantic_tests.test_flow_analysis import ROOT, analyze

EXAMPLE = "const let a: auto = new 10;\n*a"


class StatementEnd(unittest.TestCase):
    def test_solar_eof(self):
        os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
        from PyQt6.QtWidgets import QApplication
        from PyQt6.Qsci import QsciScintilla
        from Solar.widgets.code_editor import LspEditorBridge

        app = QApplication.instance() or QApplication([])
        editor = QsciScintilla()
        editor.setText(EXAMPLE)
        bridge = LspEditorBridge(editor)
        details = []
        analyze(EXAMPLE, raw_diagnostics=details)
        bridge._apply_diagnostics(details)
        self.assertEqual(bridge.error_count, 1)
        self.assertEqual(bridge._diags[0][:3], (1, len(EXAMPLE), len(EXAMPLE)))
        editor.setText(EXAMPLE + ";")
        bridge._apply_diagnostics([])
        self.assertEqual(bridge.error_count, 0)
        editor.deleteLater()
        app.processEvents()

    def test_insertion_point(self):
        for suffix in ("", "\r\n", "  // last\n\n", "\necho 1;"):
            with self.subTest(suffix=suffix):
                details = []
                analyze(EXAMPLE + suffix, raw_diagnostics=details)
                errors = [d for d in details if d["severity"] == 1]
                self.assertEqual([d["code"] for d in errors], [38])
                point = dict(line=1, character=2)
                self.assertEqual(errors[0]["range"], dict(start=point, end=point))
                self.assertIn("Expected ';'", errors[0]["message"])

    def test_required(self):
        for src in ("let x = 1; x = 2", "let x = 1; x += 2",
                    "fn f() : {} f()", "{ 1 }", "while (false) { 1 }",
                    "fn f() : { let x = 0; x = 1 }",
                    "fn f() : { let x = 0; x += 1 }",
                    "fn f() -> i64 : { ret 42 }", "let x = 1", "echo 1"):
            with self.subTest(src=src):
                self.assertIn((38, 0, 1), analyze(src)[0])

    def test_valid(self):
        for src in (EXAMPLE + ";", "let x = 1; x = 2; x += 1;",
                    "fn f() : {} f();", "fn f() -> i64 : { 42 }",
                    "if (true) { 10 } else { 20 }",
                    "let x = if (true) { 10 } else { 20 };",
                    "fn one() -> i64 : ret 1; let x = one;"):
            with self.subTest(src=src):
                self.assertFalse([d for d in analyze(src)[0] if d[2] == 1])

    def test_cli(self):
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp) / "missing.lm"
            src.write_text(EXAMPLE, encoding="utf-8")
            for flags in ([], ["-r"], ["-c", "-o", str(src.with_suffix(".cpp"))]):
                with self.subTest(flags=flags):
                    run = subprocess.run([os.getenv("LUMENC", ROOT / "lumenc.exe"),
                                          *flags, "-f", src], cwd=ROOT, timeout=10,
                                         capture_output=True)
                    self.assertIn(b"error[38]", run.stdout + run.stderr)
            self.assertFalse(src.with_suffix(".cpp").exists())
