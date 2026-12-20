from pathlib import Path
root = Path('semantic_tests/cases')

def w(rel, content):
    p = root / rel
    p.parent.mkdir(parents=True, exist_ok=True)
    p.write_text(content.lstrip('\n'), encoding='utf-8')

# 71 p0 regressions
w('71_p0_regressions/ref_field_alias.lm', '''
// @name: P0-4 ref struct field alias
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

w('71_p0_regressions/ref_return_array_writeback.lm', '''
// @name: P0-5 ref return array writeback
// @run: -r
// @out_lines:
// | 9
struct S { let a: Array[i64] = {1,2}; }
fn get(ref self: S) -> ref Array[i64] : ret self.a;
let s = S{};
get(s)[0] = 9;
echo s.a[0];
''')

w('71_p0_regressions/ref_let_rvalue_error.lm', '''
// @name: P0-6 ref let rvalue error
// @run: -r
// @error: ref-variable 'r' must reference an l-value
fn val() -> i64 : ret 5;
ref let r = val();
''')

# 72 function no ret value
w('72_void_fn/basic.lm', '''
// @name: void function call
// @run: -r
// @out_lines:
// | 1
// | 2
fn p() : { echo 1; }
p();
echo 2;
''')

# 73 array element in expr
w('73_array_expr/sum.lm', '''
// @name: array elements in expression
// @run: -r
// @out_lines:
// | 6
let a: Array[i64] = {1,2,3};
echo a[0] + a[1] + a[2];
''')

# 74 nested struct method
w('74_struct_method_nested/basic.lm', '''
// @name: struct method returns computed
// @run: -r
// @out_lines:
// | 6
struct R { let w: i64 = 0; let h: i64 = 0; fn area(self) -> i64 : ret self.w * self.h; }
let r = R{w:2,h:3};
echo r.area();
''')

# 75 reassignment after block
w('75_scope_reassign/outer_visible.lm', '''
// @name: outer variable reassigned in block
// @run: -r
// @out_lines:
// | 2
let x = 1;
{
    x = 2;
}
echo x;
''')

# 76 string eq var
w('76_string_eq/var.lm', '''
// @name: string equality var
// @run: -r
// @out_lines:
// | true
let a = "hi";
let b = "hi";
echo a == b;
''')

# 77 multiple functions
w('77_multi_fn/basic.lm', '''
// @name: multiple functions
// @run: -r
// @out_lines:
// | 3
// | 2
fn a() -> i64 : ret 3;
fn b() -> i64 : ret 2;
echo a();
echo b();
''')

# 78 bool param
w('78_bool_param/basic.lm', '''
// @name: bool parameter
// @run: -r
// @out_lines:
// | T
// | F
fn p(b: bool) : { if (b) { echo "T"; } else { echo "F"; } }
p(true);
p(false);
''')

print('ok')
