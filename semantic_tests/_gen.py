from pathlib import Path

root = Path('semantic_tests/cases')
root.mkdir(parents=True, exist_ok=True)

def w(rel, content):
    p = root / rel
    p.parent.mkdir(parents=True, exist_ok=True)
    text = content
    if text.startswith('\n'):
        text = text[1:]
    p.write_text(text, encoding='utf-8')

w('01_literals/int_basic.lm', '''
// @name: integer literal
// @run: -r
// @out_lines:
// | 42
// | -7
// | 0
echo 42;
echo -7;
echo 0;
''')

w('01_literals/float_basic.lm', '''
// @name: float literal
// @run: -r
// @out_lines:
// | 3.140000
// | -0.500000
echo 3.14;
echo -0.5;
''')

w('01_literals/bool_char_str.lm', '''
// @name: bool char str literals
// @run: -r
// @out_lines:
// | true
// | false
// | A
// | hello
echo true;
echo false;
echo 'A';
echo "hello";
''')

w('01_literals/null.lm', '''
// @name: null literal
// @run: -r
// @out_lines:
// | null
let x: i64? = null;
echo x;
''')

w('02_variables/let_infer.lm', '''
// @name: let type inference
// @run: -r
// @out_lines:
// | 10
// | hello
// | true
let x = 10;
let s = "hello";
let b = true;
echo x;
echo s;
echo b;
''')

w('02_variables/typed_let.lm', '''
// @name: typed let
// @run: -r
// @out_lines:
// | 5
// | 2.500000
// | c
let x: i64 = 5;
let y: f64 = 2.5;
let c: char = 'c';
echo x;
echo y;
echo c;
''')

w('02_variables/assign.lm', '''
// @name: assignment
// @run: -r
// @out_lines:
// | 1
// | 2
let x = 1;
echo x;
x = 2;
echo x;
''')

w('02_variables/compound_assign.lm', '''
// @name: compound assignment
// @run: -r
// @out_lines:
// | 3
// | 2
// | 6
// | 3
let x = 1;
x += 2;
echo x;
x -= 1;
echo x;
x *= 3;
echo x;
x /= 2;
echo x;
''')

w('02_variables/const_reassign_error.lm', '''
// @name: const cannot be reassigned
// @run: -r
// @error: CONST_REASSIGNED
const let x = 1;
x = 2;
''')

w('02_variables/final_reassign_error.lm', '''
// @name: final cannot be reassigned
// @run: -r
// @error: FINAL_REASSIGNED
final let x = 1;
x = 2;
''')

w('03_operators/arithmetic.lm', '''
// @name: arithmetic operators
// @run: -r
// @out_lines:
// | 7
// | 3
// | 10
// | 2
// | 1
echo 5 + 2;
echo 5 - 2;
echo 5 * 2;
echo 5 / 2;
echo 5 % 2;
''')

w('03_operators/comparison.lm', '''
// @name: comparison operators
// @run: -r
// @out_lines:
// | true
// | false
// | true
// | true
// | false
// | true
echo 1 < 2;
echo 2 < 1;
echo 2 <= 2;
echo 3 > 2;
echo 3 == 2;
echo 3 != 2;
''')

w('03_operators/logical.lm', '''
// @name: logical operators
// @run: -r
// @out_lines:
// | true
// | false
// | true
// | false
echo true and true;
echo true and false;
echo false or true;
echo !true;
''')

w('03_operators/string_concat.lm', '''
// @name: string concatenation
// @run: -r
// @out_lines:
// | hello world
let a = "hello";
let b = " world";
echo a + b;
''')

w('03_operators/unary_minus.lm', '''
// @name: unary minus
// @run: -r
// @out_lines:
// | -5
// | 5
let x = 5;
echo -x;
echo -(-x);
''')

print('ok')
