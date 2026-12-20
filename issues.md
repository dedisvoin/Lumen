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

### [x] P0-7. Native нарушает value-семантику структур

Срез 2026-12-12. `compiler/plan/structs-plan.md` (M1) и `LANG.md` фиксируют
копирование структуры при присваивании и передаче аргумента; инвариант
`let q = p; q.x = …` не должен менять `p`. В native структуры делят один `Box`,
поэтому присваивание, аргумент, возврат и извлечение элемента массива ведут
себя как ссылки.

```lumen
struct S {
    let i: i64 = 1;
    fn bump(self) : { self.i = self.i + 1; }
}
let a = S{};
let b = a;
b.bump();
echo a.i;        // -r: 1        native: 2
echo b.i;        // -r: 2        native: 2
fn pass(s: S) -> S : { ret s; }
let c = S{};
let d = pass(c);
d.i = 7;
echo c.i;        // -r: 1        native: 7
echo d.i;        // -r: 7        native: 7
let arr = {S{}, S{}};
let e = arr[0];
e.i = 9;
echo arr[0].i;   // -r: 1        native: 9
echo e.i;        // -r: 9        native: 9
```

Цепочка `a → b → c`: `-r` — `1,1,5,1,5`, native — `5,5,5,8,8`
(`c.i = 5` меняет `a` и `b`, `a.i = 8` меняет `b` и `c`). Это молчаливая
порча данных, а не только расхождение вывода.

Затронуто: `let q = p`, передача параметра, возврат из функции, элемент
массива/кортежа, цепочки присваиваний. Требуется копирование структурного
значения на всех этих путях; отдельно проверить `ref`-поля и `self`, чтобы не
сломать P0-4.

Исправлено (2026-12-12): в `lumen_rt.h` добавлены `value_copy` (рекурсивный клон
`T_STRUCT`/`T_ARR`/`T_TUP`, ссылки/указатели/функции остаются алиасами) и
`value_of` (разворот верхней ссылки + копия). Границы значения: `let` (включая
`for`-init/step и ns-переменные), value-параметры (кроме non-ref `self`),
явный/неявный `return`, `assign_dispatch`, `setindex_dispatch`, `putf_dispatch`,
`append_dispatch`, `arr_plus_assign`, `setref`/`setref_call`,
`scope_put_or_set`, foreach-биндинг по значению. `ref`-поля, `ref let`,
`ref self` и указатели сохраняют живую алиасинг-семантику. Тесты:
`semantic_tests/cases/119_struct_value_semantics/` (4 файла: `let_copy_chain`,
`param_return`, `containers_fields`, `refs_preserved`), 8/8 PASS в `-r` и
`-build`; полный прогон `[590/590]` PASS; LSP-тесты 15/15; 20-сценарный
`-r`/`-build` probe и ref-переприсваивания совпадают; overhead на скалярных
путях в пределах шума (inline-цикл на 5M итераций: 1.95s против 1.93s у
предыдущей сборки).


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

### [x] P1-13. `++/--` не пишут назад через вызов `-> ref`

```lumen
let slot = 5;
fn get() -> ref i64 : { ret slot; }
--get();  echo slot;                      // -r: 4      native: 5
get()--;  echo slot;                      // -r: 3      native: 5
let old = get()--; echo old; echo slot;   // -r: 3,2    native: 4,5
```

`get() = 10` и `get() += 5` через тот же вызов пишут корректно; ломается только
`++/--` (включая значение постфикса). Причина: в `emitIncDecWriteback`
(`compiler/CodeGenerator.cpp`) нет ветки `setref_call`, которая есть у обычного
присваивания.

Исправлено (2026-12-12): `emitIncDecStore` для `NodeFunctionCall` пишет через
`rt::setref_call(buildCall(...), v)` — тот же путь, что у `get() = v`. Чтение в
`emitIncDecWriteback` идёт через `rt::derefval(...)`, поэтому постфикс возвращает
значение ДО записи, а префикс — новое. Тест:
`semantic_tests/cases/120_inc_dec_ref_targets/ref_call_target.lm`.

### [x] P1-14. `++/--` не пишут в динамический `ns::x`

```lumen
fn mk() -> Namespace : { ret namespace { let x = 0; }; }
let n = mk();
n::x++;   echo n::x;   // -r: 1   native: 0
n::x += 5; echo n::x;  // -r: 6   native: 5
```

Литеральный namespace (`namespace N { let v = 10; } N::v++`) и статические поля
структуры (`S::c++`) работают в обоих режимах; дыра только в динамическом
namespace, полученном из функции или захваченного `ref`. Write-back `ns::x = …`
и `ns::x += …` работают, теряется только `++/--`.

Исправлено (2026-12-12): в `emitIncDecStore` добавлена ветка
`NodeBinaryScopeResolution`. Известный на этапе компиляции ключ (`nsVars` /
`isStructStatic`) пишется через `rt::setref_dispatch(ctx, ctx.get(key), v)`,
динамическое namespace-значение — через `rt::scope_put_or_set(...)`, как обычное
`ns::x = …`. Тест:
`semantic_tests/cases/120_inc_dec_ref_targets/dynamic_scope_target.lm`.
Проверено: новый набор 4/4 (`-r` и `-build`), `118_inc_dec_writeback` 8/8,
полный suite 594/594, LSP 12/12, `-r`/`-build` probe совпадают.

### [x] P1-15. Native не ловит разыменование null

```lumen
let p = ptr(0, i64);
*p = 5;
echo "after";
echo *p;
```

- `-r`: `error[164]` на `*p = 5` и на `echo *p`, печатает `after`.
- native: `after`, затем `5` — запись в нулевой адрес и чтение «успешны».

Без записи (`let p = ptr(0, i64); echo *p; echo "after";`): `-r` — `error[164]`
и `after`, native — `0` и `after`. Нужен runtime-guard, аналогичный проверкам
границ массива.

Исправлено (2026-12-13): в `compiler/runtime/lumen_rt.h` литерал `ptr(addr, T)`
помечается флагом `Box::lit`; `ptr_cell()` для него резолвит адрес по
виртуальной арене `new` (как `VirtualHeap` в `-r`), а не по фиктивной
`heap`-ячейке с дескриптором типа. Чтение `*p` в сгенерированном коде идёт через
`rt::deref_checked()` (null или не-указатель → `runtime error: null pointer
dereference`, exit 1; `*T` в позиции типа по-прежнему возвращает type-box),
запись `*p = v` / `(*p)++` — через `setptr_dispatch()` с тем же guard'ом,
`box_addr()` (`append *p`) больше не возвращает `nullptr`. Побочно `ptr(1, i64)`
после `new 42` теперь читает `42`, как в `-r`, а не сам адрес.
Тесты: `semantic_tests/cases/121_null_deref_guard` (read/write literal null —
`both`, read/write typed null — `-build`, literal_ptr_to_arena).
Проверено: новый набор 8/8, полный suite 602/602, LSP 12/12,
`-r`/`-build` probe совпадают.

### [ ] P1-16. Native не проверяет тип инициализатора `strict`

```lumen
strict let a: i32 = 10;   // -r error[76], a не определена; native печатает 10
strict let b: i64 = 1.5;  // -r error[76]; native печатает 1.500000
struct S { strict let x: i32 = 10; }
let s = S{}; echo s.x;    // -r error[76]; native печатает 10
```

Переприсваивание `strict` проверяется в обоих движках
(`strict let c: i64 = 1; c = "s";` → `error[83]`, native не собирает exe),
так что дыра именно в инициализаторе переменной и поля структуры.
**Требует исправления.**

### [ ] P1-17. Native молча принимает запись в символ строки

```lumen
let s = "abc";
s[0] = 'x';
echo s;
```

- `-r`: `error[63]` «Strings are immutable: cannot assign to a character at an
  index», печатает `abc`.
- native: компилируется без ошибок и печатает `abc` (присваивание
  проигнорировано).

Диагностика `STRING_INDEX_IMMUTABLE` в native не выдаётся.
**Требует исправления.**

### [x] P1-18. Структура из generic-фабрики не специализируется по типу-аргументу

```lumen
fn get_struct(T) -> StructType : {
    struct Test { let val: T; }
    ret Test;
}
let test_i = get_struct(i64);
let test_f = get_struct(f64);
let obj1 = test_i{val: 10};
let obj2 = test_f{val: 3};
echo typeis(obj1.val);   // i64 — верно
echo typeis(obj2.val);   // ожидалось f64; было i64
```

Локальная структура внутри generic-функции не становилась generic: в `-r`
повторное исполнение декларации использовало `decl_context` первого вызова
(`T=i64`), а native вообще не сохранял в типе структуры метаданные полей.

Исправлено (2026-12-13). `-r`: локальная структура получает неявные
type-параметры объемлющего кадра (`generic_implicit`), имя структуры
регистрируется как `Test[i64]`/`Test[f64]`, литерал использует
`bindingsFromReified`; в тексте тип остаётся `Test` (`Type::hide_struct_args`).
Native: `Box::struct_type` принимает `fdecl`/дефолты/strict-биты, новый
`rt::strct_typed` наследует их от тип-значения и проверяет strict в рантайме;
`emitStructStatics` публикует метаданные локальных структур с учётом
type-параметров объемлющей функции; литерал по значению-типу (`test_i{...}`)
эмитится через `strct_typed`; анализатор подставляет generic-аргументы
получателя в тип поля (`B[i64].val -> i64`), поэтому `typeis` не сворачивается
в `T`.

Тесты: `semantic_tests/cases/122_generic_factory_struct` (5 сценариев ×
`-r`/`-build`, 10 проверок). Проверено: набор 10/10, полный suite 612/612,
LSP 12/12, `git diff --check` по изменённым файлам чист.

### [ ] P1-19. Native не специализирует локальную структуру, используемую в той же generic-функции

```lumen
fn f(T) -> i64 : {
    struct S { let v: T; }
    let x = S{v: 1};
    echo typeis(x.v);
    ret 0;
}
let a = f(i64);
let b = f(f64);   // -r: f64; native: i64
```

Тот же корень, что P1-18, но литерал известен кодогенератору по имени `S`,
поэтому идёт через `strct("S", ...)` и не наследует метаданные типа,
опубликованные `emitStructStatics` для локальной структуры.
**Требует исправления.**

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

