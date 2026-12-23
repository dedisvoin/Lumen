# #defined
---

Проверяет, объявлено ли имя как `#define` или `#macro`. Используется внутри условий `#if`/`#elif`/`#while`.

- Синтаксис: `#defined(NAME)` (также допускается `defined(NAME)`)
- Возвращает `1`, если имя определено, иначе `0`.

```lumen
#define DEBUG = 1;
#if (#defined(DEBUG)) { outln("debug"); }
```
