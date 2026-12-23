# #ifdef
---

Условная компиляция: блок раскрывается, если имя объявлено через `#define` или
`#macro`.

- Синтаксис: `#ifdef NAME { ... } [#elifdef NAME { ... }] [#else { ... }]`
- Ветки могут содержать любые директивы и код.

```lumen
#define DEBUG = 1;
#ifdef DEBUG {
    outln("debug");
} #else {
    outln("release");
}
```
