"""Static call checking must not depend on execution or the presence of LSP hints."""
from itertools import permutations
import os
from pathlib import Path
import re
import subprocess
import tempfile
import unittest

from semantic_tests.test_flow_analysis import ROOT, analyze


class CallAnalysis(unittest.TestCase):
    def check(self, source, code=None, mode=None):
        errors = [c for c, _, severity in analyze(source)[0] if severity == 1]
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp) / 'call.lm'
            src.write_text(source, encoding='utf8')
            cmd = [os.environ.get('LUMENC', ROOT / 'lumenc.exe')]
            if mode:
                cmd.append(mode)
            run = subprocess.run([*cmd, '-f', src],
                                 cwd=ROOT, timeout=8, capture_output=True)
            data = re.sub(rb'\x1b\[[0-9;]*m', b'', run.stdout + run.stderr)
            codes = [int(c) for c in re.findall(rb'error\[(\d+)\] \(ExecutableError\)', data)]
            if code is None:
                self.assertEqual(errors, [], source)
                self.assertEqual(run.returncode, 0, data)
                self.assertEqual(codes, [], data)
            else:
                self.assertIn(code, errors, source)
                self.assertIn(code, codes, data)
            return data

    def test_arguments(self):
        for call, code in [('f("s")', 93), ('f(:n = "s")', 93), ('f()', 93),
                           ('f(1,2)', 93), ('f(:bad = 1)', 132), ('f(:n=1,:n=2)', 133)]:
            with self.subTest(call=call):
                self.check('fn f(n: i64) -> i64 : ret n; ' + call + ';', code)

    def test_three_incomparable_candidates(self):
        defs = ['fn pick(a:i64,b) -> i64 : ret 1; ',
                'fn pick(a,b:i64) -> i64 : ret 2; ',
                'fn pick(a:i64,b:i64 | str) -> i64 : ret 3; ']
        for order in permutations(defs):
            for mode in (None, '-r'):
                with self.subTest(order=order, mode=mode):
                    self.check(''.join(order) + 'echo pick(1,2);', 94, mode)
            winner = 'fn pick(a:i64,b:i64) -> i64 : ret 4; '
            src = winner + ''.join(order) + 'echo pick(1,2);'
            with self.subTest(winner=order):
                self.assertIn(b'-> 4', self.check(src, mode='-r'))

    def test_named_arguments_ranked_in_call_order(self):
        src = ('fn pick(a:i64,b) -> i64 : ret 1; '
               'fn pick(b,a:i64 | str) -> i64 : ret 2; '
               'echo pick(:b=2,:a=1);')
        self.assertIn(b'-> 1', self.check(src, mode='-r'))

    def test_generic_function_value(self):
        src = """fn test[A, B](a: A, b: B) -> A | B : {
    ret a + b;
}
strict let res: auto = test(10, 20);
outln res;
strict let func: auto = test;
strict let res2: auto = func(10, 20);"""
        hints = []
        errors, hover = analyze(src, hints=hints, hover_at={5: 12, 6: 25})
        self.assertFalse(errors)
        for line in (3, 6):
            self.assertEqual([h['label'] for h in hints if h['position']['line'] == line],
                             [' > i64', '[i64, i64]', 'a:', 'b:'])
        for line in (5, 6):
            self.assertIn('fn test[A, B](a: A, b: B) -> A | B', hover[line])

    def test_alias_chain_and_reassignment(self):
        src = """fn first(x: i64) -> i64 : ret x;
fn second(y: i64) -> i64 : ret y;
let a = first;
let b = a;
echo b(1);
b = second;
echo b(2);
echo a(3);"""
        hints = []
        errors, hover = analyze(src, hints=hints)
        self.assertFalse(errors)
        self.assertEqual([h['label'] for h in hints if h['kind'] == 2], ['x:', 'y:', 'x:'])
        for line, target in [(4, 'first'), (6, 'second'), (7, 'first')]:
            self.assertIn('fn ' + target + '(', hover[line])
        self.check(src + ' b("bad");', 93)

    def test_local_alias_with_conditional_reassignment(self):
        src = """fn first(x: i64) -> i64 : ret x;
fn second(y: i64) -> i64 : ret y;
fn wrapper(flag: bool) : {
    let a = first;
    echo a(1);
    if(flag) a = second;
    echo a(2);
}"""
        hints = []
        errors, hover = analyze(src, hints=hints)
        self.assertFalse(errors)
        self.assertEqual([(h['position']['line'], h['label']) for h in hints if h['kind'] == 2],
                         [(4, 'x:')])
        self.assertIn('fn first(', hover[4])
        self.assertNotIn('fn first(', hover[6])
        self.assertNotIn('fn second(', hover[6])

    def test_ref(self):
        self.check('fn f(ref n: i64) : {} f(1);', 190)
        self.check('fn f(ref n: i64) : {} let x = 1 as i16; f(x);', 93)

    def test_named_overload(self):
        defs = ('fn pick(n: i64, s: str = "ok") -> str : ret s; '
                'fn pick(n: str, s: i64 = 1) -> i64 : ret s; ')
        self.check(defs + 'strict let x: str = pick(:s="hi", :n=1);')
        self.check(defs + 'strict let x: i64 = pick(:n=1);', 76)

    def test_return(self):
        for src in [
            'fn f(x: i64) -> i64 : ret x; strict let s: str = f(1);',
            'fn sum(a: i64,b: i64) -> auto : { ret a+b; } strict let s: str = sum(1,2);',
            'strict let s: str = last(); fn last() -> auto : ret mid(); '
            'fn mid() -> auto : ret first(); fn first() -> auto : { 42 }',
            'fn id[T](x: T) -> T : ret x; strict let s: str = id(:x=1);',
            'fn f(b: bool) -> auto : { if (b) ret 1; ret "s"; } strict let x: i64 = f(true);',
        ]:
            with self.subTest(src=src):
                self.check(src, 76)

    def test_generics(self):
        self.check('fn id[T](x: T) -> T : ret x; id:[i64]("bad");', 93)
        self.check('fn id[T](x: T) -> T : ret x; strict let v: str = id("ok");')
        self.check('fn same[T](a: T,b: T) -> T : ret a; same(1,"s");', 93)
        first = 'fn first[T](xs: Array:[T]) -> T : ret xs[0]; '
        self.check(first + 'strict let x: i64 = first({1, 2});')
        self.check(first + 'strict let x: str = first({1, 2});', 76)

    def test_method(self):
        prefix = 'struct S { fn get(self, n: i64) -> auto : ret n; } let s = S{}; '
        self.check(prefix + 's.get(:n = "wrong");', 93)
        self.check(prefix + 'strict let x: str = s.get(:n = 1);', 76)

    def test_ambiguity(self):
        self.check('fn f(a: i64, b) : {} fn f(a, b: i64) : {} f(1,2);', 94)

    def test_inference(self):
        hints = []
        src = ('fn endValue() -> auto : ret startValue();\n'
               'fn startValue() -> auto : ret 10;\nlet n: auto = endValue();')
        self.assertFalse([d for d in analyze(src, hints=hints)[0] if d[2] == 1])
        self.assertEqual([h['label'] for h in hints], [' \u2261 i64', ' \u2261 i64', ' > i64'])

    def test_recursion_and_dynamic(self):
        self.check('fn a() -> auto : ret b(); fn b() -> auto : ret a();')
        self.check('fn f(n: i64) : {} fn g(x: any) : { f(x); }')
