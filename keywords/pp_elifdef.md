# #elifdef
---

Ветка «иначе если определено» внутри `#ifdef`/`#ifndef`.

- Синтаксис: `#ifdef A { ... } #elifdef B { ... } #else { ... }`
- Проверяет следующее имя, если предыдущие ветки не сработали.

```lumen
#ifdef LINUX { let os = 1; }
#elifdef WIN { let os = 2; }
#else { let os = 0; }
```