### [x] Комбинации фич: все кейсы зелёные (2026-11-29; №1–№4 исправлены)

Добавлен набор `semantic_tests/cases/91_feature_combinations/` — 10 кейсов, каждый
проверяет пересечение двух и более фич. Прогон (`--filter 91_feature_combinations -v`):
20 проверок, 20 PASS, 0 FAIL. Ниже зафиксированы все падения и способы их устранения.

| Кейс | -r | -build | Категория |
|---|---|---|---|
| ~~`closure_through_bare_func.lm`~~ | ~~FAIL~~ PASS | ~~FAIL~~ PASS | исправлено: ошибка в ожидании теста |
| ~~`array_of_funcs_foreach.lm`~~ | ~~FAIL~~ PASS | PASS | исправлено: аннотации сигнатур в тесте |
| ~~`func_field_with_callable_struct.lm`~~ | ~~FAIL~~ PASS | PASS | исправлено: fallback `__call__` в `DeepAnalizer` |
| ~~`generic_function_as_func.lm`~~ | ~~FAIL~~ PASS | ~~FAIL~~ PASS | исправлено: value-позиция `id:[i64]` |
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

#### 4. ~~`generic_function_as_func.lm` — специализация как значение~~ [x]

Кейс:
```lumen
fn id[T](x: T) -> T : ret x;
fn call(f: Func) -> auto : { ret f(7); }
echo call(id:[i64]);
```

Было: `-r` — `error[161] Cannot index a value of type '(Function[Type](T) -> T)'`
и `error[93] No matching overload of 'call' for arguments (Null)`; `-build` —
`null`. Ожидалось `7`.

Суть: `id:[i64]` без следующего `(` разбирался как индексация (старый негатив
`error[38] Expected '('`), а специализация распознавалась только в позиции
вызова (`id:[i64](x)`).

Исправление (язык, а не обёртка в тесте): добавлен узел `NodeGenericFnValue`
для value-позиции `id:[i64]`. Парсер создаёт его, когда после `:[...]` нет `(`;
на прямой вызов это не влияет. В `-r` `DeepAnalizer` возвращает callable с
копией функции и зафиксированными generic-аргументами; в `-build` `CodeGenerator`
синтезирует функцию-обёртку с конкретными типами и телом `ret id:[i64](x);`
и регистрирует её в `lambdaMap` (runtime не менялся). `TypeAnalyzer` выводит
тип `FunctionType` с подставленными аргументами. Оба движка дают `7`.

Примечание: явный маркер специализации `:[...]` работает и в вызове
`id:[i64](x)`, и в value-позиции (`keywords/fn.md`). Старая форма `id[i64](x)`
удалена из парсера: теперь это индексация generic-функции с последующим вызовом.
Value-позиция ограничена конкретными generic-аргументами; `id:[T]` внутри другой
generic-функции не поддерживается. Негативная регрессия — `old_form_rejected.lm`.

Регрессии — `semantic_tests/cases/92_generic_colon_marker/`: явный вызов,
вложенный тип `Array[i64]`, индексация `a[i]`, value-позиция маркера без вызова,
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
выравнивания диагностики: **356 проверок, 354 PASS, 2 FAIL**. После исправления
№4 (value-позиция `id:[i64]`) полный suite: **356 проверок, 356 PASS, 0 FAIL**
в `-r` и `-build`.

### [x] Ограничения value-позиции `:[...]`: задачи №5–№7 закрыты (2026-11-29)

После исправления №4 на пробных файлах (вне репозитория) найдены три расхождения
`-r`/`-build`. Все три исправлены: №5, №6 и третье расхождение (value-позиция
внутри выражения `echo call(id:[i64]) + 1` — `-r`: `8`, `-build`: `null`).
Формулировка в `keywords/fn.md` про `id:[T]` внутри generic-функции тоже уточнена.

#### 7. Специализация внутри бинарных/унарных выражений [x]

Было: `echo call(id:[i64], 7) + 1` давало `8` в `-r` и `null` в `-build`;
аналогично `1 + call(...)`, `-call(...)`, `call(...) > 0` — `null`/`false`.

Суть: в `CodeGenerator.cpp` обход `scanGenericFnValues()` (регистрация
синтетических wrapper-функций для value-позиции `id:[i64]` в `lambdaMap`)
не обходил дочерние узлы бинарных и унарных выражений. Такой узел не получал
обёртку, и `emitExpr` подставлял `rt::Box::null()`. В `-r` отдельного обхода
нет, поэтому результат был корректным.

Исправление: добавлены шаблонные хелперы `pushBinaryChildren` /
`pushUnaryChild` и ветви `case` для всех бинарных (`l_node`/`r_node`) и унарных
(`node`) выражений, включая `&&`, `||`, `??`, сдвиги, сравнения и postfix/prefix
инкременты. Синтаксис, AST, `-r`, `TypeAnalyzer` и runtime не менялись.

Red-тест: `semantic_tests/cases/92_generic_colon_marker/nested_generic_value_in_expr.lm`
(`@run: both`, ожидается `8`, `8`, `-7`, `true`). До правки: `-r` PASS,
`-build` FAIL (`null`, `null`, `null`, `false`). После правки
`--filter 92_generic_colon_marker -v`: **22/22 PASS**;
`--filter 91_feature_combinations -v`: **20/20 PASS**; полный suite:
**368 проверок, 368 PASS, 0 FAIL**. `python -m unittest
semantic_tests.test_runner_progress -v`: 2/2 OK. `git diff --check`: только
предупреждения LF→CRLF.

#### 5. ~~`one:[i64]` у не-generic функции должно быть ошибкой~~ [x]

Ожидаемое поведение (решение автора):

```lumen
fn one(x: i64) -> i64 : ret x;
let f = one:[i64];  // вот тут должна появиться ошибка:
                    // функция не generic
eval echo f(7);
```

Было: `-r` даёт `7`, `-build` даёт `null`, ошибок нет. Причины:

- `compiler/DeepAnalizer.cpp:3499` — если нет кандидата с совпадающим числом
  generic-параметров, берётся первая функция контейнера;
- `compiler/CodeGenerator.cpp:2729–2735` — кандидат не находится, обёртка не
  создаётся и `emitExpr` подставляет `rt::Box::null()`.

Исправление: добавлена диагностика `DEEP_ERRORS::NOT_GENERIC_FUNCTION` в
`compiler/core/ErrorBase.cpp` (`error[162]`, «Function 'one' is not generic;
':[...]' requires a generic function»). Проверка `generics.empty()` на выбранной
функции добавлена в `DeepAnalizer` (ветка `NodeGenericFnValue`) и в
`TypeAnalyzer` (через `addDiag(gv, ...)`, с дедупликацией по узлу). Оба движка
выдают **одинаковую ошибку на токене `[` в строке `let f = one:[i64];`**;
`CodeGenerator` больше не получает значение для специализации, и компиляция
останавливается на диагностике. Прямой вызов `id:[i64](x)` и value-позиция
настоящей generic-функции не затронуты.

Тест: `semantic_tests/cases/92_generic_colon_marker/non_generic_value_rejected.lm`
(`@error: error[162]`, `@run: both`). Прогон `--filter 92_generic_colon_marker -v`:
**12/12 PASS**; red до правки — 10 PASS / 2 FAIL (в обоих движках не хватало
`error[162]`). Полный suite: **358 проверок, 358 PASS, 0 FAIL**.

#### 6. ~~Выбор перегрузки через `:<name, ...>`~~ [x]

Ожидаемое поведение (решение автора):

```lumen
fn pair[T](x: T, y: T) -> T : ret x;
fn pair[T](x: T) -> T : ret x;
let f = pair:<x, y>[i64]; // <...> — имена аргументов для сопоставления
                          // и нахождения нужной перегрузки
echo f(7, 13);
```

Было: `-r` — `error[92] Undefined function 'pair'` и затем `error[95]`
(вызов значения типа `Null`); `-build` — бинарник падал с `exit=-1073740791`
(`0xC0000409`): `CodeGenerator.cpp` брал первого кандидата с совпадающим числом
generic-параметров (двухпараметровую `pair`) и генерировал обёртку, читающую
`args_[1]` при одном аргументе. В `-r` перегруженный контейнер не проходил
проверку `isCallable()` (у перегрузок тип контейнера — union сигнатур).

Селектор `<...>` работает **и в value-позиции, и в прямом вызове**:

```lumen
fn pair[T](x: T, y: T) -> T : ret x;
fn pair[T](x: T) -> T : ret x;

let f = pair:<x, y>[i64];
echo f(7, 13);              // 7
echo pair:<x>[str]("ivan"); // ivan — прямой вызов
```

Исправление: парсер `ASTGenerator.cpp` после `:` принимает `[` или `<`,
собирает имена до `>` и сохраняет их в `NodeGenericFnValue::param_names` либо
`NodeFunctionCall::param_names` (вместе с токеном `<` для диагностик); `-tree`
показывает `:<x, y>`. Выбор перегрузки — точное совпадение имён формальных
параметров в указанном порядке и числа generic-аргументов. Он применён в
`DeepAnalizer` (value и прямой вызов: контейнер перегрузок сужается до выбранной
функции перед обычным резолвом), в `TypeAnalyzer` (обе позиции) и в
`CodeGenerator` (синтез обёртки и резолв внутри неё) — решения прямого вызова
кодоген берёт из `resolved_calls`, поэтому отдельного выбора там нет.

Новые диагностики в `compiler/core/ErrorBase.cpp`:

- `error[174] GENERIC_OVERLOAD_NOT_FOUND` — нет перегрузки с запрошенными
  именами; в сообщении доступные сигнатуры;
- `error[184] AMBIGUOUS_GENERIC_OVERLOAD` — value-позиция `pair:[i64]` без
  `<...>` при нескольких кандидатах; подсказка `pair:<x, y>[i64]`.

Для прямого вызова без `<...>` сохранился прежний резолв по арности и типам.
Проверка «не generic» (`error[162]`) не изменилась.

Red-тесты (`semantic_tests/cases/92_generic_colon_marker/`):
`overload_by_param_names.lm`, `direct_call_by_param_names.lm`,
`unknown_param_name.lm`, `ambiguous_without_names.lm` — до правки 8 FAIL
(синтаксис `:<...>` не распознавался; в `-build` была аварийная компиляция).
После правки `--filter 92_generic_colon_marker -v`: **20/20 PASS**;
`--filter 91_feature_combinations -v`: **20/20 PASS**; `--filter 13_generics -v`:
**4/4 PASS**. Полный suite: **366 проверок, 366 PASS, 0 FAIL**.
`python -m unittest semantic_tests.test_runner_progress -v`: 2/2 OK.
`git diff --check`: только предупреждения LF→CRLF.

