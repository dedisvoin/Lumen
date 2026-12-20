#include "ASTGenerator.cpp"

#include "core/Tokens.cpp"
#include "core/ErrorBase.cpp"
#include "core/TypeSystem.cpp"
#include "core/InlayHint.cpp"

#include <cstdlib>
#include <cstdio>
#include <map>
#include <set>
#include <vector>

// TypeAnalyzer — тип-ориентированный анализ БЕЗ исполнения кода.
//
// Задача (см. compiler/plan/type-only-analysis.md): заменить обязательный
// проход-интерпретатор (ASTDeepAnalyzer) статическим выводом типов, чтобы
// большие циклы и рекурсия не «подвешивали» компиляцию и редактор.
//
// M0 — каркас + публичный интерфейс (совпадает с ASTDeepAnalyzer:
//      resolved_calls / local_types / inlay_hints / aborted / operator()).
// M1 — абстрактный домен StaticValue + вывод типов выражений (литералы,
//      переменные, арифметика, сравнения, логика, приведение, массивы).

// «Статическое значение» = тип + свойства места. Значения (конкретные
// константы, куча, ref) на этом этапе не моделируются.
static bool isTypeValue(const Type& t) {
    if (t == Ty::Type_) return true;
    if (t.type == TypeType::BASE && t.name == "StructType") return true;
    if (t.type == TypeType::BASE && t.name == "TypeStruct") return true;
    if (t.type == TypeType::BASE && t.name == "Type") return true;
    if (t.isStruct() && !t.name.empty()) return true;
    if (t.type == TypeType::ARRAY) return true;
    if (t.type == TypeType::UNION) return true;
    if (t.is_any) return true;
    return false;
}

struct StaticValue {
    Type type      = Ty::Any;   // выведенный (текущий) тип
    Type declared_type = Ty::Any; // объявленный тип: меняется только при объявлении
    bool has_declared_type = false;
    bool explicit_declared_type = false; // annotate was written (`let x: T`), not inferred
    bool is_const  = false;     // известно ли значение на этапе компиляции
    bool is_lvalue = false;     // присваиваемое место (для CONST_ASSIGN, M5)
    bool is_ref    = false;     // живая ссылка (для VALUE_RETURNS_REF, M5)
    bool nullable  = false;     // может быть null
    bool dynamic   = false;     // тип не выводится (Any/union) → runtime-dispatch
    bool is_type_value = false; // значение-тип (`Vector:[i64, 10]`), а не инстанс

    // M5: объявленные модификаторы неизменяемости. Запись в такую переменную —
    // CONST_REASSIGNED (91) / FINAL_REASSIGNED (82). НЕ путать с `is_const`
    // (последний означает «значение известно на этапе компиляции»).
    bool immutable = false;     // `const`
    bool final_decl = false;    // `final`

    // M9: объявленные модификаторы (strict/final/static/ref/private/...).
    // Нужны для `mod(expr, modifier)` — кодоген берёт результат из узла NodeMod.
    std::vector<String> mods;

    bool isAny() const { return type.is_any || type.is_auto; }
};

inline void setDeclared(StaticValue& v, const Type& t) {
    v.declared_type = t;
    v.has_declared_type = true;
}

// Аналог modifierFlag() интерпретатора: есть ли у объявления модификатор `name`.
// `public` истинно при отсутствии `private` (как в интерпретаторе).
inline bool hasModFlag(const std::vector<String>& mods, const String& name) {
    bool priv = false;
    for (const auto& m : mods) if (m == "private") { priv = true; break; }
    if (name == "public") return !priv;
    for (const auto& m : mods) if (m == name) return true;
    return false;
}

// Mirror StructSymbol::is_type_generic(): bare `T` and `T: Type` are type
// params; `N: i64` is a value param. Defaults come from the same declaration.
static bool genericParamIsType(const GenericParam& gp) {
    if (!gp.type) return true;
    if (gp.type->type != NodeTypes::NodeVariable) return false;
    return static_cast<struct NodeVariable*>(gp.type)->name == String("Type");
}

static bool staticIntLiteral(Node* n, long long& out) {
    while (n && n->type == NodeTypes::NodeModifier)
        n = static_cast<struct NodeModifier*>(n)->node;
    while (n && n->type == NodeTypes::NodeScope)
        n = static_cast<struct NodeScope*>(n)->node;
    if (!n) return false;
    if (n->type == NodeTypes::NodeNumber) {
        auto* num = static_cast<struct NodeNumber*>(n);
        if (num->is_integer) { out = static_cast<long long>(num->int_value); return true; }
        return false;
    }
    if (n->type == NodeTypes::NodeUnaryMinus) {
        long long inner = 0;
        if (staticIntLiteral(static_cast<struct NodeUnaryMinus*>(n)->node, inner)) {
            out = -inner;
            return true;
        }
    }
    return false;
}

struct TypeAnalyzer {
    AbstractTreeT ast;
    ErrorContainer& error_container;

    // Публичный контракт — как у ASTDeepAnalyzer.
    std::map<Node*, Node*> resolved_calls;
    std::map<unsigned long long, Type> local_types;
    std::vector<InlayHintData> inlay_hints;
    bool aborted = false;

    // M8: top-level `eval { ... }` блоки, собранные collect-проходом. По ним
    // lumenc/LSP поднимают интерпретатор (см. §11.5 плана).
    std::vector<Node*> eval_blocks;

    // стек областей видимости (верх — back())
    std::vector<std::map<String, StaticValue>> scopes;

    // Function summaries (M4): имя функции -> список перегрузок с типами
    // параметров и объявленным типом возврата. Заполняется пред-проходом по
    // объявлениям, поэтому вызовы резолвятся независимо от порядка в файле.
    struct ParamSummary {
        Type type = Ty::Any;      // объявленный тип (Any, если generic/auto)
        bool is_generic = false;  // параметр — имя generic-параметра функции
        bool is_auto = false;     // `auto`/отсутствие типа/невыводимый тип
        bool has_default = false; // есть значение по умолчанию
    };
    struct FnSummary {
        Node* decl = nullptr;     // NodeFunctionDeclaration* (служит значением resolved_calls)
        std::vector<ParamSummary> params;
        Type ret = Ty::Any;       // объявленный `-> T`
        bool ret_known = false;   // `ret` валиден (не Any/auto)
        bool is_static = false;   // метод структуры, объявлен `static fn`
        bool returns_ref = false; // `-> ref T`: результат — живая lvalue-ссылка
        Type callable = Ty::Any;  // D06: тип значения функции (для typeis)
    };
    std::map<String, std::vector<FnSummary>> fn_summaries;

    // Символ структуры: типы полей (в т.ч. static) + методы по имени.
    struct StructSym {
        std::map<String, Type> fields;
        std::map<String, std::vector<String>> field_mods;   // M9: модификаторы поля
        std::map<String, std::vector<FnSummary>> methods;
        std::vector<GenericParam> generics; // для `S:[T, N]` в value-позиции
        bool has_generics = false;   // generic-структура: методы/__call__ не резолвим
    };
    std::map<String, StructSym> struct_syms;

    // P2-13: имена, которые легально стоят слева от `::` (enum/namespace),
    // но не являются ни переменными, ни структурами, ни функциями.
    std::set<String> known_scope_roots;
    std::set<String> namespace_roots;  // D09: typeis(N) == Namespace
    std::set<String> enum_roots;       // D08: enum-имена и их варианты
    std::map<String, std::set<String>> enum_variants;

    // M9: имена ref-параметров текущей функции (`ref arg`) — для `mod(x, ref)`,
    // который в интерпретаторе становится динамическим (читает mods значения).
    std::set<String> cur_ref_params;

    // M5: диагностики. `diagnosed` — чтобы не дублировать на один узел (infer
    // может вызываться многократно). `cur_ret*` — объявленный возврат текущей
    // функции (для RETURN_TYPE_MISMATCH).
    std::set<Node*> diagnosed;
    Type cur_ret = Ty::Any;
    bool cur_ret_known = false;
    // Generic-имена текущей функции и объемлющей структуры: в теле `T`
    // остаётся symbolic BASE-типом, а не сворачивается в any.
    std::set<String> cur_generics;

    // M9: анализ тел методов структур (ради аннотаций mod/typeof) ведётся в
    // режиме подавления диагностик — у методов своя область и self, ложные
    // срабатывания недопустимы (гейт кодогена).
    bool suppress_diag = false;

    bool debug_dump = false;   // LUMEN_TYPES: печатать выведенные типы (отладка)

    TypeAnalyzer(AbstractTreeT ast, ErrorContainer& error_container)
        : ast(ast), error_container(error_container) {}

    // ---------- окружение ----------
    void pushScope() { scopes.emplace_back(); }
    void popScope()  { if (!scopes.empty()) scopes.pop_back(); }

    void declare(const String& name, const StaticValue& v) {
        if (scopes.empty()) return;
        scopes.back()[name] = v;
    }

    const StaticValue* lookup(const String& name) const {
        for (auto it = scopes.rbegin(); it != scopes.rend(); ++it) {
            auto f = it->find(name);
            if (f != it->end()) return &f->second;
        }
        return nullptr;
    }

    StaticValue* lookupMutable(const String& name) {
        for (auto it = scopes.rbegin(); it != scopes.rend(); ++it) {
            auto f = it->find(name);
            if (f != it->end()) return &f->second;
        }
        return nullptr;
    }

    // Запись в место: для переменной обновляем её статический тип. Более
    // сложные места (индексы, поля, разыменование) — M5+.
    void assignTo(Node* lval, const StaticValue& v) {
        Node* l = unwrapScope(lval);
        if (l && l->type == NodeTypes::NodeVariable) {
            auto* var = static_cast<struct NodeVariable*>(l);
            if (StaticValue* slot = lookupMutable(var->name)) {
                slot->type = v.type;
                slot->dynamic = v.dynamic || v.type.is_any;
                slot->nullable = v.nullable;
            }
        }
    }

    static const StaticValue* findInStack(
            const std::vector<std::map<String, StaticValue>>& stack,
            const String& name) {
        for (auto it = stack.rbegin(); it != stack.rend(); ++it) {
            auto f = it->find(name);
            if (f != it->end()) return &f->second;
        }
        return nullptr;
    }

    // Слияние значений после ветвления: тип — объединение, const только
    // если const в обеих ветвях, nullable — если хотя бы в одной.
    StaticValue mergeValue(const StaticValue& a, const StaticValue& b) const {
        StaticValue m = a;
        m.type = joinType(a.type, b.type);
        m.is_const = a.is_const && b.is_const;
        m.nullable = a.nullable || b.nullable;
        m.dynamic = a.dynamic || b.dynamic || m.type.is_any;
        return m;
    }

    // Слить изменения пред-существующих переменных из двух прогонов ветвлений.
    // Новые локали, объявленные только в ветви, не переносятся (они вне scope).
    void mergeBranches(
            const std::vector<std::map<String, StaticValue>>& base,
            const std::vector<std::map<String, StaticValue>>& then_s,
            const std::vector<std::map<String, StaticValue>>& else_s) {
        for (size_t lvl = 0; lvl < base.size() && lvl < scopes.size(); lvl++) {
            for (const auto& kv : base[lvl]) {
                const StaticValue* a = findInStack(then_s, kv.first);
                const StaticValue* b = findInStack(else_s, kv.first);
                if (!a) a = &kv.second;
                if (!b) b = &kv.second;
                scopes[lvl][kv.first] = mergeValue(*a, *b);
            }
        }
    }

    // ---------- типы из тип-выражений ----------
    // Внимание: Type::operator== считает Any равным чему угодно, поэтому
    // «встроенное ли имя» проверяем строками, а не сравнением с Ty::Any.
    static bool builtinType(const String& nm, Type& out) {
        if (nm == "i8")  { out = Ty::i8;  return true; }
        if (nm == "i16") { out = Ty::i16; return true; }
        if (nm == "i32") { out = Ty::i32; return true; }
        if (nm == "i64") { out = Ty::i64; return true; }
        if (nm == "f16") { out = Ty::f16; return true; }
        if (nm == "f32") { out = Ty::f32; return true; }
        if (nm == "f64") { out = Ty::f64; return true; }
        if (nm == "bool") { out = Ty::Bool; return true; }
        if (nm == "char") { out = Ty::Char; return true; }
        if (nm == "str")  { out = Ty::Str;  return true; }
        if (nm == "Type") { out = Ty::Type_; return true; }
        if (nm == "TypeStruct") { out = Type(TypeType::BASE, "StructType"); return true; }
        if (nm == "StructType") { out = Type(TypeType::BASE, "StructType"); return true; }
        if (nm == "Null") { out = Ty::Null; return true; }
        if (nm == "Func") { out = Ty::Func; return true; }
        if (nm == "Array") { out = Type::ArrayType(Ty::Any, -1); return true; }
        if (nm == "Tuple") { out = Type::TupleType(std::vector<Type>{}); return true; }
        if (nm == "any")  { out = Ty::Any;  return true; }
        if (nm == "auto") { out = Ty::Auto; return true; }
        return false;
    }
    static bool isBuiltinName(const String& nm) {
        Type t = Ty::Any; return builtinType(nm, t);
    }

    static Node* unwrapScope(Node* n) {
        while (n && n->type == NodeTypes::NodeScope)
            n = static_cast<struct NodeScope*>(n)->node;
        return n;
    }

    // Снять обёртки scope/modifier (модификаторы членов структуры: static и пр.).
    static Node* unwrapMod(Node* n) {
        while (n && (n->type == NodeTypes::NodeScope
                  || n->type == NodeTypes::NodeModifier)) {
            if (n->type == NodeTypes::NodeScope)
                n = static_cast<struct NodeScope*>(n)->node;
            else
                n = static_cast<struct NodeModifier*>(n)->node;
        }
        return n;
    }

    // BASE-тип symbolic generic-имени. Кэшируем по имени: Type::operator==
    // для BASE сравнивает id, а возврат функции и её аргументы приходят из
    // разных мест — без общего id `T` не равен `T` при проверке `ret`.
    static Type symbolicBaseType(const String& name) {
        static std::map<String, Type> cache;
        auto it = cache.find(name);
        if (it != cache.end()) return it->second;
        Type t(TypeType::BASE, name);
        cache.emplace(name, t);
        return t;
    }

