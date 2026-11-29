# Известные проблемы Lumen

Срез на 2026-10-23. Каждый пункт воспроизведён в обоих режимах:

- `-r` — интерпретатор;
- native — `lumenc -f <file> -build -o <exe> -g <tmpdir>` + запуск exe.

Все пробники лежат в `%TEMP%\opencode\probes` и в репозиторий не входят.
Легенда: `[ ]` — открыто, `[x]` — исправлено.

---

## P0 — критично

### [x] P0-1. Замыкания не компилируются в native

Исправлено в `compiler/CodeGenerator.cpp` (`emitNestedFn`): захват строится через
`rt::scope_snapshot(env, {})`, снимок владеет копиями кадров цепочки (root `g_ctx`
заимствуется), а `ctx` инициализируется конструктором `Ctx(std::shared_ptr<Ctx>)`.
Проверено: `sum(10)(20)` → `30` в обоих движках; замыкания, переживающие выход из
объемлющей функции (`let add5 = makeAdder(5); echo add5(1);` → `6`), и вложенные
два уровня (`outer(100)(20)(3)` → `123`) работают в native. Регрессия: 72/0.

```lumen
fn sum(a: i64) -> Func[](i64) -> i64 : {
    fn inner(b: i64) -> i64 : { ret a + b; }
    ret inner;
}
echo sum(10)(20);
```

- `-r`: `30`
- native: `30` (до фикса — ошибка сборки `no viable overloaded '='`)

Исходная причина: `Ctx::parent` объявлен как `shared_ptr<Ctx>`, а кодогенератор
присваивал сырой указатель.
Файлы: `compiler/CodeGenerator.cpp` (генерация лямбд), `compiler/runtime/lumen_rt.h` (`Ctx`, `scope_snapshot`).

### [x] P0-1b. Замыкания ломаются (2+ уровней вложенности)

Проверено на текущем состоянии (2026-11-29): repro из issue возвращает `123` в `-r` и native; дополнительная проверка глубины 4 (`a(1)(2)(3)(4)`) возвращает `10` в `-r` и native. Исправление уже присутствует в дереве (capture snapshot/chain).


### [x] P0-2. native молча печатает `null` вместо диагностики

Перепроверено 2026-11-29 на текущем дереве: пример из issue даёт одинаковый
результат в `-r` и native (`StructType` / `1`, exit 0), тихого `Null/null` нет.

```lumen
struct INNER { static fn op() -> i64 : ret 1; }
fn make() -> auto : ret INNER;
let p = make();
echo typeof(p);
echo p::op();
```

- `-r`: `StructType` / `1`
- native: `StructType` / `1`, exit 0
### [x] P0-3. Выход за границы массива и деление на ноль

Исправлено: `TypeAnalyzer` ловит статически известные literal-кейсы без `-deep`; в `compiler/runtime/lumen_rt.h` добавлены runtime-guards для динамических случаев (`rt::index` bounds-check, `rt::bin` div/mod by zero) — печатается `runtime error: ...` в stderr и `exit(1)`.

Проверено: `a[10]`/`1/0` ловятся статически; динамические `f(10)` по массиву и `d(1,0)` в native завершаются с `rc=1` и сообщениями `array index 10 is out of range (size 3)` / `division by zero`.

### [x] P0-4. `ref` на поле структуры молча копирует

Исправлено: `ref`-поля struct поддержаны как живые алиасы (как `ref let`). `DeepAnalizer` хранит `ref_fields` в `RuntimeStruct` (узел-цель+контекст), читает/пишет через них; `CodeGenerator` эмитит ref-init в `Box::strct` через `refSourceAlias`; `lumen_rt.h` `field/putf/putf_dispatch` разыменовывают/пишут в `T_REF/T_REFI`. Проверено: интерпретатор `9/9`, натив `9/9`; rvalue-init даёт ошибку адресуемости.

### [x] P0-5. Нет write-back через `-> ref Array`

Исправлено: в `DeepAnalizer` index-assign (`a[i]=v`) распознаёт базу-`NodeFunctionCall` с `-> ref` и делегирует в `writePathValue`, который делает write-back через ref-return. В `lumen_rt.h` `setindex_dispatch` разыменовывает `T_REF/T_REFI` цель через `derefcell`, чтобы нативная запись шла в живой массив. Проверено: `get(s)[0]=9` даёт `9` в `-r` и native; множественные индексы через ref-return тоже пишутся.


### [x] P0-6. `ref let` от rvalue (возврат по значению)

Исправлено: `DeepAnalizer::isAddressablePath/isAssignablePath` теперь считают `NodeFunctionCall` адресуемым только если вызов резолвится в `NodeFunctionDeclaration` с `returns_ref=true` (value-return/rvalue call отклоняется). `CodeGenerator` также проверяет адресуемость ref-bind источника и при rvalue выдаёт статическую диагностику `REF_BAD_TARGET` (без генерации exe). Проверено: `ref let r = val()` даёт `error[186]` (REF_BAD_TARGET) на binding и в `-r`, и в `-c`.