### [x] A7/P2-19. Единое представление/семантика указателей (`-r` / `-build`)

Проблема: literal/new указатели печатались одинаково (`0x...`), но указатели на живые ячейки расходились: `-r` печатал hex-адрес виртуальной ячейки (`&x` → `0x1000000000000002`), `-build` печатал `ptr`. Причина была в `compiler/runtime/lumen_rt.h`: `refptr()`/`fieldptr()` не назначали числовой `addr`, а `fmt(T_PTR)` имел fallback `"ptr"/"null-ptr"`; `==` для таких указателей сравнивал identity через `heap/refi`.

Исправление (2026-11-29):
- `compiler/runtime/lumen_rt.h`: добавлены виртуальные базы `VAR_PTR_BASE`/`FIELD_PTR_BASE`; `refptr(Box&)` назначает стабильный виртуальный addr для одной и той же ячейки (`unordered_map<const Box*, long long>`); `fieldptr(...)` назначает уникальный slot-addr `FIELD_PTR_BASE + seq`, сохраняя семантику “каждый `&obj.field` — новый указатель”.
- `fmt(T_PTR)` печатает hex по `addr`; fallback `"ptr"` убран из нормального пути.
- `T_PTR ==/!=` сравнивает `addr`, что сохраняет identity копий и различие независимых `&obj.field`.

Контракт/покрытие: `semantic_tests/cases/94_pointer_repr/*` (`@run: both`) — literal roundtrip/typeof, `&x` identity+writeback, `&s.field` identity+writeback, `new` identity+deref; `semantic_tests/test_pointer_repr.py` проверяет, что `&x` и `&s.field` печатаются как `0x...` в `-r` и `-build`. Проверки: `python -B -m unittest semantic_tests.test_pointer_repr semantic_tests.test_runner_progress semantic_tests.test_cpp_readability -v` — 5/5 OK; `python semantic_tests/run_semantic_tests.py --filter 94_pointer_repr -j 2` — 8/8 PASS; точечные pointer/ref регрессии (`12_refs`, `21_pointers`, `22_refs_struct`, `26_struct_ref_param`, `57_ref_struct_param`, `88_mod_ref_const`, `89_typeis_ref`) — PASS.

Ограничение: literal `ptr(addr,T)` может вручную совпасть с виртуальным addr live/new указателя; это существующая особенность адресной модели, не менялась в этом фиксe.

### [x] 95_feature_showcase: итоговая зелёная пачка (2026-11-30)

Добавлены 20 интеграционных кейсов `semantic_tests/cases/95_feature_showcase/`
(`@run: both`). По просьбе автора удалён `11_sizeof_del_new_ptr.lm`: `del` пока не
работает как удалятель по указателю. Осталось 19 файлов / 38 проверок.
Красный срез после удаления: **30 PASS / 8 FAIL**; после правок ниже —
**38 PASS / 0 FAIL** в `-r` и `-build`.

| Кейс | Красный симптом | Что исправлено |
| --- | --- | --- |
| `03_bool_call_index_as_dunders.lm` | запись через `__set_index__` не сохранялась в `-r`; native терял мутацию `self` | `compiler/DeepAnalizer.cpp` — write-back дюндера в `-r`; `compiler/runtime/lumen_rt.h::setindex_dispatch` — write-back мутированного `self`; `compiler/CodeGenerator.cpp` — индексное присваивание предпочитает `appendLvalueRef` базы. Ожидание `truthy,10,10,20,30,7,9` без изменений |
| `09_nullable_union_flow.lm` | ожидание не совпадало с семантикой `Null`; `-build` сворачивал `typeis` в статический `any` | автор уточнил ожидание и добавил `eval echo`; для выведенного `any` кодоген уходит в runtime-dispatch, а явная аннотация `any` по-прежнему сворачивается в `Box::typ("any")` (уточнено ниже) |
| `14_short_circuit_and_truthiness.lm` | в ожидании был вывод от `assert(true)` | ожидание исправлено на `false,false,0,true,ok` (assert ничего не печатает) |
| `16_union_param_return_and_typeis.lm` | `-r` перезаписывал runtime-тип union-параметра объявленным типом | `compiler/DeepAnalizer.cpp` убрал `po.value.T = wt`; тест аннотирован `let a/b: i64 \| str`. Повторный пробник 2026-11-30 без аннотации тоже даёт `str / true` в обоих движках |
| `17_array_index_assign_loop_append_like.lm` | после исправления автором синтаксиса вывод стал `1,9,3,3,4`, а в ожидании не было строки `sizeof(a)` | добавлена строка `3` в `@out_lines`; 2/2 PASS |
| `20_mixed_feature_integration.lm` | ожидание не содержало `0x1` от `echo p`; `-build`: `p as *i64 == p` → `false`, `-r` → `true` | добавлена строка `0x1`; `compiler/CodeGenerator.cpp`, кейс `NodeCast`: цель `NodeUnaryDereference` теперь эмитится как `rt::Box::typ("*(i64)")` через `declaredTypeName()` вместо `/* TBD cast target */ Box::null()`. Оба движка дают `11,1,0x1,8,8,true`; 2/2 PASS |

Проверка: `python semantic_tests/run_semantic_tests.py --filter 95_feature_showcase -j 1 -v`
→ `Total: 38  Passed: 38  Failed: 0  Skipped: 0`. `lumenc.exe` пересобран;
commit/push не выполнялись, дерево остаётся uncommitted.

### [x] Регрессии после фиксов `03`/`09` — полный suite зелёный (2026-11-30)

Прогон `python semantic_tests/run_semantic_tests.py --verbose -j 16` сразу после
правок `95_feature_showcase`: `Total: 436  Passed: 431  Failed: 5`. Все 5 падений
воспроизводились и с `-j 1`, то есть не были гонкой параллельного раннера.

| Кейсы | Красный симптом | Причина / исправление |
| --- | --- | --- |
| `12_refs\ref_return_writeback.lm`, `71_p0_regressions\ref_return_array_writeback.lm` | `-r` PASS, `-build`: `error: expected ';' after expression` на сгенерированной лямбде `([&]() -> rt::Box { ... return __bi; }())` | В фиксе `03` ветка index-assign через временную `Box` возвращалась как statement без завершающей `;`. В `compiler/CodeGenerator.cpp` к обеим temp-лямбдам (одиночный и вложенный индекс) добавлено `; // index writeback via temp`; комментарий после `;` не даёт `emitInitOrStep()` срезать разделитель в for-step |
| `85_p2_16_type_equality\any_basics.lm`, `85_p2_16_type_equality\type_compare.lm`, `87_semantic_divergences\d05_any_typeis_after_assign.lm` | `-r` PASS, `-build`: `typeis(v: any)` давал `i64`/`f64`/`str` вместо `any` | Фикс `09` отключил свёртку `static_type == "any"` для всех `typeis`. Теперь различаются явная аннотация и выведенный тип: добавлены `StaticValue::explicit_declared_type` и `NodeTypeOf::declared_static_type`; `TypeAnalyzer` выставляет флаг только при `let v: any`, `CodeGenerator` сворачивает `any` только при флаге. Для `let a = maybe(false)` остаётся runtime-dispatch (`Null`) |

Точечные проверки после правки: `[2/2]`, `[2/2]`, `[9/9]`, `[2/2]`, `[2/2]` PASS
(включая `09_nullable_union_flow` и `85_p2_16_type_equality\type_equality.cpp`).
Итоговый полный прогон: `python semantic_tests/run_semantic_tests.py --verbose -j 16`
→ **436 проверок, 436 PASS, 0 FAIL, 0 SKIP**. `lumenc.exe` пересобран;
commit/push не выполнялись.

### [x] `&var`: адреса в `-build` были на 1 меньше, чем в `-r` (2026-11-30)

Добавлен тест автора `semantic_tests/cases/94_pointer_repr/var_ptr_repr_start.lm`
(`@run: both`): `let a = 10; let b = 100; eval echo &a; eval echo &b;`.

Красный результат: `-r` PASS с `0x1000000000000001 / 0x1000000000000002`,
`-build` FAIL с `0x1000000000000000 / 0x1000000000000001`.

Причина: `compiler/runtime/lumen_rt.h::var_ptr_addr()` брал `long long addr = next++`,
то есть первый адрес совпадал с `VAR_PTR_BASE`. В интерпретаторе
`VirtualHeap::allocate_high()` (`compiler/runtime/Context.cpp`) делает `++_high`,
и `fieldptr()` в том же рантайме тоже использует `++seq`. исправлено на `++next`
с комментарием про канонический `BASE + 1`; `lumenc.exe` пересобран.

Проверка: новый тест `[2/2]`, вся папка `94_pointer_repr` `[10/10]`,
`95_feature_showcase` `[38/38]`, полный suite `--verbose -j 16`
→ **438 проверок, 438 PASS, 0 FAIL, 0 SKIP**. commit/push не выполнялись.

### [x] `create_new(Test)` / `create_new(Test{...})`: -build печатал null и падал (2026-11-30)

Добавлен тест `semantic_tests/cases/95_feature_showcase/21_callable_overload_dispatch.lm`
(`@run: both`) с кодом пользователя: две перегрузки `create_new` —
`fn create_new(struct_: StructType)` и `fn create_new(obj_: CallableObject)`,
где `let CallableObject = Func;`. Ожидание интерпретатора: `Ivan1`, `Ivan2`.

Красный результат: `-r` PASS, `-build` FAIL:
`exit code: expected 0, got 3221225477` (`0xC0000005`), stdout пуст.
С небуферизованным stdout было видно `null` перед падением.

Причины (две, независимые):

