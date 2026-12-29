"""Solar's C++ preview must show the exact -c output and real source ranges."""
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


class CppPreview(unittest.TestCase):
    def test_map(self):
        root = Path(__file__).resolve().parents[1]
        compiler = os.environ.get("LUMENC", root / "lumenc.exe")
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp)
            (path / "lib.lm").write_text("echo 91;\n", encoding="utf8")
            source = path / "main.lm"
            source.write_text(
                '#include "lib.lm"\n'
                'fn plus(x:i64) -> i64 : {\n'
                '    let n = x +\n'
                '        1;\n'
                '    ret n;\n'
                '}\n'
                'echo plus(10);\n'
                'echo plus(10);\n'
                '// comment\n'
                'if (true) {\n'
                '    echo "Привет";\n'
                '}\n', encoding='utf8')
            for name, flag in [('plain', '-c'), ('preview', '-cpp-preview')]:
                run = subprocess.run([compiler, flag, '-f', str(source), '-o', name + '.cpp'],
                                     cwd=path, capture_output=True, timeout=10)
                self.assertTrue((path / (name + '.cpp')).exists(), run.stdout + run.stderr)
            cpp = path / 'preview.cpp'
            self.assertEqual(cpp.read_bytes(), (path / 'plain.cpp').read_bytes())
            self.assertFalse((path / 'plain.cpp.map').exists())
            lines = cpp.read_text(encoding="utf8").splitlines()
            spans = [tuple(map(int, row.split())) for row in
                     (path / 'preview.cpp.map').read_text().splitlines()]
            self.assertTrue(all(0 <= a <= b < 12 and 0 <= c <= d < len(lines)
                                for a, b, c, d in spans))
            self.assertFalse(any(a in (0, 8) for a, *_ in spans))
            self.assertTrue(any((a, b) == (2, 3) and '"n"' in lines[c] for a, b, c, d in spans))
            self.assertTrue(any(a == 1 and 'static rt::Box' in lines[c] for a,b,c,d in spans))
            self.assertTrue(any(a == 4 and 'return ' in lines[c] for a,b,c,d in spans))
            self.assertTrue(any(a == 10 and 'Привет' in lines[c] for a,b,c,d in spans))
            same = [c for a,b,c,d in spans if a in (6, 7)]
            self.assertEqual(len(set(same)), 2)
            self.assertEqual(lines[same[0]], lines[same[1]])