---

## P1 — заметно

### [x] P1-7. out / outln не интерпретируются (не баг / by design)

out/outln работают только после компиляции (native/C++), в интерпретаторе -r не поддерживаются. Это ожидаемое поведение, не баг.


### [x] P1-8. Static method reassignment was no-op

Fixed. `DeepAnalizer` exposes struct static methods as writable callable slots in `decl_context` (`resolveScopeMember`/`resolveTypeMember`), allows `X::op = fn` assignment without signature check on callable slots, and call dispatch uses reassigned callable slot. `CodeGenerator` emits struct-static calls through `rt::static_call` (so assigned overrides win) and emits function values as `rt::Box::fn_ovbox(...)` for overload sets. `lumen_rt.h`: added `Ctx::set`, `Box::T_FN_OV`/`fn_ovbox`, `dunder_select_noself`, overload dispatch in `call/static_call`, and `tyname` for `T_FN_OV`. Verified both issue repros return `30` in `-r` and native build. Added `semantic_tests/cases/79_p1_8_static_assign` (incompatible/compatible/overload dispatch); targeted semantic run 6/6 PASS.

### [x] P1-9. Вызов `Func`-поля как метода

Исправлено. `DeepAnalizer::executeFunctionCall` для `NodeMemberAccess` теперь,
если метода с таким именем нет, ищет одноимённое поле структуры; если поле
callable — вызывает сохранённую функцию как обычное значение (без подстановки
self и write-back) и не регистрирует `resolved_calls`, чтобы кодогенератор не
запекал вызов как метод. `CodeGenerator::buildCall` при отсутствии `FnSig`
метода эмитирует `rt::call(rt::field(...), ...)`, то есть тот же путь, что и
для `let g = s.op; g(...)`. Repro из issue возвращает `30` в `-r` и native.
Добавлены `semantic_tests/cases/80_p1_9_func_field_call` (basic / from_variable /
two_fields; red до правки 0/6, после — 6/6). Регрессии `71_p0_regressions`,
`79_p1_8_static_assign`, `06_structs`, `29_function_values` зелёные; полный
semantic suite: 251/251 PASS.

```lumen
struct S { let op: Func[](i64, i64) -> i64; }
fn sum(a: i64, b: i64) -> i64 : ret a + b;
let s = S{op: sum};
echo s.op(10, 20);
```

- `-r`: `error[112] Struct 'S' has no method 'op'`
- native: `null`

Обходной путь работает в обоих движках:

```lumen
let g = s.op;
echo g(10, 20); // 30
```

### [x] P1-10. Namespace-литерал как вызываемый объект

Исправлено. Repro из issue теперь даёт `Namespace` / `30` в `-r` и native.
Причина в native: `p::op(...)` эмитировалось как `static_call(Box::typ("p"), ...)`
и работало только для прямого `let p = namespace {...}`, где кодоген заранее
делал `g_ctx.define("p::op", ...)`; для значения, возвращённого из функции,
такого define нет. Добавлен `rt::scope_call`, который сначала ищет callable
через `scope_field()` в самом значении и только потом падает на старую схему
`static_call`. Кроме того, `nslit` теперь использует имя типа `Namespace`
(вместо `namespace`), поэтому `typeof` совпадает с интерпретатором.
Тесты: `semantic_tests/cases/81_p1_10_namespace_callable` (issue_repro,
direct_literal; red до правки 1/4, после — 4/4). Регрессии `08_namespaces`,
`58_namespace_nested`, `79_p1_8_static_assign`, `80_p1_9_func_field_call`
зелёные; полный semantic suite: 255/255 PASS. Оставшиеся расхождения `typeof`
для функций/типов — в P2-14.

```lumen
fn MyStruct(f: Func[](i64, i64) -> i64) -> Namespace : {
    ret namespace { let op = f; };
}
fn sum(a: i64, b: i64) -> i64 : ret a + b;
let p = MyStruct(sum);
eval echo typeof(p);
echo p::op(10, 20);
```

- `-r`: `Namespace` / `30`
- native: `namespace` / `null`

### [x] P1-11. `del` по полю-массиву

Рабочий синтаксис (в issue изначально был указан неверно — `del s.a[1];`):

```lumen
struct S { let a: Array[i64] = {1, 2, 3}; }
let s = S{};
del s.a, 1;
echo s.a;
```

- `-r`: `{1, 3}` — работает
- native до правки: `{1, 2, 3}` — молча без эффекта