    // Тип из узла-выражения типа (`i64`, `bool`, ...). M1: встроенные и struct.
    // `symbolic` — имена generic-параметров (функции/объемлющей структуры),
    // которые в позиции типа надо сохранить как BASE-имена, а не свернуть в any.
    Type typeFromTypeExpr(Node* t, const std::set<String>* symbolic = nullptr) {
        t = unwrapMod(t);
        if (!t) return Ty::Any;
        if (t->type == NodeTypes::NodeVariable) {
            String nm = static_cast<struct NodeVariable*>(t)->name;
            Type out = Ty::Any;
            if (builtinType(nm, out)) return out;
            if (nm == "auto" || nm == "any") return Ty::Any;
            if (nm == "StructType") return Ty::Type_;
            if (symbolic && symbolic->count(nm)) return symbolicBaseType(nm);
            if (auto sit = struct_syms.find(nm); sit != struct_syms.end()) {
                Type st = Type::StructType(nm);
                if (sit->second.methods.count(String(U"__call__"))) st.callable_struct = true;
                return st;
            }
            return Ty::Any;
        }
        // Bare `Name[...]` в аннотации — это индексация, а не тип. Param-тип
        // создаётся только маркером `Name:[...]` (NodeArrayType/NodeTupleType
        // или реифицированный generic-struct).
        if (t->type == NodeTypes::NodeArrayAccess) {
            auto* aa = static_cast<struct NodeArrayAccess*>(t);
            Node* base = unwrapMod(aa->base);
            while (base && base->type == NodeTypes::NodeScope)
                base = unwrapScope(base);
            if (base && base->type == NodeTypes::NodeVariable) {
                const String& nm = static_cast<struct NodeVariable*>(base)->name;
                auto sit = struct_syms.find(nm);
                if (nm == String("Array") || nm == String("Tuple")
                    || (sit != struct_syms.end() && !sit->second.generics.empty())) {
                    addDiag(t, DEEP_ERRORS::GENERIC_STRUCT_MARKER_REQUIRED(
                        aa->token, nm));
                    return Ty::Any;
                }
            }
            return Ty::Any;
        }
        // M9: составные типы — массив, кортеж, union, nullable (?T).
        if (t->type == NodeTypes::NodeArrayType) {
            auto* at = static_cast<struct NodeArrayType*>(t);
            Type elem = typeFromTypeExpr(at->element_type, symbolic);
            int sz = -1;
            if (at->count) {
                Node* c = unwrapMod(at->count);
                if (c && c->type == NodeTypes::NodeNumber) {
                    auto* num = static_cast<struct NodeNumber*>(c);
                    if (num->is_integer) sz = num->int_value;
                }
            }
            return Type::ArrayType(elem, sz);
        }
        if (t->type == NodeTypes::NodeTupleType) {
            auto* tt = static_cast<struct NodeTupleType*>(t);
            std::vector<Type> ts;
            ts.reserve(tt->types.size());
            for (auto* e : tt->types) ts.push_back(typeFromTypeExpr(e, symbolic));
            return Type::TupleType(std::move(ts));
        }
        // `Pair:[A, B]` в позиции типа — StructType с generic-аргументами.
        // Собираем через genericStructType: он выставляет корректную arg_mask
        // (тип/значение) и умеет сохранять symbolic-имена (`A`, `B`).
        if (t->type == NodeTypes::NodeGenericFnValue) {
            auto* gv = static_cast<struct NodeGenericFnValue*>(t);
            Node* base = gv->callee;
            while (base && base->type == NodeTypes::NodeScope)
                base = unwrapScope(base);
            if (base && base->type == NodeTypes::NodeVariable) {
                const String& nm = static_cast<struct NodeVariable*>(base)->name;
                auto sit = struct_syms.find(nm);
                if (sit != struct_syms.end() && !sit->second.generics.empty())
                    return genericStructType(nm, gv->generics, gv, gv->token, symbolic);
            }
            return Ty::Any;
        }
        if (t->type == NodeTypes::NodeBinaryBitwiseOr) {
            auto* b = static_cast<struct NodeBinaryBitwiseOr*>(t);
            Type l = typeFromTypeExpr(b->l_node, symbolic);
            Type r = typeFromTypeExpr(b->r_node, symbolic);
            if (isAnyType(l) || isAnyType(r)) return Ty::Any;
            return l | r;
        }
        // `*T` в позиции типа — указатель (парсер строит NodeUnaryDereference).
        if (t->type == NodeTypes::NodeUnaryDereference) {
            auto* u = static_cast<struct NodeUnaryDereference*>(t);
            Type inner = typeFromTypeExpr(u->node, symbolic);
            if (isAnyType(inner)) return Ty::Any;
            return *inner;
        }
        if (t->type == NodeTypes::NodeUnaryNegation) {
            auto* u = static_cast<struct NodeUnaryNegation*>(t);
            if (u->token.value == "?") {
                Type inner = typeFromTypeExpr(u->node, symbolic);
                if (isAnyType(inner)) return Ty::Any;
                return inner | Ty::Null;
            }
        }
        return Ty::Any;
    }

    // Реифицированный StructType для `Name:[T, N]`. Один источник для
    // value-позиции (NodeGenericFnValue), литерала и type-аннотации.
    Type genericStructType(const String& name, const std::vector<Node*>& gargs,
                           Node* diag_node, const Token& token,
                           const std::set<String>* symbolic = nullptr) {
        auto sit = struct_syms.find(name);
        if (sit == struct_syms.end() || sit->second.generics.empty())
            return Type::StructType(name);
        const auto& params = sit->second.generics;
        if (gargs.size() > params.size()) {
            addDiag(diag_node, DEEP_ERRORS::STRUCT_GENERIC_ARG_COUNT(
                token, name,
                static_cast<long long>(gargs.size()),
                static_cast<long long>(params.size())));
            return Ty::Any;
        }
        std::vector<Type> targs;
        std::vector<long long> vargs;
        uint32_t mask = 0;
        for (size_t i = 0; i < params.size(); ++i) {
            Node* arg = i < gargs.size() ? gargs[i] : params[i].default_value;
            if (genericParamIsType(params[i])) {
                if (!arg) {
                    addDiag(diag_node, DEEP_ERRORS::STRUCT_GENERIC_ARG_COUNT(
                        token, name,
                        static_cast<long long>(gargs.size()),
                        static_cast<long long>(params.size())));
                    return Ty::Any;
                }
                // Symbolic generic-имя (`A` в `Pair:[A, B]`) сохраняем как
                // BASE-тип, чтобы последующая подстановка могла его заменить.
                Node* an = unwrapScope(arg);
                if (symbolic && an && an->type == NodeTypes::NodeVariable
                        && symbolic->count(static_cast<struct NodeVariable*>(an)->name)) {
                    targs.push_back(symbolicBaseType(
                        static_cast<struct NodeVariable*>(an)->name));
                } else {
                    targs.push_back(typeFromTypeExpr(arg, symbolic));
                }
                mask |= (1u << i);
            } else {
                long long val = 0;
                if (!arg || !staticIntLiteral(arg, val)) {
                    addDiag(diag_node, DEEP_ERRORS::STRUCT_VALUE_GENERIC_TYPE(
                        token, params[i].name, String("any")));
                    return Ty::Any;
                }
                vargs.push_back(val);
            }
        }
        Type st = Type::StructType(name, targs, vargs, mask);
        if (sit->second.methods.count(String(U"__call__"))) st.callable_struct = true;
        return st;
    }

    // ---------- function summaries и резолв вызовов (M4) ----------
    // Собираем объявления функций (только top-level, без захода в тела и
    // namespace) в таблицу перегрузок, затем резолвим вызовы и заполняем
    // resolved_calls[call] = NodeFunctionDeclaration* — контракт кодогена.
    // Заполнить сигнатуру из объявления функции (параметры + объявленный `-> T`).
    void fillSummary(FnSummary& s, struct NodeFunctionDeclaration* fd,
                     const std::set<String>* enclosing_generics = nullptr) {
        s.decl = (Node*)fd;
        std::set<String> gnames;
        for (const auto& g : fd->generics) gnames.insert(g.name);
        if (enclosing_generics)
            gnames.insert(enclosing_generics->begin(), enclosing_generics->end());
        for (const auto& p : fd->params) {
            ParamSummary ps;
            ps.has_default = p.default_value != nullptr;
            Node* tn = unwrapMod(p.type);
            if (tn && tn->type == NodeTypes::NodeVariable) {
                String nm = static_cast<struct NodeVariable*>(tn)->name;
                if (gnames.count(nm)) ps.is_generic = true;
                else if (nm == "auto" || nm == "any") ps.is_auto = true;
                else {
                    ps.type = typeFromTypeExpr(tn, &gnames);
                    if (isAnyType(ps.type)) ps.is_auto = true;
                }
            } else {
                ps.is_auto = true;   // нет типа / составной тип — не резолвим по нему
            }
            s.params.push_back(ps);
        }
        Type rt = typeFromTypeExpr(fd->return_type, &gnames);
        if (!isAnyType(rt)) { s.ret = rt; s.ret_known = true; }
        s.returns_ref = fd->returns_ref;
        std::vector<Type> ps;
        for (const auto& p : s.params) ps.push_back(p.is_auto ? Ty::Any : p.type);
        s.callable = Type::FunctionType(ps, s.ret);
    }

    void collectFunction(struct NodeFunctionDeclaration* fd) {
        FnSummary s;
        fillSummary(s, fd);
        fn_summaries[fd->name].push_back(std::move(s));
    }

    // Рекурсивно собрать поля/методы из тела структуры. Модификаторы-блоки
    // (`strict { ... }`, `private { ... }`) разворачиваются в NodeStatementsScope,
    // поэтому обходим их так же, как DeepAnalizer::collectFields/collectMethods.
    void collectStructMembers(Node* n, std::vector<String> mods,
                              StructSym& sym, const std::set<String>& gnames) {
        if (!n) return;
        if (n->type == NodeTypes::NodeModifier) {
            auto* mod = static_cast<struct NodeModifier*>(n);
            mods.push_back(mod->name);
            collectStructMembers(mod->node, std::move(mods), sym, gnames);
            return;
        }
        if (n->type == NodeTypes::NodeScope) {
            collectStructMembers(static_cast<struct NodeScope*>(n)->node,
                                 std::move(mods), sym, gnames);
            return;
        }
        if (n->type == NodeTypes::NodeStatementsScope) {
            auto* ss = static_cast<struct NodeStatementsScope*>(n);
            for (Node* child : ss->nodes)
                collectStructMembers(child, mods, sym, gnames);
            return;
        }
        if (n->type == NodeTypes::NodeVariableDeclaration) {
            auto* vd = static_cast<struct NodeVariableDeclaration*>(n);
            Type ft = Ty::Any;
            Node* tn = unwrapMod(vd->type_node);
            if (tn && tn->type == NodeTypes::NodeVariable) {
                String nm = static_cast<struct NodeVariable*>(tn)->name;
                if (!gnames.count(nm)) ft = typeFromTypeExpr(tn);
                else ft = symbolicBaseType(nm);
            }
            sym.fields.emplace(vd->name, ft);
            sym.field_mods[vd->name] = mods;
        } else if (n->type == NodeTypes::NodeFunctionDeclaration) {
            auto* fd = static_cast<struct NodeFunctionDeclaration*>(n);
            FnSummary s;
            fillSummary(s, fd, &gnames);
            s.is_static = ::hasModFlag(mods, "static");
            sym.methods[fd->name].push_back(std::move(s));
        }
    }

    // Собрать структуру: типы полей (включая static) и методы (с флагом static).
    void collectStruct(struct NodeStructDeclaration* sd) {
        // Регистрируем имя структуры заранее: типы её полей/методов могут
        // ссылаться на саму структуру (self-referencing).
        StructSym& sym = struct_syms[sd->name];
        std::set<String> gnames;
        for (const auto& g : sd->generics) gnames.insert(g.name);
        sym.generics = sd->generics;
        sym.has_generics = !sd->generics.empty();
        collectStructMembers(sd->body, {}, sym, gnames);
    }

    // Рекурсивная замена BASE-имён по карте привязок (generic-параметры ->
    // конкретные типы). Нужна для полей реифицированных структур: `B:[i64]`
    // хранит `val: i64`, а не символический `T`.
    static Type substTypeNames(const Type& t, const std::map<String, Type>& binds) {
        if (t.isBase()) {
            auto it = binds.find(t.name);
            if (it != binds.end()) return it->second;
            return t;
        }
        Type r = t;
        for (auto& c : r.container_1) c = substTypeNames(c, binds);
        for (auto& c : r.container_2) c = substTypeNames(c, binds);
        for (auto& c : r.container_3) c = substTypeNames(c, binds);
        return r;
    }

    // Тип поля в контексте конкретного получателя: `B:[i64].val -> i64`.
    Type substStructArgs(const Type& field_t, const Type& recv) {
        if (!recv.isStruct() || recv.container_1.empty()) return field_t;
        auto sit = struct_syms.find(recv.name);
        if (sit == struct_syms.end() || sit->second.generics.empty()) return field_t;
        std::map<String, Type> binds;
        size_t ti = 0;
        size_t total = recv.container_1.size() + recv.int_args.size();
        for (size_t i = 0; i < total && i < sit->second.generics.size(); ++i) {
            if (recv.arg_mask & (1u << i)) {
                if (ti < recv.container_1.size())
                    binds.emplace(sit->second.generics[i].name, recv.container_1[ti]);
                ++ti;
            }
        }
        if (binds.empty()) return field_t;
        return substTypeNames(field_t, binds);
    }

    void collectFunctions(const std::vector<Node*>& nodes) {
        for (Node* n : nodes) {
            Node* u = unwrapMod(n);
            if (!u) continue;
            if (u->type == NodeTypes::NodeFunctionDeclaration)
                collectFunction(static_cast<struct NodeFunctionDeclaration*>(u));
            else if (u->type == NodeTypes::NodeStatementsScope) {
                auto* s = static_cast<struct NodeStatementsScope*>(u);
                collectFunctions(s->nodes);
            }
            // не заходим в тела функций и namespace (консервативно: там свои
            // области, разрешение которых кодоген делает сам).
        }
    }

    // Отдельный проход: сначала все структуры (чтобы struct-типы были известны
    // при разборе сигнатур функций), затем — функции.
    void collectStructs(const std::vector<Node*>& nodes) {
        for (Node* n : nodes) {
            Node* u = unwrapMod(n);
            if (!u) continue;
            if (u->type == NodeTypes::NodeStructDeclaration)
                collectStruct(static_cast<struct NodeStructDeclaration*>(u));
            else if (u->type == NodeTypes::NodeStatementsScope) {
                auto* s = static_cast<struct NodeStatementsScope*>(u);
                collectStructs(s->nodes);
            }
        }
    }

    void collectScopeRoots(const std::vector<Node*>& nodes) {
        for (Node* n : nodes) {
            Node* u = unwrapMod(n);
            if (!u) continue;
            if (u->type == NodeTypes::NodeEnumDeclaration) {
                auto* ed = static_cast<struct NodeEnumDeclaration*>(u);
                String nm = ed->name;
                known_scope_roots.insert(nm);
                enum_roots.insert(nm);
                for (const auto& v : ed->variants) enum_variants[nm].insert(v.value);
            } else if (u->type == NodeTypes::NodeNamespace) {
                String nm = static_cast<struct NodeNamespace*>(u)->name;
                known_scope_roots.insert(nm);
                namespace_roots.insert(nm);
            }
            else if (u->type == NodeTypes::NodeStatementsScope)
                collectScopeRoots(static_cast<struct NodeStatementsScope*>(u)->nodes);
        }
    }

