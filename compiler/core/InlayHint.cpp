#pragma once
#include "../utils/Strings.cpp"

// Инлайн-хинт редактора: позиция (строка/символ) и текст метки.
// Общий тип для двух движков:
//   • ASTDeepAnalyzer (интерпретатор) — типы `auto` и значения `echo`;
//   • TypeAnalyzer (статика)        — выведенные типы без исполнения.
enum class InlayKind { Type = 1, Parameter = 2 };

struct InlayHintData {
    int line;
    int character;
    String label;
    InlayKind kind = InlayKind::Type;
};
