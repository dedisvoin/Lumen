import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]
LUMENC = ROOT / "lumenc.exe"

# Литерал `test_f{val: 3}` находится на строке 14.
REPRO = """fn get_struct(T) -> StructType : {
    struct Test {
        strict let val: T;
    }
    ret Test;
}


let test_i = get_struct(i64);
let test_f = get_struct(f64);


let obj1 = test_i{val: 10};
let obj2 = test_f{val: 3};

eval echo obj1.val;
eval echo typeis(obj1.val);


eval echo obj2.val;
eval echo typeis(obj2.val);
"""

VALID = """fn get_struct(T) -> StructType : {
    struct Test { strict let val: T; }
    ret Test;
}
let test_i = get_struct(i64);
let test_f = get_struct(f64);
let obj1 = test_i{val: 10};
let obj2 = test_f{val: 3.5};
echo obj1.val;
echo typeis(obj1.val);
echo obj2.val;
echo typeis(obj2.val);
"""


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


class CompileAbortOnAnalysisErrorTests(unittest.TestCase):
    def _workspace(self, source: str):
        tmp = Path(tempfile.mkdtemp(prefix="lumenc_abort_"))
        self.addCleanup(shutil.rmtree, tmp, ignore_errors=True)
        shutil.copy(ROOT / "compiler" / "runtime" / "lumen_rt.h", tmp / "lumen_rt.h")
        src = tmp / "probe.lm"
        src.write_text(source, encoding="utf-8")
        return tmp, src

    def test_build_does_not_emit_exe_on_value_dependent_error(self):
        tmp, src = self._workspace(REPRO)
        exe = tmp / "probe.exe"

        r = _run([str(LUMENC), "-build", "-f", str(src), "-o", str(exe)], tmp)
        output = r.stdout + "\n" + r.stderr

        self.assertIn("Type mismatch in 'strict' declaration", output)
        self.assertIn(":14:", output)
        self.assertNotIn("runtime error:", output)
        self.assertNotIn("Finished", output)
        self.assertFalse(exe.exists(), msg=output)

    def test_emit_cpp_does_not_emit_cpp_on_value_dependent_error(self):
        tmp, src = self._workspace(REPRO)
        cpp = tmp / "probe.cpp"

        r = _run([str(LUMENC), "-c", "-f", str(src), "-o", str(cpp)], tmp)
        output = r.stdout + "\n" + r.stderr

        self.assertIn("Type mismatch in 'strict' declaration", output)
        self.assertIn(":14:", output)
        self.assertFalse(cpp.exists(), msg=output)

    def test_valid_factory_literal_still_builds_and_runs(self):
        tmp, src = self._workspace(VALID)
        exe = tmp / "probe.exe"

        b = _run([str(LUMENC), "-build", "-f", str(src), "-o", str(exe)], tmp)
        self.assertEqual(b.returncode, 0, msg=b.stdout + "\n" + b.stderr)
        self.assertTrue(exe.exists(), msg=b.stdout + "\n" + b.stderr)

        e = _run([str(exe)], tmp)
        self.assertEqual(e.returncode, 0, msg=e.stdout + "\n" + e.stderr)
        self.assertEqual(_normalize_output(e.stdout), ["10", "i64", "3.500000", "f64"])


if __name__ == "__main__":
    unittest.main()
