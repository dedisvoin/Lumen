from pathlib import Path
root = Path('semantic_tests/cases')

def w(rel, content):
    p = root / rel
    p.parent.mkdir(parents=True, exist_ok=True)
    p.write_text(content.lstrip('\n'), encoding='utf-8')

# 16 scopes
w('16_scopes/block_shadowing.lm', '''
// @name: block shadowing
// @run: -r
// @out_lines:
// | 2
// | 1
let x = 1;
{
    let x = 2;
    echo x;
}
echo x;
''')

w('16_scopes/function_scope.lm', '''
// @name: function local scope
// @run: -r
// @out_lines:
// | 5
// | 1
let x = 1;
fn f() -> i64 : {
    let x = 5;
    ret x;
}
echo f();
echo x;
''')

# 17 bool/null ops
w('17_bool_null/equality.lm', '''
// @name: bool and null equality
// @run: -r
// @out_lines:
// | true
// | true
// | true
echo true == true;
echo true != false;
echo null == null;
''')

w('17_bool_null/not.lm', '''
// @name: boolean not
// @run: -r
// @out_lines:
// | false
// | true
echo !true;
echo !false;
''')

# 18 methods/operators on structs
w('18_struct_ops/field_assign.lm', '''
// @name: struct field assignment
// @run: -r
// @out_lines:
// | 2
// | 9
struct P { let x: i64 = 0; }
let p = P{x: 2};
echo p.x;
p.x = 9;
echo p.x;
''')

# 19 arrays more
w('19_arrays_more/nested_index.lm', '''
// @name: nested array index
// @run: -r
// @out_lines:
// | 4
let a: Array[Array[i64]] = {{1,2},{3,4}};
echo a[1][1];
''')

w('19_arrays_more/sizeof_after_assign.lm', '''
// @name: sizeof array
// @run: -r
// @out_lines:
// | 3
let a: Array[i64] = {1,2,3};
echo sizeof(a);
''')

# 20 functions more
w('20_functions_more/default_args.lm', '''
// @name: default args
// @run: -r
// @out_lines:
// | 3
// | 6
fn add(a: i64, b: i64 = 2) -> i64 : ret a + b;
echo add(1);
echo add(1, 5);
''')

w('20_functions_more/forward_call.lm', '''
// @name: function call
// @run: -r
// @out_lines:
// | 42
fn mainv() -> i64 : ret answer();
fn answer() -> i64 : ret 42;
echo mainv();
''')

# 21 pointers
w('21_pointers/basic_deref_assign.lm', '''
// @name: pointer deref assign
// @run: -r
// @out_lines:
// | 7
let a: i64 = 5;
let p: *i64 = &a;
*p = 7;
echo a;
''')

# 22 refs struct field
w('22_refs_struct/ref_field_alias.lm', '''
// @name: ref struct field alias
// @run: -r
// @out_lines:
// | 9
// | 9
struct S { ref let x: i64; }
let a = 5;
let s = S{x: a};
s.x = 9;
echo a;
echo s.x;
''')

# 23 control flow errors/warns are noisy, but functional
w('23_flow/return_in_if.lm', '''
// @name: return in if
// @run: -r
// @out_lines:
// | ok
fn f(x: i64) -> str : {
    if (x > 0) { ret "ok"; }
    ret "bad";
}
echo f(1);
''')

# 24 numeric types
w('24_numeric/i64_ops.lm', '''
// @name: i64 ops
// @run: -r
// @out_lines:
// | 1
// | 0
echo 10 % 3;
echo 10 % 2;
''')

w('24_numeric/float_ops.lm', '''
// @name: float ops
// @run: -r
// @out_lines:
// | 1.500000
echo 3.0 / 2.0;
''')

# 25 assignment to field/index
w('25_assign/index_expr.lm', '''
// @name: index expression assign
// @run: -r
// @out_lines:
// | 8
let a: Array[i64] = {1,2,3};
let i = 1;
a[i] = 8;
echo a[1];
''')

# 26 function ref param to struct
w('26_struct_ref_param/mutate_struct.lm', '''
// @name: mutate struct via ref param
// @run: -r
// @out_lines:
// | 10
struct S { let x: i64 = 0; }
fn set(ref s: S, v: i64) : { s.x = v; }
let s = S{};
set(s, 10);
echo s.x;
''')

print('ok')