Исправлено в `compiler/CodeGenerator.cpp`: для `NodeDelete` с составным
хозяином (`s.a`, `s.inner.a`) результат `rt::del(...)` теперь пишется обратно
через `appendLvalueRef()` — тот же живой path полей, что используется в
`append`/`reserve`. Ветка для локальной переменной не изменилась.
Тесты: `semantic_tests/cases/82_p1_11_del_array_field` (field_array,
nested_field, local_array; red до правки 2/6, после — 6/6). Регрессии
`09_arrays`, `19_arrays_more`, `54_array_struct_field`, `71_p0_regressions`
зелёные; полный semantic suite: 261/261 PASS.

### [ ] P1-12. `std/Dict.lm` и `std/String.lm` сломаны

```lumen
#include "std/Dict.lm"
let d = Dict[str, i64]{};
d["a"] = 1;
echo d["a"];
```

- `-r`: `error[112] Struct 'Pair' has no method 'create'` (`std/Dict.lm:11`) →
  `error[76]` → `call error in '__set_index__'` →
  `Assertion failed: 'Dict not containe this key.'`
- native: `assertion failed (Dict not containe this key.)`, crash `exit=-1073740791`

Причины: `Dict` вызывает `Pair::create`/`.first`/`.second`, которых в текущем
`Pair` нет; плюс опечатка `get_index`.

```lumen
#include "std/String.lm"
let s = String("abc");
echo sizeof(s);
echo s as str;
```

- `-r`: `error[109] Struct 'String' has no field '_size'` (`std/String.lm:36`) →
  `call error in '__sizeof__'`, затем `abc`
- native: `null` / `abc`

Нужно `self._str._size` вместо `self._size`.

---

## P2 — хвосты

### [x] P2-13. 13 заглушек `TBD` в кодогенераторе

Исправлено в части воспроизводимых no-op (2026-11-29). Причина: `-build`
запускает `TypeAnalyzer`, а перечисленные диагностики были только в
`ASTDeepAnalyzer` (`-r`). Поэтому `hard_errors == 0`, кодоген доходил до
`/* TBD ... */` и молча ничего не делал. Теперь `TypeAnalyzer` ставит те же
коды: `179`/`138` для append/reserve по rvalue, `163` для записи в результат
обычного (не `-> ref`) вызова, `73` для неизвестного корня `::`. Список
легальных корней `::` пополнен enum/namespace; `-> ref` учитывается через
`FnSummary::returns_ref`, поэтому `get(s)[0] = 9` не ломается.
Тесты: `semantic_tests/cases/83_p2_13_tbd_noop` (4 кейса × 2 движка; red 4/8,
после 8/8). Полный semantic suite: 269/269 PASS.
Оставшиеся `TBD` в CodeGenerator — резервные ветки, для которых нет
воспроизведения на валидной программе; при появлении такого кейса — отдельный
баг.

`compiler/CodeGenerator.cpp`:

| Строка | Что не поддержано |
| --- | --- |
| 617 | call |
| 854 | cast target |
| 938 | scope-res expr |
| 1117 | expr fallback |
| 1248 | for-step |
| 1460 | scope-res lhs |
| 1470 | lhs |
| 1591 | call statement |
| 1629 | append lhs |
| 1637 | reserve lhs |
| 1652, 1662 | del host (erase / write-back) |
| 1710 | statement |

Воспроизводимые no-op:

```lumen
append {1, 2}, 3;      // -r: error[179]   native: 0, без эффекта
reserve {1, 2}, 5;     // -r: error[138]   native: 0
fn f() -> i64 : ret 1;
f() = 5;               // -r: error[163]   native: exit 0
Nope::x = 5;           // -r: error[73]    native: exit 0
// del s.a, 1; — больше не no-op, исправлено в P1-11
```

`cast`, `for-step`, `scope-res expr` достижимы реже — при появлении repro
открывать отдельный баг (в текущем suite они не дают молчаливых no-op).

### [x] P2-14. `typeof` в native

Исправлено 2026-11-29.

- `typeof(sum)` теперь даёт `(Function[](i64, i64) -> i64)` в обоих движках.
  В `rt::Box` добавлено поле `ftype`; кодоген передаёт в `Box::fn` /
  `fn_ovbox` / `clos` сигнатуру по объявлению функции, а `typeof_dispatch`
  берёт её вместо `fn`.
- `typeof` на Type-значениях больше не подменяется константой `"Type"`:
  кодоген уходит в `typeof_dispatch`, который возвращает хранимый тип
  (`i64`, `Null`, ...). `typeof(StructType)` остаётся `Type`, имя структуры
  (`S`) — `StructType`.
- `Namespace` был исправлен ранее в P1-10.

Тесты: `semantic_tests/cases/84_p2_14_typeof` (function, type_values,
struct_type; 6/6 PASS). Регрессии `14_types`, `29_function_values`,
`81_p1_10_namespace_callable` зелёные; полный semantic suite: 275/275 PASS.

---

