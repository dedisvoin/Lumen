"""Проверки читаемости сгенерированного C++ ( lumenc.exe -c )."""

import os
import re
import subprocess
import tempfile
import unittest
from pathlib import Path

WORKSPACE = Path(__file__).resolve().parent.parent
LUMENC = WORKSPACE / ("lumenc.exe" if os.name == "nt" else "lumenc")

SOURCE = """fn pair[T](x: T, y: T) -> T : ret x + y;
fn pair[T](x: T) -> T : ret x;

let f = pair:<x, y>[i64];
eval echo f(7, 13);
eval echo pair:<x>[str]("ivan");
"""


def body_lines(code: str):
    """Строки внутри тел static-функций (глубина фигурных скобок > 0)."""
    inside = False
    depth = 0
    for line in code.splitlines():
        stripped = line.strip()
        if not inside and line.startswith("static rt::Box "):
            inside = True
            depth = 0
        if inside and depth > 0 and stripped and stripped != "}":
            yield line
        if inside:
            depth += line.count("{") - line.count("}")
            if depth <= 0:
                inside = False


class CppReadabilityTests(unittest.TestCase):
    def generate(self, source: str) -> str:
        with tempfile.TemporaryDirectory(prefix="lumen_cpp_readability_") as tmp:
            src = Path(tmp) / "case.lm"
            out = Path(tmp) / "generated.cpp"
            src.write_text(source, encoding="utf-8")
            proc = subprocess.run(
                [str(LUMENC), "-f", str(src), "-c", "-o", str(out)],
                cwd=str(WORKSPACE), capture_output=True, text=True,
                encoding="utf-8", errors="replace", timeout=120,
            )
            self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
            return out.read_text(encoding="utf-8", errors="replace")

    def test_generated_code_is_readable(self):
        code = self.generate(SOURCE)

        # Специализация должна быть подписана, а не названа «лямбдой».
        # (Текст в файле — корректный UTF-8; «Р»СЏРјР±РґР°» в консоли — только
        # ошибка отображения кодовой страницы.)
        self.assertNotIn("лямбда", code)
        self.assertIn("// специализация pair:<x, y>[i64]", code)

        # Нет мёртвых return без отступа и дублирующихся fallback'ов.
        self.assertIsNone(re.search(r"(?m)^return ", code))
        self.assertIsNone(re.search(
            r"return rt::Box::null\(\);[^\n]*\n[ \t]*return rt::Box::null\(\);", code))

        # Тело функции имеет отступ 4 пробела.
        for line in body_lines(code):
            self.assertTrue(line.startswith("    "), f"no indent: {line!r}")

        # Скрытые generic-аргументы несут имя параметра.
        self.assertIn("gen_T_0", code)
        self.assertIn("gen_T_1", code)
        self.assertNotIn("gen_h0", code)
        self.assertNotIn("gen_h1", code)


if __name__ == "__main__":
    unittest.main()