    static int specRankOf(const ParamSummary& p) {
        if (p.is_auto) return 2;
        if (p.is_generic) return 1;
        return 0;
    }

    // Ранг совпадения аргумента с параметром: 0 exact, 1 convert, 2 слабое, -1 мимо.
    int matchRank(const ParamSummary& p, const StaticValue& a) {
        if (p.is_generic) return 2;
        if (p.is_auto || isAnyType(p.type)) return 2;
        if (isAnyType(a.type)) return 2;   // неизвестный тип аргумента — слабое
        // BASE-типы вроде StructType/TypeStruct создаются отдельными объектами
        // с уникальным id, поэтому operator== не считает их равными по имени.
        // Для резолва перегрузок сравниваем их по имени.
        if (a.type.type == TypeType::BASE && p.type.type == TypeType::BASE
            && a.type.name == p.type.name) return 0;
        if (a.type == p.type) return 0;
        if (a.type >> p.type) return 1;
        return -1;
    }

    // Подставить generic-имена в типе на конкретные типы из карты связей.
    static Type substituteGenerics(const Type& t,
                                   const std::map<String, Type>& bindings) {
        if (t.type == TypeType::BASE) {
            auto it = bindings.find(t.name);
            if (it != bindings.end()) return it->second;
            return t;
        }
        Type result = t;
        for (auto& ct : result.container_1) ct = substituteGenerics(ct, bindings);
        for (auto& ct : result.container_2) ct = substituteGenerics(ct, bindings);
        return result;
    }

    // Выбор перегрузки по статическим типам аргументов. `skipSelf` — первый
    // параметр это `self` (instance-метод), он не сопоставляется с аргументами.
    // Возвращает nullptr, если кандидатов нет или выбор неоднозначен (тогда
    // кодоген резолвит сам).
    const FnSummary* chooseOverloadList(const std::vector<FnSummary>& cands,
                                        const std::vector<StaticValue>& args,
                                        bool skipSelf) {
        if (cands.empty()) return nullptr;
        size_t off = skipSelf ? 1 : 0;

        struct Cand {
            const FnSummary* f;
            std::vector<std::pair<int, int>> pos;   // (ранг совпадения, специфичность)
        };
        std::vector<Cand> good;
        for (const auto& f : cands) {
            if (f.params.size() < off) continue;
            size_t np = f.params.size() - off;   // число «настоящих» параметров
            if (args.size() > np) continue;
            bool missing = false;
            for (size_t j = args.size(); j < np; j++)
                if (!f.params[off + j].has_default) { missing = true; break; }
            if (missing) continue;
            Cand c; c.f = &f;
            bool ok = true;
            for (size_t j = 0; j < args.size(); j++) {
                int mr = matchRank(f.params[off + j], args[j]);
                if (mr < 0) { ok = false; break; }
                c.pos.push_back({mr, specRankOf(f.params[off + j])});
            }
            if (ok) good.push_back(std::move(c));
        }
        if (good.empty()) return nullptr;
        if (good.size() == 1) return good[0].f;

        auto posLess = [](const std::pair<int, int>& a, const std::pair<int, int>& b) {
            if (a.first != b.first) return a.first < b.first;
            return a.second < b.second;
        };
        const Cand* best = &good[0];
        bool ambiguous = false;
        for (size_t k = 1; k < good.size(); k++) {
            const Cand& c = good[k];
            bool domAB = true, domBA = true, strictAB = false, strictBA = false;
            size_t n = best->pos.size() < c.pos.size() ? best->pos.size() : c.pos.size();
            for (size_t i = 0; i < n; i++) {
                if (posLess(best->pos[i], c.pos[i])) { strictAB = true; domBA = false; }
                else if (posLess(c.pos[i], best->pos[i])) { strictBA = true; domAB = false; }
            }
            if (strictAB && domAB) { /* best не хуже — остаётся */ }
            else if (strictBA && domBA) { best = &c; ambiguous = false; }
            else ambiguous = true;
        }
        if (ambiguous) return nullptr;
        return best->f;
    }

    const FnSummary* chooseOverload(const String& name,
                                    const std::vector<StaticValue>& args) {
        auto it = fn_summaries.find(name);
        if (it == fn_summaries.end()) return nullptr;
        return chooseOverloadList(it->second, args, /*skipSelf=*/false);
    }

    // Прямые вызовы перегруженных top-level функций должны резолвиться,
    // даже если их имена зарегистрированы в глобальном скоупе. Локальные
    // callable-переменные с тем же именем продолжают пропускаться: вызов
    // значения-функции кодоген разбирает сам.
    bool isGlobalOverloadName(const String& name) const {
        auto fit = fn_summaries.find(name);
        if (fit == fn_summaries.end() || fit->second.size() < 2) return false;
        if (scopes.empty()) return false;
        auto git = scopes.front().find(name);
        if (git == scopes.front().end()) return false;
        const StaticValue* found = lookup(name);
        return found == &git->second;
    }

    // Одиночная top-level функция с `-> ref T`: её вызов обязан попасть в
    // resolved_calls, иначе кодоген не отличит живой lvalue-результат от rvalue
    // и отвергает `ref let x = f(...)` (error[186]) при одиночной декларации.
    // Локальные callable-переменные с тем же именем не затрагиваются.
    bool isGlobalRefFunction(const String& name) const {
        auto fit = fn_summaries.find(name);
        if (fit == fn_summaries.end() || fit->second.size() != 1) return false;
        if (!fit->second[0].returns_ref) return false;
        if (scopes.empty()) return false;
        auto git = scopes.front().find(name);
        if (git == scopes.front().end()) return false;
        const StaticValue* found = lookup(name);
        return found == &git->second;
    }

    // ---------- диагностики (M5) ----------
    // Паритет по статическим кодам с интерпретатором: имена/члены/арность,
    // объявленный возврат, запись в const/final. Диагностика эмитится один раз
    // на узел (infer может вызываться многократно).
    void addDiag(Node* n, const BaseError& e) {
        if (suppress_diag) return;
        if (!n) return;
        if (!diagnosed.insert(n).second) return;
        error_container.addError(e);
    }

    // Паритет с DeepAnalizer: `id[i64](x)` — это индексация функции, а не
    // generic-вызов. Callee вызова TypeAnalyzer не прогоняет через infer,
    // поэтому ошибку ставим здесь, на самом callee (дедупликация по узлу).
    void diagnoseIndexedFunctionCall(Node* callee) {
        if (!callee || callee->type != NodeTypes::NodeArrayAccess) return;
        auto* aa = static_cast<struct NodeArrayAccess*>(callee);
        Node* base = unwrapScope(aa->base);
        while (base && base->type == NodeTypes::NodeModifier)
            base = unwrapScope(static_cast<struct NodeModifier*>(base)->node);
        if (!base || base->type != NodeTypes::NodeVariable) return;
        const String& name = static_cast<struct NodeVariable*>(base)->name;
        // Имена функций тоже объявлены в глобальной области (как callable).
        // Отсекаем только не-callable локальные переменные.
        if (const StaticValue* sv = lookup(name))
            if (!sv->type.isCallable()) return;
        auto it = fn_summaries.find(name);
        if (it == fn_summaries.end() || it->second.empty()) return;

        Type ft = it->second.front().callable;
        if (auto* fd = static_cast<struct NodeFunctionDeclaration*>(it->second.front().decl)) {
            std::set<String> gnames;
            std::vector<Type> gs, ps;
            for (const auto& g : fd->generics) {
                gnames.insert(g.name);
                gs.push_back(g.type ? typeFromTypeExpr(g.type) : Ty::Type_);
            }
            auto genericAware = [&](Node* tn) -> Type {
                tn = unwrapMod(tn);
                if (tn && tn->type == NodeTypes::NodeVariable) {
                    const String& nm = static_cast<struct NodeVariable*>(tn)->name;
                    if (gnames.count(nm)) return symbolicBaseType(nm);
                }
                return tn ? typeFromTypeExpr(tn) : Ty::Any;
            };
            for (const auto& p : fd->params) ps.push_back(genericAware(p.type));
            Type rt = genericAware(fd->return_type);
            ft = Type::FunctionType(ps, isAnyType(rt) ? Ty::Any : rt, gs);
        }
        addDiag(callee, DEEP_ERRORS::CANNOT_INDEX(aa->token, ft.toString()));
    }

    // Принимает ли перегрузка такое число аргументов (с учётом дефолтов).
    static bool candidateAcceptsArity(const FnSummary& f, size_t nargs, bool skipSelf) {
        size_t off = skipSelf ? 1 : 0;
        if (f.params.size() < off) return false;
        size_t np = f.params.size() - off;
        if (nargs > np) return false;
        for (size_t j = nargs; j < np; j++)
            if (!f.params[off + j].has_default) return false;
        return true;
    }
    static bool anyAcceptsArity(const std::vector<FnSummary>& cands, size_t nargs, bool skipSelf) {
        for (const auto& f : cands) if (candidateAcceptsArity(f, nargs, skipSelf)) return true;
        return false;
    }

    static String argsTypeStringOf(const std::vector<StaticValue>& args) {
        String s;
        for (size_t i = 0; i < args.size(); i++) {
            if (i) s += ", ";
            s += args[i].type.toString();
        }
        return s;
    }

    static String joinParamNames(const std::vector<String>& names) {
        String s;
        for (size_t i = 0; i < names.size(); ++i) {
            if (i) s += ", ";
            s += names[i];
        }
        return s;
    }

    static bool genericParamNamesMatchDecl(Node* decl, const std::vector<String>& wanted) {
        auto* fd = static_cast<struct NodeFunctionDeclaration*>(decl);
        if (!fd || fd->params.size() != wanted.size()) return false;
        for (size_t i = 0; i < wanted.size(); ++i)
            if (fd->params[i].name != wanted[i]) return false;
        return true;
    }

    static String describeFnSummaries(const std::vector<FnSummary>& cands, const String& name) {
        std::vector<String> items;
        for (const auto& s : cands) {
            std::vector<String> pn;
            if (s.decl) {
                auto* fd = static_cast<struct NodeFunctionDeclaration*>(s.decl);
                for (const auto& p : fd->params) pn.push_back(p.name);
            }
            items.push_back(name + "(" + joinParamNames(pn) + ")");
        }
        return joinParamNames(items);
    }

    // P2-13: зеркало isAssignablePath() интерпретатора. ref-возврат функции —
    // адресуемое место; для вызовов, которые мы не можем статически резолвить,
    // ошибочных диагностик не ставим (консервативный fallback).
    bool callReturnsRef(Node* n) {
        auto* call = static_cast<struct NodeFunctionCall*>(n);
        Node* callee = unwrapMod(call->callee);
        if (!callee) return false;
        if (callee->type != NodeTypes::NodeVariable) return true;
        const String& name = static_cast<struct NodeVariable*>(callee)->name;
        auto it = fn_summaries.find(name);
        if (it == fn_summaries.end()) return false;
        for (const auto& f : it->second)
            if (f.returns_ref) return true;
        return false;
    }

    bool pathIsLvalue(Node* n) {
        n = unwrapMod(n);
        if (!n) return false;
        switch (n->type) {
            case NodeTypes::NodeVariable:
            case NodeTypes::NodeUnaryDereference:
            case NodeTypes::NodeBinaryScopeResolution:
            case NodeTypes::NodeMemberAccess:
            case NodeTypes::NodeArrayAccess:
                return true;
            case NodeTypes::NodeFunctionCall:
                return callReturnsRef(n);
            default:
                return false;
        }
    }

    // M5 + P2-13: запись в const/final и в не-lvalue. Диагностика вешается на
    // узел-владелец (assign/inc/dec), чтобы не задваивать.
    void checkAssignTarget(Node* target, const Token& tok, Node* diag_owner) {
        Node* l = unwrapMod(target);
        if (!l) return;
        if (!pathIsLvalue(l)) {
            addDiag(diag_owner, DEEP_ERRORS::ASSIGN_TO_EXPRESSION(tok, "expr"));
            return;
        }
        if (l->type != NodeTypes::NodeVariable) return;
        auto* v = static_cast<struct NodeVariable*>(l);
        const StaticValue* sv = lookup(v->name);
        if (!sv) return;
        if (sv->final_decl)
            addDiag(diag_owner, DEEP_ERRORS::FINAL_REASSIGNED(tok, v->name));
        else if (sv->immutable)
            addDiag(diag_owner, DEEP_ERRORS::CONST_REASSIGNED(tok, v->name));
    }

    // ---------- вывод типа выражений ----------
    static bool isAnyType(const Type& t) { return t.is_any || t.is_auto; }

    bool isBoolLike(const StaticValue& v) const {
        if (isAnyType(v.type) || v.dynamic) return true;
        if (v.type == Ty::Bool || isNumberType(v.type)) return true;
        if (v.type.isStruct()) {
            auto sit = struct_syms.find(v.type.name);
            if (sit != struct_syms.end()) {
                auto mit = sit->second.methods.find(String(U"__bool__"));
                if (mit != sit->second.methods.end()) return true;
            }
        }
        return false;
    }

    // Наращивающий тип: меньший ранг -> больший; int+float -> float.
    Type resultTypeOf(const Type& a, const Type& b) const {
        if (isAnyType(a) || isAnyType(b)) return Ty::Any;
        auto intRank = [](const Type& t) -> int {
            if (t == Ty::i8)  return 1;
            if (t == Ty::i16) return 2;
            if (t == Ty::i32) return 3;
            if (t == Ty::i64) return 4;
            return 0;
        };
        auto fltRank = [](const Type& t) -> int {
            if (t == Ty::f16) return 1;
            if (t == Ty::f32) return 2;
            if (t == Ty::f64) return 3;
            return 0;
        };
        bool af = (a == Ty::f16 || a == Ty::f32 || a == Ty::f64);
        bool bf = (b == Ty::f16 || b == Ty::f32 || b == Ty::f64);
        if (af || bf) {
            if (af && bf) return (fltRank(a) >= fltRank(b)) ? a : b;
            return af ? a : b;
        }
        if (intRank(a) == 0 || intRank(b) == 0) return Ty::Any;
        return (intRank(a) >= intRank(b)) ? a : b;
    }

    // Тип-объединение: совпадающие -> сам тип; иначе Any (для v1).
    Type joinType(const Type& a, const Type& b) const {
        if (isAnyType(a) || isAnyType(b)) return Ty::Any;
        if (a == b) return a;
        if (a.isUnion() || b.isUnion()) return a | b;
        return Ty::Any;
    }

    // Общий тип элемента массива — зеркало DeepAnalizer::commonElementType.
    // Используется для литералов `{...}`, конкатенации и append.
    Type commonElemType(const Type& a, const Type& b) const {
        if (isAnyType(a) || isAnyType(b)) return Ty::Any;
        if (a == b) return a;
        if (b >> a) return a;
        if (a >> b) return b;
        return a | b;
    }

