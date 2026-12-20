from pathlib import Path
base=Path('semantic_tests/cases')
p=base/'03_operators/logical.lm'
p.write_text('''// @name: logical operators
// @run: -r
// @out_lines:
// | true
// | false
// | true
// | false
echo true && true;
echo true && false;
echo false || true;
echo !true;
''', encoding='utf-8')
p=base/'04_control_flow/if_elif_else.lm'
p.write_text('''// @name: if else-if else
// @run: -r
// @out_lines:
// | b
let x = 2;
if (x == 1) {
    echo "a";
} else if (x == 2) {
    echo "b";
} else {
    echo "c";
}
''', encoding='utf-8')
print('ok')
