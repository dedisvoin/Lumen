from pathlib import Path

root = Path('semantic_tests/cases')

def w(rel, content):
    p = root / rel
    p.parent.mkdir(parents=True, exist_ok=True)
    text = content.lstrip('\n')
    p.write_text(text, encoding='utf-8')

# 04 control flow
w('04_control_flow/if_else.lm', '''
// @name: if else
// @run: -r
// @out_lines:
// | 1
// | 2
let x = 1;
if (x == 1) { echo 1; } else { echo 0; }
if (x == 2) { echo 0; } else { echo 2; }
''')

w('04_control_flow/if_elif_else.lm', '''
// @name: if elif else
// @run: -r
// @out_lines:
// | b
let x = 2;
if (x == 1) {
    echo "a";
} elif (x == 2) {
    echo "b";
} else {
    echo "c";
}
''')

w('04_control_flow/while.lm', '''
// @name: while loop
// @run: -r
// @out_lines:
// | 0
// | 1
// | 2
let i = 0;
while (i < 3) {
    echo i;
    i += 1;
}
''')

w('04_control_flow/for.lm', '''
// @name: for loop
// @run: -r
// @out_lines:
// | 0
// | 1
// | 2
for (let i = 0; i < 3; i += 1;) {
    echo i;
}
''')

w('04_control_flow/break_continue.lm', '''
// @name: break and continue
// @run: -r
// @out_lines:
// | 1
// | 2
// | 4
for (let i = 0; i < 6; i += 1;) {
    if (i == 0) { continue; }
    if (i == 3) { break; }
    echo i;
}
echo 4;
''')

w('04_control_flow/nested_loops.lm', '''
// @name: nested loops
// @run: -r
// @out_lines:
// | 0,0
// | 0,1
// | 1,0
// | 1,1
for (let i = 0; i < 2; i += 1;) {
    for (let j = 0; j < 2; j += 1;) {
        echo "{i},{j}";
    }
}
''')

# 05 functions
w('05_functions/basic.lm', '''
// @name: function basic
// @run: -r
// @out_lines:
// | 5
fn add(a: i64, b: i64) -> i64 : ret a + b;
echo add(2, 3);
''')

w('05_functions/block_body.lm', '''
// @name: function block body
// @run: -r
// @out_lines:
// | 6
fn mul(a: i64, b: i64) -> i64 : {
    ret a * b;
}
echo mul(2, 3);
''')

w('05_functions/recursion.lm', '''
// @name: recursion
// @run: -r
// @out_lines:
// | 120
fn fact(n: i64) -> i64 : {
    if (n <= 1) { ret 1; }
    ret n * fact(n - 1);
}
echo fact(5);
''')

w('05_functions/void_return.lm', '''
// @name: void/no explicit return
// @run: -r
// @out_lines:
// | hi
fn greet() : {
    echo "hi";
}
greet();
''')

w('05_functions/early_return.lm', '''
// @name: early return
// @run: -r
// @out_lines:
// | 1
// | 2
fn check(x: i64) -> i64 : {
    if (x < 0) { ret -1; }
    if (x == 0) { ret 0; }
    ret 1;
}
echo check(5);
echo check(0) + 2;
''')

w('05_functions/overload.lm', '''
// @name: function overload
// @run: -r
// @out_lines:
// | 3
// | 3.500000
fn add(a: i64, b: i64) -> i64 : ret a + b;
fn add(a: f64, b: f64) -> f64 : ret a + b;
echo add(1, 2);
echo add(1.5, 2.0);
''')

# 06 structs
w('06_structs/basic.lm', '''
// @name: struct basic
// @run: -r
// @out_lines:
// | 1
// | 2
struct P {
    let x: i64 = 0;
    let y: i64 = 0;
}
let p = P{x: 1, y: 2};
echo p.x;
echo p.y;
''')

w('06_structs/method.lm', '''
// @name: struct method
// @run: -r
// @out_lines:
// | 3
struct P {
    let x: i64 = 0;
    let y: i64 = 0;
    fn sum(self) -> i64 : ret self.x + self.y;
}
let p = P{x: 1, y: 2};
echo p.sum();
''')

w('06_structs/mut_method.lm', '''
// @name: mutating method with ref self
// @run: -r
// @out_lines:
// | 10
struct Box {
    let v: i64 = 0;
    fn set(ref self, x: i64) : { self.v = x; }
}
let b = Box{};
b.set(10);
echo b.v;
''')

w('06_structs/nested.lm', '''
// @name: nested struct field access
// @run: -r
// @out_lines:
// | 5
struct Inner { let v: i64 = 0; }
struct Outer { let i: Inner = Inner{}; }
let o = Outer{i: Inner{v: 5}};
echo o.i.v;
''')

# 07 enums
w('07_enums/basic.lm', '''
// @name: enum basic
// @run: -r
// @out_lines:
// | 0
// | 1
// | 2
enum Color { Red, Green, Blue }
echo Color::Red;
echo Color::Green;
echo Color::Blue;
''')

w('07_enums/compare.lm', '''
// @name: enum comparison
// @run: -r
// @out_lines:
// | true
// | false
enum Color { Red, Green, Blue }
let c = Color::Green;
echo c == Color::Green;
echo c == Color::Red;
''')

# 08 namespaces
w('08_namespaces/basic.lm', '''
// @name: namespace basic
// @run: -r
// @out_lines:
// | 5
// | 7
namespace M {
    fn add(a: i64, b: i64) -> i64 : ret a + b;
    let X: i64 = 7;
}
echo M::add(2, 3);
echo M::X;
''')

# 09 arrays
w('09_arrays/basic.lm', '''
// @name: array basic
// @run: -r
// @out_lines:
// | 10
// | 20
// | 3
let a: Array[i64] = {10, 20, 30};
echo a[0];
echo a[1];
echo sizeof(a);
''')

w('09_arrays/assign_index.lm', '''
// @name: array index assign
// @run: -r
// @out_lines:
// | 99
let a: Array[i64] = {1, 2, 3};
a[1] = 99;
echo a[1];
''')

w('09_arrays/for_each.lm', '''
// @name: for each array
// @run: -r
// @out_lines:
// | 1
// | 2
// | 3
let a: Array[i64] = {1, 2, 3};
for (let x; of a;) {
    echo x;
}
''')

print('ok')
