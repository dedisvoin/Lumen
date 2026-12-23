# #continue
---

Переходит к следующей итерации ближайшего препроцессорного цикла `#while` или `#foreach`.

- Синтаксис: `#continue` или `#continue;`
- Допустим только внутри `#while`/`#foreach`, иначе ошибка `PP_CONTINUE_OUTSIDE_LOOP` (215).

```lumen
#counter I = 0;
#while (#get_counter(I) < 5) {
    #inc I;
    #if (#get_counter(I) == 2) { #continue }
    I
}
```
