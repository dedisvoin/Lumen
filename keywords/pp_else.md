# #else
---

Ветка «иначе» для условных директив препроцессора.

- Используется внутри `#ifdef`/`#ifndef`/`#if`: `#if (<cond>) { ... } #else { ... }`
- Выполняется, когда ни одна предыдущая ветка (`#ifdef`/`#ifndef`/`#elifdef`/`#if`) не сработала.

```lumen
#ifdef DEBUG {
    outln("debug");
} #else {
    outln("release");
}
```