### [x] P2-14 (historical). `typeof` в native

```lumen
fn sum(a: i64, b: i64) -> i64 : ret a + b;
eval echo typeof(sum);
let ns = namespace {};
eval echo typeof(ns);
```

- `-r`: `(Function[](i64, i64) -> i64)` / `Namespace`
- native: `fn` / `Namespace` (случай `Namespace` исправлен в P1-10)

Осталось: вывод сигнатуры функции вместо `fn`, а также `Type` vs `Null`
(см. P0-2). Для имени структуры (`S`) совпадает.

### [x] P2-15. `keywords/Func.md` устарел

Исправлено 2026-11-29 вместе с семантикой голого `Func`. Раньше `let f: Func = add;`
давало `error[38] Expected '[', but found '='`. Теперь `Func` — встроенный wildcard-
тип «любой вызываемый объект»: конкретная функция/замыкание/поле `Func` или объект
структуры с `__call__`; подробная форма `Func[](i64, i64) -> i64` осталась без изменений.

`strict let f: Func = 10;` отклоняется в обоих движках (`error[76]`:
`expected 'Func', found 'i64'`). Документация обновлена в `keywords/Func.md`.

Тесты: `semantic_tests/cases/90_func_any_callable/` — `bare_func`,
`mixed_signatures`, `callable_struct`, `non_callable_strict` (все зелёные в `-r`
и `-build`).

### [x] P2-16. `Type::operator==` без гарда (внутренний риск)

Исправлено 2026-11-29. `operator==` теперь строгое структурное равенство:
`any`/`auto` равны только самим себе (`any == i64` → `false`). Wildcard-
совместимость осталась в `operator>>` (`i64 >> any` → `true`, `any >> i64` →
`false`) и в `operator|` (`any | i64` → `any`).

Побочный эффект (важно для семантики): старый wildcard в
`DeepAnalizer::staticTypeOfExpr` делал `wait_type == Ty::Null` истинным для
`any`, из-за чего `typeis(v: any)` возвращал `i64` — тип ЗНАЧЕНИЯ. После
строгого `==` условие стало ложным и `typeis` корректно возвращает тип САМОЙ
переменной — `any`. `typeof(v)` по-прежнему даёт `i64`.

В native (`TypeAnalyzer`) `typeis` вообще не отличался от `typeof`: при
`infer(v) == any` static-тип не сворачивался и кодоген уходил в runtime-dispatch.
Теперь `NodeTypeOf::is_static` учитывается: `typeis` сворачивается в объявленный
тип даже для `any`/`auto` и массивов с неизвестной длиной.

Тесты: `semantic_tests/cases/85_p2_16_type_equality` — 4 `.lm`-кейса
(`any_basics`, `any_overload`, `type_compare`, `any_array`) и C++-юнит
`type_equality.cpp` с прямыми проверками `==`/`>>`/`|`. Юнит красный до правки
(3 assertion failure), зелёный после. Runner `semantic_tests/run_semantic_tests.py`
теперь discovers и `.cpp`-кейсы (компилирует и запускает их один раз); temporary
`.__sem_*` файлы игнорируются. Полный semantic suite: 284/284 PASS.

---

### [x] P2-16 (historical). `Type::operator==` без гарда (внутренний риск)

`compiler/core/TypeSystem.cpp:214-215`:

```cpp
inline bool operator==(const Type& _T) const {
    if (isAny() || _T.isAny()) return true;
```

`any` считается равным любому типу. Внешнего repro сейчас нет
(`typeis(v: any) == str` → `false` в обоих движках), но гард
`!is_any && !is_auto` нужен, иначе новые проверки через `==` будут ложно-положительными.

### [x] P2-17. `Numeric`-индексация в native без `std/Typing.lm`

```lumen
struct W {
    let b: Tuple[i64, i64] = {1, 2};
    fn __get_index__(ref self, index: Numeric) -> i64 : {
        ret self.b[index];
    }
}
let w = W{};
echo w[1];
```

- `-r`: `2`
- native: `null`

Исправлено 2026-11-29: `rt::tag_accepts()` знает встроенные union-псевдонимы
`Numeric` / `Integer` / `Float` и без `std/Typing.lm` (зеркало `TypeSystem.cpp`).
Кейс `semantic_tests/cases/87_semantic_divergences/d02_numeric_index.lm` зелёный
в обоих движках.

### [x] Известные расхождения семантики `-r` / `-build` (2026-11-29)

Все 11 расходжений из `semantic_tests/cases/87_semantic_divergences/` (D01–D11)
исправлены. Тесты остаются как регрессионные и зелёны в обоих движках.

