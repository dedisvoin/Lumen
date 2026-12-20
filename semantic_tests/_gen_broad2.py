from pathlib import Path
root = Path('semantic_tests/cases')

def w(rel, content):
    p = root / rel
    p.parent.mkdir(parents=True, exist_ok=True)
    p.write_text(content.lstrip('\n'), encoding='utf-8')

# 51 const/final ok
w('51_modifiers/const_ok.lm', '''
// @name: const read
// @run: -r
// @out_lines:
// | 5
const let x = 5;
echo x;
''')

w('51_modifiers/final_ok.lm', '''
// @name: final read
// @run: -r
// @out_lines:
// | 5
final let x = 5;
echo x;
''')

# 52 nested functions? probably not supported; skip
# 53 structs - multiple instances
w('53_structs_multi/instances.lm', '''
// @name: multiple struct instances
// @run: -r
// @out_lines:
// | 1
// | 2
struct P { let x: i64 = 0; }
let a = P{x:1};
let b = P{x:2};
echo a.x;
echo b.x;
''')

# 54 array element struct field assign
w('54_array_struct_field/assign.lm', '''
// @name: assign struct field in array element
// @run: -r
// @out_lines:
// | 9
struct P { let x: i64 = 0; }
let a: Array[P] = {P{x:1}, P{x:2}};
a[0].x = 9;
echo a[0].x;
''')

# 55 function returns struct
w('55_fn_struct/return.lm', '''
// @name: function returns struct
// @run: -r
// @out_lines:
// | 3
struct P { let x: i64 = 0; let y: i64 = 0; }
fn make(x: i64, y: i64) -> P : ret P{x:x, y:y};
let p = make(1,2);
echo p.x + p.y;
''')

# 56 pass struct to fn
w('56_fn_struct/pass.lm', '''
// @name: pass struct to function
// @run: -r
// @out_lines:
// | 3
struct P { let x: i64 = 0; let y: i64 = 0; }
fn sum(p: P) -> i64 : ret p.x + p.y;
echo sum(P{x:1,y:2});
''')

# 57 ref struct param field write
w('57_ref_struct_param/field_write.lm', '''
// @name: ref struct param field write
// @run: -r
// @out_lines:
// | 5
struct P { let x: i64 = 0; }
fn set(ref p: P) : { p.x = 5; }
let p = P{};
set(p);
echo p.x;
''')

# 58 nested namespace? 
w('58_namespace_nested/basic.lm', '''
// @name: nested namespace
// @run: -r
// @out_lines:
// | 3
namespace A {
    namespace B {
        fn v() -> i64 : ret 3;
    }
}
echo A::B::v();
''')

# 59 enum as fn arg/ret
w('59_enum_fn/basic.lm', '''
// @name: enum arg and return
// @run: -r
// @out_lines:
// | 1
enum C { A, B }
fn id(c: C) -> C : ret c;
echo id(C::B);
''')

# 60 boolean operators with vars
w('60_bool_vars/ops.lm', '''
// @name: bool vars ops
// @run: -r
// @out_lines:
// | true
// | false
let a = true;
let b = false;
echo a || b;
echo a && b;
''')

# 61 integer comparison vars
w('61_cmp_vars/basic.lm', '''
// @name: comparisons on vars
// @run: -r
// @out_lines:
// | true
// | false
// | true
let a = 5;
let b = 10;
echo a < b;
echo a == b;
echo b >= a;
''')

# 62 while sum
w('62_while_sum/basic.lm', '''
// @name: while sum
// @run: -r
// @out_lines:
// | 10
let i = 1;
let s = 0;
while (i <= 4) {
    s += i;
    i += 1;
}
echo s;
''')

# 63 for sum
w('63_for_sum/basic.lm', '''
// @name: for sum
// @run: -r
// @out_lines:
// | 6
let s = 0;
for (let i = 1; i <= 3; i += 1;) { s += i; }
echo s;
''')

# 64 array of bool
w('64_array_bool/basic.lm', '''
// @name: array of bool
// @run: -r
// @out_lines:
// | true
// | false
let a: Array[bool] = {true, false};
echo a[0];
echo a[1];
''')

# 65 string empty
w('65_string_empty/basic.lm', '''
// @name: empty string
// @run: -r
// @out_lines:
// | 0
let s = "";
echo sizeof(s);
''')

# 66 function returning bool
w('66_fn_bool/basic.lm', '''
// @name: function returning bool
// @run: -r
// @out_lines:
// | true
// | false
fn is_pos(x: i64) -> bool : ret x > 0;
echo is_pos(1);
echo is_pos(-1);
''')

# 67 struct bool field
w('67_struct_bool/field.lm', '''
// @name: struct bool field
// @run: -r
// @out_lines:
// | true
struct F { let ok: bool = false; }
let f = F{ok: true};
echo f.ok;
''')

# 68 if no else
w('68_if_no_else/basic.lm', '''
// @name: if without else
// @run: -r
// @out_lines:
// | 1
// | 2
let x = 1;
if (x == 1) { echo 1; }
echo 2;
''')

# 69 nested array assign
w('69_nested_array_assign/basic.lm', '''
// @name: nested array assign
// @run: -r
// @out_lines:
// | 9
let a: Array[Array[i64]] = {{1,2},{3,4}};
a[1][0] = 9;
echo a[1][0];
''')

# 70 many args
w('70_many_args/basic.lm', '''
// @name: many args
// @run: -r
// @out_lines:
// | 15
fn sum5(a:i64,b:i64,c:i64,d:i64,e:i64) -> i64 : ret a+b+c+d+e;
echo sum5(1,2,3,4,5);
''')

print('ok')
