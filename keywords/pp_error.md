# #error
---

Выдаёт ошибку препроцессора и останавливает успешную компиляцию на этапе препроцессинга.

- Синтаксис: `#error "message"` или `#error message;`
- Полезно для проверки аргументов макросов и feature-guard’ов.

```lumen
#ifndef OS
#error "OS is not defined"
#endif
```