1. `compiler/TypeAnalyzer.cpp` пропускал резолв прямых вызовов по имени,
   потому что top-level функции уже зарегистрированы в глобальном скоупе
   (`if (!lookup(cn->name))`). `resolved_calls` был пуст, и кодоген-fallback
   (`exprTag`) давал `unknown` и для `Test`, и для `Test{name: ...}`; обе
   перегрузки получали равный score, поэтому winner'ом становилась первая.
   Добавлен `isGlobalOverloadName()`: перегруженные top-level функции
   резолвятся, локальные callable-переменные с тем же именем — по-прежнему нет.
   Дополнительно в `matchRank()` BASE-типы сравваются по имени: `StructType`
   создаётся отдельными объектами с уникальными `id`, поэтому `operator==`
   не находил точного совпадения и ошибочно отклонял нужную overload.
2. В `compiler/runtime/lumen_rt.h::call()` не обрабатывался `T_STRUCTTYPE`.
   Вызов `struct_("Ivan1")` через параметр типа `StructType` возвращал `null`.
   Добавлен forward на `static_call()` и ветка `T_STRUCTTYPE -> __call__`,
   соответствующая диспетчу интерпретатора в `DeepAnalizer.cpp`.

`lumenc.exe` пересобран. Проверка: новый тест `[2/2]`, `95_feature_showcase`
`[40/40]`, полный suite `--verbose -j 16` → **440 проверок, 440 PASS,
0 FAIL, 0 SKIP**. commit/push не выполнялись.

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

### [x] P2-19. `Vector:[i64, 10]` для generic-структур

Срез на 2026-11-30. Новый red-тест
`semantic_tests/cases/96_generic_struct_marker/alias_type_values.lm` до фикса
падал: `-r` давал `error[92] Undefined function 'Vector'`, а `-build` молча
печатал `null`.

Причина: маркер `:[...]` парсится в `NodeGenericFnValue`, и все три движка
(resolve в `DeepAnalizer`, `TypeAnalyzer`, `CodeGenerator`) трактовали имя слева
исключительно как generic-функцию. Для generic-структуры `Vector` зарегистрирован
как тип, поэтому specialization function value не находилась.

Исправление (аддитивно, без изменения function specialization):

- `compiler/DeepAnalizer.cpp`: `NodeGenericFnValue` сначала проверяет
  generic-структуру по имени и строит реифицированный Type через
  `buildStructInstance()`; если структуры нет — старый путь функции;
- `compiler/TypeAnalyzer.cpp`: `StructSym` хранит generic-параметры, для
  `S:[...]` выводится `Type::StructType(...)`; арность/value-аргументы
  диагностируются уже на static-проходе;
- `compiler/CodeGenerator.cpp`: для struct-имени `S:[...]` эмитится
  `rt::Box::struct_type("S[i64, 10]")` вместо `rt::Box::null()`; форма
  `id:[i64]` по-прежнему даёт callable wrapper.

Добавлены тесты `96_generic_struct_marker`: alias-значения с дефолтом
`SIZE: i64 = -1`, regression generic-функции, отказ не-generic функции и
проверка арности. Проверка: targeted `8/8`, `13_generics` `4/4`,
`92_generic_colon_marker` `22/22`, `95_feature_showcase` `40/40`,
unit-тесты `6/6`, полный suite `-j 16` → **448 проверок, 448 PASS,
0 FAIL, 0 SKIP** в `-r` и `-build`. `git diff --check` — без ошибок.
commit/push не выполнялись.

### [x] P2-20. Запрет bare-формы generic-структуры в value-позиции

Срез на 2026-11-30. Red-тест
`semantic_tests/cases/96_generic_struct_marker/bare_form_rejected.lm` до фикса
проходил и в `-r`, и в `-build`: `let bad = Vector[i64, 10];` молча создавал
реифицированный тип, `error[192]` отсутствовал.

Причина: `Vector[...]` парсится в `NodeArrayAccess`. В `DeepAnalizer` ветка
`Type_ + isStruct` всё ещё вызывала `buildStructInstance()`, оставшись от
старого синтаксиса; `TypeAnalyzer` такую форму не диагностировал, а `-build`
мог выдать тихий `null`.

Исправление:

- `compiler/core/ErrorBase.cpp`: добавлен `GENERIC_STRUCT_MARKER_REQUIRED`
  (`error[192]`), hint у `STRUCT_GENERIC_ARG_COUNT` (`error[106]`) переписан на
  `Vec:[i64, 8]`;
- `compiler/DeepAnalizer.cpp`: в `NodeArrayAccess` generic-структура без `:` в
  value-позиции теперь даёт `error[192]`;
- `compiler/runtime/Context.cpp`: добавлен `Context::TypeExprGuard` и флаг
  `type_expr_eval`;
- `compiler/runtime/Functions.cpp`, `compiler/DeepAnalizer.cpp`: guard
  установлен на два path-а вычисления type-аннотаций (`evalTypeNode` fallback и
  реификация return-типа при резолве вызова). Bare-форма в `-> Ok[T]` /
  `-> Vec[i64]` сохраняется, структурные литералы `Ok[T]{...}` не затронуты;
- `compiler/TypeAnalyzer.cpp`: статическая диагностика `error[192]` по
  `struct_syms` для `S[...]`;
- `LANG.md` §7.3: указано, что value-форма — только `Vec:[i64, 8]`, а bare
  остаётся в type-аннотациях.

В ходе проверки `95_feature_showcase` сначала упал на `-> Ok[T]`: не был
покрыт прямой `ev(fn.return_type, ret_ctx)` при резолве static `__call__`.
После добавления guard-а на этом вызове регрессия ушла.

Проверка: targeted `96_generic_struct_marker` `10/10`, `13_generics` `4/4`,
`92_generic_colon_marker` `22/22`, `95_feature_showcase` `40/40`, unit-тесты
`6/6`, полный suite `-j 16` → **450 проверок, 450 PASS, 0 FAIL, 0 SKIP**
в `-r` и `-build`, счётчик `[450/450]` сохранён. `lumenc.exe` пересобран,
`git diff --check` — без ошибок. commit/push не выполнялись.

### [x] P2-21. Полный запрет bare-generic синтаксиса: только `Name:[...]`

Срез на 2026-11-30. Требование: `Array[...]` / `Tuple[...]` / `Ok[...]` и др.
больше не являются generic-синтаксисом ни в аннотациях, ни в литералах; bare
`[...]` — всегда индексация. Рабочий синтаксис — `Array:[i64, 3]`,
`Tuple:[i64, str]`, `Ok:[i64]{...}`, `Vector:[i64, 10]`.

Красные тесты до фикса:

- `semantic_tests/cases/97_generic_colon_types/` (6 кейсов × 2 движка):
  `0/12`, все новые кейсы падали;
- `semantic_tests/cases/98_generic_literal_marker/` (2 кейса × 2 движка):
  `2/4` — bare `Box[i64]{...}` молча принимался;

Причины:

- `ASTGenerator::parsePrimaryExpression()` для KEYWORD `Array` / `Tuple`
  возвращал `NodeVariable`, поэтому `:[...]` не поглощался, а следующий `[`
  разбирался как индексация;
- `Context::TypeExprGuard` / `type_expr_eval` скрывали bare-индексацию при
  вычислении type-аннотаций; после удаления guard-а проверка должна работать
  через обычный `typeFromTypeExpr()` / `NodeArrayAccess`;
- `NodeGenericFnValue` для `Box:[i64]{...}` не передавал аргументы в
  `parseStructLiteralBody()`, а `TypeAnalyzer::NodeStructLiteral` не строил
  реифицированный `Type::StructType` из `sl->generics`;
- `TypeAnalyzer` читал размер/элемент кортежа из `container_2`, тогда как
  `Type::TupleType` хранит типы в `container_1`;
- `TypeAnalyzer::NodeArrayAccess` считал, что имя generic-структуры — это
  `Type`, тогда как структуры объявлены как `StructType`; из-за этого `-build`
  не ставил `error[192]` для `Vector[i64, 10]`;
- bare `Name[T]{...}` для generic-структур по-прежнему принимался как
  `NodeStructLiteral` с generics без маркера `:`;

Исправление:

- `compiler/ASTGenerator.cpp`: `parseArrayType(true)` / `parseTupleType(true)`
  поглощают `:[...]`; `Array`/`Tuple` без маркера — `NodeVariable` +
  `NodeArrayAccess`; `parsePostfixExpression()` передаёт `:[...]` в литерал
  структуры;
- `compiler/core/Nodes/NodeStructLiteral.cpp`: добавлены `colon_marked` и
  `marker_token`;
- `compiler/DeepAnalizer.cpp`, `compiler/TypeAnalyzer.cpp`: bare generic в
  аннотации, value-позиции и литерале даёт `error[192]`; реификация generic-
  структуры вынесена в `genericStructType()`; исправлены контейнеры кортежа;
- `compiler/runtime/Context.cpp`, `compiler/runtime/Functions.cpp`: удалены
  `TypeExprGuard` / `type_expr_eval`;
- `compiler/core/ErrorBase.cpp`: текст `error[192]` обобщён на `Generic type`;
- `compiler/CodeGenerator.cpp`: поддержка `NodeGenericFnValue` и
  реифицированных имён structural type;
- мигрированы все старые использования в `semantic_tests/cases` (39 файлов,
  58 замен) и примеры в `LANG.md`; ожидаемые строки вывода (`// | Array[...]`)
  оставлены — это форма печати типа, а не исходный синтаксис.

Проверка: targeted `97` `12/12`, `98` `4/4`, `96` `10/10`, `13_generics`
`4/4`, `92_generic_colon_marker` `22/22`, `95_feature_showcase` `40/40`,
unit-тесты `6/6`; полный suite `-j 16` → **466 проверок, 466 PASS,
0 FAIL, 0 SKIP** в `-r` и `-build`, счётчик `[n/m]` сохранён. `lumenc.exe`
пересобран, `git diff --check` — без ошибок. commit/push не выполнялись.

### [x] P2-22. Псевдоним generic-типа как конструктор structs в `-build`

Срез на 2026-11-30. Пользовательский пример:

```lumen
struct[T, SIZE: i64 = -1] Vector {
    strict let _array: Array:[T, SIZE];
}
let VectorI = Vector:[i64, 3];
let v1 = VectorI{_array:{1, 2, 4}};
```

Красный тест `semantic_tests/cases/99_type_alias_struct_literal/alias_literal.lm`
до фикса: `-r` PASS, `-build` FAIL — вместо `Vector[i64, 3]` в `typeof(v1)`
печаталось `VectorI` (итог `1/2`).

