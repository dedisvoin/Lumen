# Func
---

Тип callable-значения. Голый `Func` означает **любой вызываемый объект**:

- функцию-значение (`sum`, `div`, замыкание, поле структуры с типом `Func`);
- объект структуры, у которой реализован метод `__call__`.

```lumen
fn call(f: Func) -> auto : {
    ret f(10, 20);
}

fn sum(a, b) : ret a + b;
fn div(a, b) : ret a / b;

eval echo call(sum);  // 30
eval echo call(div);  // 0
```

Структура с `__call__` передаётся точно так же:

```lumen
struct Adder {
    fn __call__(self, a, b) : ret a + b;
}

let add = Adder{};
eval echo call(add);  // 30
```

`strict let f: Func = 10;` — ошибка: число не является callable.

Для точной сигнатуры сохраняется подробная форма:

```lumen
let g: Func[](i64, i64) -> i64 = sum;
echo g(1, 2);
```
