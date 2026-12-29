"""Container contracts must agree in the editor, -r and a standalone native executable."""
import re
import subprocess
import unittest
from semantic_tests import test_type_rules as rules
from semantic_tests.test_flow_analysis import analyze


class Sequences(unittest.TestCase):
    setUp = rules.Rules.setUp
    cli = rules.Rules.cli
    both = rules.Rules.both

    def test_native_literals(self):
        src = ('let a={1,2,3}; let b={1.5,2.5}; let c={"ab","cd"}; '
               'let f=Array:[i64,2]{4,5}; echo a[1]; assert(b[0]==1.5); echo c[1]; echo f[0];')
        cpp = self.src.with_suffix('.cpp')
        log = self.cli(src, '-c', '-o', cpp)
        self.assertTrue(cpp.exists(), log)
        code = cpp.read_text(encoding='utf-8')
        for kind in ('std::int64_t', 'double', 'std::string'):
            self.assertIn(f'std::vector<{kind}>', code, kind)
        self.assertNotIn('rt::array_literal(std::vector<rt::Box>', code)
        self.assertNotIn('rt::typed_array(std::vector<rt::Box>', code)
        self.both(src, ['2', 'cd', '4'])

    def test_native_operations(self):
        self.both('let a={}; reserve a,128; append a,1; append a,2; '
                  'let copy=a; a[0]=7; a+=a; del a,1; echo copy; echo a; '
                  'let b=a+copy; b[1]=5; echo a[1]; echo b[1]; '
                  'let flags={false,true}; flags[0]=true; echo flags[0]; '
                  'let s={"one","two"}; append s,"three"; echo s[2]; '
                  'let bytes=Array:[i8]{}; append bytes,(-1 as i8); echo bytes[0]; '
                  'let d:Array:[any]={1,2}; d[1]="x"; append d,false; echo d; '
                  'let v: Array:[i64|str]={1}; append v,"x"; echo v[1];',
                  ['{1, 2}', '{7, 7, 2}', '7', '5', 'true', 'three', '-1', '{1, x, false}', 'x'])

    def test_native_delete(self):
        self.both('fn drop(ref a:Array:[i64]) : {del a,0;} let xs={1,2,3}; drop(xs); echo xs; '
                  'let a={1,2}; ref let r=a; del r,0; echo a;', ['{2, 3}', '{2}'])

    def test_native_widths_and_copy(self):
        self.both('let a=Array:[i16]{(-12) as i16}; let b=Array:[i32]{9 as i32}; '
                  'echo a[0]; echo b[0]; let c=Array:[f16]{2.5 as f16}; '
                  'let d=Array:[f32]{3.5 as f32}; assert(c[0]==(2.5 as f16)); '
                  'assert(d[0]==(3.5 as f32)); let text={\'я\',\'🙂\'}; '
                  'assert(text[1]==\'🙂\'); let x={1,2}; let y=x; '
                  'for(ref let e; of y;) {e+=2;} echo x; echo y;',
                  ['-12', '9', '{1, 2}', '{3, 4}'])

    def test_native_buffer_layout(self):
        cpp = self.src.with_suffix('.cpp')
        cpp.write_text(r'''
#include "compiler/runtime/lumen_rt.h"
#include <cassert>
int main() {
    rt::Ctx env;
    auto a = rt::array_literal({});
    rt::reserve_dispatch(env, a, rt::Box::i64(4096));
    rt::append_dispatch(env, a, rt::Box::i64(1));
    assert(a.items.packed && a.items.boxed.empty());
    assert(a.items.packed->width() == sizeof(std::int64_t));
    assert(a.items.packed->capacity() >= 4096);
    auto copy = rt::value_of(a);
    assert(copy.items.packed == a.items.packed);
    rt::setindex_dispatch(env, a, rt::Box::i64(0), rt::Box::i64(42));
    assert(copy.items.packed != a.items.packed);
    assert(rt::index(copy, rt::Box::i64(0)).i == 1);
    assert(rt::index(a, rt::Box::i64(0)).i == 42);
    auto alias = rt::refindex_cell(rt::refcell_ptr(a), rt::Box::i64(0));
    assert(rt::derefval(alias).i == 42);
    rt::setref_dispatch(env, alias, rt::Box::i64(5));
    assert(a.items.packed && a.items.boxed.empty() && a.items[0].i == 5);
    auto bytes = rt::array_literal({rt::Box::i8(2)});
    assert(bytes.items.packed && bytes.items.packed->width() == 1);
    assert(bytes.items.boxed.empty());
}
''', encoding='utf-8')
        result = subprocess.run(['clang', '-std=c++17', '-I.', str(cpp), '-o', str(self.exe)],
                                cwd=rules.ROOT, capture_output=True, timeout=60)
        self.assertEqual(result.returncode, 0, result.stderr[:800])
        subprocess.run([self.exe], check=True, timeout=10)

    def reject(self, src, code, runtime=True):
        with self.subTest(src=src):
            errors = [d[0] for d in analyze(src)[0] if d[2] == 1]
            self.assertIn(code, errors)
            for mode in (['-c', '-r'] if runtime else ['-c']):
                log = self.cli(src, mode, '-o', self.src.with_suffix('.cpp'))
                self.assertIn(f'error[{code}]', log, log[:360])

    def test_constructors(self):
        for src in ['let a=Array:[i64,3]{};', 'let a=Array:[any,2]{1};',
                    'let a=Tuple:[str,i64]{"x"};', 'let a=Tuple:[i64]{1,2};']:
            self.reject(src, 185)
        self.reject('let a=Array:[i8]{1};', 187)
        self.reject('let a=Array:[i64,-2]{};', 103)
        self.reject('let a:Array:[any,2]={1};', 83)
        self.both('let a=Array:[i64,0]{}; echo sizeof(a); let b=Tuple:[str,i64]{"x",1}; echo b[1];',
                  ['0', '1'])

    def test_extent(self):
        for prefix in ['let a:Array:[i64,2]={1,2};', 'let a=Array:[i64,2]{1,2};',
                       'let a:Array:[any,2]={1,2};']:
            for action in ['append a,3;', 'del a,0;', 'a+={3};']:
                self.reject(prefix+action, 83)
        self.reject('let t=!{1,2}; del t,0;', 123)
        self.reject('let t=!{1,2}; append t,3;', 177)
        self.reject('let a={1}; reserve a,-1;', 141)
        self.reject('let a={1}; reserve a,2.0;', 139)
        self.reject('let a={1}; append a,2; echo a[2];', 158)
        self.reject('let a={1,2}; del a,0; echo a[1];', 158)
        self.both('strict let a:auto={1}; append a,2; echo a[1]; a+={3}; del a,0; '
                  'reserve a,8; echo a[1]; echo sizeof(a);', ['2','3','2'])

    def test_elements(self):
        for src in ['let x={}; append x,1; append x,"s";', 'let x={1}; x+={"s"};',
                    'let x={1}; append x,2.0;', 'let x:Array:[i8]={}; append x,1;',
                    'let x={}; append x,1; del x,0; append x,true;']:
            self.reject(src, 83)
        self.both('let a={}; append a,42; echo a[0]; let b:Array:[any]={}; '
                  'append b,42; append b,"x"; echo b[1]; let c:Array:[i64|str]={}; '
                  'append c,"x"; append c,42; echo c[1];', ['42','x','42'])

    def test_indices(self):
        self.reject('let a={1}; echo a[-1];', 158)
        self.reject('let a={1}; echo a[true];', 157)
        self.reject('let a={{1,2},{3,4}}; echo a[1,2];', 158)
        self.reject('let a={{1,2},{3,4}}; a[1,0]="bad";', 83)
        self.reject('let a=!{"s",1}; a[1]="bad";', 83)
        self.reject('fn write(i:i64) : {let a=!{"s",1}; a[i]=1;}', 83, False)
        self.reject('const let a={{1}}; a[0][0]=2;', 91, False)
        self.reject('let a={1}; let p=&a[0]; *p="s";', 83)
        self.reject('let a={1}; ref let r=a[0]; r="s";', 83)
        self.both('let a={{1,2},{3,4}}; a[1,0]=7; strict let n:i64=a[1,0]; echo n; '
                  'let p=&a[1,0]; *p=9; echo a[1][0];', ['7','9'])

    def test_flow(self):
        for src in ['fn f(b:bool) : {let a={1}; if(b){append a,2;} echo a[1];}',
                    'fn f(b:bool) : {let a={}; while(b){append a,2;} echo a[0];}',
                    'let a={1}; ref let b=a; append b,2; echo a[1];']:
            self.assertFalse([d for d in analyze(src)[0] if d[2]==1], src)

    def test_all_in_one(self):
        src = (rules.ROOT / 'all_in_one.lm').read_text(encoding='utf-8')
        self.both(src, ['all_in_one OK'])

    def test_aliases(self):
        self.reject('const let a={1}; let p=&a[0]; *p=2;', 91)
        self.both('fn grow(ref x:Array:[i64]) : {append x,2;} let a={1}; grow(a); echo a[1]; '
                  'let b={1}; ref let x=b; x+={2}; echo b[1];', ['2','2'])

    def test_dynamic_contracts(self):
        for src in [
            'fn grow(ref x:Array:[i64],v:any) : {append x,v;} let a:Array:[i64]={}; grow(a,"s");',
            'fn grow(ref x:Array:[i64]) : {append x,2;} let a=Array:[i64,1]{1}; grow(a);',
            'fn put(ref a:Array:[i64],v:any) : {a[0]=v;} let x={1}; put(x,"oops");',
        ]:
            with self.subTest(src=src):
                self.assertIn('runtime error:', self.cli(src, '-r'))
                self.exe.unlink(missing_ok=True)
                log = self.cli(src, '-build', '-o', self.exe)
                self.assertTrue(self.exe.exists(), log[:800])
                p = subprocess.run([self.exe], capture_output=True, timeout=10)
                self.assertNotEqual(p.returncode, 0)
                self.assertTrue(p.stderr)

    def test_reflection_and_address(self):
        self.both('let a:Array:[any]={1,"x"}; echo typeof(a); del a,1; echo typeof(a); '
                  'append a,true; echo typeis(a); echo typeof(a);',
                  ['Array[i64 | str, 2]', 'Array[i64, 1]', 'Array[any]', 'Array[i64 | bool, 2]'])
        self.both('let a={{1,2}}; ref let r=a[0][1]; let p=&a[0,0]; reserve a,64; '
                  'r=7; *p=9; echo a[0,1]; echo a[0,0];', ['7','9'])

    def test_nested_flow(self):
        self.both('let a={{1},{2}}; append a[0],3; echo a[0,1]; '
                  'let b={1}; let p=&b; append *p,2; echo b[1];', ['3','2'])
        self.reject('let a={{1},{2,3}}; a[1,0]="bad";', 83)
        self.reject('let a={1}; let b=&a; append *b,2; echo a[2];', 158)

    def test_concatenation(self):
        self.reject('let t=!{1,2}; t+={3};', 83)
        self.reject('let a={1}; a+=!{"str"};', 83)
        self.reject('let a={}; a+={1}; append a,"str";', 83)
        self.both('let a={1}; a+=!{2,3}; echo a[2]; '
                  'let b=!{1,2}+{3}; echo b[2];', ['3','3'])

    def test_catalog_diagnostics(self):
        src = (rules.ROOT / 'all_in_one.lm').read_text(encoding='utf-8')
        cases = list(re.finditer(r'^// ERROR (\d+) +(.+)$', src, re.MULTILINE))
        self.assertTrue(cases)
        for case in cases:
            with self.subTest(example=case.group(2)):
                sample = src[:case.start()] + case.group(2)
                line = sample.count('\n')
                self.assertIn((int(case.group(1)), line, 1), analyze(sample)[0])

    def test_empty_type(self):
        self.both('let a={}; echo typeof(a); append a,1; del a,0; echo typeof(a);',
                  ['Array[any, 0]', 'Array[i64, 0]'])

    def test_contract_rebinding(self):
        self.reject('let a=Array:[i64,2]{1,2}; a={2,3}; append a,4;', 83)
        self.reject('let x={1}; ref let r=x; r+={"str"};', 83)
        self.both('let a=Array:[i64,2]{1,2}; let b:Array:[i64]=a; append b,3; '
                  'echo b[2]; echo sizeof(a);', ['3','2'])
