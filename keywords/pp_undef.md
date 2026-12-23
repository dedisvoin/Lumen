# #undef
---

Снимает ранее объявленный `#define` или `#macro`.

- Синтаксис: `#undef NAME`
- Если имя не было объявлено — ошибка `UNDEF_NOT_DEFINED`.

```lumen
#define DEBUG = 1;
#undef DEBUG
```
