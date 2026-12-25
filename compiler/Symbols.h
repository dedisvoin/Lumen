#pragma once
#include "runtime/Functions.cpp"

// =========================== структуры ====================================
// Метаданные объявленной структуры (заполняются при NodeStructDeclaration,
// используются при материализации литералов и вызове методов).

struct StructFieldDef {
    String name;
    Token token;
    Node* type_node = nullptr;      // тип поля (nullptr = auto)
    Node* default_node = nullptr;   // дефолт-значение (nullptr = обязательное поле)
    ContextObject::Modifiers mods;
    String doc_comment;
};

struct StructSymbol {
    String name;
    Token name_token;
    std::vector<GenericParam> generics;
    std::vector<StructFieldDef> fields;
    std::map<String, FunctionContainer> methods;   // методы (перегрузки по имени)
    Context decl_context;                          // лекс-окружение декларации (для дефолтов)
    Token decl_token;
    // имена static-полей (регистрируются как переменные в decl_context)
    std::vector<String> static_fields;
    // узел-декларация: повторное исполнение того же узла (структура внутри функции,
    // вызванной многократно) не считается переопределением
    Node* decl_node = nullptr;
    // `final struct X {}` — передекларация такой структуры запрещена
    bool final = false;

    // Локальная структура внутри generic-функции получает неявные
    // type-параметры объемлющего кадра (`fn f(T) { struct X { let v: T; } }`).
    // Они не пишутся в тексте `X`, но несут конкретную специализацию в типе.
    bool is_implicit_generic(const GenericParam& gp) const {
        return std::find(gp.modifiers.begin(), gp.modifiers.end(), String(U"implicit"))
               != gp.modifiers.end();
    }

    // голый 'T' и 'T: Type' — тип-параметр; 'N: i64' — value-параметр
    bool is_type_generic(const GenericParam& gp) const {
        if (gp.type && gp.type->type == NodeTypes::NodeVariable)
            return static_cast<struct NodeVariable*>(gp.type)->name == "Type";
        return true;
    }
    bool has_field(const String& name) const {
        for (const auto& f : fields)
            if (f.name == name) return true;
        return false;
    }
    const StructFieldDef* field_def(const String& name) const {
        for (const auto& f : fields)
            if (f.name == name) return &f;
        return nullptr;
    }
};

// C++-стиль enum: набор именованных констант (последовательные целые).
// Варианты живут как переменные в enum_context — доступ через `Name::var`.
struct EnumSymbol {
    String name;
    Token name_token;
    Token decl_token;
    Context enum_context;   // вариант -> ContextObject{ EnumType(name), index }
    Node* decl_node = nullptr;
};
