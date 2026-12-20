from pathlib import Path
root = Path('semantic_tests/cases')

def w(rel, content):
    p = root / rel
    p.parent.mkdir(parents=True, exist_ok=True)
    p.write_text(content.lstrip('\n'), encoding='utf-8')

# 10 strings
w('10_strings/concat_and_len.lm', '''
// @name: string concat and sizeof
// @run: -r
// @out_lines:
// | ab
// | 2
let s = "a" + "b";
echo s;
echo sizeof(s);
''')

w('10_strings/index.lm', '''
// @name: string index
// @run: -r
// @out_lines:
// | h
let s = "hi";
echo s[0];
''')

w('10_strings/escape.lm', '''
// @name: string escapes
// @run: -r
// @out_lines:
// | a"b
// | line1
// | line2
echo "a\\"b";
echo "line1\\nline2";
''')

# 11 nullability / optionals
w('11_nullability/nullable_basic.lm', '''
// @name: nullable basic
// @run: -r
// @out_lines:
// | null
// | 5
let x: i64? = null;
echo x;
x = 5;
echo x;
''')

w('11_nullability/null_compare.lm', '''
// @name: null comparison
// @run: -r
// @out_lines:
// | yes
// | no
let x: i64? = null;
if (x == null) { echo "yes"; } else { echo "no"; }
x = 1;
if (x == null) { echo "yes"; } else { echo "no"; }
''')

# 12 refs
w('12_refs/ref_param.lm', '''
// @name: ref parameter mutates caller
// @run: -r
// @out_lines:
// | 10
fn inc(ref x: i64) : { x += 1; }
let a = 9;
inc(a);
echo a;
''')

w('12_refs/ref_return_writeback.lm', '''
// @name: ref return writeback
// @run: -r
// @out_lines:
// | 9
struct S { let a: Array[i64] = {1, 2}; }
fn get(ref self: S) -> ref Array[i64] : ret self.a;
let s = S{};
get(s)[0] = 9;
echo s.a[0];
''')

w('12_refs/ref_let_rvalue_error.lm', '''
// @name: ref let from rvalue is static error
// @run: -r
// @error: ref-variable 'r' must reference an l-value
fn val() -> i64 : ret 5;
ref let r = val();
''')

# 13 generics
w('13_generics/generic_fn.lm', '''
// @name: generic function
// @run: -r
// @out_lines:
// | 1
// | hello
fn id[T](x: T) -> T : ret x;
echo id[i64](1);
echo id[str]("hello");
''')

w('13_generics/generic_struct.lm', '''
// @name: generic struct
// @run: -r
// @out_lines:
// | 7
struct Box[T] { let v: T; }
let b = Box[i64]{v: 7};
echo b.v;
''')

# 14 type cast / sizeof / typeof
w('14_types/cast_numeric.lm', '''
// @name: numeric cast
// @run: -r
// @out_lines:
// | 3
// | 3.000000
let x: f64 = 3.9;
echo (x as i64);
let y: i64 = 3;
echo (y as f64);
''')

w('14_types/sizeof.lm', '''
// @name: sizeof
// @run: -r
// @out_lines:
// | 3
// | 2
let a: Array[i64] = {1,2,3};
echo sizeof(a);
echo sizeof("hi");
''')

w('14_types/typeof.lm', '''
// @name: typeof
// @run: -r
// @out_lines:
// | i64
// | str
let x = 1;
echo typeof(x);
echo typeof("hi");
''')

# 15 errors / safety
w('15_errors/div_zero.lm', '''
// @name: division by zero
// @run: -r
// @error: Division by zero
let x = 1 / 0;
''')

w('15_errors/index_oob.lm', '''
// @name: array index out of bounds
// @run: -r
// @error: out of bounds
let a: Array[i64] = {1,2,3};
echo a[3];
''')

w('15_errors/undefined_var.lm', '''
// @name: undefined variable
// @run: -r
// @error: Undefined variable
echo nope;
''')

print('ok')
