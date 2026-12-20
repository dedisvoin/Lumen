import os
import re
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]
LUMENC = ROOT / "lumenc.exe"
HEX_PTR_RE = re.compile(r"^0x[0-9a-f]+$")


def _run(cmd, cwd):
    return subprocess.run(
        cmd,
        cwd=str(cwd),
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        timeout=120,
    )


def _normalize_output(stdout: str) -> list[str]:
    lines = []
    for line in stdout.replace("\r\n", "\n").replace("\r", "\n").split("\n"):
        s = line.rstrip()
        if not s:
            continue
        if s.startswith("-> "):
            s = s[3:].strip()
        lines.append(s.strip())
    return lines


class PointerReprTests(unittest.TestCase):
    def _run_lm(self, src_text: str) -> tuple[list[str], list[str]]:
        tmp = Path(tempfile.mkdtemp(prefix="lumenc_ptr_repr_"))
        try:
            shutil.copy(ROOT / "compiler" / "runtime" / "lumen_rt.h", tmp / "lumen_rt.h")
            src = tmp / "probe.lm"
            src.write_text(src_text, encoding="utf-8")

            r = _run([str(LUMENC), "-r", "-f", str(src)], ROOT)
            self.assertEqual(r.returncode, 0, msg=r.stdout + "\n" + r.stderr)
            r_lines = _normalize_output(r.stdout)

            b = _run([str(LUMENC), "-build", "-f", str(src)], tmp)
            self.assertEqual(b.returncode, 0, msg=b.stdout + "\n" + b.stderr)
            exe = tmp / "out.exe"
            self.assertTrue(exe.exists(), msg=b.stdout + "\n" + b.stderr)
            e = _run([str(exe)], tmp)
            self.assertEqual(e.returncode, 0, msg=e.stdout + "\n" + e.stderr)
            b_lines = _normalize_output(e.stdout)
            return r_lines, b_lines
        finally:
            shutil.rmtree(tmp, ignore_errors=True)

    def test_var_pointer_prints_hex(self):
        r_lines, b_lines = self._run_lm(
            "let x: i64 = 5;\n"
            "echo &x;\n"
        )
        self.assertEqual(len(r_lines), 1)
        self.assertEqual(len(b_lines), 1)
        rv = r_lines[0].removeprefix("-> ").strip()
        bv = b_lines[0].removeprefix("-> ").strip()
        self.assertRegex(rv, HEX_PTR_RE)
        self.assertRegex(bv, HEX_PTR_RE)
        self.assertNotEqual(rv.lower(), "ptr")
        self.assertNotEqual(bv.lower(), "ptr")

    def test_field_pointer_prints_hex(self):
        r_lines, b_lines = self._run_lm(
            "struct S { let a: i64 = 0; }\n"
            "let s = S { a: 1 };\n"
            "echo &s.a;\n"
        )
        self.assertEqual(len(r_lines), 1)
        self.assertEqual(len(b_lines), 1)
        rv = r_lines[0].removeprefix("-> ").strip()
        bv = b_lines[0].removeprefix("-> ").strip()
        self.assertRegex(rv, HEX_PTR_RE)
        self.assertRegex(bv, HEX_PTR_RE)
        self.assertNotEqual(rv.lower(), "ptr")
        self.assertNotEqual(bv.lower(), "ptr")


if __name__ == "__main__":
    unittest.main()
