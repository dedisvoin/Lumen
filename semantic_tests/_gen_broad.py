from pathlib import Path
root = Path('semantic_tests/cases')

def w(rel, content):
    p = root / rel
    p.parent.mkdir(parents=True, exist_ok=True)
    p.write_text(content.lstrip('\n'), encoding='utf-8')

# 27 structs more
w('27_structs_more/constructor_style.lm', '''
// @name: struct literal and default fields
// @run: -r
// @out_lines:
// | 0
// | 5
struct P { let x: i64 = 0; let y: i64 = 5; }
let p = P{};
echo p.x;
echo p.y;
''')

w('27_structs_more/method_return_self_field.lm', '''
// @name: method reads fields
// @run: -r
// @out_lines:
// | 3
struct P { let x: i64 = 1; let y: i64 = 2; fn sum(self) -> i64 : ret self.x + self.y; }
let p = P{};
echo p.sum();
''')

# 28 arrays of structs
w('28_arrays_structs/array_struct.lm', '''
// @name: array of structs
// @run: -r
// @out_lines:
// | 2
struct P { let x: i64 = 0; }
let a: Array[P] = {P{x:1}, P{x:2}};
echo a[1].x;
''')

# 29 functions as values not supported? skip lambda; but Func type assign from fn? tested maybe.
w('29_function_values/assign_named_fn.lm', '''
// @name: assign named function to Func
// @run: -r
// @out_lines:
// | 3
fn add(a: i64, b: i64) -> i64 : ret a + b;
let f: Func[i64, i64, i64] = add;
echo f(1,2);
''')

# 30 if expression? not sure; use ternary-like? likely not. skip.

# 31 while with break condition
w('31_loops_more/while_break.lm', '''
// @name: while break
// @run: -r
// @out_lines:
// | 0
// | 1
let i = 0;
while (true) {
    echo i;
    if (i == 1) { break; }
    i += 1;
}
''')

# 32 recursion fibonacci
w('32_recursion/fib.lm', '''
// @name: fibonacci recursion
// @run: -r
// @out_lines:
// | 8
fn fib(n: i64) -> i64 : {
    if (n <= 1) { ret n; }
    ret fib(n - 1) + fib(n - 2);
}
echo fib(6);
''')

# 33 string compare
w('33_strings_more/compare.lm', '''
// @name: string compare
// @run: -r
// @out_lines:
// | true
// | false
echo "a" == "a";
echo "a" == "b";
''')

# 34 char
w('34_char/basic.lm', '''
// @name: char variable
// @run: -r
// @out_lines:
// | z
let c: char = 'z';
echo c;
''')

# 35 bool logic precedence
w('35_bool/precedence.lm', '''
// @name: boolean precedence
// @run: -r
// @out_lines:
// | true
// | false
echo true || false && false;
echo (true || false) && false;
''')

# 36 nested if
w('36_nested_if/basic.lm', '''
// @name: nested if
// @run: -r
// @out_lines:
// | ok
let x = 5;
if (x > 0) {
    if (x < 10) { echo "ok"; }
}
''')

# 37 multiple returns
w('37_return/multi_branch.lm', '''
// @name: multiple return branches
// @run: -r
// @out_lines:
// | neg
// | zero
// | pos
fn sign(x: i64) -> str : {
    if (x < 0) { ret "neg"; }
    if (x == 0) { ret "zero"; }
    ret "pos";
}
echo sign(-1);
echo sign(0);
echo sign(2);
''')

# 38 array of strings
w('38_array_strings/basic.lm', '''
// @name: array of strings
// @run: -r
// @out_lines:
// | a
// | b
let a: Array[str] = {"a", "b"};
echo a[0];
echo a[1];
''')

# 39 struct in struct assign
w('39_struct_assign/nested_field.lm', '''
// @name: nested struct field assign
// @run: -r
// @out_lines:
// | 9
struct I { let v: i64 = 0; }
struct O { let i: I = I{}; }
let o = O{};
o.i.v = 9;
echo o.i.v;
''')

# 40 global? keyword exists, but semantics tricky; skip.

# 41 comparison chained? not typical.
# 42 unary not on bool var
w('42_bool_var/not.lm', '''
// @name: not bool var
// @run: -r
// @out_lines:
// | false
let b = true;
echo !b;
''')

# 43 empty array? may need typed; try
w('43_array_empty/typed.lm', '''
// @name: typed empty array
// @run: -r
// @out_lines:
// | 0
let a: Array[i64] = {};
echo sizeof(a);
''')

# 44 enum in struct
w('44_enum_struct/field.lm', '''
// @name: enum as struct field
// @run: -r
// @out_lines:
// | 1
enum C { A, B, C }
struct S { let c: C = C::A; }
let s = S{c: C::B};
echo s.c;
''')

# 45 function call as arg
w('45_call_arg/basic.lm', '''
// @name: function call as argument
// @run: -r
// @out_lines:
// | 6
fn id(x: i64) -> i64 : ret x;
fn add(a: i64, b: i64) -> i64 : ret a + b;
echo add(id(1), id(5));
''')

# 46 while false
w('46_while_false/basic.lm', '''
// @name: while false
// @run: -r
// @out_lines:
// | ok
while (false) { echo "bad"; }
echo "ok";
''')

# 47 parens expr
w('47_parens/basic.lm', '''
// @name: parentheses
// @run: -r
// @out_lines:
// | 20
echo (2 + 3) * 4;
''')

# 48 negative numbers
w('48_negative/basic.lm', '''
// @name: negative numbers
// @run: -r
// @out_lines:
// | -1
// | -3
let x = -1;
echo x;
echo x - 2;
''')

# 49 struct equality? may not exist. skip.
# 50 array assign element in loop
w('50_array_loop/fill.lm', '''
// @name: array fill loop
// @run: -r
// @out_lines:
// | 0
// | 1
// | 2
let a: Array[i64] = {0,0,0};
for (let i = 0; i < 3; i += 1;) {
    a[i] = i;
}
for (let x; of a;) { echo x; }
''')

print('ok')