Причина: в `CodeGenerator` для `NodeStructLiteral` имя бралось из `type_expr`
(переменная `VectorI`), а каноническое имя `Vector[i64, 3]`, выработанное при
эмиссии `Vector:[i64, 3]`, нигде не сохранялось. В `-r` тот же путь уже
разворачивался через `DeepAnalizer::evalTypeExpr()`.

Исправление:

- `compiler/CodeGenerator.cpp`: добавлена карта `typeAliasStructNames`;
  `rememberTypeAlias()` запоминает каноническое имя для `let V = S:[...]`;
  `resolveStructTypeAlias()` применяется и при эмиссии `rt::Box::strct(...)`,
  и при заполнении `varTypeNames` для `let v = V{...}`.

Вне скоупа (зафиксировано отдельно): прямой литерал `Vector:[i64, 3]{...}` и
отсутствие `strict`-проверки длины массива в `-build`.

Проверка: targeted `99` `2/2`, `96` `10/10`, `97` `12/12`, `98` `4/4`,
`13_generics` `4/4`, `92_generic_colon_marker` `22/22`,
`95_feature_showcase` `40/40`, unit-тесты `6/6`; полный suite `-j 16` →
**468 проверок, 468 PASS, 0 FAIL, 0 SKIP** в `-r` и `-build`, счётчик
`[n/m]` сохранён. `lumenc.exe` пересобран, commit/push не выполнялись.

### [x] P2-23. Ложное `error[106]` в LSP для псевдонима generic-struct

Срез на 2026-11-30. Пользовательский пример из P2-22 в `-r`/`-build` работает,
но LSP подчёркивал `VectorI` в `VectorI{_array:{1, 2, 4}}` и выдавал:

```text
error[106]: Struct 'Vector' expects 2 generic argument(s), found 0
```

Красный тест: добавлен `semantic_tests/test_lsp_generic_alias.py`, который
отправляет пример в `lumen-lsp.exe` через JSON-RPC `textDocument/didOpen` и
ожидает пустой `textDocument/publishDiagnostics`. До фикса тест FAIL:
`diagnostics == [{'code': 106, ...}]`; при `deepAnalysis.enable=false` ошибок
не было, то есть дефект был именно в связке static-анализаторов.

Причина: LSP запускает `DeepAnalyzer(symbols_only=true)`, затем `TypeAnalyzer`.
`DeepAnalyzer` разворачивает `let VectorI = Vector:[i64, 3]` и записывает в
`NodeStructLiteral::struct_name` имя `Vector`, но `sl->generics` у литерала
`VectorI{...}` остаётся пустым. `TypeAnalyzer` видел `struct_name == "Vector"`
и вызывал `genericStructType("Vector", {})`, откуда и бралась арность `0`.

Исправление:

- `compiler/TypeAnalyzer.cpp`: в `NodeStructLiteral`, если `sl->generics` пуст,
  но есть `sl->type_expr`, берём уже реифицированный `Type` из
  `infer(sl->type_expr)` и используем его, когда имя совпадает с `struct_name`.
  Прямой литерал `S:[...]{...}` и bare-форма `S[...]{...}` идут по прежним
  путям и не затронуты.

Проверка: новый LSP-тест `1/1 OK`; unit-тесты
`test_pointer_repr`, `test_runner_progress`, `test_cpp_readability`,
`test_lsp_generic_alias` — `7/7 OK`; targeted `96` `10/10`, `97` `12/12`,
`98` `4/4`, `99` `2/2`, `13_generics` `4/4`; полный suite `-j 16` →
**468 проверок, 468 PASS, 0 FAIL, 0 SKIP** в `-r` и `-build`, счётчик
`[468/468]` сохранён. `lumenc.exe` и `lumen-lsp.exe` пересобраны,
`git diff --check` — без ошибок. commit/push не выполнялись.

### [x] P2-24. Статический `__call__` не находился через generic-псевдоним в `-build`

Срез на 2026-11-30. Пользовательский пример с `Ok`, `VecI` и `res?.x`:

- `-r`: `2 / 1`;
- нативный `-build`: `null / null`.

Красные тесты добавлены в
`semantic_tests/cases/100_generic_alias_static_call/`:

- `alias_ctor.lm`: `let VecI = Vec:[i64]; let v = VecI(20, 20);` →
  ожидается `20 / 20`;
- `ok_chain.lm`: полный пример пользователя → ожидается `2 / 1`.

До фикса: `-r` PASS, `-build` FAIL в обоих кейсах (`2 passed, 2 failed`;
реальный вывод `null / null`).

Причина: `let VecI = Vec:[i64]` эмитится как
`rt::Box::struct_type("Vec[i64]")`, а статический `Vec::__call__` регистрируется
в `g_static_methods` под базовым ключом `"Vec"`. `rt::static_call()` искал
перегрузку только по точному имени `"Vec[i64]:: __call__"`, не находил её и
возвращал `Box::null()`. Поэтому `v1`/`v2` становились `null`, деление давало
`null`, `Ok(v)` оборачивало `null`, а `?.` честно печатал `null`. В
интерпретаторе псевдоним разворачивался в `Vec`, поэтому результат был верным.

Исправление:

- `compiler/runtime/lumen_rt.h`: добавлен `base_type_name()` — часть имени до
  первого `[` (`Vec[i64]` → `Vec`, `Ok[?Vec[i64]]` → `Ok`);
- `static_call()` теперь проверяет как точное имя типа, так и базовое имя:
  сначала для назначенного статического callable, затем для таблицы
  зарегистрированных статических методов. Аргументы и сам `owner` при этом не
  подменяются — меняется только ключ поиска перегрузки.

Имя реифицированного типа не изменилось, поэтому P2-19/P2-20/P2-22 затронуты
не были.

Проверка: новый suite `100` `4/4`; targeted `96` `10/10`, `97` `12/12`,
`98` `4/4`, `99` `2/2`, `13_generics` `4/4`, `92_generic_colon_marker` `22/22`,
`95_feature_showcase` `40/40`; unit-тесты `7/7 OK`; полный suite `-j 16` →
**472 проверки, 472 PASS, 0 FAIL, 0 SKIP** в `-r` и `-build`, счётчик
`[472/472]` сохранён. `lumenc.exe` и `lumen-lsp.exe` пересобраны,
`git diff --check` — без ошибок. commit/push не выполнялись.

### [x] P2-25. Struct-generic `T` не виден в return type static-метода generic-структуры

Срез на 2026-11-30. Пользовательский пример:

```lumen
struct[T] Vec {
    strict let x: T;
    strict let y: T;
    static fn __call__(x: T, y: T) -> Vec:[T] : { ret Vec:[T]{x, y}; }
}
let VecI = Vec:[i64];
let v = VecI(20, 20);
eval echo v.x;
```

- `-r` / `-deep` / LSP: `error[73] Undefined variable 'T'` на `Vec:[T]`,
  каскад `error[76]` по полям/вызову;
- `-build`: компилировался и печатал `20`.

Красные тесты добавлены в
`semantic_tests/cases/101_struct_generic_static_return/`:

- `static_call.lm`: `static fn __call__ -> Vec:[T]` через псевдоним `VecI`;
- `static_scope_call.lm`: `Vec:[i64]::make(...) -> Vec:[T]`;
- `static_plain_t.lm`: static-методы возвращают `T` и `?T`.

До фикса: `-r` FAIL во всех трёх кейсах, `-build` PASS (`3 passed, 3 failed`).

Причина: `DeepAnalizer` при декларации методов структуры реифицировал сигнатуры
в `sym_fctx`, где были generic-имена метода, но **не** generic-имена самой
структуры (`T` из `struct[T]`). Дополнительно `executeFunctionCall` привязывал
struct-genericы только для instance-методов (`struct_method_call`) через
`recv_value.T`; для static-вызовов `VecI(...)`, `Vec:[i64]::make(...)`,
`Type.__call__` инстанс-типа в контексте резолва/return-type/body не было, поэтому
`NodeGenericFnValue`/`declTypeNode` не находили `T`.

Исправление:

- `compiler/DeepAnalizer.cpp`, collectMethods: в `sym_fctx` добавляются generic-
  имена структуры (`sym.generics`) как symbolic type/value bindings; после
  реификации return type делается `validateReturnTypeNames(..., sym_fctx)`.
- `executeFunctionCall`: введён `method_inst_type` (reified struct instance type)
  для static struct method calls. Он заполняется для member-call по инстансу,
  `Type(...)`/`Type.__call__`, и scope-resolution `Vec:[i64]::make`. Этот тип
  используется для generic-defaults метода, resolve caller, reify return type и
  call-context тела.
- После ре-реификации return type метода в call-site `fn.reified_ret` обновляется,
  если был `Any`, чтобы последующие проверки ret-типа видели конкретный `Vec[i64]`.

Проверка: новый suite `101` `6/6`; targeted `96` `10/10`, `97` `12/12`,
`98` `4/4`, `99` `2/2`, `100` `4/4`, `13_generics` `4/4`,
`92_generic_colon_marker` `22/22`, `95_feature_showcase` `40/40`; unit-тесты
`7/7 OK`; полный suite `-j 16` → **478 проверок, 478 PASS, 0 FAIL, 0 SKIP** в
`-r` и `-build`, счётчик `[478/478]` сохранён. `lumenc.exe` и
`lumen-lsp.new.exe`/`lumen-lsp.exe` пересобраны, `git diff --check` — без ошибок.
commit/push не выполнялись.

### [x] P2-26. Generic-имена функции не видны в составном return type (`Ok:[?A | B]`)

Срез на 2026-11-30. Пользовательский пример:

```lumen
fn div[A, B](a: A, b: B) -> Ok:[?A | B] : { ... }
```

- `-r` / `-deep`: `error[73] Undefined variable 'A'/'B'` на return type,
  побочный `error[159]` на `?A`;
- `-build`: ошибку не репортил в мини-кейсе, но поведение было несогласованным.

Красные тесты добавлены в
`semantic_tests/cases/102_generic_fn_union_return/`:

- `ok_union_generic.lm`: `fn div[A,B](...) -> Ok:[?A | B]`, возвращает `Ok(a)`,
  проверяет `r.res` и аннотированный `Ok:[?i64 | str]`.
- `array_union_generic.lm` (переформулирован после уточнения): generic-функция
  возвращает `T | U`, результат используется как `i64 | str`.

До фикса: `-r` FAIL (`2 passed, 2 failed`), `-build` PASS.