    // Тип без члена Null (для `l ?? r`): union -> union без Null, одиночный Null
    // -> Any (значение неопределимо), прочее -> как есть.
    Type dropNull(const Type& t) const {
        if (isAnyType(t)) return Ty::Any;
        if (t == Ty::Null) return Ty::Any;
        if (!t.isUnion()) return t;
        std::vector<Type> keep;
        for (const auto& e : t.container_1) {
            if (!isAnyType(e) && e == Ty::Null) continue;
            keep.push_back(e);
        }
        if (keep.empty()) return Ty::Any;
        Type u = keep[0];
        for (size_t i = 1; i < keep.size(); i++) u = u | keep[i];
        return u;
    }

    StaticValue infer(Node* n) {
        StaticValue sv;
        n = unwrapScope(n);
        if (!n) return sv;

        switch (n->type) {
            case NodeTypes::NodeNumber: {
                auto* num = static_cast<struct NodeNumber*>(n);
                sv.type = num->is_integer ? Ty::i64 : Ty::f64;
                sv.is_const = true;
                return sv;
            }
            case NodeTypes::NodeString: {
                auto* s = static_cast<struct NodeString*>(n);
                sv.type = s->is_char ? Ty::Char : Ty::Str;
                sv.is_const = true;
                return sv;
            }
            case NodeTypes::NodeBool:
                sv.type = Ty::Bool;
                sv.is_const = true;
                return sv;
            case NodeTypes::NodeNull:
                sv.type = Ty::Null;
                sv.nullable = true;
                return sv;

            case NodeTypes::NodeVariable: {
                auto* v = static_cast<struct NodeVariable*>(n);
                if (const StaticValue* found = lookup(v->name)) return *found;
                if (isBuiltinName(v->name)) { sv.type = Ty::Type_; return sv; }
                sv.type = Ty::Any;
                sv.dynamic = true;
                return sv;
            }

            case NodeTypes::NodeArray: {
                auto* arr = static_cast<struct NodeArray*>(n);
                Type elem = Ty::Any;
                bool first = true;
                for (auto* e : arr->elements) {
                    Type et = infer(e).type;
                    elem = first ? et : commonElemType(elem, et);
                    first = false;
                }
                sv.type = Type::ArrayType(elem, (int)arr->elements.size());
                sv.dynamic = elem.is_any;
                return sv;
            }

            // `Array[T, N]{…}` — конструктор: тип элемента из `Array[…]`,
            // длина — фактическое число элементов (как в интерпретаторе).
            case NodeTypes::NodeArrayType: {
                auto* at = static_cast<struct NodeArrayType*>(n);
                for (auto* it : at->items) infer(it);
                if (!at->has_body) { sv.type = typeFromTypeExpr(at, &cur_generics); return sv; }
                Type elem = typeFromTypeExpr(at->element_type, &cur_generics);
                sv.type = Type::ArrayType(elem, (int)at->items.size());
                sv.dynamic = elem.is_any;
                return sv;
            }

            // `Tuple[T, U]{…}` — типизированный конструктор кортежа.
            case NodeTypes::NodeTupleType: {
                auto* tt = static_cast<struct NodeTupleType*>(n);
                for (auto* it : tt->items) infer(it);
                if (!tt->has_body) { sv.type = typeFromTypeExpr(tt, &cur_generics); return sv; }
                std::vector<Type> ts;
                ts.reserve(tt->types.size());
                for (auto* e : tt->types) ts.push_back(typeFromTypeExpr(e, &cur_generics));
                if ((int)tt->items.size() != (int)ts.size()) {
                    addDiag(n, DEEP_ERRORS::ARRAY_CTOR_SIZE_MISMATCH(
                        tt->close_token.value.empty() ? tt->open_token : tt->close_token,
                        String("tuple"), (long long)ts.size(), (long long)tt->items.size()));
                }
                // Проверяем элементы по объявленным позиционным типам (strict).
                for (size_t i = 0; i < tt->items.size() && i < ts.size(); ++i) {
                    StaticValue iv = infer(tt->items[i]);
                    if (!isAnyType(ts[i]) && !isAnyType(iv.type) && !(ts[i] << iv.type)) {
                        addDiag(tt->items[i], DEEP_ERRORS::ASSIGNMENT_TYPE_MISMATCH(
                            tt->open_token.value.empty() ? Token() : tt->open_token,
                            String("_tuple[" + std::to_string(i) + "]"),
                            ts[i].toString(), iv.type.toString()));
                    }
                }
                sv.type = Type::TupleType(std::move(ts));
                return sv;
            }

            case NodeTypes::NodeArrayAccess: {
                auto* aa = static_cast<struct NodeArrayAccess*>(n);
                Type bt = infer(aa->base).type;
                for (auto* idx_node : aa->indices) infer(idx_node);
                // `Vec[i64, 8]` без `:` — это индексация, а не инстанс
                // generic-структуры. Инстанс разрешён только как `Vec:[i64, 8]`.
                Node* base = unwrapScope(aa->base);
                while (base && base->type == NodeTypes::NodeModifier)
                    base = unwrapScope(static_cast<struct NodeModifier*>(base)->node);
                if (base && base->type == NodeTypes::NodeVariable) {
                    const String& bname = static_cast<struct NodeVariable*>(base)->name;
                    auto bit = struct_syms.find(bname);
                    // Array/Tuple объявлены как `Type`, имена структур — как
                    // `StructType`; оба случая — тип-значения, а не переменные.
                    bool type_value = bt.type == TypeType::BASE
                        && (bt.name == String("Type") || bt.name == String("StructType")
                            || bt.name == String("TypeStruct"));
                    bool generic_type = type_value
                        && ((bname == String("Array") || bname == String("Tuple"))
                            || (bit != struct_syms.end() && !bit->second.generics.empty()));
                    if (generic_type) {
                        addDiag(n, DEEP_ERRORS::GENERIC_STRUCT_MARKER_REQUIRED(
                            aa->token, bname));
                        sv.type = Ty::Any;
                        sv.dynamic = true;
                        return sv;
                    }
                }
                // Статическая проверка границ для целочисленных литералов.
                if (aa->indices.size() == 1) {
                    Node* ix = unwrapMod(aa->indices[0]);
                    while (ix && ix->type == NodeTypes::NodeScope)
                        ix = static_cast<struct NodeScope*>(ix)->node;
                    if (ix && ix->type == NodeTypes::NodeNumber) {
                        auto* num = static_cast<struct NodeNumber*>(ix);
                        if (num->is_integer) {
                            long long idx = static_cast<long long>(num->int_value);
                            long long sz = -1;
                            if (bt.isArray() && bt.size >= 0) sz = bt.size;
                            else if (bt.isTuple()) sz = static_cast<long long>(bt.container_1.size());
                            if (sz >= 0 && (idx < 0 || idx >= sz))
                                addDiag(n, DEEP_ERRORS::ARRAY_INDEX_OUT_OF_RANGE(
                                    aa->token, idx, sz));
                        }
                    }
                }
                // Паритет с DeepAnalizer: индексация callable-значения —
                // ошибка, а не молчаливое `any`. Строки, __get_index__ и
                // динамические значения не трогаем.
                if (bt.isCallable())
                    addDiag(n, DEEP_ERRORS::CANNOT_INDEX(aa->token, bt.toString()));

                if (bt.isArray() && !bt.container_1.empty()) { sv.type = bt.container_1[0]; return sv; }
                if (bt.isTuple() && !bt.container_1.empty()) {
                    // Литеральный индекс -> точный тип элемента.
                    // Нелитеральный индекс -> union всех элементов (безопасно для строгой проверки).
                    if (aa->indices.size() == 1) {
                        Node* ix = unwrapMod(aa->indices[0]);
                        while (ix && ix->type == NodeTypes::NodeScope)
                            ix = static_cast<struct NodeScope*>(ix)->node;
                        if (ix && ix->type == NodeTypes::NodeNumber) {
                            auto* num = static_cast<struct NodeNumber*>(ix);
                            if (num->is_integer && num->int_value >= 0
                                    && static_cast<size_t>(num->int_value) < bt.container_1.size()) {
                                sv.type = bt.container_1[static_cast<size_t>(num->int_value)];
                                return sv;
                            }
                        }
                    }
                    Type u = bt.container_1[0];
                    for (size_t ti = 1; ti < bt.container_1.size(); ++ti) u = joinType(u, bt.container_1[ti]);
                    sv.type = u;
                    sv.dynamic = u.is_any;
                    return sv;
                }
                sv.type = Ty::Any; sv.dynamic = true;
                return sv;
            }

            case NodeTypes::NodeCast: {
                auto* c = static_cast<struct NodeCast*>(n);
                StaticValue src = infer(c->l_node);
                Type target = typeFromTypeExpr(c->r_node, &cur_generics);
                if (target == Ty::Bool && !isBoolLike(src))
                    addDiag(n, DEEP_ERRORS::INVALID_CAST(c->token, src.type.toString(), target.toString()));
                sv.type = target;
                sv.dynamic = sv.type.is_any;
                return sv;
            }

            case NodeTypes::NodeStructLiteral: {
                auto* sl = static_cast<struct NodeStructLiteral*>(n);
                for (const auto& init : sl->inits) infer(init.value);
                String nm = sl->struct_name;
                if (nm.empty()) {
                    Node* te = unwrapMod(sl->type_expr);
                    if (te && te->type == NodeTypes::NodeVariable)
                        nm = static_cast<struct NodeVariable*>(te)->name;
                }
                if (!nm.empty() && struct_syms.count(nm)) {
                    // `Box:[i64]{…}` и `-> Box:[i64]` дают один реифицированный
                    // тип; bare `Box[i64]{…}` — индексация и всегда ошибка.
                    if (!sl->colon_marked && !sl->generics.empty()
                        && !struct_syms[nm].generics.empty()) {
                        addDiag(n, DEEP_ERRORS::GENERIC_STRUCT_MARKER_REQUIRED(
                            sl->marker_token.value.empty() ? sl->open_token
                                                           : sl->marker_token,
                            nm));
                        sv.type = Ty::Any;
                        sv.dynamic = true;
                        return sv;
                    }
                    // LSP прогоняет DeepAnalyzer(symbols_only) перед TypeAnalyzer:
                    // для `V{...}`, где `let V = S:[T, N]`, анализатор уже
                    // развернул псевдоним и записал base.name в struct_name,
                    // а generics у литерала пуст. Берём готовый реифицированный
                    // тип из type_expr вместо повторной инстанциации с 0 аргументов.
                    if (sl->generics.empty() && sl->type_expr) {
                        Type from_expr = infer(sl->type_expr).type;
                        if (from_expr.isStruct() && from_expr.name == nm) {
                            sv.type = from_expr;
                            return sv;
                        }
                    }
                    sv.type = genericStructType(nm, sl->generics, n, sl->open_token,
                                                &cur_generics);
                    return sv;
                }
                sv.type = Ty::Any; sv.dynamic = true;
                return sv;
            }

            case NodeTypes::NodeMemberAccess: {
                auto* ma = static_cast<struct NodeMemberAccess*>(n);
                StaticValue recv = infer(ma->l_node);
                String memb;
                Node* mr = unwrapMod(ma->r_node);
                if (mr && mr->type == NodeTypes::NodeVariable)
                    memb = static_cast<struct NodeVariable*>(mr)->name;
                if (recv.type.isStruct() && !memb.empty()) {
                    auto sit = struct_syms.find(recv.type.name);
                    if (sit != struct_syms.end()) {
                        auto fit = sit->second.fields.find(memb);
                        if (fit != sit->second.fields.end()) {
                            sv.type = substStructArgs(fit->second, recv.type);
                            sv.dynamic = sv.type.is_any;
                            return sv;
                        }
                        // M5: у известной не-generic структуры нет ни поля, ни
                        // метода с таким именем -> NO_SUCH_FIELD.
                        if (!sit->second.has_generics
                                && !sit->second.methods.count(memb)) {
                            addDiag(ma, DEEP_ERRORS::NO_SUCH_FIELD(
                                ma->member_token, recv.type.name, memb));
                        }
                    }
                }
                sv.type = Ty::Any; sv.dynamic = true;
                return sv;
            }

            // --- арифметика ---
            case NodeTypes::NodeBinaryMultiplicative:
            case NodeTypes::NodeBinaryDivision:
            case NodeTypes::NodeBinaryRemainder:
            case NodeTypes::NodeBinaryAdditive:
            case NodeTypes::NodeBinarySubtraction:
            case NodeTypes::NodeBinaryShiftLeft:
            case NodeTypes::NodeBinaryShiftRight:
            case NodeTypes::NodeBinaryBitwiseAnd:
            case NodeTypes::NodeBinaryBitwiseXor:
            case NodeTypes::NodeBinaryBitwiseOr: {
                auto* b = static_cast<struct NodeBinaryAdditive*>(n);
                StaticValue l = infer(b->l_node), r = infer(b->r_node);
                // Статическая проверка деления/остатка на ноль по литералу.
                if (n->type == NodeTypes::NodeBinaryDivision
                        || n->type == NodeTypes::NodeBinaryRemainder) {
                    Node* rn = unwrapMod(b->r_node);
                    while (rn && rn->type == NodeTypes::NodeScope)
                        rn = static_cast<struct NodeScope*>(rn)->node;
                    if (rn && rn->type == NodeTypes::NodeNumber) {
                        auto* num = static_cast<struct NodeNumber*>(rn);
                        bool is_zero = num->is_integer
                            ? (num->int_value == 0)
                            : (num->float_value == 0.0L);
                        if (is_zero) {
                            if (n->type == NodeTypes::NodeBinaryDivision)
                                addDiag(n, DEEP_ERRORS::DIVISION_BY_ZERO(b->start, b->end));
                            else
                                addDiag(n, DEEP_ERRORS::MODULO_BY_ZERO(b->start, b->end));
                        }
                    }
                }
                // D10/D11: массив/кортеж + скаляр — ошибка, а не тихое null
                // (зеркало DeepAnalizer::binaryMath -> error[72]).
                if (n->type == NodeTypes::NodeBinaryAdditive) {
                    bool lc = l.type.isArray() || l.type.isTuple();
                    bool rc = r.type.isArray() || r.type.isTuple();
                    if (lc != rc)
                        addDiag(n, DEEP_ERRORS::UNSUPPORTED_OPERATOR(
                            b->start, b->end, String("+"),
                            l.type.toString(), r.type.toString()));
                }
                // M9: конкатенация массивов `a + b` -> Array[общий_элемент, n1+n2].
                if (n->type == NodeTypes::NodeBinaryAdditive
                        && l.type.isArray() && r.type.isArray()
                        && !l.type.container_1.empty() && !r.type.container_1.empty()) {
                    Type elem = commonElemType(l.type.container_1[0], r.type.container_1[0]);
                    int lsz = l.type.size, rsz = r.type.size;
                    int total = (lsz >= 0 && rsz >= 0) ? lsz + rsz : -1;
                    sv.type = Type::ArrayType(elem, total);
                    sv.dynamic = sv.type.is_any || elem.is_any;
                    return sv;
                }
                sv.type = resultTypeOf(l.type, r.type);
                sv.is_const = l.is_const && r.is_const;
                sv.dynamic = sv.type.is_any;
                return sv;
            }

            // --- сравнения и логика -> bool ---
            case NodeTypes::NodeBinaryEqual:
            case NodeTypes::NodeBinaryNotEqual:
            case NodeTypes::NodeBinaryLess:
            case NodeTypes::NodeBinaryGreater:
            case NodeTypes::NodeBinaryLessEqual:
            case NodeTypes::NodeBinaryGreaterEqual: {
                auto* b = static_cast<struct NodeBinaryAdditive*>(n);
                StaticValue l = infer(b->l_node), r = infer(b->r_node);
                sv.type = Ty::Bool;
                sv.is_const = l.is_const && r.is_const;
                return sv;
            }
            case NodeTypes::NodeBinaryLogicalAnd:
            case NodeTypes::NodeBinaryLogicalOr: {
                auto* b = static_cast<struct NodeBinaryAdditive*>(n);
                StaticValue l = infer(b->l_node), r = infer(b->r_node);
                if (!isBoolLike(l))
                    addDiag(n, DEEP_ERRORS::BINARY_COMPARE_INVALID_TYPE(
                        b->start, b->end, l.type.toString(), l.type.toString(),
                        n->type == NodeTypes::NodeBinaryLogicalAnd ? "&&" : "||"));
                if (!isBoolLike(r))
                    addDiag(n, DEEP_ERRORS::BINARY_COMPARE_INVALID_TYPE(
                        b->start, b->end, l.type.toString(), r.type.toString(),
                        n->type == NodeTypes::NodeBinaryLogicalAnd ? "&&" : "||"));
                sv.type = Ty::Bool;
                sv.is_const = l.is_const && r.is_const;
                return sv;
            }

            case NodeTypes::NodeBinaryNullCoalesce: {
                auto* b = static_cast<struct NodeBinaryNullCoalesce*>(n);
                StaticValue l = infer(b->l_node), r = infer(b->r_node);
                if (!isAnyType(l.type) && l.type == Ty::Null) { sv.type = r.type; }
                else {
                    // `l ?? r` никогда не даёт Null: убираем Null из типа l.
                    Type ln = dropNull(l.type);
                    sv.type = isAnyType(ln) ? joinType(l.type, r.type)
                                            : joinType(ln, r.type);
                }
                sv.dynamic = sv.type.is_any;
                return sv;
            }

            // Присваивание: `a = expr`, `a += b` (канонизовано в `a = a + b`).
            // RHS выводим ДО записи (важно для `a = a + b`), потом обновляем
            // тип места. Тип выражения = тип записанного значения.
            case NodeTypes::NodeBinaryAssignment: {
                auto* a = static_cast<struct NodeBinaryAssignment*>(n);
                StaticValue lhs = infer(a->l_node);   // текущее значение места
                StaticValue rhs = infer(a->r_node);
                checkAssignTarget(a->l_node, a->start_token, a);   // M5: const/final

                // Статическая проверка типа назначения (особенно важна для *ptr = v
                // и индексированных tuple-элементов). Не сужаем динамические/Any
                // цели, чтобы не ломать существующую динамическую семантику.
                {
                    Node* lt = unwrapScope(a->l_node);
                    Type target_t = Ty::Any;
                    String tname = "assignment";
                    bool check = false;

                    if (lt && lt->type == NodeTypes::NodeUnaryDereference) {
                        StaticValue pv = infer(static_cast<struct NodeUnaryDereference*>(lt)->node);
                        if (pv.type.isPointer() && !pv.type.container_1.empty()) {
                            target_t = pv.type.container_1[0];
                            tname = "deref";
                            check = true;
                        } else if (pv.type.isUnion()) {
                            // `*a`, где `a` — union указателей (`*A | *B`, например
                            // возврат generic-метода с динамическим индексом tuple).
                            // Цель записи — union разыменованных типов.
                            Type out = Ty::Null;
                            bool first = true, all_ptr = !pv.type.container_1.empty();
                            for (const auto& m : pv.type.container_1) {
                                if (!m.isPointer() || m.container_1.empty()) { all_ptr = false; break; }
                                out = first ? m.container_1[0]
                                            : (out | m.container_1[0]);
                                first = false;
                            }
                            if (all_ptr && !first) {
                                target_t = out;
                                tname = "deref";
                                check = true;
                            }
                        }
                    } else if (lt && lt->type == NodeTypes::NodeVariable) {
                        auto* var = static_cast<struct NodeVariable*>(lt);
                        const StaticValue* slot = lookup(var->name);
                        tname = var->name;
                        if (slot) {
                            Type wt = slot->type;
                            bool constrained = slot->final_decl && !(wt == Ty::Null) && !wt.is_auto && !wt.is_any && !isAnyType(wt);
                            // для обычных let без аннотации wait_type не фиксирован здесь; final/strict покрываем консервативно
                            if (constrained || (::hasModFlag(slot->mods, "strict") && !isAnyType(wt) && !wt.is_auto)) {
                                target_t = wt;
                                check = true;
                            }
                        }
                    } else if (lt && lt->type == NodeTypes::NodeArrayAccess) {
                        // индексированная запись: arr[i] = v / tuple literal slots не пишутся, но arr/field slots да.
                        auto* aa = static_cast<struct NodeArrayAccess*>(lt);
                        StaticValue base = infer(aa->base);
                        if (base.type.isArray() && !base.type.container_1.empty()) {
                            target_t = base.type.container_1[0];
                            tname = "array element";
                            // array может быть динамически типизирован (any/union) - не ужесточаем
                            if (!isAnyType(target_t) && !target_t.is_auto) check = true;
                        } else if (base.type.isTuple() && !base.type.container_1.empty()) {
                            // per-index для tuple; нелитеральный индекс -> union.
                            target_t = base.type.container_1[0];
                            if (aa->indices.size() == 1) {
                                Node* ix = unwrapMod(aa->indices[0]);
                                while (ix && ix->type == NodeTypes::NodeScope)
                                    ix = static_cast<struct NodeScope*>(ix)->node;
                                if (ix && ix->type == NodeTypes::NodeNumber) {
                                    auto* num = static_cast<struct NodeNumber*>(ix);
                                    if (num->is_integer && num->int_value >= 0
                                            && static_cast<size_t>(num->int_value) < base.type.container_1.size()) {
                                        target_t = base.type.container_1[static_cast<size_t>(num->int_value)];
                                    } else {
                                        for (size_t ti = 1; ti < base.type.container_1.size(); ++ti)
                                            target_t = joinType(target_t, base.type.container_1[ti]);
                                    }
                                } else {
                                    for (size_t ti = 1; ti < base.type.container_1.size(); ++ti)
                                        target_t = joinType(target_t, base.type.container_1[ti]);
                                }
                            }
                            tname = "tuple element";
                            if (!isAnyType(target_t) && !target_t.is_auto) check = true;
                        }
                    }

                    auto mentionsGeneric = [&](const Type& t, auto&& self) -> bool {
                        if (t.type == TypeType::BASE && cur_generics.count(t.name)) return true;
                        for (const auto& c : t.container_1) if (self(c, self)) return true;
                        for (const auto& c : t.container_2) if (self(c, self)) return true;
                        for (const auto& c : t.container_3) if (self(c, self)) return true;
                        return false;
                    };
                    if (check && !isAnyType(rhs.type) && !isAnyType(target_t) && !target_t.is_auto
                            && !mentionsGeneric(target_t, mentionsGeneric)
                            && !mentionsGeneric(rhs.type, mentionsGeneric)
                            && !(target_t << rhs.type)) {
                        addDiag(a, DEEP_ERRORS::ASSIGNMENT_TYPE_MISMATCH(
                            a->start_token, tname, target_t.toString(), rhs.type.toString()));
                    }
                }

                assignTo(a->l_node, rhs);
                sv = lhs;
                sv.type = rhs.type;
                sv.is_const = rhs.is_const;
                sv.nullable = rhs.nullable;
                sv.dynamic = rhs.dynamic || sv.type.is_any;
                return sv;
            }

            // --- унарные ---
            case NodeTypes::NodeUnaryMinus:
            case NodeTypes::NodeUnaryPlus: {
                auto* u = static_cast<struct NodeUnaryMinus*>(n);
                return infer(u->node);
            }
            case NodeTypes::NodeUnaryBitwiseNot: {
                auto* u = static_cast<struct NodeUnaryBitwiseNot*>(n);
                return infer(u->node);
            }
            case NodeTypes::NodeUnaryNegation: {
                auto* u = static_cast<struct NodeUnaryNegation*>(n);
                // `?T` — тип-nullable (в контексте типа даёт Type-значение).
                if (u->token.value == "?") {
                    infer(u->node);
                    sv.type = Ty::Type_;
                    return sv;
                }
                // `!{...}` — литерал кортежа: тип = Tuple[тип_i каждого элемента].
                Node* op = unwrapMod(u->node);
                if (op && op->type == NodeTypes::NodeArray) {
                    auto* arr = static_cast<struct NodeArray*>(op);
                    std::vector<Type> ts;
                    ts.reserve(arr->elements.size());
                    for (auto* e : arr->elements) ts.push_back(infer(e).type);
                    sv.type = Type::TupleType(std::move(ts));
                    return sv;
                }
                StaticValue o = infer(u->node);
                if (o.type.isArray() && !o.type.container_1.empty()) {
                    // `!arr` — кортеж из типов элементов (как интерпретатор).
                    std::vector<Type> ts;
                    int cnt = o.type.size >= 0 ? o.type.size : 1;
                    for (int i = 0; i < cnt; i++) ts.push_back(o.type.container_1[0]);
                    sv.type = Type::TupleType(std::move(ts));
                    return sv;
                }
                if (!isBoolLike(o))
                    addDiag(n, DEEP_ERRORS::UNARY_NEGETATION_NOT_INVALID_TYPE(u->token, o.type.toString()));
                sv.type = Ty::Bool;
                return sv;
            }
            case NodeTypes::NodeGenericFnValue: {
                auto* gv = static_cast<struct NodeGenericFnValue*>(n);
                infer(gv->callee);
                for (auto* g : gv->generics) infer(g);

                Node* base = unwrapScope(gv->callee);
                while (base && base->type == NodeTypes::NodeModifier)
                    base = unwrapScope(static_cast<struct NodeModifier*>(base)->node);
                if (base && base->type == NodeTypes::NodeVariable) {
                    const String& name = static_cast<struct NodeVariable*>(base)->name;
                    // `Vector:[i64, 10]` is a generic struct instance when the
                    // name resolves to a generic struct; function specialization
                    // below keeps the old behaviour.
                    auto sit = struct_syms.find(name);
                    if (sit != struct_syms.end() && !sit->second.generics.empty()) {
                        sv.type = genericStructType(name, gv->generics, gv, gv->token,
                                                    &cur_generics);
                        sv.is_type_value = true;
                        sv.dynamic = false;
                        return sv;
                    }
                    auto it = fn_summaries.find(name);
                    if (it != fn_summaries.end() && !it->second.empty()) {
                        FnSummary* chosen = nullptr;
                        if (!gv->param_names.empty()) {
                            for (auto& s : it->second)
                                if (s.decl
                                    && static_cast<struct NodeFunctionDeclaration*>(s.decl)->generics.size() == gv->generics.size()
                                    && genericParamNamesMatchDecl(s.decl, gv->param_names)) {
                                    chosen = &s;
                                    break;
                                }
                            if (!chosen) {
                                Token tok = gv->names_open.type != TypeOfToken::DUMMY
                                    ? gv->names_open : gv->token;
                                addDiag(gv, DEEP_ERRORS::GENERIC_OVERLOAD_NOT_FOUND(
                                    tok, name, joinParamNames(gv->param_names),
                                    describeFnSummaries(it->second, name)));
                                sv.type = Ty::Any;
                                sv.dynamic = true;
                                return sv;
                            }
                        } else {
                            for (auto& s : it->second) {
                                if (!s.decl) continue;
                                auto* fd0 = static_cast<struct NodeFunctionDeclaration*>(s.decl);
                                if (fd0->generics.size() != gv->generics.size()) continue;
                                if (chosen) {
                                    addDiag(gv, DEEP_ERRORS::AMBIGUOUS_GENERIC_OVERLOAD(
                                        gv->token, name, describeFnSummaries(it->second, name)));
                                    sv.type = Ty::Any;
                                    sv.dynamic = true;
                                    return sv;
                                }
                                chosen = &s;
                            }
                            if (!chosen) chosen = &it->second.front();
                        }
                        auto* fd = chosen ? static_cast<struct NodeFunctionDeclaration*>(chosen->decl) : nullptr;
                        if (fd) {
                            if (fd->generics.empty()) {
                                addDiag(gv, DEEP_ERRORS::NOT_GENERIC_FUNCTION(gv->token, name));
                                sv.type = Ty::Any;
                                sv.dynamic = true;
                                return sv;
                            }
                            std::map<String, Type> sub;
                            std::vector<Type> gs;
                            for (size_t gi = 0; gi < gv->generics.size()
                                    && gi < fd->generics.size(); ++gi) {
                                Type gt = typeFromTypeExpr(gv->generics[gi], &cur_generics);
                                gs.push_back(gt);
                                sub.emplace(fd->generics[gi].name, gt);
                            }
                            auto subst = [&](Node* tn) -> Type {
                                tn = unwrapMod(tn);
                                if (tn && tn->type == NodeTypes::NodeVariable) {
                                    auto sit = sub.find(static_cast<struct NodeVariable*>(tn)->name);
                                    if (sit != sub.end()) return sit->second;
                                }
                                return tn ? typeFromTypeExpr(tn, &cur_generics) : Ty::Any;
                            };
                            std::vector<Type> ps;
                            for (const auto& p : fd->params) ps.push_back(subst(p.type));
                            Type rt = subst(fd->return_type);
                            sv.type = Type::FunctionType(ps, isAnyType(rt) ? Ty::Any : rt, gs);
                            return sv;
                        }
                    }
                }
                sv.type = Ty::Any;
                sv.dynamic = true;
                return sv;
            }

            case NodeTypes::NodeUnaryDereference: {
                auto* u = static_cast<struct NodeUnaryDereference*>(n);
                StaticValue pv = infer(u->node);
                if (pv.type.isPointer() && !pv.type.container_1.empty()) {
                    sv.type = pv.type.container_1[0];
                } else if (pv.type.isUnion()) {
                    Type out = Ty::Any;
                    bool first = true;
                    bool all_ptr = !pv.type.container_1.empty();
                    for (const auto& m : pv.type.container_1) {
                        if (!m.isPointer() || m.container_1.empty()) { all_ptr = false; break; }
                        out = first ? m.container_1[0] : joinType(out, m.container_1[0]);
                        first = false;
                    }
                    sv.type = all_ptr ? out : Ty::Any;
                } else {
                    sv.type = Ty::Any;
                }
                sv.dynamic = sv.type.is_any;
                return sv;
            }
            case NodeTypes::NodeUnaryAddressOf: {
                auto* u = static_cast<struct NodeUnaryAddressOf*>(n);
                // `&arr[i]` / `&tuple[i]` — тип элемента (per-index для tuple).
                Node* inner = unwrapScope(u->node);
                if (inner && inner->type == NodeTypes::NodeArrayAccess) {
                    auto* aa = static_cast<struct NodeArrayAccess*>(inner);
                    StaticValue base = infer(aa->base);
                    for (auto* ixn : aa->indices) infer(ixn);
                    Type bt = base.type;
                    if (bt.isArray() && !bt.container_1.empty()) {
                        sv.type = *bt.container_1[0];
                        return sv;
                    }
                    if (bt.isTuple() && !bt.container_1.empty()) {
                        // Для неизвестного индекса возвращаем union указателей (*A|*B),
                        // а не указатель на union (*(A|B)), чтобы совпадать с сигнатурами.
                        if (aa->indices.size() == 1) {
                            Node* ix = unwrapMod(aa->indices[0]);
                            while (ix && ix->type == NodeTypes::NodeScope)
                                ix = static_cast<struct NodeScope*>(ix)->node;
                            if (ix && ix->type == NodeTypes::NodeNumber) {
                                auto* num = static_cast<struct NodeNumber*>(ix);
                                if (num->is_integer && num->int_value >= 0
                                        && static_cast<size_t>(num->int_value) < bt.container_1.size()) {
                                    sv.type = *bt.container_1[static_cast<size_t>(num->int_value)];
                                    return sv;
                                }
                            }
                        }
                        Type out = *bt.container_1[0];
                        for (size_t ti = 1; ti < bt.container_1.size(); ++ti)
                            out = joinType(out, *bt.container_1[ti]);
                        sv.type = out;
                        return sv;
                    }
                }
                StaticValue ov = infer(u->node);
                if (!isAnyType(ov.type)) sv.type = *ov.type;
                else { sv.type = Ty::Any; sv.dynamic = true; }
                return sv;
            }
            case NodeTypes::NodePtr:
            case NodeTypes::NodeNew:
            case NodeTypes::NodeLambda:
                sv.type = Ty::Any;
                sv.dynamic = true;
                return sv;

            case NodeTypes::NodePostfixUnwrap: {
                // `x?` (авто-распаковка через __get__): вывести тип операнда,
                // чтобы резолвить вызовы/аннотации внутри (иначе `Num(9)?` не
                // резолвится). Тип результата неизвестен статически.
                auto* u = static_cast<struct NodePostfixUnwrap*>(n);
                infer(u->node);
                sv.type = Ty::Any;
                sv.dynamic = true;
                return sv;
            }

            case NodeTypes::NodeUnaryPostfixIncrement:
            case NodeTypes::NodeUnaryPostfixDecrement:
            case NodeTypes::NodeUnaryPrefixIncrement:
            case NodeTypes::NodeUnaryPrefixDecrement: {
                auto* u = static_cast<struct NodeUnaryPostfixIncrement*>(n);
                checkAssignTarget(u->node, u->token, n);   // M5: const/final
                return infer(u->node);
            }

            case NodeTypes::NodeMod: {
                // M9: кодоген читает n->value/n->resolved/n->dynamic, вычисленные
                // анализатором (интерпретатор делает это в resolveMod). Повторяем
                // дословно: переменная в области -> её модификаторы; поле структуры
                // -> модификаторы поля. `ref`-параметр делает проверку динамической.
                auto* nm = static_cast<struct NodeMod*>(n);
                nm->resolved = false;
                nm->value = false;
                Node* e = unwrapMod(nm->expr);
                if (e && e->type == NodeTypes::NodeVariable) {
                    auto* var = static_cast<struct NodeVariable*>(e);
                    if (const StaticValue* sv0 = lookup(var->name)) {
                        nm->resolved = true;
                        nm->value = ::hasModFlag(sv0->mods, nm->modifier);
                        // Модификаторы ref-параметра определяются аргументом
                        // в месте вызова — не только `ref`, но и `const`/`final`.
                        if (cur_ref_params.count(var->name))
                            nm->dynamic = true;
                    }
                } else if (e && e->type == NodeTypes::NodeMemberAccess) {
                    auto* ma = static_cast<struct NodeMemberAccess*>(e);
                    String field;
                    Node* mr = unwrapMod(ma->r_node);
                    if (mr && mr->type == NodeTypes::NodeVariable)
                        field = static_cast<struct NodeVariable*>(mr)->name;
                    StaticValue base = infer(ma->l_node);
                    if (base.type.isStruct() && !field.empty()) {
                        auto sit = struct_syms.find(base.type.name);
                        if (sit != struct_syms.end()) {
                            auto mit = sit->second.field_mods.find(field);
                            if (mit != sit->second.field_mods.end()) {
                                nm->resolved = true;
                                nm->value = ::hasModFlag(mit->second, nm->modifier);
                            }
                        }
                    }
                } else if (e && e->type == NodeTypes::NodeBinaryScopeResolution) {
                    // `Struct::field` / `Ns::Struct::field`: статическое поле
                    // структуры. Namespace-переменная (`Ns::x`) не совпадёт с
                    // struct_syms, поэтому остаётся нерезолвленной.
                    auto* sr = static_cast<struct NodeBinaryScopeResolution*>(e);
                    Node* l = unwrapScope(sr->l_node);
                    while (l && l->type == NodeTypes::NodeBinaryScopeResolution)
                        l = unwrapScope(static_cast<struct NodeBinaryScopeResolution*>(l)->r_node);
                    Node* r = unwrapMod(sr->r_node);
                    if (l && l->type == NodeTypes::NodeVariable
                            && r && r->type == NodeTypes::NodeVariable) {
                        String sn = static_cast<struct NodeVariable*>(l)->name;
                        String field = static_cast<struct NodeVariable*>(r)->name;
                        auto sit = struct_syms.find(sn);
                        if (sit != struct_syms.end()) {
                            auto mit = sit->second.field_mods.find(field);
                            if (mit != sit->second.field_mods.end()) {
                                nm->resolved = true;
                                nm->value = ::hasModFlag(mit->second, nm->modifier);
                            }
                        }
                    }
                }
                sv.type = Ty::Bool;
                return sv;
            }
            case NodeTypes::NodeSizeOf:
                sv.type = Ty::i64;
                return sv;
            case NodeTypes::NodeTypeOf: {
                auto* t = static_cast<struct NodeTypeOf*>(n);
                // M9 (вариант B): typeof/typeis сворачиваются в СТАТИЧЕСКИЙ тип.
                // Интерпретатор использует рантайм-тип значения; здесь — тип,
                // выведенный статикой (может быть шире, напр. i64|f64 вместо i64).
                // typeis(refParam): объявленный тип принадлежит аргументу вызова,
                // а не параметру `any`. Как и mod(), помечаем узел динамическим —
                // кодогенератор прочитает тип из rt::Box::dtype, принесённый вызовом.
                Node* te = unwrapScope(t->expr);
                bool ref_decl_type = t->is_static && te && te->type == NodeTypes::NodeVariable
                        && cur_ref_params.count(static_cast<struct NodeVariable*>(te)->name) > 0;
                if (ref_decl_type) {
                    t->dynamic = true;
                    t->has_static_type = false;
                    t->static_type_ambiguous = false;
                }
                StaticValue inner = infer(t->expr);
                // typeis читает объявленный тип, который не меняется при
                // присваивании; typeof читает текущий тип значения.
                Type st = (t->is_static && inner.has_declared_type)
                        ? inner.declared_type : inner.type;
                // Различаем явную аннотацию (`let v: any`) и выведенный any
                // (`let a = maybe(false)`): первый должен сворачиваться в `any`,
                // второй — уходить в runtime-dispatch (например, вернуть Null).
                t->declared_static_type = t->is_static && inner.explicit_declared_type
                        && !ref_decl_type;
                // typeis — это тип САМОЙ переменной (объявленный), а не тип её
                // текущего значения. Поэтому `typeis(v: any)` сворачивается в
                // `any`, даже хотя infer(v) == any и раньше уходил в runtime.
                // typeof (не is_static) по-прежнему берёт рантайм-тип значения.
                // ::type на типе-массиве: элемент известен даже при size<0.
                if (st.isArray() && !st.container_1.empty()
                        && !isAnyType(st.container_1[0])) {
                    t->static_type_elem = st.container_1[0].toString();
                    t->has_static_elem = true;
                }
                // typeof (не is_static) — тип ЗНАЧЕНИЯ: сворачивать нельзя,
                // иначе `let a: i64|f64 = 5` даст union вместо i64, а
                // `typeof(Array[any])` потеряет рантайм-юнион элементов.
                bool fold_static = t->is_static && !ref_decl_type;
                // typeof инстанса generic-структуры сворачиваем в реифицированный
                // тип (`Pair[str, bool]`). Для значений-типов (`let V = S:[T,N]`)
                // это неверно: там typeof(V) == StructType, поэтому оставляем
                // runtime-dispatch.
                bool fold_struct_typeof = !t->is_static && !inner.is_type_value
                        && st.isStruct() && !st.name.empty();
                if (!fold_static && !fold_struct_typeof && st.isEnum() && !st.name.empty()
                        && !t->has_static_type) {
                    // Вариант enum — числовой Box в рантайме, но его тип известен
                    // на этапе компиляции: typeof(E::B) == E.
                    t->static_type = st.toString();
                    t->has_static_type = true;
                }
                if (fold_static || fold_struct_typeof) {
                    String repr;
                    if (t->is_static && st.isStruct() && !st.name.empty()) repr = String("StructType");
                    else if (st.type == TypeType::BASE && st.name == "StructType") repr = String("StructType");
                    else if (st.type == TypeType::BASE && st.name == "Type") repr = String("Type");
                    else repr = st.toString();
                    if (!t->has_static_type) {
                        t->static_type = repr;
                        t->has_static_type = true;
                    } else if (t->static_type != repr) {
                        t->static_type_ambiguous = true;
                    }
                }
                sv.type = Ty::Type_;
                return sv;
            }

            // `typeof(x)::type` / `::size`, enum-доступ, статики структур:
            // просто выводим обе стороны (важно — вывести l_node, чтобы у
            // вложенного typeof проставились static_type_elem/static_type).
            case NodeTypes::NodeBinaryScopeResolution: {
                auto* sr = static_cast<struct NodeBinaryScopeResolution*>(n);
                // P2-13: корень `Nope::x` должен диагностироваться и в -build.
                // Rename-корень может быть переменной, встроенным именем,
                // структурой или функцией; иначе — undefined variable.
                Node* root = unwrapScope(sr->l_node);
                while (root && root->type == NodeTypes::NodeBinaryScopeResolution)
                    root = unwrapScope(static_cast<struct NodeBinaryScopeResolution*>(root)->l_node);
                String root_name;
                if (root && root->type == NodeTypes::NodeVariable) {
                    const String& nm = static_cast<struct NodeVariable*>(root)->name;
                    root_name = nm;
                    if (!lookup(nm) && !isBuiltinName(nm)
                            && !struct_syms.count(nm) && !fn_summaries.count(nm)
                            && !known_scope_roots.count(nm))
                        addDiag(sr, DEEP_ERRORS::UNDEFINED_VARIABLE(sr->member_token, nm));
                }
                StaticValue l = infer(sr->l_node);
                infer(sr->r_node);
                String rname;
                Node* r = unwrapMod(sr->r_node);
                if (r && r->type == NodeTypes::NodeVariable)
                    rname = static_cast<struct NodeVariable*>(r)->name;
                if (isTypeValue(l.type) && rname == "size") { sv.type = Ty::i64; return sv; }
                if (isTypeValue(l.type) && rname == "type") { sv.type = Ty::Type_; return sv; }
                if (!root_name.empty() && enum_variants.count(root_name)
                        && enum_variants[root_name].count(rname)) {
                    sv.type = Type::EnumType(root_name);
                    return sv;
                }
                sv.type = Ty::Any;
                sv.dynamic = true;
                return sv;
            }

            case NodeTypes::NodeFunctionCall: {
                auto* call = static_cast<struct NodeFunctionCall*>(n);
                std::vector<StaticValue> argv;
                argv.reserve(call->args.size());
                bool has_named = false;
                for (auto* a : call->args) {
                    Node* au = unwrapScope(a);
                    if (au && au->type == NodeTypes::NodeNamedArgument) {
                        has_named = true;
                        argv.push_back(infer(static_cast<struct NodeNamedArgument*>(au)->value));
                    } else {
                        argv.push_back(infer(a));
                    }
                }
                Node* callee = unwrapScope(call->callee);
                diagnoseIndexedFunctionCall(callee);
                const FnSummary* resolved = nullptr;
                String dbg_name;
                std::vector<FnSummary> namedFiltered; // перегрузки, отобранные по :<names>
                // Явные generic-аргументы вызова: `f:[T](...)` или `S:[T](...)`.
                std::vector<Node*> explicit_generics;
                if (!has_named) {
                    if (callee && callee->type == NodeTypes::NodeVariable) {
                        auto* cn = static_cast<struct NodeVariable*>(callee);
                        // не резолвим по имени, если это локальная переменная
                        // (вызов значения-функции — кодоген разбирает сам).
                        // Перегруженные top-level функции резолвим: иначе
                        // кодоген-fallback не различает StructType и объект
                        // структуры с __call__ (оба дают "unknown").
                        if (!lookup(cn->name) || isGlobalOverloadName(cn->name) ||
                                isGlobalRefFunction(cn->name) ||
                                struct_syms.count(cn->name)) {
                            if (!call->generics.empty())
                                explicit_generics = call->generics;
                            if (!call->param_names.empty()) {
                                auto fit = fn_summaries.find(cn->name);
                                if (fit != fn_summaries.end())
                                    for (auto& s : fit->second)
                                        if (genericParamNamesMatchDecl(s.decl, call->param_names))
                                            namedFiltered.push_back(s);
                                if (namedFiltered.empty()) {
                                    Token tok = call->names_open.type != TypeOfToken::DUMMY
                                        ? call->names_open : call->open_token;
                                    String avail;
                                    if (fit != fn_summaries.end())
                                        avail = describeFnSummaries(fit->second, cn->name);
                                    addDiag(call, DEEP_ERRORS::GENERIC_OVERLOAD_NOT_FOUND(
                                        tok, cn->name, joinParamNames(call->param_names), avail));
                                } else {
                                    resolved = chooseOverloadList(namedFiltered, argv, /*skipSelf=*/false);
                                }
                            } else {
                                resolved = chooseOverload(cn->name, argv);
                            }
                            if (!resolved) {
                                // структура как вызываемое значение: `Number(20)` -> __call__ (static)
                                auto sit = struct_syms.find(cn->name);
                                if (sit != struct_syms.end()) {
                                    auto mit = sit->second.methods.find("__call__");
                                    if (mit != sit->second.methods.end())
                                        resolved = chooseOverloadList(mit->second, argv, /*skipSelf=*/false);
                                }
                            }
                            dbg_name = cn->name;
                            // M5: диагностика неразрешённого вызова. Консервативно:
                            // структуры/enum/встроенные имена не трогаем (у них своя
                            // семантика конструктора/приведения).
                            if (!resolved && !struct_syms.count(cn->name)
                                    && !isBuiltinName(cn->name)) {
                                auto fit = fn_summaries.find(cn->name);
                                if (fit != fn_summaries.end()) {
                                    if (!anyAcceptsArity(fit->second, argv.size(), false))
                                        addDiag(call, DEEP_ERRORS::NO_MATCHING_OVERLOAD(
                                            call->open_token, call->close_token, cn->name,
                                            argsTypeStringOf(argv)));
                                } else {
                                    addDiag(call, DEEP_ERRORS::FUNCTION_NOT_FOUND(
                                        cn->token, cn->name));
                                }
                            }
                        }
                    } else if (callee && callee->type == NodeTypes::NodeGenericFnValue) {
                        // `S:[T](...)` — реифицированная generic-структура как
                        // callable: резолвим её static `__call__`.
                        auto* gv = static_cast<struct NodeGenericFnValue*>(callee);
                        explicit_generics = gv->generics;
                        Node* base = unwrapScope(gv->callee);
                        while (base && base->type == NodeTypes::NodeModifier)
                            base = unwrapScope(static_cast<struct NodeModifier*>(base)->node);
                        if (base && base->type == NodeTypes::NodeVariable) {
                            const String& name = static_cast<struct NodeVariable*>(base)->name;
                            auto sit = struct_syms.find(name);
                            if (sit != struct_syms.end()) {
                                auto mit = sit->second.methods.find(String(U"__call__"));
                                if (mit != sit->second.methods.end())
                                    resolved = chooseOverloadList(mit->second, argv,
                                                                  /*skipSelf=*/false);
                            }
                            dbg_name = name;
                        }
                    } else if (callee && callee->type == NodeTypes::NodeMemberAccess) {
                        auto* ma = static_cast<struct NodeMemberAccess*>(callee);
                        String memb;
                        Node* mr = unwrapMod(ma->r_node);
                        if (mr && mr->type == NodeTypes::NodeVariable)
                            memb = static_cast<struct NodeVariable*>(mr)->name;
                        StaticValue recv = infer(ma->l_node);
                        if (recv.type.isStruct() && !memb.empty()) {
                            auto sit = struct_syms.find(recv.type.name);
                            if (sit != struct_syms.end()) {
                                auto mit = sit->second.methods.find(memb);
                                if (mit != sit->second.methods.end()) {
                                    resolved = chooseOverloadList(mit->second, argv, /*skipSelf=*/true);
                                    // M5: метод есть, но ни одна перегрузка не принимает
                                    // такое число аргументов.
                                    if (!resolved
                                            && !anyAcceptsArity(mit->second, argv.size(), true))
                                        addDiag(call, DEEP_ERRORS::NO_MATCHING_OVERLOAD(
                                            call->open_token, call->close_token, memb,
                                            argsTypeStringOf(argv)));
                                } else if (!sit->second.has_generics && !sit->second.fields.count(memb)) {
                                    // M5: у структуры нет ни поля, ни метода с таким именем.
                                    addDiag(call, DEEP_ERRORS::METHOD_NOT_FOUND(
                                        ma->member_token, memb, recv.type.name));
                                }
                            }
                        }
                        dbg_name = memb;
                    } else if (callee && callee->type == NodeTypes::NodeBinaryScopeResolution) {
                        auto* sr = static_cast<struct NodeBinaryScopeResolution*>(callee);
                        Node* ln = unwrapMod(sr->l_node);
                        Node* rn = unwrapMod(sr->r_node);
                        String lname, rname;
                        if (ln && ln->type == NodeTypes::NodeVariable)
                            lname = static_cast<struct NodeVariable*>(ln)->name;
                        if (rn && rn->type == NodeTypes::NodeVariable)
                            rname = static_cast<struct NodeVariable*>(rn)->name;
                        // `Struct:[T,...]::static_method(...)` — реифицированный
                        // generic-конструктор/статический метод. Резолвим метод
                        // по символу структуры, чтобы получить объявленный возврат
                        // (например `Pair:[A,B]::make` -> `Pair:[str,bool]`).
                        Node* scoped_base = unwrapScope(sr->l_node);
                        while (scoped_base && scoped_base->type == NodeTypes::NodeModifier)
                            scoped_base = unwrapScope(static_cast<struct NodeModifier*>(scoped_base)->node);
                        if (scoped_base && scoped_base->type == NodeTypes::NodeGenericFnValue
                                && !rname.empty()) {
                            auto* gv = static_cast<struct NodeGenericFnValue*>(scoped_base);
                            Node* gbase = unwrapScope(gv->callee);
                            while (gbase && gbase->type == NodeTypes::NodeModifier)
                                gbase = unwrapScope(static_cast<struct NodeModifier*>(gbase)->node);
                            if (gbase && gbase->type == NodeTypes::NodeVariable) {
                                String sname = static_cast<struct NodeVariable*>(gbase)->name;
                                auto sit = struct_syms.find(sname);
                                if (sit != struct_syms.end() && !sit->second.generics.empty()) {
                                    auto mit = sit->second.methods.find(rname);
                                    if (mit != sit->second.methods.end())
                                        resolved = chooseOverloadList(mit->second, argv, /*skipSelf=*/false);
                                    dbg_name = sname + "::" + rname;
                                }
                            }
                        }
                        if (!lname.empty() && !rname.empty()) {
                            auto sit = struct_syms.find(lname);
                            if (sit != struct_syms.end()) {
                                if (!sit->second.has_generics) {
                                    auto mit = sit->second.methods.find(rname);
                                    if (mit != sit->second.methods.end()) {
                                        resolved = chooseOverloadList(mit->second, argv, /*skipSelf=*/false);
                                        // M5: только instance-методы вызваны как `Struct::m()`
                                        // без ресивера.
                                        bool has_static = false;
                                        for (const auto& f : mit->second) if (f.is_static) { has_static = true; break; }
                                        if (!has_static)
                                            addDiag(call, DEEP_ERRORS::INSTANCE_METHOD_SCOPE_CALL(
                                                sr->member_token, rname, lname));
                                    }
                                }
                            } else {
                                auto it = fn_summaries.find(lname + "::" + rname);
                                if (it != fn_summaries.end())
                                    resolved = chooseOverloadList(it->second, argv, /*skipSelf=*/false);
                            }
                            dbg_name = lname + "::" + rname;
                        }
                    }
                }
                if (resolved) {
                    resolved_calls[(Node*)call] = resolved->decl;
                    if (debug_dump)
                        std::fprintf(stderr, "[types] call %s -> ret %s\n",
                                     dbg_name.to_utf8().c_str(),
                                     resolved->ret.toString().to_utf8().c_str());
                    if (resolved->ret_known) {
                        sv.type = resolved->ret;
                        std::map<String, Type> bindings;

                        // Связать generic-параметры функции (например Pair:[A,B](...))
                        if (resolved->decl &&
                            resolved->decl->type == NodeTypes::NodeFunctionDeclaration) {
                            auto* fd = static_cast<struct NodeFunctionDeclaration*>(resolved->decl);
                            if (!fd->generics.empty()) {
                                std::set<String> fgnames;
                                for (const auto& g : fd->generics) fgnames.insert(g.name);
                                for (size_t gi = 0; gi < explicit_generics.size()
                                        && gi < fd->generics.size(); ++gi) {
                                    bindings.emplace(fd->generics[gi].name,
                                        typeFromTypeExpr(explicit_generics[gi],
                                                         &cur_generics));
                                }
                                for (size_t pi = 0; pi < resolved->params.size()
                                        && pi < argv.size(); ++pi) {
                                    if (!resolved->params[pi].is_generic) continue;
                                    Node* ptn = unwrapMod(fd->params[pi].type);
                                    if (!ptn || ptn->type != NodeTypes::NodeVariable) continue;
                                    String gname = static_cast<struct NodeVariable*>(ptn)->name;
                                    if (fgnames.count(gname))
                                        bindings.emplace(gname, argv[pi].type);
                                }
                            }
                        }

                        // Связать generic-параметры структуры-ресивера (методы generic struct).
                        if (callee && callee->type == NodeTypes::NodeMemberAccess) {
                            auto* ma = static_cast<struct NodeMemberAccess*>(callee);
                            StaticValue recv = infer(ma->l_node);
                            if (recv.type.isStruct()) {
                                auto sit = struct_syms.find(recv.type.name);
                                if (sit != struct_syms.end() && !sit->second.generics.empty()) {
                                    size_t ti = 0, vi = 0;
                                    for (size_t gi = 0; gi < sit->second.generics.size(); ++gi) {
                                        const auto& g = sit->second.generics[gi];
                                        if (recv.type.arg_mask & (1u << static_cast<unsigned>(gi))) {
                                            if (ti < recv.type.container_1.size())
                                                bindings.emplace(g.name, recv.type.container_1[ti]);
                                            ti++;
                                        } else {
                                            // value-generic: оставляем symbolic name as-is
                                            if (vi < recv.type.int_args.size()) { /* numeric, no Type binding */ }
                                            vi++;
                                        }
                                    }
                                }
                            }
                        } else if (callee && callee->type == NodeTypes::NodeBinaryScopeResolution) {
                            auto* sr = static_cast<struct NodeBinaryScopeResolution*>(callee);
                            Node* ln = unwrapMod(sr->l_node);
                            if (ln && ln->type == NodeTypes::NodeGenericFnValue) {
                                // e.g. Pair:[str,bool]::make(...)
                                auto* gv = static_cast<struct NodeGenericFnValue*>(ln);
                                Node* gbase = unwrapScope(gv->callee);
                                if (gbase && gbase->type == NodeTypes::NodeVariable) {
                                    String sname = static_cast<struct NodeVariable*>(gbase)->name;
                                    auto sit = struct_syms.find(sname);
                                    if (sit != struct_syms.end()) {
                                        for (size_t gi = 0; gi < gv->generics.size() && gi < sit->second.generics.size(); ++gi) {
                                            bindings.emplace(sit->second.generics[gi].name,
                                                typeFromTypeExpr(gv->generics[gi], &cur_generics));
                                        }
                                    }
                                }
                            }
                        }

                        if (!bindings.empty()) {
                            sv.type = substituteGenerics(resolved->ret, bindings);
                        }
                        return sv;
                    }
                }
                sv.type = Ty::Any;
                sv.dynamic = true;
                return sv;
            }

            default:
                sv.type = Ty::Any;
                sv.dynamic = true;
                return sv;
        }
    }

