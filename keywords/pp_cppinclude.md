# #cppinclude
---

Подключает C++-заголовок/рантайм для связывания с `extern fn`.

- Синтаксис: `#cppinclude "path.cpp"` (или `.h`)
- Используется для подключения C++-реализаций, вызываемых из Lumen через
  `extern fn`.

```lumen
#cppinclude "std/Stream/_Iostream.cpp"
extern fn readln(msg: str) -> str;
```
