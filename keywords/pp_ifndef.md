# #ifndef
---

Обратная условная компиляция: блок раскрывается, если имя НЕ объявлено.

- Синтаксис: `#ifndef NAME { ... } [#elifdef NAME { ... }] [#else { ... }]`
- Часто используется вместе с `#define` как include guard.

```lumen
#ifndef MY_LIB {
    #define MY_LIB = 1;
    // тело библиотеки
}
```