| Кейс |Что было|Что стало / правка|
|---|---|---|
| D01 | `-r` `Array[i64 \| str, 2]`, native `Array[i64, 2]` | `tyname()` собирает юнион всех элементов массива; `typeof` больше не сворачивается статикой |
| D02 | `-r` `2`, native `null` | `tag_accepts()` знает `Numeric`/`Integer`/`Float` без `std/Typing.lm` (P2-17) |
| D03 | `-r` `i64`, native `i64 \| f64` | `typeof` (не `typeis`) ушёл в runtime-dispatch |
| D04 | `typeis(v)` после присваивания: `-r` `i64 \| f64`, native `f64` | `StaticValue::declared_type` не меняется при `assignTo` |
| D05 | `typeis(v: any)` после присваивания: `-r` `any`, native `str` | то же |
| D06 | `typeis(function variable)`: native `any` | у функций есть callable-тип в `FnSummary` |
| D07 | `typeof(s)`/`typeis(S)`: native `StructType`/`any` | `typeof` runtime; имена структур объявляются как `StructType` |
| D08 | enum: native `i64`/`any`/`Null`/`any` | enum-имена/варианты типизированы, `typeof(E)` эмитит тип-значение |
| D09 | `typeis(namespace)`: native `any` | namespace-корни объявляются как `Namespace` |
| D10 | `a += 3`: native ошибки нет | `TypeAnalyzer` даёт `error[72]`, как интерпретатор |
| D11 | `a += "x"`: native ошибки нет | то же |

Формат имени типа (по просьбе пользователя): `Array[T, N]` / `Array[T]` вместо
`{T, N}` / `{T, ...}`, `Tuple[...]` вместо `[...]`. Правка в
`Type::toString()`, `rt::tyname()` и `CodeGenerator::declaredTypeName()`.
`CodeGenerator::typeText()` теперь тоже берёт имена от `declaredTypeName()` —
вложенные юнионы больше не превращаются в `?type`/`any`; `lumen-lsp.cpp`
научился печатать `Tuple[...]`. `split_union_top`/`canonical_type_name`
в runtime не рвут `|` внутри `Array[...]` и сравнивают вложенные юнионы как
множества. Тесты `semantic_tests/cases/86_type_format/`
(`array_tuple.lm`, `nested_union.lm`, `union_names.lm`) зелёны в обоих движках.

Прогон набора D01–D11: 22 проверки, 22 PASS.
Полный suite: **312 проверок, 312 PASS, 0 FAIL**.

### [x] `mod(refParam, m)` для всех модификаторов (2026-11-29)

```lumen
fn is_const(ref val: auto) -> bool : ret mod(val, const);
const let a = 10;
let b = 20;
echo is_const(a); // true
echo is_const(b); // false
```

Было: `-r` давал `error[190]` (const-переменная считалась не-lvalue для
ref-аргумента), `error[82]` для `final`, native давал `false` для `const`/`final`.
Стало — работает со всеми модификаторами: `const`, `final`, `strict`, `static`,
`ref`, `private`, `public` (`public` = отсутствие `private`):

- интерпретатор: ref-аргумент проверяется через `isAddressablePath()`;
  модификаторы объявления аргумента (переменной **или поля структуры**)
  переносятся в ref-параметр, `mod()` динамический для всех модификаторов;
  write-back в const/final-ячейку пропускается;
- native: `NodeMod::dynamic` теперь не только для `ref`; `CodeGenerator`
  запоминает биты модификаторов переменных и полей, добавляет `MOD_PUBLIC`
  для не-private-объявлений и передаёт их в `rt::Box::mods` через
  `rt::refmods()` (транзитивность для ref-параметров сохранена).

Тесты `semantic_tests/cases/88_mod_ref_const/` (`const_arg.lm`,
`all_modifiers.lm`) зелёны в обоих движках.

### [x] `typeis(refParam)` возвращает тип аргумента (2026-11-29)

```lumen
fn is_const(ref val: any) -> Type : ret typeis(val);

strict let a: i64 | i32 = 10;
let b = 20;

echo is_const(a); // i64 | i32
echo is_const(b); // i64
```

Было: оба движка давали `any`/`any` (параметр объявлен как `any`). Стало:

- интерпретатор: `ContextObject` ref-параметра сохраняет объявленный тип
  аргумента из места вызова; `staticTypeOfExpr()` читает его раньше `wait_type`
  параметра;
- native: `NodeTypeOf` помечается динамическим для `typeis(refParam)`;
  `CodeGenerator` кладёт объявленный тип аргумента в `rt::Box::dtype`
  (`rt::reftype()`), а `rt::decltype_of()` читает его в теле (транзитивность для
  ref-параметров сохранена — Box не перезаписывается).

Тест `semantic_tests/cases/89_typeis_ref/declared_type.lm` зелёный в обоих
движках. Полный suite после этого фикса: **318 проверок, 318 PASS, 0 FAIL**.

### [x] Голый `Func` = любой callable (2026-11-29)