    // ---------- операторы/объявления (минимально, M1) ----------
    void statement(Node* n) {
        n = unwrapScope(n);
        if (!n) return;
        // Модификаторы (const/final/strict/ref/static/public/...): снимаем
        // обёртки NodeModifier, запоминая неизменяемость (M5). Иначе объявление
        // `const let x = ...;` вообще не попало бы в область видимости.
        bool m_const = false, m_final = false;
        std::vector<String> decl_mods;
        while (n && n->type == NodeTypes::NodeModifier) {
            auto* mod = static_cast<struct NodeModifier*>(n);
            decl_mods.push_back(mod->name);
            if (mod->name == "const") m_const = true;
            else if (mod->name == "final") m_final = true;
            n = unwrapScope(mod->node);
        }
        if (!n) return;
        switch (n->type) {
            case NodeTypes::NodeStatementsScope: {
                auto* s = static_cast<struct NodeStatementsScope*>(n);
                pushScope();
                for (auto* c : s->nodes) statement(c);
                popScope();
                return;
            }
            case NodeTypes::NodeStructDeclaration: {
                // M9: анализ тел методов структуры — только ради аннотаций
                // (mod/typeof) внутри тел; диагностики подавлены, self типизирован
                // структурой. Иначе `mod(self._inner, strict)` не резолвится.
                auto* sd = static_cast<struct NodeStructDeclaration*>(n);
                Node* body = unwrapMod(sd->body);
                if (!body || body->type != NodeTypes::NodeStatementsScope) return;
                auto* ss = static_cast<struct NodeStatementsScope*>(body);
                Type self_t = Type::StructType(sd->name);
                for (Node* m : ss->nodes) {
                    Node* u = m;
                    while (u && u->type == NodeTypes::NodeModifier)
                        u = unwrapMod(static_cast<struct NodeModifier*>(u)->node);
                    u = unwrapMod(u);
                    if (!u || u->type != NodeTypes::NodeFunctionDeclaration) continue;
                    auto* fd = static_cast<struct NodeFunctionDeclaration*>(u);
                    bool saved_suppress = suppress_diag;
                    suppress_diag = true;
                    std::set<String> saved_generics = cur_generics;
                    cur_generics.clear();
                    for (const auto& g : sd->generics) cur_generics.insert(g.name);
                    for (const auto& g : fd->generics) cur_generics.insert(g.name);
                    pushScope();
                    for (const auto& p : fd->params) {
                        StaticValue pv;
                        pv.type = (p.name == "self") ? self_t
                                                     : typeFromTypeExpr(p.type, &cur_generics);
                        if (pv.type.is_auto) pv.type = Ty::Any;
                        setDeclared(pv, pv.type);
                        pv.explicit_declared_type = p.type != nullptr;
                        pv.mods = p.modifiers;
                        declare(p.name, pv);
                        if (::hasModFlag(p.modifiers, "ref")) cur_ref_params.insert(p.name);
                    }
                    Type saved_ret = cur_ret;
                    bool saved_known = cur_ret_known;
                    std::set<String> saved_ref = cur_ref_params;
                    cur_ret = typeFromTypeExpr(fd->return_type, &cur_generics);
                    cur_ret_known = !isAnyType(cur_ret);
                    statement(fd->body);
                    cur_ret = saved_ret;
                    cur_ret_known = saved_known;
                    cur_ref_params = saved_ref;
                    cur_generics = saved_generics;
                    popScope();
                    suppress_diag = saved_suppress;
                }
                return;
            }
            case NodeTypes::NodeVariableDeclaration: {
                auto* d = static_cast<struct NodeVariableDeclaration*>(n);
                StaticValue v;
                StaticValue rhs;
                bool has_rhs = (d->value_node != nullptr);
                bool auto_typed = false;
                if (d->type_node) {
                    v.type = typeFromTypeExpr(d->type_node, &cur_generics);
                    auto_typed = (v.type.is_auto);
                }
                if (has_rhs) {
                    rhs = infer(d->value_node);
                    if (!d->type_node || auto_typed) {
                        v.type = rhs.type;
                        v.is_const = rhs.is_const;
                        // `let V = S:[i64, 10]` — значение-тип, а не инстанс:
                        // typeof(V) должен остаться StructType (runtime-dispatch).
                        v.is_type_value = rhs.is_type_value;
                    }
                    v.nullable = rhs.nullable;
                }
                if (!d->type_node && d->value_node) {
                    Node* vn = unwrapScope(d->value_node);
                    if (vn && vn->type == NodeTypes::NodeVariable) {
                        String nm = static_cast<struct NodeVariable*>(vn)->name;
                        if (struct_syms.count(nm)) v.type = Type(TypeType::BASE, "StructType");
                    }
                }
                // `strict let f: Func = ...`: wildcard callable reject non-callable
                // already in the static engine (the full interpreter does the same
                // in DeepAnalizer). Other strict annotations keep their existing
                // diagnostic policy; only `Func` is checked here to avoid changing
                // unrelated native behavior.
                if (d->type_node && has_rhs && v.type.isAnyCallable()
                        && hasModFlag(decl_mods, "strict")
                        && !rhs.dynamic && !rhs.type.isAny() && !rhs.type.isAuto()
                        && !(rhs.type >> v.type)) {
                    addDiag(d, DEEP_ERRORS::STRICT_TYPE_MISMATCH(
                        d->name_token, v.type.toString(), rhs.type.toString()));
                }
                if (v.type.is_auto) v.type = Ty::Any;
                setDeclared(v, v.type);
                v.explicit_declared_type = d->type_node != nullptr;
                v.immutable = m_const;
                v.final_decl = m_final;
                v.mods = decl_mods;
                declare(d->name, v);

                if (d->value_node) {
                    local_types.emplace(
                        ((unsigned long long)(unsigned int)d->name_token.position.line << 32)
                            | (unsigned int)d->name_token.position.index,
                        v.type);
                    if (auto_typed && d->type_node
                            && d->type_node->type == NodeTypes::NodeVariable) {
                        auto* tn = static_cast<struct NodeVariable*>(d->type_node);
                        int hl = tn->token.position.line;
                        int hc = tn->token.position.index + tn->token.position.size;
                        String hlabel(" > ");
                        hlabel += v.type.toString();
                        inlay_hints.push_back({hl, hc, hlabel});
                        if (debug_dump)
                            std::fprintf(stderr, "[types] let %s : %s\n",
                                         d->name.to_utf8().c_str(), v.type.toString().to_utf8().c_str());
                    }
                }
                return;
            }
            case NodeTypes::NodeFunctionDeclaration: {
                auto* fd = static_cast<struct NodeFunctionDeclaration*>(n);
                // Сигнатура уже собрана пред-проходом (collectFunctions).
                // Тело функции: параметры в области, хинты локалов внутри функций.
                std::set<String> saved_generics = cur_generics;
                cur_generics.clear();
                for (const auto& g : fd->generics) cur_generics.insert(g.name);
                pushScope();
                for (const auto& p : fd->params) {
                    StaticValue pv;
                    pv.type = typeFromTypeExpr(p.type, &cur_generics);
                    if (pv.type.is_auto) pv.type = Ty::Any;
                    pv.mods = p.modifiers;
                    declare(p.name, pv);
                    if (::hasModFlag(p.modifiers, "ref")) cur_ref_params.insert(p.name);
                }
                // M5: объявленный возврат — контекст для проверки `ret`.
                Type saved_ret = cur_ret;
                bool saved_known = cur_ret_known;
                std::set<String> saved_ref_params = cur_ref_params;
                cur_ret = typeFromTypeExpr(fd->return_type, &cur_generics);
                cur_ret_known = !isAnyType(cur_ret);
                statement(fd->body);
                cur_ret = saved_ret;
                cur_ret_known = saved_known;
                cur_ref_params = saved_ref_params;
                cur_generics = saved_generics;
                popScope();
                return;
            }
            case NodeTypes::NodeIf: {
                auto* i = static_cast<struct NodeIf*>(n);
                StaticValue cond = infer(i->condition);
                if (!isBoolLike(cond))
                    addDiag(n, DEEP_ERRORS::IF_CONDITION_NOT_BOOL(i->token, cond.type.toString()));
                std::vector<std::map<String, StaticValue>> base = scopes;
                scopes = base; pushScope(); statement(i->then_body);
                auto then_s = scopes;
                scopes = base; pushScope(); statement(i->else_body);
                auto else_s = scopes;
                scopes = base;
                mergeBranches(base, then_s, else_s);
                return;
            }
            case NodeTypes::NodeWhile: {
                auto* w = static_cast<struct NodeWhile*>(n);
                StaticValue cond = infer(w->condition);
                if (!isBoolLike(cond))
                    addDiag(n, DEEP_ERRORS::LOOP_CONDITION_NOT_BOOL(w->token, cond.type.toString()));
                // M3: один проход по телу + widening (join входа и выхода) —
                // тип переменной, меняющейся в теле, безопасно расширяется.
                auto base = scopes;
                scopes = base; pushScope(); statement(w->body);
                auto after = scopes;
                scopes = base;
                mergeBranches(base, after, base);
                return;
            }
            case NodeTypes::NodeFor: {
                auto* f = static_cast<struct NodeFor*>(n);
                auto base = scopes;
                pushScope();
                statement(f->init);
                StaticValue cond = infer(f->check);
                if (f->check && !isBoolLike(cond))
                    addDiag(n, DEEP_ERRORS::LOOP_CONDITION_NOT_BOOL(f->token, cond.type.toString()));
                pushScope(); statement(f->body); popScope();
                infer(f->update);
                auto after = scopes;
                scopes = base;
                mergeBranches(base, after, base);
                return;
            }
            case NodeTypes::NodeForEach: {
                auto* fe = static_cast<struct NodeForEach*>(n);
                StaticValue src = infer(fe->source);
                Type elem = Ty::Any;
                // `Any` = тип неизвестен (например, обобщённая структура, чей тип
                // не удалось вывести). Такие случаи НЕ диагностируем: сравнение
                // Type с Any всегда истинно, поэтому `src.type == Ty::Str` и т.п.
                // дают ложные срабатывания.
                const bool known = !src.type.is_any && !src.type.is_auto;
                if ((src.type.isArray() || src.type.isTuple()) && !src.type.container_1.empty())
                    elem = src.type.container_1[0];
                else if (known && src.type == Ty::Str)
                    elem = Ty::Char;
                if (fe->by_ref && known && src.type == Ty::Str) {
                    Token tk = fe->decl ? fe->decl->name_token : fe->of_token;
                    addDiag(fe, SEMANTIC_ERRORS::REF_BAD_TARGET(
                        tk, fe->decl ? fe->decl->name : String("element")));
                }
                // `ref`-цикл по обёртке с `__of__`, возвращающим контейнер ПО ЗНАЧЕНИЮ,
                // бесполезен (правка ушла бы в копию) — отклоняем, как и интерпретатор.
                if (fe->by_ref && src.type.isStruct()) {
                    auto sit = struct_syms.find(src.type.name);
                    if (sit != struct_syms.end()) {
                        auto mit = sit->second.methods.find(String(U"__of__"));
                        if (mit != sit->second.methods.end() && !mit->second.empty()
                                && mit->second[0].decl
                                && !static_cast<struct NodeFunctionDeclaration*>(mit->second[0].decl)->returns_ref) {
                            Token tk = fe->decl ? fe->decl->name_token : fe->of_token;
                            addDiag(fe, SEMANTIC_ERRORS::REF_BAD_TARGET(
                                tk, fe->decl ? fe->decl->name : String("element")));
                        }
                    }
                }
                auto base = scopes;
                pushScope();
                StaticValue ev;
                ev.type = elem;
                if (fe->decl && fe->decl->type_node) {
                    Type ann = typeFromTypeExpr(fe->decl->type_node, &cur_generics);
                    if (!ann.is_auto) ev.type = ann;
                }
                if (fe->by_ref) ev.immutable = false;
                setDeclared(ev, ev.type);
                ev.explicit_declared_type = fe->decl && fe->decl->type_node != nullptr;
                if (fe->decl) declare(fe->decl->name, ev);
                pushScope(); statement(fe->body); popScope();
                auto after = scopes;
                scopes = base;
                mergeBranches(base, after, base);
                return;
            }
            case NodeTypes::NodeReturn: {
                auto* r = static_cast<struct NodeReturn*>(n);
                StaticValue v = infer(r->expr);
                // M5: `ret expr` несовместим с объявленным `-> T`. Только при
                // известном типе выражения (Any не диагностируем).
                {
                    auto mentionsGeneric = [&](const Type& t, auto&& self) -> bool {
                        if (t.type == TypeType::BASE && cur_generics.count(t.name)) return true;
                        for (const auto& c : t.container_1) if (self(c, self)) return true;
                        for (const auto& c : t.container_2) if (self(c, self)) return true;
                        for (const auto& c : t.container_3) if (self(c, self)) return true;
                        return false;
                    };
                    if (cur_ret_known && r->expr && !isAnyType(v.type)
                            && !mentionsGeneric(cur_ret, mentionsGeneric)
                            && !mentionsGeneric(v.type, mentionsGeneric)
                            && !(cur_ret << v.type))
                        addDiag(r, DEEP_ERRORS::RETURN_TYPE_MISMATCH(
                            r->token, cur_ret.toString(), v.type.toString()));
                }
                return;
            }
            case NodeTypes::NodeEcho:
                infer(static_cast<struct NodeEcho*>(n)->expr);
                return;
            case NodeTypes::NodeOut: {
                auto* o = static_cast<struct NodeOut*>(n);
                for (auto* e : o->exprs) infer(e);
                return;
            }
            case NodeTypes::NodeOutln: {
                auto* o = static_cast<struct NodeOutln*>(n);
                for (auto* e : o->exprs) infer(e);
                return;
            }
            case NodeTypes::NodeAssert: {
                auto* a = static_cast<struct NodeAssert*>(n);
                StaticValue cond = infer(a->check);
                if (!isBoolLike(cond))
                    addDiag(n, DEEP_ERRORS::ASSERT_CONDITION_NOT_BOOL(a->token, cond.type.toString()));
                if (a->message) infer(a->message);
                return;
            }
            case NodeTypes::NodeExit:
                infer(static_cast<struct NodeExit*>(n)->expr);
                return;
            case NodeTypes::NodeDelete: {
                auto* d = static_cast<struct NodeDelete*>(n);
                StaticValue base = infer(d->expr);
                if (d->index) infer(d->index);
                // M9: `del arr, i` уменьшает длину массива-переменной на 1.
                Node* tgt = unwrapScope(d->expr);
                if (tgt && tgt->type == NodeTypes::NodeVariable
                        && base.type.isArray() && base.type.size >= 0) {
                    StaticValue nv = base;
                    nv.type = Type::ArrayType(base.type.container_1.empty() ? Ty::Any
                                                : base.type.container_1[0],
                                              base.type.size - 1);
                    assignTo(d->expr, nv);
                }
                return;
            }
            case NodeTypes::NodeAppend: {
                auto* a = static_cast<struct NodeAppend*>(n);
                // P2-13: интерпретатор требует lvalue; без этой проверки -build
                // молча эмитил `/* TBD append lhs */` и ничего не делал.
                if (!pathIsLvalue(a->array_expr))
                    addDiag(a, DEEP_ERRORS::APPEND_TARGET_NOT_LVALUE(a->token, "expr"));
                infer(a->array_expr);
                infer(a->value_expr);
                return;
            }
            case NodeTypes::NodeReserve: {
                auto* r = static_cast<struct NodeReserve*>(n);
                if (!pathIsLvalue(r->array_expr))
                    addDiag(r, DEEP_ERRORS::RESERVE_TARGET_NOT_LVALUE(r->token, "expr"));
                infer(r->array_expr);
                infer(r->count_expr);
                return;
            }
            case NodeTypes::NodeEvalBlock: {
                // M7: тело eval анализируется прозрачно в текущей области (top-level
                // → объявления попадают в глобальную область). Размещение проверяет
                // парсер; исполнение/заморозка значений — M8.
                auto* ev = static_cast<struct NodeEvalBlock*>(n);
                if (ev->body) statement(ev->body);
                return;
            }
            case NodeTypes::NodeBinaryAssignment:
                // Присваивание — узел-оператор (ST), но имеет побочный эффект:
                // обновляет статический тип переменной. Прогоняем через вывод.
                infer(n);
                return;
            default:
                // Выражения-операторы (присваивания, ++/--, вызовы) прогоняем
                // через вывод типа — это обновляет статический тип переменных.
                if (n->op == EX) infer(n);
                return;
        }
    }