Причина: `DeepAnalizer` при декларации обычной функции реифицировал сигнатуру в
`func.context`, где generic-имена `A/B/T` не были привязаны. В методах структур
аналогичная проблема уже решалась через `sym_fctx`; для top-level/local функций
символического generic-контекста не было. Дополнительно `evalTypeNode` в
`runtime/Functions.cpp` не умел реифицировать `NodeGenericFnValue` в type-позиции
с видимостью generic bindings (`Ok:[?A|B]`).

Исправление:

- `compiler/DeepAnalizer.cpp`, `NodeFunctionDeclaration`: перед реификацией
  сигнатуры создаётся `sym_fctx`, в него привязываются generic-имена функции как
  symbolic `Type(BASE, name)`; params/ret/constraints и `validateReturnTypeNames`
  выполняются в `sym_fctx`.
- `compiler/runtime/Functions.cpp`, `evalTypeNode`: добавлена ветка
  `NodeGenericFnValue` для type-позиции. Она оценивает маркер в контексте, где
  видны `b`/`gvals` и symbolic generic-имена функции, поэтому `Ok:[?A|B]`
  реифицируется корректно.

Проверка: новый suite `102` `4/4`; targeted `101` `6/6`, `100` `4/4`,
`13_generics` `4/4`, `92_generic_colon_marker` `22/22`; unit-тесты `7/7 OK`;
полный suite `-j 16` → **482 проверки, 482 PASS, 0 FAIL, 0 SKIP** в `-r` и
`-build`, счётчик `[482/482]` сохранён. `lumenc.exe` и `lumen-lsp.exe`
пересобраны, `git diff --check` — без ошибок (только LF→CRLF warnings).
commit/push не выполнялись.

### [x] P2-27. `-r` не репортит error[192] для bare generic в return type, тогда как `-deep`/`-build` репортят

Срез на 2026-12-01. Пользовательский пример:

```lumen
struct[T] Box { strict let v: T; }
fn bad[T](x: T) -> Box[T] : { ret Box:[T]{v:x}; }
```

- `-r`: **нет диагностики** для `Box[T]` в return type — ошибка проглатывается;
- `-deep` / `-build`: `error[192] Generic type 'Box' must be instantiated with ':' — write 'Box:[...]'`.

Красные тесты добавлены в
`semantic_tests/cases/109_generic_diagnostics/bare_generic_return_type.lm`
(`@run: -r`, `@error: 192`).

До фикса: `-r` FAIL (missing error[192]), `-deep`/`-build` PASS.

Причина: `DeepAnalizer::validateReturnTypeNames` не обрабатывала
`NodeArrayAccess` — при реификации сигнатуры функции bare `Box[T]` в return
типе проходил без проверки. `TypeAnalyzer::typeFromTypeExpr` эту проверку
делал (строки 326-338), поэтому `-deep`/`-build` ловили ошибку, а `-r` — нет.

Исправление:

- `compiler/DeepAnalizer.cpp`, `validateReturnTypeNames`: добавлена ветка
  `NodeArrayAccess` — при базовом узле `NodeVariable` с именем generic-структуры
  (или `Array`/`Tuple`) emitting `DEEP_ERRORS::GENERIC_STRUCT_MARKER_REQUIRED`
  (error[192]). Зеркалит проверку в `TypeAnalyzer::typeFromTypeExpr`.

Проверка: новый suite `109` `3/3`; targeted `101` `6/6`, `102` `4/4`,
`103` `8/8`, `104` `8/8`, `105` `8/8`, `100` `4/4`, `13_generics` `4/4`,
`92_generic_colon_marker` `22/22`; unit-тесты `7/7 OK`; полный suite
`-j 16` → **509 проверок, 509 PASS, 0 FAIL, 0 SKIP** в `-r` и `-build`,
счётчик `[509/509]` сохранён. `lumenc.exe` пересобран, `git diff --check`
— без ошибок (только LF→CRLF warnings). commit/push не выполнялись.

### [x] P2-28. Адресуемая индексация: `&arr[i]`, `&self.field[i]`, `ref let r = arr[i]`, `*ptr`

Срез на 2026-12-01. Новая возможность: взять адрес элемента массива/кортежа,
включая элемент поля структуры (`self._box[0]`), создать ref-псевдоним к
элементу, разыменовать указатель на элемент.

До фикса:
- `&arr[i]` — `error[85] Cannot take the address ... not an lvalue` даже когда
  `arr` — переменная (адресуемый l-value);
- `&self.field[i]` — та же ошибка, так как база индексации — `NodeMemberAccess`,
  а не `NodeVariable`;
- `ref let r = arr[i]` — работала только для чтения, запись через `r` не
  распространялась обратно в массив (в некоторых конфигурациях);
- `ref let r = tmp_arr()[0]` / `&tmp_arr()[0]` — не диагностировались как
  обращение к временному объекту.

Красные тесты добавлены в `semantic_tests/cases/111_addressable_index/`:
- `ref_let_array_element.lm` — `ref let r = a[1]; r = 42; echo a[1]` → запись через ref alias распространяется;
- `ptr_array_element.lm` — `let p = &a[0]; *p; *p = 99; echo a[0]` → указатель на элемент, чтение и запись;
- `ptr_const_error.lm` — `const let a; &a[0]` даёт `*const T`, запись через такой указатель — ошибка;
- `ref_let_temp_error.lm` — `ref let r = tmp_arr()[0]` → `error[186]`;
- `addr_temp_error.lm` — `&tmp_arr()[0]` → `error[85]`.

Причина: `NodeUnaryAddressOf` в `DeepAnalizer` не обрабатывал `NodeArrayAccess`
— падение в `ADDRESS_OF_INVALID` (error[85]). Для записи через `*ptr` на элемент
массива не было слотов в трёх проходах присваивания (dry check, commit phase,
NodeBinaryAssignment LHS). Критичный баг: слот хранил `ContextObject* root` и
читал `root->value`, что для `ref self` параметра давало копию значения, а не
живой оригинал — мутации через `*ptr` не достигали владельца.

Исправление:
- `compiler/DeepAnalizer.cpp`: структура `ArrayElemSlot` хранит
  `uint64_t owner_addr` (кучевой адрес владельца — `ContextObject.addr`),
  `std::vector<String> field_path` (путь по полям до массива), `size_t index`;
- `NodeUnaryAddressOf`: новая ветка для `NodeArrayAccess` — ходит по цепочке
  `NodeMemberAccess` до корневой `NodeVariable`, берёт `root->addr` как
  `owner_addr`, регистрирует слот, возвращает `new_pointer(elem_type, slot)`;
- `NodeUnaryDereference` (чтение): проверка `array_elem_slots` перед кучей —
  читает элемент из `RuntimeArray` живого владельца (`heap.get(owner_addr)`);
- `NodeUnaryDereference` (запись, два прохода): проверка `array_elem_slots` —
  пишет элемент через `RuntimeArray::mut()` с copy-on-write, навигация по
  полям через `Value*` (без копирования, чтобы не триггерить COW);
- `NodeBinaryAssignment` LHS `NodeUnaryDereference`: та же проверка
  `array_elem_slots` для записи через `*ptr = v`.

Проверка: новый suite `111` `7/7` (14 проверок с `-r` и `-build`);
targeted `109` `3/3`, `101` `6/6`, `102` `4/4`, `103` `8/8`, `104` `8/8`,
`105` `8/8`, `100` `4/4`, `13_generics` `4/4`, `92_generic_colon_marker`
`22/22`; unit-тесты `7/7 OK`; полный suite `-j 16` → **516 проверок,
516 PASS, 0 FAIL, 0 SKIP** в `-r` и `-build`, счётчик `[516/516]` сохранён.
`lumenc.exe` пересобран, `git diff --check` — без ошибок (только LF→CRLF
warnings). commit/push не выполнялись.

### [x] P2-29. `typeof` generic-структуры в `-build`: `Pair[str, bool]` вместо `Pair[any, any]`

Срез на 2026-12-02. Пользовательский repro:

```lumen
#include "std/Pair.lm"

let p = Pair("Ivan", true);
eval echo typeof(p);
```

- `-r` печатал `Pair[str, bool]`;
- `-build` падал при запуске (exit `3221225477`) с пустым stdout, а на более
  простых инстансах печатал `Pair[any, any]`.

Красные тесты добавлены в `semantic_tests/cases/112_generic_struct_typeof/`:
- `std_pair_typeof.lm` — точный пользовательский случай с `std/Pair.lm`;
- `local_generic_typeof.lm` — две локальные инстанциации generic-структуры
  с разными аргументами.

Оба теста помечены `// @run: both`. До фикса `--filter 112 --mode both`:
2 PASS (`-r`), 2 FAIL (`-build`, пустой stdout / падение).

Причины:
- `TypeAnalyzer` не сохранял symbolic generic-имена при реификации сигнатур:
  `typeFromTypeExpr` сворачивал `T`/`A`/`B` в `any`, поэтому возвращаемый тип
  `Pair:[A, B]` терял фактические аргументы;
- generic-параметры структуры не прокидывались в `fillSummary` и тела методов,
  из-за чего `static fn __call__[A, B](...) -> Pair:[A, B]` резолвился как
  `Pair[any, any]`;
- у `NodeGenericFnValue` не было ветки реификации `S:[T]` в позиции
  возвращаемого типа/значения;
- `NodeFunctionCall` связывал generic-параметры только по аргументам и только
  при `!argv.empty()`: zero-arg вызов `Ok:[i64]()` оставлял `T` несвязанным;
- `fold_struct_typeof` начал сворачивать и значения-типы (`let V = S:[i64, 10]`),
  из-за чего `typeof(V)` переставал быть `StructType`;
- symbolic-типы с одинаковым именем создавались как разные `Type` с разными
  `id`, а `Type::operator==` для `BASE` сравнивает `id` — возврат `T` не
  совпадал с аргументом `T` в проверке `ret`.

