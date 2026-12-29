"""The CLI always checks source statically and runs only compiled programs."""
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
COMPILER = Path(os.environ.get("LUMENC", ROOT / "lumenc.exe")).resolve()


class NativeDriver(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory(prefix="lumen test ")
        self.addCleanup(tmp.cleanup)
        self.work = Path(tmp.name)
        self.src = self.work / "main.lm"

    def cli(self, src, *args, data=b''):
        self.src.write_text(src, encoding="utf-8")
        return subprocess.run([COMPILER, *args, "-f", self.src], cwd=ROOT, timeout=90,
                              env=dict(os.environ, TMP=str(self.work), TEMP=str(self.work)),
                              input=data, capture_output=True)

    def test_native_io_exit_and_cleanup(self):
        p = self.cli('let s=input(); out "Hello "; outln s; eval echo 42; exit 17;',
                     '-r', data=b'Ivan\n')
        self.assertEqual(p.returncode, 17, p.stdout + p.stderr)
        self.assertEqual(p.stdout.replace(b'\r\n', b'\n'), b'Hello Ivan\n42\n')
        self.assertEqual(list(self.work.iterdir()), [self.src])

    def test_no_execution_when_checking_or_emitting(self):
        for mode in [[], ['-c'], ['-cpp-preview']]:
            p = self.cli('eval echo "unreachable"; exit 19;', *mode, '-o', self.work / 'code.cpp')
            self.assertEqual(p.returncode, 0)
            self.assertNotIn(b'unreachable', p.stdout)

    def test_reject_legacy_modes(self):
        for flag in ['-deep', '--strict']:
            p = self.cli('echo 3;', flag)
            self.assertNotEqual(p.returncode, 0)
            self.assertIn(flag.encode(), p.stdout + p.stderr)

    def test_static_errors_prevent_launch(self):
        p = self.cli('outln "MUST_NOT_RUN";\nstrict let x:i8=5;', '-r')
        self.assertIn(b'error[76]', p.stdout + p.stderr)
        self.assertNotEqual(p.returncode, 0)
        self.assertNotIn(b'MUST_NOT_RUN', p.stdout.splitlines())

    def test_failed_build_cannot_run_stale_output(self):
        exe = self.work / 'saved.exe'
        good = self.cli('echo "previous";', '-build', '-o', exe)
        self.assertEqual(good.returncode, 0, good.stdout + good.stderr)
        bad = self.cli('#cppinclude "__lumen_missing_header__.h"\necho 1;', '-r', '-o', exe)
        self.assertNotEqual(bad.returncode, 0)
        self.assertNotIn(b'previous', bad.stdout)

    def test_diagnostics_do_not_mix_with_program_output(self):
        p = self.cli('let x:i64=1; x="changed"; echo x;', '-r')
        self.assertEqual(p.returncode, 0, p.stdout + p.stderr)
        self.assertEqual(p.stdout.splitlines(), [b'changed'])
        self.assertIn(b'[225]', p.stderr)

    def test_benchmark(self):
        p = self.cli('echo 42;', '-bench', '-benchruns', '2', '-o', self.work / 'bench.exe')
        self.assertEqual(p.returncode, 0, p.stdout + p.stderr)
        self.assertIn(b'best of ', p.stdout)
        self.assertNotIn(b'interpreter', p.stdout.lower())

    def test_static_reference_safety(self):
        from semantic_tests.test_flow_analysis import analyze
        decl = 'struct S { const static let n=1; } '
        for src, code in [
            ('fn tmp()->Array:[i64] : ret {1}; let p=&tmp()[0];', 85),
            (decl + 'fn change(ref v:i64) : {v+=1;} change(S::n);', 91),
            (decl + 'S::n=2;', 91),
        ]:
            with self.subTest(src=src):
                self.assertIn((code, 0, 1), analyze(src)[0])
                p = self.cli(src, '-c', '-o', self.work / 'fail.cpp')
                self.assertIn(f'error[{code}]'.encode(), p.stdout + p.stderr)
                self.assertFalse((self.work / 'fail.cpp').exists())
        read = decl + 'fn read(ref v:i64)->i64 : ret v; echo read(S::n);'
        self.assertFalse([d for d in analyze(read)[0] if d[2] == 1])