```lumen
fn call(f: Func) -> auto : { ret f(10, 20); }
fn sum(a, b) : ret a + b;
fn div(a, b) : ret a / b;
eval echo call(sum);  // 30
eval echo call(div);  // 0
```

Раньше `Func` без `[...]` был синтаксической ошибкой (`error[38]`). Теперь:

- `ASTGenerator::parseFunctionType()` возвращает узел встроенного имени `Func`,
  если сразу после ключевого слова нет `[`;
- `TypeSystem` добавил wildcard `CALLABLE` с именем `Func`: `toString()` даёт
  `Func`, `operator>>` принимает конкретную сигнатуру, другую `Func`, union с
  callable-членом и struct с `__call__`; конкретная сигнатура не является
  подтипом wildcard, а `any` не стал callable;
- `DeepAnalizer`/`TypeAnalyzer` знают `Func` как встроенный тип и помечают
  структуры с `__call__` флагом `callable_struct`;
- `strict let f: Func = 10;` отклоняется и в интерпретаторе, и в static/native
  движке (`error[76] expected 'Func', found 'i64'`);
- подробная форма `Func[](i64, i64) -> i64` не изменена;
- `keywords/Func.md` обновлён, P2-15 закрыт.

Тесты: `semantic_tests/cases/90_func_any_callable/` — 4 файла, 8 проверок, все
зелёные в `-r` и `-build`. Регрессии `29_function_values`, `80_p1_9_func_field_call`,
`81_p1_10_namespace_callable`, `14_types`, `05_functions` зелёные. Полный suite:
**326 проверок, 326 PASS, 0 FAIL**.

### [ ] Комбинации фич: 1 красный кейс из `91_feature_combinations` (2026-11-29; №1–№3 исправлены)

Добавлен набор `semantic_tests/cases/91_feature_combinations/` — 10 кейсов, каждый
проверяет пересечение двух и более фич. Прогон (`--filter 91_feature_combinations -v`):
20 проверок, 18 PASS, 2 FAIL (после исправления №1–№3). Ниже зафиксированы все
падения и способы их устранения.

| Кейс | -r | -build | Категория |
|---|---|---|---|
| ~~`closure_through_bare_func.lm`~~ | ~~FAIL~~ PASS | ~~FAIL~~ PASS | исправлено: ошибка в ожидании теста |
| ~~`array_of_funcs_foreach.lm`~~ | ~~FAIL~~ PASS | PASS | исправлено: аннотации сигнатур в тесте |
| ~~`func_field_with_callable_struct.lm`~~ | ~~FAIL~~ PASS | PASS | исправлено: fallback `__call__` в `DeepAnalizer` |
| `generic_function_as_func.lm` | FAIL | FAIL | неподдерживаемая форма значения |
| `del_callable_struct_array.lm` | PASS | PASS | — |
| `func_ref_writeback.lm` | PASS | PASS | — |
| `namespace_with_bare_func.lm` | PASS | PASS | — |
| `recursive_func_as_func.lm` | PASS | PASS | — |
| `strict_func_mod_typeis.lm` | PASS | PASS | — |
| `func_field_callable_struct_parenthesized.lm` | PASS | PASS | регрессия на обход |

#### 1. ~~`closure_through_bare_func.lm` — неверное ожидание в тесте~~ [x]

Исправлено 2026-11-29: замена `echo call(add5);` на `echo add5(1);`, кейс зелёный
в `-r` и `-build`.

Оба движка: ожидалось `30 / 6`, получено `30 / 25`.
`call(f)` всегда вызывает `f(20)`, поэтому для `let add5 = makeAdder(5)`
результат `25`. Ошибка в тесте, не в языке.

Как исправить: заменить последнюю строку
`echo call(add5);` → `echo add5(1);`
(или добавить `fn call1(f: Func) -> auto : ret f(1);` и звать `call1(add5)`).
Ожидаемый вывод `30 / 6` оставить без изменений.

#### 2. ~~`array_of_funcs_foreach.lm` — расхождение `-r` / `-build`~~ [x]

Исправлено 2026-11-29 в тесте: функции аннотированы как
`fn sum(a: i64, b: i64) -> i64` и `fn div(a: i64, b: i64) -> i64`; кейс зелёный
в `-r` и `-build`, вывод `30 / 0` без изменений. Движковую совместимость
`(Function[](auto, auto) -> any)` с конкретной сигнатурой пока не меняли —
отдельная задача с риском ослабить проверку типов.

Исходный кейс:
```lumen
fn call(f: Func) -> auto : { ret f(10, 20); }
fn sum(a, b) : ret a + b;
fn div(a, b) : ret a / b;
let fs: Array[Func[](i64, i64) -> i64] = {sum, div};
for (let f; of fs;) {
    echo call(f);
}
```

