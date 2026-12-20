from pathlib import Path
p=Path('semantic_tests/cases/46_while_false/basic.lm')
p.write_text('''// @name: while false
// @run: -r
// @out_lines:
// | ok
let cond = false;
while (cond) { echo "bad"; }
echo "ok";
''', encoding='utf-8')
print('ok')
