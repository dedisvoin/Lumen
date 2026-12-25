"""Check console bytes before the semantic runner strips whitespace and prefixes."""
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[1]
BUILD = ROOT / "build_input"
COMPILER = Path(os.environ.get("LUMENC", BUILD / "lumenc_fixed.exe"))
if not COMPILER.exists() and "LUMENC" not in os.environ:
    COMPILER = ROOT / ("lumenc.exe" if os.name == "nt" else "lumenc")


class StreamTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.source = Path(tmp.name) / "stream.lm"
        self.exe = self.source.with_suffix(".exe")

    def program(self, body):
        self.source.write_text('#include "std/Stream/Output.lm"\n' + body, encoding="utf-8")

    def run_checked(self, *args):
        result = subprocess.run(args, cwd=ROOT, capture_output=True, timeout=90)
        self.assertEqual(result.returncode, 0, (result.stderr + result.stdout)[:800])
        self.assertEqual(result.stderr, b"")
        return result.stdout

    def compile(self, *flags):
        out = self.run_checked(COMPILER, *flags, "-f", self.source, "-o", self.exe)
        self.assertTrue(self.exe.exists(), out[:800])
        return out

    def check_output(self, expected):
        data = expected.replace("\n", os.linesep).encode("utf-8")
        self.assertEqual(self.run_checked(COMPILER, "-r", "-f", self.source), data)
        self.compile("-build")
        self.assertEqual(self.run_checked(self.exe), data)

    def test_exact_bytes(self):
        self.program('std::cout << "" << "  Привет" << "  " << std::flush;\n'
                     'std::cout << std::endl << "\\n" << "末尾" << " ";')
        self.check_output("  Привет  \n\n末尾 ")

    def test_long_chain(self):
        self.program("std::cout" + "".join(f" << {i}" for i in range(80)) + ";")
        self.check_output("".join(str(i) for i in range(80)))

    def test_analysis_is_silent(self):
        self.program('std::cout << "only-at-runtime" << std::endl;')
        for flags in [("-c",), ("-deep", "-c"), ("-types", "-c")]:
            with self.subTest(flags=flags):
                self.assertEqual(self.run_checked(COMPILER, *flags, "-f", self.source,
                                                  "-o", self.exe), b"")
                self.assertTrue(self.source.with_suffix(".cpp").exists())
        self.assertNotIn(b"only-at-runtime", self.compile("-build", "-noanalize"))
        self.assertEqual(self.run_checked(self.exe), b"only-at-runtime" + os.linesep.encode())

    def test_native_flush(self):
        # Count actual sync calls before process exit. A newline alone must not flush.
        header = self.source.with_suffix(".hpp")
        header.write_text("""
#include <sstream>
struct Probe : std::stringbuf {
    int calls = 0;
    int sync() override { ++calls; return 0; }
};
static Probe probe;
static auto* original = std::cout.rdbuf(&probe);
rt::Box lf_check_sync(rt::Ctx, const std::vector<rt::Box>&) {
    std::cout.rdbuf(original);
    std::cout << probe.calls;
    return rt::Box::null();
}
""", encoding="utf-8")
        self.program(f'#cppinclude "{header.as_posix()}"\n'
                     'extern fn check_sync() -> Null;\n'
                     'std::cout << "x" << "\\n" << std::flush << std::endl;\n'
                     'check_sync();')
        self.compile("-build")
        self.assertEqual(self.run_checked(self.exe), b"2")