`-r`, строка 10:
```
error[83]: expected 'Array[(Function[](i64, i64) -> i64)]',
           found 'Array[(Function[](auto, auto) -> any), 2]'
```
далее каскад: `error[73] Undefined variable 'fs'` (11), `error[161] Cannot index a value of type 'Null'` (11). `-build`: `30 / 0`.

Суть: интерпретатор выводит тип неаннотированных `fn sum(a, b)` как
`(Function[](auto, auto) -> any)` и не считает его совместимым с объявленной
сигнатурой элемента массива; static/native движок сигнатуры разрешает.
Проверка: `compiler/DeepAnalizer.cpp:3301–3305` (`arrayAnnotationOk`).

Как исправить:
- минимально (только тест): аннотировать функции —
  `fn sum(a: i64, b: i64) -> i64 : ret a + b;` и так же `fn div(a: i64, b: i64) -> i64`;
- глубже (компилятор): сделать `(Function[](auto, auto) -> any)` совместимым
  с конкретной объявленной сигнатурой либо выводить сигнатуру элемента из
  аннотации массива. Риск: ослабление проверки типов может скрыть реальные
  несовместимости — делать отдельной задачей с отдельным подтверждением.

#### 3. ~~`func_field_with_callable_struct.lm` — расхождение `-r` / `-build`~~ [x]

Исправлено 2026-11-29 в `compiler/DeepAnalizer.cpp:6107–6114`: если значение
`Func`-поля — callable-объект (`isCallableObject()`), он кладётся в `cv` и идёт
в общий fallback `__call__` (`6132–6145`) вместо раннего `error[95]`; для обычных
функций по-прежнему создаётся `FunctionContainer` и выставляется `func_field_call`.
Кейс зелёный в `-r` и `-build`, регрессии `80_p1_9_func_field_call`,
`81_p1_10_namespace_callable`, `71_p0_regressions` зелёные.

Исходный кейс:
```lumen
struct Adder {
    fn __call__(self, a, b) : ret a + b;
}
struct Holder { let op: Func; }
fn call(f: Func) -> auto : { ret f(10, 20); }
let h = Holder{op: Adder{}};
echo h.op(10, 20);
echo call(h.op);
```

`-r`, строка 13: `error[95] Call attempted on a value of type 'Adder', which is not a function`.
Строка 14 при этом работает (`30`); `-build`: `30 / 30`.

Обход (проверено 2026-11-29): `echo (h.op)(10, 20);` работает в `-r` и `-build`.
Зелёная регрессия на эту форму — `func_field_callable_struct_parenthesized.lm`.

Суть (уточнено): `h.op(10, 20)` строит `NodeFunctionCall` с callee
`NodeMemberAccess`, а `(h.op)(10, 20)` — с callee `NodeScope(NodeMemberAccess)`
(`ASTGenerator::parseScope`, `ASTGenerator.cpp:118–129`). В
`DeepAnalizer::executeFunctionCall` ветка `NodeMemberAccess` (`6091+`) не находит
метод `op`, переходит к `Func`-полю `P1-9` и проверяет его через
`isCallableLike` (`compiler/DeepAnalizer.cpp:5996`). Для callable-структуры
функция даёт `false`, после чего ветка **сразу** выдаёт `error[95]` и делает
`return` (`6107–6110`), не доходя до общего fallback `__call__`. Скобки уводят
вычисление callee в ветку `else` (`6126–6129`): `fc` остаётся нулевым и
срабатывает fallback `__call__` (`6132–6145`). Через параметр `Func` объект
тоже попадает именно в этот fallback — поэтому `call(h.op)` работает.

Как исправить: в ветке `NodeMemberAccess` (`6107–6110`) не возвращать
`error[95]`, если значение поля — callable-структура, а передать его в общий
fallback: положить значение в `cv` (`cv = fv`), не выставлять `func_field_call`
и продолжить к `6132`. После фикса `echo h.op(10, 20);` должен дать `30` в
обоих движках.

⚠️ Недостаточно просто расширить `isCallableLike` до `isCallableObject()`:
в ветках `6011`, `6024` и `6128` за проверкой следует
`get_ref<FunctionContainer>()`; структуры не являются FunctionContainer —
такое расширение приведёт к неверному приведению. Нужно именно направить
callable-структуру в fallback `__call__`.

#### 4. `generic_function_as_func.lm` — специализация как значение

Кейс:
```lumen
fn id[T](x: T) -> T : ret x;
fn call(f: Func) -> auto : { ret f(7); }
echo call(id[i64]);
```

`-r`, строка 8: `error[161] Cannot index a value of type '(Function[Type](T) -> T)'`,
затем `error[93] No matching overload of 'call' for arguments (Null)`.
`-build`: `null`. Ожидалось `7`.

Суть: `id[i64]` в позиции значения разбирается как индексация, а не как
специализация generic-функции; специализация распознаётся только в позиции
вызова (`id:[i64](x)`).

