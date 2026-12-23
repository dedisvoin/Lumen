# #break
---

Прерывает выполнение ближайшего препроцессорного цикла `#while` или `#foreach`.

- Синтаксис: `#break` или `#break;`
- Допустим только внутри `#while`/`#foreach`, иначе ошибка `PP_BREAK_OUTSIDE_LOOP` (214).

```lumen
#counter I = 0;
#while (1) {
    #inc I;
    #if (#get_counter(I) == 3) { #break }
}
```