    void operator()() {
        debug_dump = std::getenv("LUMEN_TYPES") != nullptr;
        collectStructs(ast);     // M4: сначала структуры (типы полей/методов)
        collectFunctions(ast);   // M4: затем функции (до анализа вызовов)
        collectScopeRoots(ast);  // P2-13: enum/namespace как левая часть `::`
        pushScope();   // глобальная область
        // typeis(name) для имён, которые codebase -r держит как тип-значения.
        auto declareStatic = [&](const String& name, const Type& t) {
            StaticValue v;
            v.type = t;
            setDeclared(v, t);
            declare(name, v);
        };
        for (const auto& kv : struct_syms)
            declareStatic(kv.first, Type(TypeType::BASE, "StructType"));
        for (const auto& nm : enum_roots)
            declareStatic(nm, Type::EnumType(nm));
        for (const auto& nm : namespace_roots)
            declareStatic(nm, Ty::Namespace);
        for (const auto& kv : fn_summaries)
            if (!kv.second.empty()) declareStatic(kv.first, kv.second[0].callable);
        for (Node* node : ast) {
            if (aborted) break;
            // M8: собрать top-level eval-блоки для последующего исполнения
            // драйвером (движок интерпретатора исполнит только их). Снимаем
            // возможные обёртки-модификаторы/wrapper-скоупы.
            Node* top = unwrapScope(node);
            while (top && top->type == NodeTypes::NodeModifier)
                top = unwrapScope(static_cast<struct NodeModifier*>(top)->node);
            if (top && top->type == NodeTypes::NodeEvalBlock)
                eval_blocks.push_back(top);
            statement(node);
        }
        if (debug_dump && !scopes.empty()) {
            std::fprintf(stderr, "[types] --- globals ---\n");
            for (const auto& kv : scopes.front())
                std::fprintf(stderr, "[types]   %s : %s%s\n",
                             kv.first.to_utf8().c_str(), kv.second.type.toString().to_utf8().c_str(),
                             kv.second.dynamic ? " (dynamic)" : "");
        }
        popScope();
    }
};
