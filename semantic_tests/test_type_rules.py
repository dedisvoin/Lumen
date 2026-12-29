"""Shared declaration, assignment and conversion contracts in Lumen."""
import os
from pathlib import Path
import re
import subprocess
import tempfile
import unittest

from semantic_tests.test_flow_analysis import analyze, ROOT

COMPILER = Path(os.environ.get("LUMENC", ROOT / "lumenc.exe")).resolve()


class Rules(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.src = Path(tmp.name) / "rules.lm"
        self.exe = self.src.with_suffix(".exe")

    def cli(self, source, *flags):
        self.src.write_text(source, encoding="utf-8")
        p = subprocess.run([COMPILER, *flags, "-f", self.src], capture_output=True,
                           timeout=60, cwd=ROOT)
        return re.sub(rb"\x1b\[[0-9;]*m", b"", p.stdout + p.stderr).decode(errors="replace")

    def both(self, src, expected):
        self.assertFalse([d for d in analyze(src)[0] if d[2] == 1], src)
        self.src.write_text(src, encoding="utf-8")
        run = subprocess.run([COMPILER, "-r", "-f", self.src], capture_output=True,
                             cwd=ROOT, timeout=60)
        self.assertEqual(run.returncode, 0, (run.stdout + run.stderr)[:700])
        self.assertEqual(run.stdout.decode().splitlines(), expected)
        log = self.cli(src, "-build", "-o", self.exe)
        self.assertTrue(self.exe.exists(), log[:800])
        p = subprocess.run([self.exe], capture_output=True, timeout=10)
        self.assertEqual(p.returncode, 0, p.stderr)
        self.assertEqual(p.stdout.decode().splitlines(), expected)

    def test_strict_union_does_not_shrink(self):
        self.both('strict let x: i64 | str = 1; x = "s"; x = 2; echo typeis(x); echo typeof(x);',
                  ['i64 | str', 'i64'])

    def test_nullable(self):
        self.both('strict let x: ?i64 = null; x = 3; x = null; echo typeof(x);', ['Null'])

    def test_dynamic(self):
        self.both('let a: auto = 1; a = "s"; let b: any = 1; b = "s"; final let c = 1; c = "s";'
                  'echo typeis(a); echo typeof(a); echo typeis(b); echo typeof(b); echo typeof(c);',
                  ['i64', 'str', 'any', 'str', 'str'])

    def test_warning(self):
        for src, code in [('let x: i64 = 1; x = "s";', 225),
                          ('strict let x: any = 1;', 77)]:
            with self.subTest(src=src):
                self.assertIn((code, 0, 2), analyze(src)[0])
                self.assertIn(f'[{code}]', self.cli(src, '-r'))

    def test_reject(self):
        for src, code in [
            ('struct S { strict let x: i8; } let s = S{x: 128};', 76),
            ('struct S { strict let x: i8; } let s = S{x: 1 as i8}; s.x = 128;', 76),
            ('strict let a: Array:[i64] = {1}; a[0] = "bad";', 83),
            ('strict let n: i64 = "s";', 76),
            ('strict let n: auto;', 78),
            ('strict let n: auto = 1; n = "s";', 83),
            ('strict let n: i64 | str = 1; n = true;', 83),
            ('strict let n: ?i64 = null; n = "s";', 83),
            ('strict let n: i8 = 128;', 76),
            ('strict let n: i8 = -129;', 76),
            ('let a = 1; strict let n: i32 = a;', 76),
            ('let a = 1; strict let n: f64 = a;', 76),
            ('strict let n: i64 = 1.5;', 76),
            ('strict let n: i64 = true;', 76),
            ('strict let n: i64 = 1; ref let y = n; y = "s";', 83),
            ('let n = 1; const ref let y = n; y = 2;', 91),
            ('const let n = 1; let p = &n; *p = 2;', 91),
            ('final let x = 1; let x = 2;', 74),
            ('strict let x: auto = null; x = 1;', 83),
        ]:
            with self.subTest(src=src):
                self.assertIn(code, [c for c, _, severity in analyze(src)[0] if severity == 1])
                self.assertIn(f'[{code}]', self.cli(src, '-r'))
                self.assertIn(f'[{code}]', self.cli(src, '-c', '-o', self.src.with_suffix('.cpp')))

    def test_explicit_numeric_only(self):
        vec = 'struct[T] Vec2 { strict let x:T; strict let y:T; } '
        cases = [
            (vec + 'let v=Vec2:[i8]{x:10,y:20};', 76),
            ('strict let n:i8 = (-1);', 76),
            ('strict let n:i64 = 10 as i8;', 76),
            ('strict let n:f64 = 1 as i32;', 76),
            ('strict let n:f64 = 1.0 as f32;', 76),
            ('strict let n:i8 | f64 = 1;', 76),
            ('strict let n:?i16 = 1;', 76),
            ('strict let n:i8 = 1 as i8; n=2;', 83),
            ('strict let n:i8 = 1 as i8; let p=&n; *p=2;', 83),
            ('strict let n:i8 = 1 as i8; ref let r=n; r=2;', 83),
            ('strict let n:i8 = 1 as i8; n+=2;', 228),
            ('let a=Array:[i8]{1};', 187),
            ('let a=Tuple:[i8]{1};', 83),
            ('fn f(x:i8) : { echo x; } f(1);', 93),
            ('fn f() -> i64 : ret 1 as i8; echo f();', 98),
        ]
        cases += [('echo (1 as i8) ' + op + ' 2;', 228)
                  for op in ['+', '-', '*', '/', '%', '==', '!=', '<', '>', '<=', '>=',
                             '&', '|', '^', '<<', '>>']]
        cases += [('echo 1 == 1.0;', 228), ('echo 1.0 + (1.0 as f32);', 228)]
        for src, code in cases:
            with self.subTest(src=src):
                self.assertIn((code, 0, 1), analyze(src)[0])
                for flags in [('-r',), ('-c', '-o', self.src.with_suffix('.cpp'))]:
                    output = self.cli(src, *flags)
                    self.assertIn(f'[{code}]', output)
                    if code == 228:
                        self.assertIn(' as ', output)
        self.both(vec + 'let v=Vec2:[i8]{x:10 as i8,y:20 as i8}; '
                  'echo typeof(v.x); echo v.x + v.y; echo (v.x as i64) == 10; '
                  'strict let n:i8 | i64 = 1; echo typeof(n);', ['i8', '30', 'true', 'i64'])

    def test_numeric_type_matrix(self):
        types = 'i8 i16 i32 i64 f16 f32 f64'.split()
        pairs = [(a, b) for a in types for b in types]
        for pattern, code in [
                ('strict let v{i}:{b} = 1 as {a};', 76),
                ('echo (1 as {a}) + (1 as {b});', 228),
                ('echo (1 as {a}) == (1 as {b});', 228),
                ('echo ((1 as {a}) as {b}) == (1 as {b});', None)]:
            with self.subTest(pattern=pattern):
                source = '\n'.join(pattern.format(i=i, a=a, b=b) for i, (a, b) in enumerate(pairs))
                expected = [(code, i, 1) for i, (a, b) in enumerate(pairs) if code and a != b]
                self.assertCountEqual(analyze(source)[0], expected)

    def test_explicit_widening(self):
        self.both('strict let a: i8 = (-128) as i8; a = 127 as i8; strict let b: i16 = a as i16; '
                  'strict let c: i32 = b as i32; strict let d: i64 = c as i64; strict let e: f64 = c as f64; '
                  'let h = 2.5 as f16; strict let f: f32 = h as f32; strict let g: f64 = f as f64; '
                  'echo typeof(a); echo typeof(b); echo typeof(c); echo typeof(d); '
                  'echo typeof(e); echo typeof(f); echo typeof(g); echo d;',
                  ['i8', 'i16', 'i32', 'i64', 'f64', 'f32', 'f64', '127'])

    def test_numeric_identity(self):
        self.both('strict let a:i8=1 as i8; a++; echo typeof(a); echo a; '
                  'let b=2.0 as f32; --b; echo typeof(b); '
                  'let big = 1 << 54; echo big == (big + 1); echo big < (big + 1); '
                  'echo (big + 1) & 1; echo typeof(Tuple:[i8]{a}[0]);',
                  ['i8', '2', 'f32', 'false', 'true', '1', 'i8'])

    def test_numeric_runtime_guards(self):
        for src in [
            'fn f(x:any,y:any) -> auto : ret x+y; echo f(1,2.0);',
            'fn f(x:any,y:any) -> auto : ret x==y; echo f(1,2.0);',
            'struct[T] Box { strict let x:T; } fn f(x:any) : { let b=Box:[i8]{x:x}; echo b.x; } f(1);',
        ]:
            with self.subTest(src=src):
                self.assertIn('runtime error:', self.cli(src, '-r'))
                log = self.cli(src, '-build', '-o', self.exe)
                self.assertTrue(self.exe.exists(), log[:800])
                p = subprocess.run([self.exe], capture_output=True, timeout=10)
                self.exe.unlink()
                self.assertNotEqual(p.returncode, 0, p.stdout)
                self.assertIn(b'as', p.stderr)

    def test_params_and_returns(self):
        self.both('fn up(x: i32) -> i64 : { echo typeof(x); ret x as i64; } '
                  'let v = 12 as i16; let w = up(v as i32); echo typeof(w);', ['i32','i64'])

    def test_const_pointer(self):
        self.both('let x = 1; const let p = &x; *p = 2; echo x;', ['2'])

    def test_storage(self):
        self.both('strict let a: i8 = 0 as i8; ref let b = a; b = 12 as i8; let p = &a; *p = (-2) as i8; '
                  'let copy = a; copy = "ok"; echo typeof(a); echo a; echo copy;',
                  ['i8', '-2', 'ok'])

    def test_fields(self):
        self.both('struct S { strict let x: i8; } let s = S{x: 1 as i8}; s.x = 2 as i8; echo typeof(s.x); echo s.x;',
                  ['i8', '2'])

    def test_suffix(self):
        self.both('strict let x: i64? = null; x = 1; x = null; echo typeof(x);', ['Null'])

    def test_literal_argument(self):
        self.both('fn f(x: i8) -> i16 : { echo typeof(x); ret x as i16; } echo typeof(f(42 as i8));',
                  ['i8', 'i16'])

    def test_array_write(self):
        self.both('strict let a: Array:[i8] = {1 as i8}; a[0] = 12 as i8; echo typeof(a[0]);', ['i8'])

    def test_annotation_identity(self):
        self.both('let a: auto = null; a = 1; let b: any = i64; echo typeis(a); echo typeis(b);',
                  ['Null', 'any'])

    def test_dynamic_pointer(self):
        self.both('let a = 1; let p = &a; *p = "ok"; echo a;', ['ok'])

    def test_ref_writeback(self):
        src = 'fn change(ref n: any) : { n = "bad"; } strict let a: i64 = 1; change(a); echo a;'
        self.assertIn('Type mismatch', self.cli(src, '-r'))
        output = self.cli(src, '-build', '-o', self.exe)
        if self.exe.exists():
            p = subprocess.run([self.exe], capture_output=True, timeout=10)
            self.assertNotEqual(p.returncode, 0)
            self.assertIn(b'Type mismatch', p.stderr)
        else:
            self.assertIn('[83]', output)

    def test_new_auto(self):
        src = 'const let a: auto = new 10 ;'
        hints = []
        diagnostics, hover = analyze(src + '\necho a;', hints=hints)
        self.assertEqual(diagnostics, [])
        self.assertIn(' > *(i64)', [h['label'] for h in hints])
        self.assertIn('a: *(i64)', hover[1])
        self.both(src + ' echo typeis(a); echo typeof(a); echo *a;', ['*(i64)', '*(i64)', '10'])

    def test_dynamic_check(self):
        src = 'fn get() -> any : ret "bad"; strict let n: i64 = get(); echo n;'
        log = self.cli(src, '-build', '-o', self.exe)
        self.assertTrue(self.exe.exists(), log)
        p = subprocess.run([self.exe], capture_output=True, timeout=10)
        self.assertNotEqual(p.returncode, 0)
        self.assertIn(b'Type mismatch', p.stderr)