Исправление:
- `compiler/TypeAnalyzer.cpp`:
  - `typeFromTypeExpr(Node*, const std::set<String>* symbolic)` сохраняет
    generic-имена как symbolic BASE-типы;
  - `symbolicBaseType` кэширует такие типы по имени — одинаковые `T` теперь
    имеют одинаковый `id`;
  - `genericStructType(..., symbolic)` реифицирует `Name:[...]` с учётом
    symbolic-аргументов; `fillSummary(..., enclosing_generics)` прокидывает
    generic-имена структуры в сигнатуры методов;
  - добавлены ветки `NodeGenericFnValue`, резолв `static __call__` для
    `S:[T](...)`, подстановка `substituteGenerics` в возвращаемый тип;
  - `cur_ret` для функций и методов структур вычисляется с учётом
    `cur_generics` (generic-имена функции + объемлющей структуры);
  - `NodeFunctionCall` сначала связывает явные generic-аргументы вызова
    (`f:[T](...)`, `Ok:[i64]()`), затем — оставшиеся по именам generic-параметров
    в типах аргументов; работает и при нуле аргументов;
  - `StaticValue::is_type_value` отличает значение-тип (`Vector:[i64, 10]`) от
    инстанса: `typeof` инстанса сворачивается в реифицированный тип, а
    `typeof(VectorI)` остаётся `StructType`.
- Регрессии, найденные полным прогоном и исправленные в этом же срезе:
  `104/ret_nested_generic_struct.lm` (`Ok:[Box:[T]]`), `91` и `95`
  (`Ok:[i64]()`), `96/alias_type_values.lm` (`typeof(VectorI)`).

Проверка: `112` `4/4`, `101` `6/6`, `102` `4/4`, `104` `8/8`, `91_feature`
`22/22`, `95_feature` `40/40`, `96_generic` `10/10`; unit-тесты `7/7 OK`;
полный suite `-j 16` → **520 проверок, 520 PASS, 0 FAIL, 0 SKIP** в `-r` и
`-build`, счётчик `[520/520]` сохранён. Ручной repro с `std/Pair.lm`:
`-r` и `-build` оба печатают `Pair[str, bool]`. `lumenc.exe` пересобран.
`git diff --check` по изменённым файлам чист; единственные замечания —
trailing whitespace в `std/Pair.lm` (пользовательские изменения, не трогали).
commit/push не выполнялись, `--clean-cpp` не запускался.

### [x] P2-30. `Tuple:[A, B]{...}` и немедленная проверка записи через указатель на элемент кортежа

Срез на 2026-12-06. Пользовательский repro: generic-структура `Pair:[A, B]`
с полем `_box: Tuple:[A, B]`, метод `ptr_to` возвращает `&self._box[index]`,
и запись `*a = 10` при `Pair:[str, bool]` должна падать **на самом
присваивании**, а не позже в `ret self._box[0]`.

Добавлены red-тесты `semantic_tests/cases/113_tuple_typed_ctor/` (все
`// @run: both`):

- `tuple_typed_ctor_basic.lm` — `Tuple:[str, bool]{"Ivan", true}`, доступ по
  индексам;
- `tuple_typed_ctor_bad_element.lm` — несовместимый элемент конструктора;
- `tuple_typed_ptr_write_error.lm` — `let a = &p[0]; *a = 10` для
  `Tuple:[str, bool]` → `Type mismatch` сразу;
- `tuple_typed_ptr_write_ok.lm` — `*a = "Petr"` для того же слота;
- `generic_pair_ptr_write_error.lm` — тот же сценарий через generic-метод
  `ptr_to` с динамическим индексом.

До фикса: `-r` не репортил `*a = 10` для generic-случая (значение
заменялось на `i64`, ошибка всплывала как `error[98]` на `ret self._box[0]`),
`-build` не репортил ни generic-случай, ни union-указатель. `tuple_typed_ctor`
не существовал как выражение: `Tuple:[...]` без тела оставался type-значением.

Причины:
- `DeepAnalizer` при записи в слот `&self.field[i]` брал **объявленный**
  тип поля (`Tuple:[A, B]`, symbolic `A`/`B`) вместо фактического типа
  значения в куче, поэтому `wt` оставался generic и проверка
  `wt << r.T` не срабатывала;
- `TypeAnalyzer` в `-build` не резолвил статический вызов generic-структуры
  `Pair:[str, bool]::make(...)` (возврат оставался `any`), не разбирал
  `*T` в type-выражении и не проверял `*a = v`, когда `a` имеет тип
  union указателей (`*A | *B`): ветка присваивания смотрела только
  `isPointer()`;
- runtime-тип `&tuple[dynamic_index]` — `*(A|B)`, а объявленный return —
  `*A | *B`; без правила совместимости `ptr_to` не проходил проверку ret.

Исправление:
- `compiler/core/Nodes/NodeTupleType.cpp` + `compiler/ASTGenerator.cpp`:
  `NodeTupleType` получил поля тела конструктора (`items/has_body/
  open_token/close_token`), `parseTupleType` разбирает `Tuple:[...]{...}`.
- `compiler/TypeAnalyzer.cpp`: `Tuple:[...]{...}` выводит tuple-значение с
  поэлементной проверкой; `typeFromTypeExpr` понимает `*T`; статический
  вызов `Struct:[...]::method(...)` резолвится по `struct_syms` с привязкой
  generic-аргументов; при `*a = v` для union указателей цель записи —
  union разыменованных типов; сохранены guards `mentionsGeneric`, чтобы
  symbolic `A`/`B` внутри generic-тела не давали ложных ошибок.
- `compiler/DeepAnalizer.cpp`: при записи в tuple/array слот путь по полям
  берёт фактический `Value::T` (`arr_val->T` / `tv->T`), а не symbolic
  объявление; добавлены/уточнены проверки deref-присваивания в
  `NodeBinaryAssignment` и `writePathValue`; commit-путь использует
  `RuntimeStruct::mut()` для получения неконстантного `Value*`.
- `compiler/core/TypeSystem.cpp`: добавлено правило совместимости
  `*(A|B)` → `(*A|*B)` для возврата `&tuple[dynamic_index]`.
- `compiler/CodeGenerator.cpp`: типизированный tuple-конструктор
  эмитится и в `-build`.

Проверка: `113_tuple_typed_ctor` — `10/10` в `-r` и `-build`; targeted
`111_addressable_index` `7/7`, `21_pointers` `2/2`, `94_pointer_repr`
`10/10`, `95_feature_showcase` `40/40`, `96_generic_struct_marker` `10/10`,
`104_generic_fn_composed_types` `8/8`, `112_generic_struct_typeof` `4/4`;
unit-тесты `7/7 OK`; полный suite `-j 16` → **530 проверок, 530 PASS,
0 FAIL, 0 SKIP** в `-r` и `-build`, счётчик `[n/m]` сохранён.
`lumenc.exe` пересобран. `std/Pair.lm` не изменялся; commit/push не
выполнялись, `--clean-cpp` не запускался. Вне скоупа остаются прямой
литерал `Vector:[i64, 10]{...}`, `strict`-проверка длины массива в
`-build` и borrow-checker/lifetime-энфорсмент.

### [x] P2-31. LSP: ложный `error[164]` при разыменовании указателя из неполной кучи (`symbols_only`)

Симптом: в `main.lm` LSP показывал

```text
code=164  main.lm:17  Cannot dereference a null pointer
```

на `echo *(p+1);`, хотя `lumenc.exe -r -f main.lm` и `-build` выполнялись
без ошибок и печатали `0x1`, `0x2`, `0`, `0`.

Причина:
- LSP включает `da.symbols_only = true` (`lumen-lsp.cpp`), чтобы не
  прокручивать тела циклов вне `eval`; такие циклы помечаются пропущенными
  в `DeepAnalizer`.
- `let p = alloc(4)` — верхний уровень, поэтому цикл внутри `alloc`
  пропускался и ячейки `0x2..` в виртуальной куче не создавались; сам
  `eval { ... }` исполнялся.
- Проверки `addr == 0 || !heap.contains(addr)` (15 мест) трактовали любой
  ненулевой адрес, отсутствующий в частичной куче, как `null`, и давали
  ложный `error[164]`.

Исправление (`compiler/DeepAnalizer.cpp`):
- добавлен флаг `partial_execution`, который ставится при пропуске цикла в
  режиме `symbols_only`;
- добавлен классификатор `classifyAddress()`: `Null` (адрес `0`), `Known`
  (есть в куче), `Unknown` (ненулевой адрес при неполном исполнении);
- все 15 проверок `!heap.contains(...)` переведены на классификатор:
  `Unknown` не даёт диагностику, чтение отдаёт `null`, запись — no-op,
  `heap.get()` для отсутствующего адреса не вызывается; `Null` и `Known`
  работают как раньше. Вне `symbols_only` и при полном heap поведение
  идентично прежнему.

Тесты:
- новый `semantic_tests/test_lsp_partial_heap_deref.py`:
  - указатель из цикла + `*p`/`*(p+1)` в `eval` → диагностик нет;
  - настоящий `*i64 = null` → диагностика остаётся;
  - `*(p+5)` без пропущенных циклов → `error[164]` остаётся.

Проверка: LSP-проба `main.lm` больше не публикует диагностик; unit-тесты
`10/10 OK`; полный suite `-j 16` → **530 проверок, 530 PASS, 0 FAIL,
0 SKIP** в `-r` и `-build`, счётчик `[n/m]` сохранён. `lumenc.exe` и
`lumen-lsp.exe` пересобраны. Commit/push не выполнялись, `--clean-cpp` не
запускался; `std/` не изменялся.

### [x] P2-32. `-p`: остановка конвейера после препроцессора

`-p` (`SAVE_PREPROCESSED_FILE`) уже писал `pp.lm` через
`stringFromTokens(result)`, но продолжал AST/semantic/deep-анализ и мог
печатать их диагностики.

Изменение (`lumenc.cpp`):
- сразу после записи `pp.lm` при `-d` печатается сводка стадий Lexer и
  Preprocessor, затем `error_container.viewError()` и `return 0`;
- AST, семантический и глубокий анализ при `-p` не запускаются;
- `-p` совместим с `-t`: оба дампа (`tokens.txt`, `tokens_p.txt`) пишутся
  до выхода.

Help (`compiler/utils/ArgParser.cpp`): `-p` теперь описан как
`Emit preprocessed source to pp.lm and stop`.

Проверка: `lumenc.exe -f outlib.lm -p -d` печатает только стадии Lexer и
Preprocessor, создаёт `pp.lm` и завершается с кодом 0; обычный запуск
(`-types -d`) по-прежнему проходит все стадии. `lumenc.exe` пересобран
(clang++), commit/push не выполнялись.