Как исправить:
- минимально (только тест): обёртка
  `fn wrap(x: i64) -> i64 : ret id:[i64](x);` и `echo call(wrap);`;
- полностью (язык): распознавать `[T]` после имени generic-функции как
  специализацию и в позиции значения (`ASTGenerator` / `DeepAnalizer`).
  Это расширение синтаксиса — отдельная задача.

Примечание (2026-11-29): добавлен явный маркер специализации `:[...]` **только
для позиции вызова** — `id:[i64](x)` работает в `-r` и `-build`, описание в
`keywords/fn.md`. Старая форма `id[i64](x)` удалена из парсера: теперь это
индексация generic-функции с последующим вызовом. Value-позиция намеренно не
поддерживается: `let f = id:[i64];` даёт `error[38] Expected '('`. Поэтому кейс
`generic_function_as_func` остаётся красным.

Регрессии — `semantic_tests/cases/92_generic_colon_marker/`: явный вызов,
вложенный тип `Array[i64]`, индексация `a[i]`, диагностика маркера без вызова,
отвержение старой формы. Структурные литералы `Box[i64]{...}` и типы
`Array[i64]`/`Func[](...) -> ...` сохранены. Мигрированы 8 вызовов в stdlib:
`std/Convert.lm:36,65,103` и `std/Math.lm:81,104,121,137,154`. В
`std/Typing.lm` старая форма осталась только в комментариях-примерах —
документацию stdlib в этой задаче не трогали.

Расхождение диагностики устранено: `TypeAnalyzer` теперь проверяет callee
вызова (`NodeFunctionCall`) и на индексации имени функции выдаёт тот же
`error[161] Cannot index a value of type '(Function[Type](T) -> T)'`, что и
`DeepAnalizer`. Негативный тест `old_form_rejected.lm` работает в `-r` и
`-build`. Индексация callable-значения в `NodeArrayAccess` тоже диагностируется
в `-build`; строки, `__get_index__` и динамические значения не затронуты.

#### Зелёные комбинации (без действий)

`del_callable_struct_array`, `func_ref_writeback`, `namespace_with_bare_func`,
`recursive_func_as_func`, `strict_func_mod_typeis`,
`func_field_callable_struct_parenthesized` — зелёные в `-r` и `-build`.

Для воспроизведения: `python semantic_tests/run_semantic_tests.py --filter 91_feature_combinations -v`

После исправления №1–№3 полный suite: **346 проверок, 344 PASS, 2 FAIL** —
остался один задокументированный красный кейс `generic_function_as_func`
(`-r` и `-build`). С добавлением набора `92_generic_colon_marker` и после
выравнивания диагностики полный suite: **356 проверок, 354 PASS, 2 FAIL**.
Остаются только два известных падения `generic_function_as_func` (`-r` и `-build`).

### [ ] P2-18. Мусор и незакоммиченные изменения

Срез на 2026-11-29. Старый список (`foreach_test.cpp`, `foreach_test.exe`,
`editor/sessions/session.json`, whitespace-диф в `std/String.lm`) больше не
актуален.

Фактически:

- изменён отслеживаемый файл `Solar/sessions/session.json` — шум сессии;
- untracked в корне: `main.asm`, `main.lm` — локальные пробники;
- `semantic_tests/` — **рабочая инфраструктура**, удалять целиком нельзя:
  `run_semantic_tests.py`, кейсы `cases/**/*.lm`,
  `cases/85_p2_16_type_equality/type_equality.cpp`,
  `cases/87_semantic_divergences/README.md`;
- кандидаты на уборку внутри `semantic_tests/`: временные генераторы/патчеры
  `_fix2.py`, `_fix3.py`, `_gen.py`, `_gen_all.py`, `_gen_broad*.py`,
  `_gen_more*.py`, `_patch_runner.py`;
- мусор генерации: `semantic_tests/cases/**/.__sem_*.cpp` — runner их игнорирует,
  но `.gitignore` их не покрывает, поэтому Git показывает их как untracked.

`compiler/core/Nodes/NodeForEach.cpp` и `keywords/of.md` уже в git (не untracked).

---

## Полезные ссылки

- `compiler/CodeGenerator.cpp` — кодогенерация, TBD-заглушки, ref-логика.
- `compiler/runtime/lumen_rt.h` — `Box`/`T_REF`/`T_REFI`, `refi_cell`, `refpath`,
  `refindex_cell`, `refindex_path`, `setref_dispatch`.
- `compiler/plan/references-plan.md` — правила `ref`.
- `compiler/plan/transpilation-cpp.md` — §14 `out`, §19 `NodeLambda`.
- `compiler/core/TypeSystem.cpp:214` — `Type::operator==`.
- `std/Dict.lm`, `std/String.lm`, `std/Pair.lm`, `keywords/Func.md`.
