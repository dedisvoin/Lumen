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
    def test_unresolved_names(self):
        for src in ['echo missing;', 'let x=missing+1;', 'missing=1;',
                    'fn f() : { echo missing; }', 'if(true) { let local=1; } echo local;',
                    'echo later; let later=1;', 'echo missing.value;', 'echo Nope::method();',
                    'fn f(n:i64) : {} f(missing);']:
            with self.subTest(src=src):
                self.check(src, 73)
        self.check('let x=10; echo x.missing;', 111)
        self.check('let x=10; x.missing();', 111)
        self.check('echo missing();', 92)
        self.check('namespace M { let x=1; } echo M::y;', 87)
        self.check('enum Color { Red } echo Color::Misspelled;', 122)
        self.check('let n=1; strict let x:n=2;', 75)
        self.check('let Small=i8; strict let x:Small=1;', 76)
        self.check('struct S { fn bad(ref self) : { echo missing; } }', 73)
        self.check('echo sizeof(missing);', 73)
        self.check('fn f(x:i64=missing) : {}', 73)
        self.check('struct S {} echo S::missing;', 112)
        self.check('let obj=namespace {let x=missing;};', 73)
        self.check('let T=i64; fn f(x:T) : {echo x;} f("s");', 93)
        self.check('let n=1; echo n::x;', 166)

    def test_unresolved_type_names(self):
        for src in ['strict let x:Misspelled=1;', 'let x:Array:[Missing];',
                    'fn f(x:Missing) : {}', 'fn f() -> Missing : ret 1;',
                    'struct S { let value:Missing; }', 'echo 1 as Missing;',
                    'let x=Missing{};', 'struct[T] S {let x:T;} let a=S:[Missing]{x:1};']:
            with self.subTest(src=src):
                self.check(src, 229)

    def test_name_error_recovery(self):
        raw, hints = [], []
        src = 'let x:auto = missing.value;\nstrict let y:i64=x;\necho alsoMissing;'
        diagnostics, _ = analyze(src, raw_diagnostics=raw, hints=hints)
        self.assertEqual([d for d in diagnostics if d[2] == 1], [(73, 0, 1), (73, 2, 1)])
        self.assertEqual(raw[0]['range']['start'], dict(line=0, character=13))
        self.assertIn('missing', raw[0]['message'])
        self.assertFalse(hints)
        obj = 'struct S{let a:i64;} let s=S{a:1}; '
        for src, code in [('fn f(x:i64) -> i64 : ret x; let y=f(missing());', 92),
                          (obj + 'let y=s.bad;', 109), (obj + 'let y=s.bad();', 112),
                          ('let a=Array:[i64]{1}; let y=a+missing;', 73)]:
            with self.subTest(src=src):
                diagnostics, hover = analyze(src + '\necho y;')
                self.assertEqual(diagnostics, [(code, 0, 1)])
                self.assertIn('let y: unresolved', hover[1])
        self.check('struct S {fn f(ref self) : {missing();}}', 92)

    def test_explicit_any_vs_unresolved(self):
        hints = []
        diagnostics, hover = analyze('fn id(x:any) -> any : ret x; let y:auto=id(1);\necho y;',
                                     hints=hints)
        self.assertFalse(diagnostics)
        self.assertIn('let y: any', hover[1])
        self.assertIn(' > any', [h['label'] for h in hints])
        hints = []
        diagnostics, hover = analyze('fn f() -> auto : ret f(); let v:auto=f();\necho v;', hints=hints)
        self.assertFalse(diagnostics)
        self.assertIn('let v: unknown', hover[1])
        self.assertFalse(hints)
        diagnostics, hover = analyze('let x=missing;\necho x;')
        self.assertEqual(diagnostics, [(73, 0, 1)])
        self.assertIn('let x: unresolved', hover[1])

    def test_lexical_names(self):
        for src in ['fn f(x:any) : { echo x.value; x.run(); }',
                    'fn f[T](x:T) -> T : ret x; echo f(1);',
                    'fn f() -> i64 : ret g(); fn g() -> i64 : ret 1;',
                    'let x=1; if(true) { let x="s"; echo x; } strict let n:i64=x;',
                    'namespace M { let x=1; } echo M::x;',
                    'enum Color { Red, Blue } echo Color::Red;',
                    'let N=i64; strict let x:N=1;',
                    'struct A { let b:B; } struct B {let n:i64;}']:
            with self.subTest(src=src):
                self.check(src)

    box = ('struct[T] Box { let value:T; fn get(ref self) -> T : ret self.value; '
           'fn set(ref self, x:T) : { self.value = x; } '
           'static fn make(x:T) -> Box:[T] : ret Box:[T]{value:x}; }\n')

    def test_generic_struct_calls(self):
        src = self.box + 'let b = Box:[i64]::make(1); '
        self.check(src + 'b.set(2); strict let n:i64 = b.get();')
        self.check(src + 'b.set("bad");', 93)
        self.check(self.box + 'let b = Box:[i64]::make("bad");', 93)
        self.check(src + 'strict let s:str = b.get();', 76)

    def test_generic_struct_member_hover(self):
        src = self.box + 'let b=Box:[i64]{value:1};\necho b.value;\necho b.get();\nb.set(2);'
        _, hover = analyze(src, hover_at={2: 7, 3: 7, 4: 2})
        self.assertIn('let value: i64', hover[2])
        self.assertIn('get(ref self) -> i64', hover[3])
        self.assertIn('set(ref self, x: i64)', hover[4])

    def test_generic_struct_alias_and_defaults(self):
        self.check(self.box + 'let B=Box:[i64]; let bad=B{value:"bad"};', 83)
        self.check(self.box + 'let b=Box:[f64]{value:4};', 83)
        self.check(self.box + 'let b=Box:[f64]{value:4 as f64};')
        self.check('struct[N:i64,T=str] S { let x:T; } let s=S:[2]{x:1};', 83)
        self.check(self.box + 'let b=Box:[i64]{oops:1};', 109)
        self.check(self.box + 'let b=Box:[str]{value:"a"}; echo b.oops;', 109)
        self.check(self.box + 'let b=Box:[str]{value:"a"}; b.oops();', 112)

    def test_generic_struct_mutability(self):
        src = self.box + 'const let b=Box:[i64]{value:1}; '
        self.check(src + 'b.value=2;', 91)
        self.check(src + 'b.set(2);', 91)
        self.check(src + 'strict let n:i64=b.get();')
        self.check(self.box + 'final let b=Box:[i64]{value:1}; b.set(2);')
        self.check('struct[T] S { fn take(ref self, ref x:T) : { echo x; } } '
                   'let a=S:[i64]{}; a.take(1);', 190)

    def test_generic_struct_composite_checks(self):
        for field in ['?T', 'T | str', 'Box:[T]']:
            with self.subTest(field=field):
                self.check(self.box + 'struct[T] S { let x:' + field + '; } '
                           'let a=S:[i64]{x:false};', 83)
        self.check('struct[T] S { let data:Array:[T]; } let a=S:[i64]{data:{1,2}}; '
                   'strict let s:str=a.data[0];', 76)

    def test_generic_struct_initializers(self):
        src = self.box + 'let b = Box:[i64]{value:"bad"};'
        data = self.check(src, 83)
        self.assertIn(b"expected 'i64'", data)
        raw = []
        analyze(src, raw_diagnostics=raw)
        self.assertEqual(next(d for d in raw if d['code'] == 83)['range']['start'],
                         dict(line=1, character=18))
        self.check('struct[T] S { strict let x:T; } let s=S:[str]{x:1};', 76)
        self.check('struct[T] S { let x:?T; let y:T | str; } let s=S:[i64]{x:null,y:"ok"};')

    def test_generic_struct_fields(self):
        src = (self.box + 'struct[T] Wrap { let inner:Box:[T]; let data:*T; let pair:Tuple:[T,str]; }\n'
               'let w = Wrap:[i64]{inner:Box:[i64]{value:1},data:new 2,pair:Tuple:[i64,str]{3,"a"}};\n')
        for expr in ['w.inner.value', '*w.data', 'w.pair[0]']:
            with self.subTest(expr=expr):
                self.check(src + 'strict let s:str = ' + expr + ';', 76)
        hints = []
        errors, hover = analyze(src + 'let n:auto = w.inner.get();\necho n;', hints=hints)
        self.assertFalse([e for e in errors if e[2] == 1])
        self.assertIn('let n: i64', hover[4])
        self.assertIn(' > i64', [h['label'] for h in hints])

    def test_signature_calls(self):
        prefix = 'fn apply(f: Func[](i64) -> i64) -> auto : ret '
        for expr in ['f()', 'f(1,2)', 'f("bad")']:
            with self.subTest(expr=expr):
                self.check(prefix + expr + ';', 93)
        self.check('fn dynamic(f: Func) : { f("bad", 2); }')
        self.check('fn greet(s:str) -> str : ret s; strict let f: Func[](i64) -> i64 = greet;', 76)
        self.check('fn greet(s:str) -> str : ret s; ' + prefix + 'f(1); apply(greet);', 93)
        hints = []
        source = 'fn inc(n:i64) -> i64 : ret n+1; ' + prefix + 'f(1); let v: auto = apply(inc);'
        self.assertFalse([d for d in analyze(source, hints=hints)[0] if d[2] == 1])
        self.assertIn(' > i64', [h['label'] for h in hints])
        self.assertIn(' ≡ i64', [h['label'] for h in hints])
        self.assertNotIn('n:', [h['label'] for h in hints])

    def test_signature_hover_and_return(self):
        src = ('fn apply(f: Func[](i64) -> i64, x:i64) -> auto : {\n'
               '    echo f(x);\n    ret f(x);\n}\n')
        diagnostics, hover = analyze(src)
        self.assertFalse(diagnostics)
        self.assertIn('let f: Func[](i64) -> i64', hover[1])
        inc = 'fn inc(n:i64) -> i64 : ret n+1; '
        self.check(src + inc + 'strict let text:str = apply(inc, 1);', 76)
        self.check(inc + 'strict let wrong:Func[](i64) -> str = inc;', 76)
        self.check('fn run(f:Func[i64] -> i64) : { f("bad"); }', 93)
        self.check('fn run(f:Func[]() -> i64) : { strict let n:i64 = f(); }')

    def test_indirect_signatures(self):
        for decl, target in [
                ('struct S { let op: Func[](i64) -> i64; } fn run(s:S)', 's.op'),
                ('fn run(fs:Array:[Func[](i64) -> i64])', 'fs[0]'),
                ('fn factory() -> Func[](i64) -> i64 : ret inc; fn run()', 'factory()')]:
            with self.subTest(target=target):
                src = 'fn inc(n:i64) -> i64 : ret n+1; ' + decl + ' : { '
                self.check(src + target + '("bad"); }', 93)
                self.check(src + 'strict let x:str = ' + target + '(1); }', 76)
                self.check(src + 'strict let x:i64 = ' + target + '(1); }')

    def check(self, source, code=None, mode=None):
        errors = [c for c, _, severity in analyze(source)[0] if severity == 1]
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp) / 'call.lm'
            src.write_text(source, encoding='utf8')
            cmd = [os.environ.get('LUMENC', ROOT / 'lumenc.exe')]
            if mode:
                cmd.append(mode)
            run = subprocess.run([*cmd, '-f', src],
                                 cwd=ROOT, timeout=60, capture_output=True)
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
                self.assertIn(b'4', self.check(src, mode='-r').splitlines())

    def test_named_arguments_ranked_in_call_order(self):
        src = ('fn pick(a:i64,b) -> i64 : ret 1; '
               'fn pick(b,a:i64 | str) -> i64 : ret 2; '
               'echo pick(:b=2,:a=1);')
        self.assertIn(b'1', self.check(src, mode='-r').splitlines())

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

    def test_specialized_returns(self):
        body = 'fn fixed[T](x:T) -> T : {\n    ret 1;\n}\n'
        self.check(body + 'fixed(1);')
        self.check(body + 'fixed:[str]("s");', 98)
        raw = []
        diagnostics, _ = analyze(body + 'fixed(1); fixed("a"); fixed("b");', raw_diagnostics=raw)
        self.assertEqual(diagnostics, [(98, 1, 1)])
        self.assertEqual(raw[0]['range']['start'], dict(line=1, character=4))
        self.assertIn("expected 'str'", raw[0]['message'])
        self.assertIn('fixed', raw[0]['message'])
        self.check(body + 'let alias=fixed; alias("s");', 98)
        self.check(body + 'fn dynamic(x:any) : { fixed(x); }')
        diagnostics, _ = analyze(body + 'fixed("s"); fixed(true); fixed(true);')
        self.assertEqual(diagnostics, [(98, 1, 1), (98, 1, 1)])

    def test_specialized_aliases_and_defaults(self):
        for src in [
                'fn f[T](x:T) -> T : ret 1; let y=f:[str]; y("s");',
                'fn f[T=i64]() -> T : ret "s"; f();',
                'struct[T] Box { static fn make() -> T : ret 1; } let B=Box:[str]; B::make();',
                'fn f[T](x:T) -> T : { 1 } f("s");']:
            with self.subTest(src=src):
                self.check(src, 98)
        self.check('fn f[T=i64](x:T) -> T : ret x; f("s");')
        self.check('fn f[T](x:T) -> T : { x } f("s");')
        self.check('fn f[T](x:T) -> Array:[T] : ret {x}; let y=f:[str]; y("s");')

    def test_specialized_body_checks(self):
        for src, code in [
                ('fn f[T](x:T) : { strict let y:T=1; } f("s");', 76),
                ('fn f[T](x:T) : { strict let y:i64=x; } f("s");', 76),
                ('fn f[T](x:T) -> T : ret x+1; f(1 as i8);', 228),
                ('fn g(n:i64) : {} fn f[T](x:T) : { g(x); } f("s");', 93),
                ('fn f[T](x:T) : { echo x.absent; } f(1);', 111),
                ('fn f[T](x:T) -> Array:[T] : ret {1,2}; f("s");', 98)]:
            with self.subTest(src=src):
                self.check(src, code)
        self.check('fn f[T](x:T) -> T : ret x+(1 as T); f(1 as i8);')
        self.check('fn f[T](x:T) : { strict let y:T=x; } f(1); f("s");')

    def test_specialized_methods(self):
        box = ('struct[T] Box { let value:T; '
               'fn read(ref self) -> i64 : ret self.value; '
               'fn pick[U](ref self,x:U) -> U : ret self.value; '
               'static fn make() -> T : ret 1; } ')
        self.check(box + 'let b=Box:[i64]{value:1}; b.read(); b.pick(2); Box:[i64]::make();')
        self.check(box + 'let b=Box:[str]{value:"s"}; b.read();', 98)
        self.check(box + 'let b=Box:[i64]{value:1}; b.pick("s");', 98)
        self.check(box + 'Box:[str]::make();', 98)
        self.check('struct S {fn f[T](self,x:T) -> T : ret 1;} let s=S{}; s.f("s");', 98)
        self.check('struct[T] S {let a:T; fn g[T](self,b:T) -> T : ret self.a;} '
                   'let s=S:[str]{a:"s"}; s.g(1);', 98)

    def test_specialized_nested_calls(self):
        body = ('fn inner[A](a:A) -> A : ret 1; '
                'fn outer[T](x:T) -> T : ret inner(x); ')
        self.check(body + 'outer(1);')
        self.check(body + 'outer("s");', 98)
        self.check('fn f[T](x:T) -> T : ret f(x); f(1);')
        self.check('fn f[T](x:T) -> T : ret g(x); fn g[U](x:U) -> U : ret f(x); f(1);')
        self.check('fn f[T](x:T) -> T : ret x; fn call[T](x:T) -> T : ret f(x); call("s");')
        self.check('let a="s"; fn f[T](x:T) -> T : ret a; '
                   'fn test() : { let a=1; f("s"); }')
        errors, _ = analyze('fn grow[T](x:T) -> T : ret grow(&x); grow(1);')
        self.assertEqual(errors, [(98, 0, 1)])
        chain = ''.join(f'fn step{i}[T](x:T) -> T : ret step{i+1}(x);\n' for i in range(32))
        self.check(chain + 'fn step32[T](x:T) -> T : ret 1; step0("s");', 98)

    def test_specialized_auto(self):
        body = 'fn twice[T](x:T) -> auto : ret x+x; '
        self.check(body + 'strict let y:str=twice(1);', 76)
        self.check(body + 'fn wrapper() -> auto : ret twice(1); strict let y:str=wrapper();', 76)
        hints = []
        diagnostics, _ = analyze(body + 'let a:auto=twice(1); let b:auto=twice(1 as i8);', hints=hints)
        self.assertFalse(diagnostics)
        self.assertEqual([h['label'] for h in hints if h['label'].startswith(' > ')],
                         [' > i64', ' > i8'])

    def test_specialized_integer_arguments(self):
        body = 'fn pair[N:i64]() -> Array:[i64,N] : ret {1,2}; '
        self.check(body + 'pair:[2]();')
        self.check(body + 'pair:[2](); pair:[3]();', 98)
        self.check(body + 'strict let a:Array:[i64,3]=pair:[2]();', 76)
        self.check('fn f[T,N:i64](x:T) -> T : ret N; f:[str,3]("s");', 98)
        self.check('struct[N:i64] S {fn g(self) -> str : ret N;} let s=S:[2]{}; s.g();', 98)
        self.check(body + 'fn outer[N:i64]() : { pair:[N](); } outer:[3]();', 98)
        self.check('fn size[N:i64](xs:Array:[i64,N]) -> i64 : ret N; size:[3]({1,2,3});')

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