### [ ] P2-33. Native не воспроизводит runtime-диагностики типов и операторов

Во всех примерах `-r` выдаёт `ExecutableError` и продолжает выполнение, native
молча возвращает значение:

| выражение | `-r` | native |
|---|---|---|
| `"n: " + 5`, `"x" + 42` | `error[72]` | `n: ` / `x` (число отброшено) |
| `42 + "x"` | `error[72]` | `null` |
| `true + 1`, `null + 1` | `error[72]` | `null` |
| `sizeof(5)`, `sizeof(true)`, `sizeof(1.5)`, `sizeof(S{})` | `error[172]` | `null` |
| `S{} == S{}` | `error[81]` | `false` |
| `{1,2} == {1,2}`, `!{1,2} == !{1,2}` | `error[81]` | `false` |
| `a["0"]` (массив) | `error[157]` | `null` |
| `null as i64` | `error[165]` | `0` |

Проверка `as` в native непоследовательна: `null as bool` даёт ошибку компиляции
`error[165]`, а `null as i64` — нет. Нужно привести native к диагностикам `-r`
(или явно задокументировать ослабление). **Требует исправления.**

### [ ] P2-34. `assert` в native аварийно завершает процесс

```lumen
echo "before";
assert 1 == 2, "boom";
echo "after";
```

- `-r`: `error[127]` с пометкой `[warning]`, печатает `before`/`after`, код
  возврата 0.
- native: `before`, `assertion failed (boom)`, аварийное завершение
  (`rc=-1073740791`).

Нужно определить единую семантику: предупреждение с продолжением или abort с
кодом возврата. **Требует исправления.**

### [ ] P2-35. `char++`: native без `error[181]`, оба движка портят значение

```lumen
let c = 'a';
c++;
echo typeof(c);  // -r: Null        native: Null
echo c;          // -r: null        native: null
echo c as i64;   // -r: error[165]  native: 0
```

`-r` дополнительно выдаёт `error[181]` «Implicit arithmetic on 'char' is not
allowed», native молчит. При этом оба движка обнуляют `c` в `Null` вместо
сохранения `char`; документированное поведение — ошибка без изменения значения.
**Требует исправления в обоих движках.**

### [ ] P2-36. Вызов сохранённой лямбды: `-r` не поддерживает, native работает

```lumen
let d = lambda(v: i64) -> i64 : { v * 2 };
echo typeof(d);  // -r: Null; native: (Function[](i64) -> i64)
echo d(21);      // -r: error[95] Call attempted on a value of type 'Null'; native: 42
```

`keywords/lambda.md` прямо утверждает, что вызов сохранённой лямбды в рантайме
не поддерживается. Нужно либо дореализовать `-r`, либо обновить документацию
под native. **Требует исправления/решения.**

### [x] P2-37. strict-ошибка поля generic-структуры указывает на объявление, а не на литерал

```lumen
fn get_struct(T) -> StructType : {
    struct Test { strict let val: T; }
    ret Test;
}
let test_f = get_struct(f64);
let obj = test_f{val: 3};   // ошибка должна указывать сюда
```

`-r` относил `Type mismatch in 'strict' declaration` к токену `val` в объявлении
поля (строка `strict let val: T`), хотя `T` там ещё не конкретизирован; native
печатал runtime-ошибку вообще без позиции.

Исправлено (2026-12-13). `DeepAnalizer::materializeStruct` использует токен
инициализатора поля (`StructFieldInit::token`), если поле задано в литерале, и
токен объявления только для дефолтов. `rt::strct_typed` принимает
`file`/`line`/`col`; `CodeGenerator` передаёт позицию `{`-токена литерала
(1-based строка), native-сообщение получает `(at file:line:col)`.

Тесты: `122_generic_factory_struct/factory_strict_mismatch_site.lm` (позиция
`:14:` и отсутствие вины объявления, `both`), `factory_strict_ok.lm`
(strict-поля принимают точные типы, `both`). Проверено: набор 14/14, полный
suite 616/616 (дважды подряд), LSP 12/12, probe сниппета: `-r` → `:14:18`,
native → `:14:17`.

### [x] P2-38. `-c`/`-build` не запускают кодогенерацию при value-зависимой ошибке анализа

```lumen
fn get_struct(T) -> StructType : {
    struct Test { strict let val: T; }
    ret Test;
}
let test_i = get_struct(i64);
let test_f = get_struct(f64);
let obj1 = test_i{val: 10};
let obj2 = test_f{val: 3};   // strict-ошибка
```

Обычная сборка запускала только `TypeAnalyzer`, который видит у `test_f` лишь
`StructType` и не разворачивает generic-фабрику. `strict`-несовпадение
обнаруживалось только интерпретатором (`-r`/`-deep`) и в LSP, а `-c`/`-build`
молча создавали `.cpp`/`.exe` с runtime-ошибкой.

Исправлено (2026-12-13). После type-анализа, только для `-c`/`-build` и только
при отсутствии hard-ошибок, `lumenc.cpp` строит одноразовый AST из уже
препроцессированных токенов и прогоняет `ASTDeepAnalyzer` с
`symbols_only = true` — тот же режим, что у LSP. Hard-диагностики прохода
переносятся в общий `ErrorContainer`; предупреждения и `error[130]`
(исчерпан бюджет `eval`) игнорируются. Существующий guard `hard_errors == 0`
после этого не запускает кодогенерацию. Одноразовый AST не меняет узлы
основного дерева, поэтому вывод `CodeGenerator` не изменился.

Ограничение: `symbols_only` не исполняет тела циклов, поэтому проверка остаётся
best-effort — ошибки, достижимые только внутри цикла, по-прежнему ловятся в
рантайме. `-r`, `-deep`, `-noanalize`, предупреждения и exit-коды не менялись.

Тесты: новый `semantic_tests/test_compile_abort_on_analysis_error.py` (сниппет
выше: `-build`/`-c` печатают ошибку на строке литерала и не создают
`.exe`/`.cpp`; валидный вариант собирается и печатает
`10/i64/3.500000/f64`); `122_generic_factory_struct/factory_strict_mismatch_site.lm`
и `factory_strict_mismatch_build.lm` теперь требуют отсутствия `runtime error:`
и `Finished`; `121_null_deref_guard/read_typed_null.lm` и `write_typed_null.lm`
переведены с ожидания runtime-сообщения на compile-time диагностику
(`cannot be applied to type 'Null'`), runtime-guard остаётся покрыт
`*_literal_null.lm`. Проверено: новый pytest 3/3, набор 121 — 8/8, набор 122 —
14/14, полный suite 616/616, LSP 12/12; probe сниппета: `-build`/`-c` →
`:14:18`, `.exe`/`.cpp` не созданы, `-r` печатает те же `10/i64/3/f64`.

---

## P3 — документация и общие дыры

### [ ] P3-1. `keywords/for.md`: примеры C-стиля `for` без завершающей `;`

`keywords/for.md:15`:

```lumen
for (strict let i: auto = 0; i < 10; i = i + 1) {
```

Парсер требует `;` после шага: `error[38] Expected ')', but found ...`. Рабочий
вариант — `for (...; i = i + 1;) {`; то же для примеров с `i += 1`.
**Требует исправления документации.**

### [ ] P3-2. `keywords/lambda.md` устарел и содержит опечатку

- утверждение «вызов сохранённой лямбды в рантайме пока не поддерживается» не
  соответствует native (см. P2-36);
- в примере `let f: Func = twiceork;` — опечатка вместо `twice`.

**Требует исправления документации.**

### [ ] P3-3. Общая дыра: обычная аннотация `let x: T` не проверяется

```lumen
let x: i64 = "s";
echo x;
```

И `-r`, и native печатают `s` без диагностики; `typeof(x)` остаётся `str`.
При этом `let x: i32 = 10` документированно сужает литерал. Нужно либо запретить
несовместимый тип, либо явно задокументировать, что обычная аннотация —
подсказка, а точную проверку даёт только `strict`. **Требует
исправления/решения.**

---

## Полезные ссылки

- `compiler/CodeGenerator.cpp` — кодогенерация, TBD-заглушки, ref-логика.
- `compiler/runtime/lumen_rt.h` — `Box`/`T_REF`/`T_REFI`, `refi_cell`, `refpath`,
  `refindex_cell`, `refindex_path`, `setref_dispatch`.
- `compiler/plan/references-plan.md` — правила `ref`.
- `compiler/plan/transpilation-cpp.md` — §14 `out`, §19 `NodeLambda`.
- `compiler/core/TypeSystem.cpp:214` — `Type::operator==`.
- `std/Dict.lm`, `std/String.lm`, `std/Pair.lm`, `keywords/Func.md`.

### [x] P2-39. Единый синтаксис doc-комментариев и документация переменных
- **Описание:** Док-комментарии унифицированы до канонических форм /*? ... ?*/ (многострочный) и //? ... (однострочный/серия). Старые формы //! и обычный /* ... */ больше не считаются документацией (строгий режим, подтверждён пользователем). Переменные (let, глобальные/локальные) и поля структур теперь поддерживают doc-комментарии по тем же правилам, что и функции/структуры/enum.
- **Компонент:** Compiler / AST / DeepAnalizer / LSP / Solar Editor
- **Статус:** Исправлено
- **Решение:** ASTGenerator::docCommentAbove() переписан: принимает только //? и /*? ... ?*/, снимает маркеры, требует смежности (без пустой строки) и игнорирует хвостовые комментарии после кода. NodeVariableDeclaration получил doc_comment, парсер заполняет его от токена let; ContextObject и StructFieldDef/анализатор пробрасывают doc для переменных и полей. LSP добавляет doc в hover для глобальных/локальных переменных и полей структур (docCommentAboveToken + ppendDocBlock), completion docs подтягиваются через hover/resolve. Solar: //? и /*? ... ?*/ подсвечиваются как QuestionComment и в lumen_lang.py, и в fallback semantic_lexer.py; //! и обычный /* */ остались обычными комментариями. Doc-блоки в std/*.lm/std/Stream/*.lm переведены на канонический /*? ... ?*/.
- **Тест:** semantic_tests/test_lsp_variable_doc_hover.py, semantic_tests/test_solar_doc_comment_styles.py; полный прогон semantic_tests/run_semantic_tests.py -j 16 (616/616), pytest semantic_tests -k lsp -q (20 passed).
