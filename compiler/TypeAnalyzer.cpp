#include "ASTGenerator.cpp"

#include "core/Tokens.cpp"
#include "core/ErrorBase.cpp"
#include "core/TypeSystem.cpp"
#include "core/InlayHint.cpp"
#include "analysis/DataFlowAnalysis.h"
#include "types/AssignmentRules.h"
#include "types/OverloadRanking.h"

#include <utility>
#include <tuple>
#include <functional>
#include <optional>
#include <cstdlib>
#include <cstdio>
#include <map>
#include <set>
#include <vector>

// TypeAnalyzer — тип-ориентированный анализ БЕЗ исполнения кода.
//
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
    Node* argument = nullptr;
    Type type      = Ty::Unknown;   // выведенный (текущий) тип
    Type declared_type = Ty::Any; // объявленный тип: меняется только при объявлении
    std::shared_ptr<const Type> typeAlias;
    std::optional<long long> genericInteger;
    String functionTarget; // Known overload set, including copies through variables.
    // Alias identity survives shadowing and branch snapshots.
    Node* arrayBinding = nullptr;
    bool readOnlyElement = false;
    bool elementRef = false;
    std::shared_ptr<const std::vector<Type>> writeChoices;
    bool soft = false;
    bool has_declared_type = false;
    bool explicit_declared_type = false; // annotate was written (`let x: T`), not inferred
    bool is_const  = false;     // известно ли значение на этапе компиляции
    bool is_lvalue = false;     // присваиваемое место (для CONST_ASSIGN, M5)
    bool is_ref    = false;     // живая ссылка (для VALUE_RETURNS_REF, M5)
    struct FieldPointer {
        String owner, field;
        bool local = false;
    } pointer;
    bool local = false;
    Node* factory = nullptr;
    bool nullable  = false;     // может быть null
    bool dynamic   = false;     // тип не выводится (Any/union) → runtime-dispatch
    bool is_type_value = false; // значение-тип (`Vector:[i64, 10]`), а не инстанс

    // M5: объявленные модификаторы. `const` запрещает запись (CONST_REASSIGNED, 91);
    // `final` запрещает только повторное объявление. НЕ путать `immutable` с
    // `is_const` (последний означает «значение известно на этапе компиляции»).
    bool immutable = false;     // `const`
    bool final_decl = false;    // `final` (только redeclaration)

    // M9: объявленные модификаторы (strict/final/static/ref/private/...).
    // Нужны для `mod(expr, modifier)` — кодоген берёт результат из узла NodeMod.
    std::vector<String> mods;

    bool isAny() const { return lumen_rules::unknown(type); }
};

inline void setDeclared(StaticValue& v, const Type& t) {
    v.declared_type = t;
    v.has_declared_type = true;
}

// Проверяет модификатор `name`.
// `public` истинно при отсутствии `private`.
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

    // Результаты для LSP и кодогенератора.
    std::map<Node*, Node*> resolved_calls;
    std::map<unsigned long long, Type> local_types;
    std::map<Node*, Type> flowTypes;
    std::set<Node*> flowCheckedEscapes;
    std::map<String, std::map<unsigned long long, Type>> flowHints;
    std::vector<InlayHintData> inlay_hints;
    std::function<void(Node*, const String&)> parameterHint;
    std::function<void(const PositionInFile&, const String&)> aliasHint;

    void noteAlias(const Token& token, const String& name, const StaticValue& value) {
        if (aliasHint && !value.functionTarget.empty() && value.functionTarget != name)
            aliasHint(token.position, value.functionTarget);
    }
    std::function<void(const PositionInFile&, const String&)> typeHint;

    struct ResultHints {
        std::set<Node*> sites;
        std::optional<Type> result;

        void record(Node* site, const Type& value) {
            if (sites.erase(site))
                result = result ? (*result | value) : value;
        }
    };
    ResultHints* resultHints = nullptr;
    bool returnProbe = false;
    std::set<Node*> pendingReturns;
    bool aborted = false;
    std::map<String, StaticValue> globals;
    std::vector<std::map<String, StaticValue>> scopes;

    // Function summaries (M4): имя функции -> список перегрузок с типами
    // параметров и объявленным типом возврата. Заполняется пред-проходом по
    // объявлениям, поэтому вызовы резолвятся независимо от порядка в файле.
    struct ParamSummary {
        bool byRef = false;
        Type type = Ty::Any;      // объявленный тип (Any, если generic/auto)
        bool is_generic = false;  // параметр — имя generic-параметра функции
        bool is_auto = false;     // `auto`/отсутствие типа/невыводимый тип
        bool has_default = false; // есть значение по умолчанию
    };
    struct FnSummary {
        struct NodeStructDeclaration* owner = nullptr;
        Node* decl = nullptr;     // NodeFunctionDeclaration* (служит значением resolved_calls)
        std::vector<ParamSummary> params;
        Type ret = Ty::Any;       // объявленный `-> T`
        bool inferReturn = false;
        bool ret_known = false;   // результат известен, включая явный any
        bool is_static = false;   // метод структуры, объявлен `static fn`
        bool returns_ref = false; // `-> ref T`: результат — живая lvalue-ссылка
        Type callable = Ty::Any;  // D06: тип значения функции (для typeis)
    };
    std::map<String, std::vector<FnSummary>> fn_summaries;
    std::set<std::pair<String, String>> reboundMethods;

    // Символ структуры: типы полей (в т.ч. static) + методы по имени.
    struct StructSym {
        struct NodeStructDeclaration* declaration = nullptr;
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
    std::map<std::pair<String, String>, Type> namespace_constants;
    std::set<String> enum_roots;       // D08: enum-имена и их варианты
    std::map<String, std::set<String>> enum_variants;

    // M9: имена ref-параметров текущей функции (`ref arg`) — для `mod(x, ref)`,
    // который при исполнении становится динамическим (читает mods значения).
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
    // The header, CFG and return-inference passes run before lexical bindings
    // are complete. Only resolve missing names during the final scope walk.
    bool resolvingNames = false;
    size_t nameErrors = 0;
    std::set<String> globalValues;
    std::map<String, std::set<String>> namespaceMembers;
    Node* currentFunction = nullptr;
    struct MethodEffects {
        String returnedField;
        bool sawReturn = false;
        bool writesSelf = false;
        std::set<String> writtenRefs;
    };
    std::map<Node*, MethodEffects> effects;
    struct ConstRefCall {
        struct NodeFunctionCall* call;
        Node* declaration;
        String parameter;
    };
    std::vector<ConstRefCall> constRefCalls;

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

    // Checking a declaration must not apply its assignments to the caller.
    // Save only captured bindings that are actually written.
    struct FunctionScope {
        size_t base;
        std::map<std::pair<size_t, String>, StaticValue> original;
    };
    FunctionScope* functionScope = nullptr;

    StaticValue* lookupMutable(const String& name) {
        for (size_t i = scopes.size(); i-- > 0;) {
            auto f = scopes[i].find(name);
            if (f == scopes[i].end()) continue;
            if (functionScope && i < functionScope->base)
                functionScope->original.try_emplace(std::make_pair(i, name), f->second);
            return &f->second;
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
                slot->type = hasModFlag(slot->mods, "strict") && lumen_rules::annotatedScalar(slot->declared_type)
                    ? slot->declared_type : v.type;
                slot->dynamic = v.dynamic || isAnyType(v.type);
                slot->typeAlias = v.typeAlias;
                slot->functionTarget = v.functionTarget;
                slot->nullable = v.nullable;
                slot->factory = v.factory;
                slot->pointer = v.pointer;
                slot->readOnlyElement = v.readOnlyElement;
                if (v.type.isPointer()) slot->writeChoices = v.writeChoices;
            }
        }
    }

    StaticValue mergeValue(const StaticValue& a, const StaticValue& b) const {
        StaticValue m = a;
        if (a.typeAlias != b.typeAlias) m.typeAlias.reset();
        m.type = joinType(a.type, b.type);
        if (a.type.isArray() && b.type.isArray() && !a.type.fixed_extent && !b.type.fixed_extent) {
            Type elem = a.type.pending_element ? b.type.container_1.front() :
                        b.type.pending_element ? a.type.container_1.front() :
                        commonElemType(a.type.container_1.front(), b.type.container_1.front());
            m.type = Type::ArrayType(elem, a.type.size == b.type.size ? a.type.size : -1);
            m.type.pending_element = a.type.pending_element && b.type.pending_element;
        }
        if (a.pointer.owner != b.pointer.owner || a.pointer.field != b.pointer.field)
            m.pointer = {};
        if (a.functionTarget != b.functionTarget) m.functionTarget = String();
        if (a.factory != b.factory) m.factory = nullptr;
        m.readOnlyElement = a.readOnlyElement || b.readOnlyElement;
        m.is_const = a.is_const && b.is_const;
        m.nullable = a.nullable || b.nullable;
        m.dynamic = a.dynamic || b.dynamic || isAnyType(m.type);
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
                // Merge by lexical binding. A loop variable can shadow an outer name.
                auto atLevel = [&](const auto& branch) -> const StaticValue& {
                    if (lvl >= branch.size()) return kv.second;
                    auto it = branch[lvl].find(kv.first);
                    return it == branch[lvl].end() ? kv.second : it->second;
                };
                scopes[lvl][kv.first] = mergeValue(atLevel(then_s), atLevel(else_s));
            }
        }
    }

    // ---------- типы из тип-выражений ----------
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
        if (nm == "Namespace") { out = Ty::Namespace; return true; }
        if (nm == "TypeStruct") { out = symbolicBaseType("StructType"); return true; }
        if (nm == "StructType") { out = symbolicBaseType("StructType"); return true; }
        if (nm == "Null") { out = Ty::Null; return true; }
        if (nm == "Func") { out = Ty::Func; return true; }
        if (nm == "Array") { out = Type::ArrayType(Ty::Any, -1); return true; }
        if (nm == "Tuple") { out = Type::TupleType(std::vector<Type>{}); return true; }
        if (nm == "any")  { out = Ty::Any;  return true; }
        if (nm == "auto") { out = Ty::Auto; return true; }
        return false;
    }
    bool visibleName(const String& name) const {
        return lookup(name) || isBuiltinName(name) || cur_generics.count(name)
            || (currentFunction && globalValues.count(name));
    }

    Type missingName(struct NodeVariable* var, bool typePosition) {
        if (!resolvingNames || returnProbe) return Ty::Unknown;
        ++nameErrors;
        if (diagnosed.insert(var).second)
            error_container.addError(typePosition
                ? DEEP_ERRORS::UNDEFINED_TYPE(var->token, var->name)
                : DEEP_ERRORS::UNDEFINED_VARIABLE(var->token, var->name));
        return Ty::Error;
    }

    static bool scalarReceiver(const Type& type) {
        return type.isBase() && (isNumberType(type) || type == Ty::Bool ||
            type == Ty::Char || type == Ty::Str || type == Ty::Null);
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
        const size_t before = nameErrors;
        Type result = readTypeExpr(t, symbolic);
        return before != nameErrors ? Ty::Error : result;
    }

    bool knownInteger(Node* expr, long long& value) const {
        if (staticIntLiteral(expr, value)) return true;
        auto* n = unwrapScope(expr);
        if (n && n->type == NodeVariable) {
            auto* v = lookup(static_cast<struct NodeVariable*>(n)->name);
            if (v && v->genericInteger) {
                value = *v->genericInteger;
                return true;
            }
        }
        return false;
    }

    Type readTypeExpr(Node* t, const std::set<String>* symbolic) {
        t = unwrapMod(t);
        if (!t) return Ty::Any;
        if (t->type == NodeTypes::NodeFunctionType) {
            auto* fn = static_cast<struct NodeFunctionType*>(t);
            std::vector<Type> params, generics;
            for (auto* p : fn->params) params.push_back(typeFromTypeExpr(p, symbolic));
            for (auto* g : fn->generics) generics.push_back(typeFromTypeExpr(g, symbolic));
            return Type::FunctionType(params, typeFromTypeExpr(fn->return_type, symbolic), generics);
        }
        if (t->type == NodeTypes::NodeVariable) {
            String nm = static_cast<struct NodeVariable*>(t)->name;
            Type out = Ty::Any;
            if (builtinType(nm, out)) return out;
            if (nm == "auto" || nm == "any") return Ty::Any;
            if (symbolic && symbolic->count(nm)) return symbolicBaseType(nm);
            if (auto sit = struct_syms.find(nm); sit != struct_syms.end()) {
                Type st = Type::StructType(nm);
                if (sit->second.methods.count(String(U"__call__"))) st.callable_struct = true;
                return st;
            }
            if (enum_roots.count(nm)) return Type::EnumType(nm);
            if (auto* alias = lookup(nm)) {
                if (alias->typeAlias) return *alias->typeAlias;
                if (alias->is_type_value) return alias->type;
                if (resolvingNames && scalarReceiver(alias->type)) {
                    ++nameErrors;
                    if (diagnosed.insert(t).second)
                        error_container.addError(DEEP_ERRORS::EXPECTED_TYPE_EXPRESSION(
                            static_cast<struct NodeVariable*>(t)->token, alias->type.toString()));
                    return Ty::Error;
                }
                return Ty::Unknown;
            }
            if (visibleName(nm)) return Ty::Unknown;
            return missingName(static_cast<struct NodeVariable*>(t), true);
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
                if (resolvingNames && c && c->type == NodeVariable &&
                        !(symbolic && symbolic->count(static_cast<struct NodeVariable*>(c)->name)))
                    infer(c);
                long long count;
                if (knownInteger(c, count)) {
                    if (count < -1 || count > INT_MAX)
                        addDiag(at, DEEP_ERRORS::ARRAY_SIZE_INVALID(at->count_token, String(std::to_string(count))));
                    else sz = static_cast<int>(count);
                } else if (c && (c->type == NodeNumber || c->type == NodeString || c->type == NodeBool)) {
                    addDiag(at, DEEP_ERRORS::ARRAY_SIZE_INVALID(at->count_token, infer(c).type.toString()));
                }
            }
            return Type::ArrayType(elem, sz, true);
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
                if (!visibleName(nm))
                    return missingName(static_cast<struct NodeVariable*>(base), true);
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
            // У *auto неизвестен тип значения, но сам результат обязан быть указателем.
            if (inner.is_any) {
                auto* innerNode = unwrapMod(u->node);
                if (!innerNode || innerNode->type != NodeTypes::NodeVariable ||
                        static_cast<struct NodeVariable*>(innerNode)->name != "auto") return Ty::Any;
            }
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
        if (sit == struct_syms.end() || sit->second.generics.empty()) {
            Type instance = Type::StructType(name);
            instance.callable_struct = sit != struct_syms.end() && sit->second.methods.count("__call__");
            return instance;
        }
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
                if (!arg || !knownInteger(arg, val)) {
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
    // Overload dispatch recognizes these numeric categories even without
    // a source-level binding. A user alias always takes precedence.
    Type parameterType(Node* node, const std::set<String>& generics) {
        auto* raw = unwrapMod(node);
        if (raw && raw->type == NodeVariable) {
            const auto& name = static_cast<struct NodeVariable*>(raw)->name;
            if (!generics.count(name) && !lookup(name)) {
                if (name == "Numeric") return Ty::Numeric;
                if (name == "Integer") return Ty::Integer;
                if (name == "Float") return Ty::Float;
            }
        }
        return typeFromTypeExpr(node, &generics);
    }

    void fillSummary(FnSummary& s, struct NodeFunctionDeclaration* fd,
                     const std::set<String>* enclosing_generics = nullptr) {
        s.decl = (Node*)fd;
        std::set<String> gnames;
        for (const auto& g : fd->generics) gnames.insert(g.name);
        if (enclosing_generics)
            gnames.insert(enclosing_generics->begin(), enclosing_generics->end());
        for (const auto& p : fd->params) {
            ParamSummary ps;
            ps.byRef = ::hasModFlag(p.modifiers, "ref");
            ps.has_default = p.default_value != nullptr;
            Node* tn = unwrapMod(p.type);
            if (tn && tn->type == NodeTypes::NodeVariable) {
                String nm = static_cast<struct NodeVariable*>(tn)->name;
                if (gnames.count(nm)) {
                    ps.is_generic = true;
                    ps.type = symbolicBaseType(nm);
                }
                else if (nm == "auto" || nm == "any") ps.is_auto = true;
                else {
                    ps.type = parameterType(tn, gnames);
                    if (isAnyType(ps.type)) ps.is_auto = true;
                }
            } else {
                ps.type = parameterType(tn, gnames);
                ps.is_auto = isAnyType(ps.type);
            }
            s.params.push_back(ps);
        }
        Node* annotation = unwrapScope(fd->return_type);
        s.inferReturn = annotation && annotation->type == NodeVariable &&
            static_cast<struct NodeVariable*>(annotation)->name == "auto" &&
            fd->body && !fd->is_extern && !fd->returns_ref;
        Type rt = typeFromTypeExpr(fd->return_type, &gnames);
        bool explicitAny = annotation && annotation->type == NodeVariable &&
            static_cast<struct NodeVariable*>(annotation)->name == "any";
        if (explicitAny || (!isAnyType(rt) && !lumen_rules::containsPending(rt))) {
            s.ret = rt;
            s.ret_known = true;
        }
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
    // поэтому поля и методы собираются за один обход.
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
            sym.fields.emplace(vd->name, typeFromTypeExpr(vd->type_node, &gnames));
            sym.field_mods[vd->name] = mods;
        } else if (n->type == NodeTypes::NodeFunctionDeclaration) {
            auto* fd = static_cast<struct NodeFunctionDeclaration*>(n);
            FnSummary s;
            fillSummary(s, fd, &gnames);
            s.owner = sym.declaration;
            s.is_static = ::hasModFlag(mods, "static");
            sym.methods[fd->name].push_back(std::move(s));
        }
    }

    // Type and integer arguments are stored separately.
    std::map<String, Type> structBindings(const Type& recv) const {
        if (!recv.isStruct() || recv.container_1.empty()) return {};
        auto sit = struct_syms.find(recv.name);
        if (sit == struct_syms.end()) return {};
        std::map<String, Type> bindings;
        size_t ti = 0;
        for (const auto& param : sit->second.generics) {
            if (ti == recv.container_1.size()) break;
            if (genericParamIsType(param))
                bindings.emplace(param.name, recv.container_1[ti++]);
        }
        return bindings;
    }

    Type substStructArgs(const Type& field, const Type& recv) const {
        auto bindings = structBindings(recv);
        return bindings.empty() ? field : substituteGenerics(field, bindings);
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
            if (u->type == NodeTypes::NodeStructDeclaration) {
                auto* sd = static_cast<struct NodeStructDeclaration*>(u);
                auto& sym = struct_syms[sd->name];
                sym.declaration = sd;
                sym.generics = sd->generics;
                sym.has_generics = !sd->generics.empty();
            }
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
            if (u->type == NodeTypes::NodeVariableDeclaration) {
                globalValues.insert(static_cast<struct NodeVariableDeclaration*>(u)->name);
            } else if (u->type == NodeTypes::NodeEnumDeclaration) {
                auto* ed = static_cast<struct NodeEnumDeclaration*>(u);
                String nm = ed->name;
                known_scope_roots.insert(nm);
                enum_roots.insert(nm);
                for (const auto& v : ed->variants) enum_variants[nm].insert(v.value);
            } else if (u->type == NodeTypes::NodeNamespace) {
                auto* ns = static_cast<struct NodeNamespace*>(u);
                String nm = ns->name;
                known_scope_roots.insert(nm);
                namespace_roots.insert(nm);
                // Для констант с явным типом (например, std::cout) не нужно
                // исполнять инициализатор или знать имя библиотечного объекта.
                Node* body = unwrapMod(ns->body);
                if (!body || body->type != NodeTypes::NodeStatementsScope) continue;
                for (Node* member : static_cast<struct NodeStatementsScope*>(body)->nodes) {
                    bool immutable = false;
                    while (member && member->type == NodeTypes::NodeModifier) {
                        auto* mod = static_cast<struct NodeModifier*>(member);
                        immutable |= mod->name == "const";
                        member = mod->node;
                    }
                    if (!member) continue;
                    if (member->type == NodeFunctionDeclaration)
                        namespaceMembers[nm].insert(static_cast<struct NodeFunctionDeclaration*>(member)->name);
                    if (member->type == NodeVariableDeclaration)
                        namespaceMembers[nm].insert(static_cast<struct NodeVariableDeclaration*>(member)->name);
                    if (member->type == NodeStructDeclaration)
                        namespaceMembers[nm].insert(static_cast<struct NodeStructDeclaration*>(member)->name);
                    if (member->type == NodeEnumDeclaration)
                        namespaceMembers[nm].insert(static_cast<struct NodeEnumDeclaration*>(member)->name);
                    if (member->type == NodeNamespace)
                        namespaceMembers[nm].insert(static_cast<struct NodeNamespace*>(member)->name);
                    if (!immutable || member->type != NodeTypes::NodeVariableDeclaration) continue;
                    auto* var = static_cast<struct NodeVariableDeclaration*>(member);
                    Type type = typeFromTypeExpr(var->type_node);
                    if (type.isStruct()) namespace_constants.emplace(std::make_pair(nm, var->name), type);
                }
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

    // Ранг совпадения аргумента с параметром: 0 точное, 1 совместимое, 2 слабое, -1 мимо.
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
        if (lumen_rules::matches(p.type, a.type, a.argument, p.byRef)) return 1;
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
        for (auto& ct : result.container_3) ct = substituteGenerics(ct, bindings);
        return result;
    }

    // Выбор перегрузки по статическим типам аргументов. `skipSelf` — первый
    // параметр это `self` (instance-метод), он не сопоставляется с аргументами.
    // Возвращает nullptr, если кандидатов нет или выбор неоднозначен (тогда
    // кодоген резолвит сам).
    // Deduce nested parameters structurally. Union arms are unordered, so
    // only descend through a nullable wrapper with a single non-null arm.
    static void deduceCallTypes(const Type& pattern, const Type& actual,
                                const std::vector<GenericParam>& generics,
                                std::map<String, Type>& bindings) {
        if (isAnyType(actual) || actual == Ty::Null) return;
        if (pattern.type == BASE) {
            for (const auto& g : generics)
                if (g.name == pattern.name) bindings.emplace(g.name, actual);
            return;
        }
        if (pattern.isUnion()) {
            if (pattern.container_1.size() == 2 && !actual.isUnion()) {
                auto& parts = pattern.container_1;
                if (parts[0] == Ty::Null) deduceCallTypes(parts[1], actual, generics, bindings);
                if (parts[1] == Ty::Null) deduceCallTypes(parts[0], actual, generics, bindings);
            }
            return;
        }
        if (pattern.type != actual.type || (pattern.isStruct() && pattern.name != actual.name) ||
            pattern.container_1.size() != actual.container_1.size()) return;
        for (size_t i = 0; i < pattern.container_1.size(); ++i)
            deduceCallTypes(pattern.container_1[i], actual.container_1[i], generics, bindings);
    }

    struct CallMatch {
        const FnSummary* fn = nullptr;
        std::optional<Type> receiver;
        std::vector<int> slots; // parameter (excluding self) -> source argument
        std::map<String, Type> bindings;
        std::vector<std::pair<int, int>> ranks;
    };

    std::function<void(const Token&, const String&, const CallMatch&)> methodHover;

    bool unresolvedType(const Type& type) const {
        if (isAnyType(type) || (type.type == BASE && cur_generics.count(type.name))) return true;
        for (const auto* group : {&type.container_1, &type.container_2, &type.container_3})
            for (const auto& part : *group) if (unresolvedType(part)) return true;
        return false;
    }

    // One mapping for overload ranking, ref checks, inference and editor hints.
    const FnSummary* resolveCall(const std::vector<FnSummary>& candidates,
                                 const std::vector<StaticValue>& args, bool skipSelf,
                                 struct NodeFunctionCall* call = nullptr,
                                 CallMatch* selected = nullptr,
                                 const Type* receiver = nullptr) {
        if (candidates.empty()) return nullptr;
        const size_t off = skipSelf ? 1 : 0;
        auto metas = call ? buildCallArgMetas(call->args) : std::vector<CallArgMeta>(args.size());
        const auto* first = static_cast<struct NodeFunctionDeclaration*>(candidates.front().decl);
        std::set<String> seen;
        for (auto& m : metas) {
            if (!m.named) continue;
            bool exists = false;
            for (auto& f : candidates) {
                auto& params = static_cast<struct NodeFunctionDeclaration*>(f.decl)->params;
                for (size_t j = off; j < params.size(); ++j)
                    if (params[j].name == m.name) exists = true;
            }
            if (!exists || !seen.insert(m.name).second) {
                addDiag(call, exists ? DEEP_ERRORS::NAMED_ARG_DUPLICATE(m.name_token, first->name, m.name)
                                     : DEEP_ERRORS::NAMED_ARG_UNKNOWN(m.name_token, first->name, m.name));
                return nullptr;
            }
        }
        bool uncertain = false;
        for (auto& a : args) uncertain |= unresolvedType(a.type) || a.type.isUnion();
        const auto owner = receiver ? structBindings(*receiver) : std::map<String, Type>{};
        std::vector<CallMatch> viable;
        String badRef;
        for (auto& f : candidates) {
            auto* fd = static_cast<struct NodeFunctionDeclaration*>(f.decl);
            if (f.params.size() < off + args.size()) continue;
            CallMatch c;
            c.fn = &f;
            if (!owner.empty()) {
                c.bindings = owner;
                // Method parameters shadow equally named structure parameters.
                for (const auto& g : fd->generics) c.bindings.erase(g.name);
            }
            std::vector<String> names;
            for (size_t i = off; i < fd->params.size(); ++i) names.push_back(fd->params[i].name);
            if (!placeCallArgs(names, metas, c.slots)) continue;
            if (call) {
                if (call->generics.size() > fd->generics.size()) continue;
                for (size_t i = 0; i < call->generics.size(); ++i)
                    if (genericParamIsType(fd->generics[i]))
                        c.bindings.emplace(fd->generics[i].name, typeFromTypeExpr(call->generics[i], &cur_generics));
            }
            if (!fd->generics.empty()) {
                for (size_t i = 0; i < c.slots.size(); ++i)
                    if (c.slots[i] >= 0)
                        deduceCallTypes(f.params[off + i].type, args[c.slots[i]].type, fd->generics, c.bindings);
                for (const auto& g : fd->generics)
                    if (genericParamIsType(g) && g.default_value && !c.bindings.count(g.name))
                        c.bindings.emplace(g.name, typeFromTypeExpr(g.default_value, &cur_generics));
            }
            c.ranks.resize(args.size());
            bool ok = true;
            for (size_t i = 0; i < c.slots.size() && ok; ++i) {
                int ai = c.slots[i];
                auto& p = f.params[off + i];
                if (ai < 0) { ok = p.has_default; continue; }
                auto& a = args[ai];
                ParamSummary expected = p;
                if (!c.bindings.empty()) {
                    expected.type = substituteGenerics(p.type, c.bindings);
                    if (p.is_generic && c.bindings.count(p.type.name)) expected.is_generic = false;
                }
                int rank = unresolvedType(a.type) ? 2 : matchRank(expected, a);
                if (rank < 0) { ok = false; break; }
                if (call && p.byRef && !pathIsLvalue(a.argument)) {
                    badRef = names[i];
                    ok = false;
                    break;
                }
                c.ranks[ai] = {rank, specRankOf(p)};
            }
            if (ok) viable.push_back(std::move(c));
        }
        if (viable.empty()) {
            if (call && !badRef.empty())
                addDiag(call, DEEP_ERRORS::REF_RVALUE(call->open_token, call->open_token, badRef));
            else if (call && !std::any_of(args.begin(), args.end(),
                         [](const auto& a) { return a.type.isUnion(); }))
                addDiag(call, DEEP_ERRORS::NO_MATCHING_OVERLOAD(call->open_token, call->close_token,
                                                               first->name, argsTypeStringOf(args)));
            return nullptr;
        }
        if (uncertain && viable.size() > 1) return nullptr;
        auto* best = lumen_rules::uniqueBest(viable);
        if (!best) {
            if (call) addDiag(call, DEEP_ERRORS::AMBIGUOUS_CALL(
                call->open_token, call->close_token, first->name));
            return nullptr;
        }
        const FnSummary* fn = best->fn;
        if (methodHover && !returnProbe && !owner.empty() && call) {
            auto* callee = unwrapScope(call->callee);
            if (callee && callee->type == NodeMemberAccess)
                methodHover(static_cast<struct NodeMemberAccess*>(callee)->member_token, receiver->name, *best);
            else if (callee && callee->type == NodeBinaryScopeResolution)
                methodHover(static_cast<struct NodeBinaryScopeResolution*>(callee)->member_token, receiver->name, *best);
        }
        if (selected) {
            *selected = std::move(*best);
            if (receiver) selected->receiver = *receiver;
        }
        return fn;
    }

    // Per-analysis cache. Keep the receiver separate: a method may shadow a
    // parameter of its enclosing structure. A pending entry breaks recursion.
    struct Instance {
        std::vector<Type> types;
        std::map<String, long long> integers;
        std::optional<Type> result;
        bool active = true;
    };
    std::map<Node*, std::vector<Instance>> instances;
    struct InstanceJob {
        struct NodeFunctionDeclaration* fn;
        struct NodeStructDeclaration* owner;
        Type receiver;
        std::map<String, Type> bindings;
        size_t index;
    };
    std::deque<InstanceJob> deferredInstances;
    bool drainingInstances = false;
    std::vector<std::pair<BaseError, String>> instanceErrors;
    TypeAnalyzer* instanceRoot = nullptr;
    unsigned instanceDepth = 0;

    static bool wrapsType(const Type& outer, const Type& inner) {
        for (const auto* group : {&outer.container_1, &outer.container_2, &outer.container_3})
            for (const Type& part : *group)
                if (part == inner || wrapsType(part, inner)) return true;
        return false;
    }

    std::optional<Type> checkInstance(const FnSummary& fn, const CallMatch& match,
                                      const std::vector<Node*>& arguments) {
        auto* fd = static_cast<struct NodeFunctionDeclaration*>(fn.decl);
        auto* owner = fn.owner;
        if ((!resolvingNames && !instanceRoot && !(returnProbe && fn.inferReturn)) ||
                !fd->body || fd->is_extern ||
                (fd->generics.empty() && (!owner || owner->generics.empty())))
            return {};
        TypeAnalyzer& root = instanceRoot ? *instanceRoot : *this;
        Type receiver = Ty::Unknown;
        std::vector<Type> key;
        std::map<String, long long> integers;
        if (owner) {
            receiver = match.receiver.value_or(Type::StructType(owner->name));
            if (!owner->generics.empty() && (!match.receiver || unresolvedType(receiver)))
                return {};
            key.push_back(receiver);
            size_t vi = 0;
            for (const auto& g : owner->generics) {
                if (genericParamIsType(g)) continue;
                if (vi == receiver.int_args.size()) return {};
                integers.emplace(g.name, receiver.int_args[vi++]);
            }
        }
        for (size_t i = 0; i < fd->generics.size(); ++i) {
            const auto& g = fd->generics[i];
            integers.erase(g.name);
            if (!genericParamIsType(g)) {
                Node* arg = i < arguments.size() ? arguments[i] : g.default_value;
                long long value;
                if (!arg || !knownInteger(arg, value) || typeFromTypeExpr(g.type) != Ty::i64)
                    return {};
                integers.emplace(g.name, value);
                continue;
            }
            auto it = match.bindings.find(g.name);
            if (it == match.bindings.end() || unresolvedType(it->second))
                return {};
            key.push_back(it->second);
        }
        auto& cache = root.instances[fd];
        for (const auto& entry : cache) {
            if (entry.integers == integers && entry.types == key) return entry.result;
            // Polymorphic recursion can keep growing T (e.g. T -> *T).
            if (entry.active || root.drainingInstances)
                for (size_t i = 0; i < key.size(); ++i)
                    if (wrapsType(key[i], entry.types[i])) return {};
        }
        size_t index = cache.size();
        cache.push_back({std::move(key), std::move(integers), {}});
        InstanceJob job{fd, owner, std::move(receiver), match.bindings, index};
        // Bound native stack growth without skipping diagnostics in long chains.
        if (instanceDepth >= 12) {
            root.deferredInstances.push_back(std::move(job));
            return {};
        }
        return analyzeInstance(job);
    }

    std::optional<Type> analyzeInstance(const InstanceJob& job) {
        const auto& [fd, owner, receiver, bindings, index] = job;
        TypeAnalyzer& root = instanceRoot ? *instanceRoot : *this;
        auto& cache = root.instances.at(fd);
        // Nested calls may append to the same declaration's vector.
        auto integers = cache[index].integers;
        ErrorContainer errors;
        auto worker = std::make_unique<TypeAnalyzer>(AbstractTreeT{}, errors);
        worker->instanceRoot = &root;
        worker->instanceDepth = instanceDepth + 1;
        worker->returnProbe = true; // no folding or specialization-specific AST writes
        worker->pushScope();
        // Borrow only globals and declaration tables. Never capture the caller's
        // parameters or publish this instance's flow facts and editor hints.
        auto exchangeSymbols = [&] {
            worker->scopes.front().swap(scopes.front());
            worker->fn_summaries.swap(fn_summaries);
            worker->struct_syms.swap(struct_syms);
            worker->enum_roots.swap(enum_roots);
            worker->namespace_roots.swap(namespace_roots);
            worker->namespace_constants.swap(namespace_constants);
            worker->namespaceMembers.swap(namespaceMembers);
            worker->enum_variants.swap(enum_variants);
        };
        worker->reboundMethods = reboundMethods;
        exchangeSymbols();
        worker->pushScope();
        if (owner) {
            const auto& sym = worker->struct_syms.at(owner->name);
            for (const auto& field : sym.fields) {
                StaticValue v;
                v.type = worker->substStructArgs(field.second, receiver);
                worker->declare(field.first, v);
            }
        }
        for (const auto& binding : bindings) {
            StaticValue v;
            v.type = Ty::Type_;
            v.typeAlias = std::make_shared<Type>(binding.second);
            worker->declare(binding.first, v);
        }
        for (const auto& [name, value] : integers) {
            StaticValue v;
            v.type = Ty::i64;
            v.genericInteger = value;
            worker->declare(name, v);
        }
        auto result = worker->analyzeFunction(fd, owner, &receiver);
        exchangeSymbols();
        if (!errors.errors.empty()) {
            String label = owner ? receiver.toString() + "::" + fd->name : fd->name;
            if (!fd->generics.empty()) {
                label += ":[";
                for (size_t i = 0; i < fd->generics.size(); ++i) {
                    if (i) label += ", ";
                    const auto& g = fd->generics[i];
                    label += genericParamIsType(g) ? bindings.at(g.name).toString()
                                                  : String(std::to_string(integers.at(g.name)));
                }
                label += "]";
            }
            for (auto& e : errors.errors)
                root.instanceErrors.emplace_back(std::move(e), label);
        }
        cache[index].result = result;
        cache[index].active = false;
        return result;
    }

    void publishInstanceErrors() {
        drainingInstances = true;
        while (!deferredInstances.empty()) {
            auto job = std::move(deferredInstances.front());
            deferredInstances.pop_front();
            analyzeInstance(job);
        }
        drainingInstances = false;
        if (instanceErrors.empty()) return;
        using Location = std::tuple<String, int, int, int>;
        auto location = [](const BaseError& e) {
            return Location{e.filepath, e.line, e.column, e.error_code};
        };
        std::set<Location> general;
        for (const auto& e : error_container.errors) general.insert(location(e));
        for (auto& [error, label] : instanceErrors) {
            if (general.count(location(error))) continue;
            error.message += " (in " + label + ")";
            error_container.addError(error);
        }
    }

    // A structural signature has no formal names or default argument metadata.
    StaticValue indirectCall(struct NodeFunctionCall* call, const Type& signature,
                             const String& name, const std::vector<StaticValue>& args) {
        StaticValue result;
        result.dynamic = true;
        if (!signature.isCallable() || signature.isAnyCallable() || signature.container_3.empty())
            return result;
        const auto& params = signature.container_1;
        bool ok = params.size() == args.size();
        bool named = false;
        for (auto* arg : call->args) named |= nodeIsNamedArgument(arg);
        for (size_t i = 0; ok && !named && i < args.size(); ++i) {
            auto& a = args[i];
            if (unresolvedType(params[i]) || unresolvedType(a.type) || a.type.isUnion()) continue;
            ok = lumen_rules::matches(params[i], a.type, a.argument);
        }
        if (!ok) {
            addDiag(call, DEEP_ERRORS::NO_MATCHING_OVERLOAD(call->open_token, call->close_token,
                                                           name, argsTypeStringOf(args)));
            return result;
        }
        result.type = signature.container_3.front();
        result.dynamic = isAnyType(result.type);
        return result;
    }

    void hintArguments(struct NodeFunctionCall* call, const CallMatch& match) {
        auto* fn = static_cast<struct NodeFunctionDeclaration*>(match.fn->decl);
        size_t off = fn->params.size() - match.slots.size();
        if (parameterHint) {
            for (size_t i = 0; i < match.slots.size(); ++i) {
                int ai = match.slots[i];
                if (ai < 0 || nodeIsNamedArgument(call->args[ai])) continue;
                const auto& name = fn->params[off + i].name;
                if (!name.empty()) parameterHint(call->args[ai], name);
            }
        }
        if (!typeHint || fn->generics.empty() || !call->generics.empty()) return;
        String label("[");
        for (const auto& generic : fn->generics) {
            auto it = match.bindings.find(generic.name);
            if (it == match.bindings.end() || unresolvedType(it->second) || it->second == Ty::Null) return;
            if (label.size() > 1) label += ", ";
            label += it->second.toString();
        }
        typeHint(call->open_token.position, label + "]");
    }

    void addDiag(Node* n, const BaseError& e) {
        if (!n) return;
        if (suppress_diag && !(n->type == NodeTypes::NodeReturn && cur_ret.isPointer())) return;
        if (!diagnosed.insert(n).second) return;
        error_container.addError(e);
    }

    // `id[i64](x)` — это индексация функции, а не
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

    // ref-возврат функции —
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
        if (l->type == NodeTypes::NodeBinaryScopeResolution) {
            auto* sr = static_cast<struct NodeBinaryScopeResolution*>(l);
            auto* member = unwrapMod(sr->r_node);
            if (member && member->type == NodeTypes::NodeVariable && infer(l).immutable)
                addDiag(diag_owner, DEEP_ERRORS::CONST_REASSIGNED(tok,
                    static_cast<struct NodeVariable*>(member)->name));
            return;
        }
        if (l->type != NodeTypes::NodeVariable) return;
        auto* v = static_cast<struct NodeVariable*>(l);
        const StaticValue* sv = lookup(v->name);
        if (!sv) return;
        if (currentFunction && sv->is_ref && cur_ref_params.count(v->name))
            effects[currentFunction].writtenRefs.insert(v->name);
        if (sv->immutable)
            addDiag(diag_owner, DEEP_ERRORS::CONST_REASSIGNED(tok, v->name));
    }

    // ---------- вывод типа выражений ----------
    static bool isAnyType(const Type& t) { return lumen_rules::unknown(t); }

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

    // Тип-объединение: совпадающие -> сам тип; иначе Any (для v1).
    Type joinType(const Type& a, const Type& b) const {
        if (a == Ty::Error || b == Ty::Error) return Ty::Error;
        if (a == Ty::Unknown || b == Ty::Unknown) return Ty::Unknown;
        if (isAnyType(a) || isAnyType(b)) return Ty::Any;
        if (a == b) return a;
        return a | b;
    }

    // Общий тип элемента массива.
    // Используется для литералов `{...}`, конкатенации и append.
    Type commonElemType(const Type& a, const Type& b) const {
        if (a == Ty::Error || b == Ty::Error) return Ty::Error;
        if (a == Ty::Unknown || b == Ty::Unknown) return Ty::Unknown;
        if (isAnyType(a) || isAnyType(b)) return Ty::Any;
        if (a.isArray() && b.isArray() && !a.fixed_extent && !b.fixed_extent &&
                !a.container_1.empty() && !b.container_1.empty()) {
            auto elem = commonElemType(a.container_1.front(), b.container_1.front());
            return Type::ArrayType(elem, a.size == b.size ? a.size : -1);
        }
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

    void recordArrayChange(Node* target, const Type& next) {
        target = unwrapScope(target);
        std::vector<Node*> path;
        while (target && target->type == NodeArrayAccess) {
            auto* index = static_cast<struct NodeArrayAccess*>(target);
            path.insert(path.begin(), index->indices.begin(), index->indices.end());
            target = unwrapScope(index->base);
        }
        if (!target) return;
        StaticValue* slot = nullptr;
        if (target->type == NodeVariable)
            slot = lookupMutable(static_cast<struct NodeVariable*>(target)->name);
        else if (target->type == NodeTypes::NodeUnaryDereference) {
            auto* ptr = unwrapScope(static_cast<struct NodeUnaryDereference*>(target)->node);
            if (!ptr || ptr->type != NodeVariable) return;
            auto* pv = lookup(static_cast<struct NodeVariable*>(ptr)->name);
            if (pv && !pv->pointer.owner.empty() && pv->pointer.field.empty())
                slot = lookupMutable(pv->pointer.owner);
        }
        if (!slot) return;
        Type updated = next;
        if (!path.empty()) {
            // Different rows share one element type. Drop the dimension's
            // observed bound if a mutation only changes one of several rows.
            updated = slot->type;
            Type* row = &updated;
            bool shared = false;
            for (auto* idx : path) {
                if (row->isArray() && !row->container_1.empty()) {
                    shared |= row->size != 1;
                    row = &row->container_1.front();
                } else if (row->isTuple()) {
                    long long i;
                    if (!knownInteger(idx, i) || i < 0 || (size_t)i >= row->container_1.size()) return;
                    row = &row->container_1[(size_t)i];
                } else return;
            }
            *row = shared ? lumen_rules::storageType(next) : next;
        }
        auto update = [&](StaticValue& v) {
            v.type = updated;
            if (v.declared_type.pending_element && !updated.pending_element)
                setDeclared(v, lumen_rules::storageType(updated));
        };
        update(*slot);
        if (!slot->arrayBinding) return;
        for (size_t i = 0; i < scopes.size(); ++i) {
            for (auto& [id, v] : scopes[i]) {
                if (&v == slot || v.arrayBinding != slot->arrayBinding) continue;
                if (functionScope && i < functionScope->base)
                    functionScope->original.try_emplace(std::make_pair(i, id), v);
                update(v);
            }
        }
    }

    StaticValue infer(Node* n) {
        const size_t before = nameErrors;
        auto result = inferExpr(n);
        // Keep a failed lookup from inventing a usable result or an inlay hint.
        if (before != nameErrors || result.type == Ty::Error) {
            if (before == nameErrors) ++nameErrors;
            result.type = Ty::Error;
            result.dynamic = true;
        }
        return result;
    }

    StaticValue inferExpr(Node* n) {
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
                if (const StaticValue* found = lookup(v->name)) {
                    if (found->type == Ty::Error) return *found;
                    noteAlias(v->token, v->name, *found);
                    auto narrowed = flowTypes.find(v);
                    if (narrowed == flowTypes.end()) return *found;
                    sv = *found;
                    if (!sv.has_declared_type) setDeclared(sv, sv.type);
                    if (!(hasModFlag(sv.mods, "strict") && lumen_rules::annotatedScalar(sv.declared_type)))
                        sv.type = narrowed->second;
                    return sv;
                }
                Type builtin = Ty::Unknown;
                if (builtinType(v->name, builtin)) {
                    sv.type = Ty::Type_;
                    sv.typeAlias = std::make_shared<Type>(builtin);
                    return sv;
                }
                sv.type = visibleName(v->name) ? Ty::Unknown : missingName(v, false);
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
                sv.type.pending_element = arr->elements.empty();
                sv.dynamic = isAnyType(elem);
                return sv;
            }

            // `Array[T, N]{…}` — конструктор: тип элемента из `Array[…]`,
            // длина — фактическое число элементов.
            case NodeTypes::NodeArrayType: {
                auto* at = static_cast<struct NodeArrayType*>(n);
                if (!at->has_body) { sv.type = typeFromTypeExpr(at, &cur_generics); return sv; }
                Type contract = typeFromTypeExpr(at, &cur_generics);
                if (!contract.isArray()) { sv.type = contract; return sv; }
                Type elem = contract.container_1.front();
                if (contract.fixed_extent && contract.size != (int)at->items.size())
                    addDiag(at, DEEP_ERRORS::ARRAY_CTOR_SIZE_MISMATCH(at->close_token,
                        elem.toString(), contract.size, at->items.size()));
                for (auto* item : at->items) {
                    Type actual = infer(item).type;
                    if (!unresolvedType(elem) && !unresolvedType(actual) &&
                            !lumen_rules::matches(elem, actual, item))
                        addDiag(item, DEEP_ERRORS::ARRAY_CTOR_ELEMENT_MISMATCH(
                            at->open_token, elem.toString(), actual.toString()));
                }
                sv.type = Type::ArrayType(elem, (int)at->items.size(), contract.fixed_extent);
                sv.dynamic = isAnyType(elem);
                return sv;
            }

            // `Tuple[T, U]{…}` — типизированный конструктор кортежа.
            case NodeTypes::NodeTupleType: {
                auto* tt = static_cast<struct NodeTupleType*>(n);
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
                for (size_t i = 0; i < tt->items.size(); ++i) {
                    StaticValue iv = infer(tt->items[i]);
                    if (i >= ts.size()) continue;
                    if (!unresolvedType(ts[i]) && !unresolvedType(iv.type) && !lumen_rules::matches(ts[i], iv.type, tt->items[i])) {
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
                auto receiver = infer(aa->base);
                Type bt = receiver.type;
                sv.immutable = receiver.immutable;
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
                for (Node* index : aa->indices) {
                    auto ix = infer(index);
                    if (bt.isCallable())
                        addDiag(n, DEEP_ERRORS::CANNOT_INDEX(aa->token, bt.toString()));
                    if (!bt.isArray() && !bt.isTuple() && bt != Ty::Str) {
                        bt = Ty::Any;
                        continue; // user-defined __get_index__
                    }
                    if (!unresolvedType(ix.type) && !isIntegerType(ix.type))
                        addDiag(n, DEEP_ERRORS::ARRAY_INDEX_NOT_INTEGER(aa->token, ix.type.toString()));
                    long long i = 0;
                    bool known = knownInteger(index, i);
                    long long length = bt.isTuple() ? (long long)bt.container_1.size() : bt.size;
                    if (known && (i < 0 || (length >= 0 && i >= length))) {
                        addDiag(n, DEEP_ERRORS::ARRAY_INDEX_OUT_OF_RANGE(aa->token, i, length));
                        bt = Ty::Error;
                        continue;
                    }
                    sv.writeChoices.reset();
                    if (bt == Ty::Str) bt = Ty::Char;
                    else if (bt.container_1.empty()) bt = Ty::Unknown;
                    else if (bt.isArray() || known)
                        bt = Type(bt.container_1[bt.isArray() ? 0 : (size_t)i]);
                    else {
                        sv.writeChoices = std::make_shared<std::vector<Type>>(bt.container_1);
                        Type joined = bt.container_1.front();
                        for (size_t k = 1; k < bt.container_1.size(); ++k)
                            joined = joinType(joined, bt.container_1[k]);
                        bt = joined;
                    }
                }
                sv.type = bt;
                sv.dynamic = isAnyType(bt);
                return sv;
            }

            case NodeTypes::NodeCast: {
                auto* c = static_cast<struct NodeCast*>(n);
                StaticValue src = infer(c->l_node);
                Type target = typeFromTypeExpr(c->r_node, &cur_generics);
                if (target == Ty::Bool && !isBoolLike(src))
                    addDiag(n, DEEP_ERRORS::INVALID_CAST(c->token, src.type.toString(), target.toString()));
                sv.type = target;
                sv.dynamic = isAnyType(sv.type);
                return sv;
            }

            case NodeTypes::NodeStructLiteral: {
                auto* sl = static_cast<struct NodeStructLiteral*>(n);
                auto* base = unwrapMod(sl->type_expr);
                auto* alias = base && base->type == NodeTypes::NodeVariable
                    ? lookup(static_cast<struct NodeVariable*>(base)->name) : nullptr;
                auto fields = strictFactoryFields.find(alias ? alias->factory : nullptr);
                if (base && base->type == NodeVariable && !alias &&
                        !visibleName(static_cast<struct NodeVariable*>(base)->name))
                    missingName(static_cast<struct NodeVariable*>(base), true);
                String nm = sl->struct_name;
                if (nm.empty() && base && base->type == NodeVariable)
                    nm = static_cast<struct NodeVariable*>(base)->name;
                if (!alias && !nm.empty()) alias = lookup(nm);
                if (alias && alias->is_type_value && alias->type.isStruct() && sl->generics.empty()) {
                    sv.type = alias->type;
                    nm = sv.type.name;
                } else sv.type = Ty::Any;
                auto found = struct_syms.find(nm);
                if (found != struct_syms.end()) {
                    if (!sl->colon_marked && !sl->generics.empty() && found->second.has_generics) {
                        addDiag(n, DEEP_ERRORS::GENERIC_STRUCT_MARKER_REQUIRED(
                            sl->marker_token.value.empty() ? sl->open_token : sl->marker_token, nm));
                    } else {
                        if (!sv.type.isStruct() && sl->generics.empty() && sl->type_expr) {
                            Type aliasType = infer(sl->type_expr).type;
                            if (aliasType.isStruct() && aliasType.name == nm) sv.type = aliasType;
                        }
                        if (!sv.type.isStruct())
                            sv.type = genericStructType(nm, sl->generics, n, sl->open_token, &cur_generics);
                    }
                }
                const auto bindings = structBindings(sv.type);
                for (const auto& init : sl->inits) {
                    auto value = infer(init.value);
                    if (found != struct_syms.end() && sv.type.isStruct()) {
                        auto& sym = found->second;
                        auto field = sym.fields.find(init.name);
                        if (field == sym.fields.end() && sym.has_generics) {
                            addDiag(init.value, DEEP_ERRORS::NO_SUCH_FIELD(init.token, nm, init.name));
                        } else if (field != sym.fields.end()) {
                            bool strict = hasModFlag(sym.field_mods.at(init.name), "strict");
                            if (strict || !bindings.empty()) {
                                Type target = substituteGenerics(field->second, bindings);
                                if (!unresolvedType(target) && !unresolvedType(value.type) &&
                                        !lumen_rules::matches(target, value.type, init.value)) {
                                    addDiag(init.value, strict
                                        ? DEEP_ERRORS::STRICT_TYPE_MISMATCH(init.token,
                                            target.toString(), value.type.toString())
                                        : DEEP_ERRORS::ASSIGNMENT_TYPE_MISMATCH(init.token, init.name,
                                            target.toString(), value.type.toString()));
                                }
                            }
                        }
                    }
                    if (fields == strictFactoryFields.end() || isAnyType(value.type)) continue;
                    auto ft = fields->second.find(init.name);
                    if (ft != fields->second.end() && !lumen_rules::matches(ft->second, value.type, init.value))
                        addDiag(n, DEEP_ERRORS::STRICT_TYPE_MISMATCH(init.token,
                            ft->second.toString(), value.type.toString()));
                }
                if (!sv.type.isStruct()) sv.dynamic = true;
                return sv;
            }

            case NodeTypes::NodeMemberAccess: {
                auto* ma = static_cast<struct NodeMemberAccess*>(n);
                StaticValue recv = infer(ma->l_node);
                String memb;
                Node* mr = unwrapMod(ma->r_node);
                if (mr && mr->type == NodeTypes::NodeVariable)
                    memb = static_cast<struct NodeVariable*>(mr)->name;
                if (scalarReceiver(recv.type) && !memb.empty()) {
                    addDiag(ma, DEEP_ERRORS::MEMBER_OF_NON_STRUCT(ma->member_token, recv.type.toString(), memb));
                    sv.type = Ty::Error;
                    return sv;
                }
                if (recv.type.isStruct() && !memb.empty()) {
                    auto sit = struct_syms.find(recv.type.name);
                    if (sit != struct_syms.end()) {
                        auto fit = sit->second.fields.find(memb);
                        if (fit != sit->second.fields.end()) {
                            sv.type = substStructArgs(fit->second, recv.type);
                            sv.immutable = recv.immutable || hasModFlag(sit->second.field_mods[memb], "const");
                            if (typeHint && !returnProbe && sit->second.has_generics && !unresolvedType(sv.type)) {
                                const auto& pos = ma->member_token.position;
                                flowHints[pos.file_path].insert_or_assign(
                                    (uint64_t(uint32_t(pos.line)) << 32) | uint32_t(pos.index), sv.type);
                            }
                            sv.dynamic = isAnyType(sv.type);
                            return sv;
                        }
                        if (!sit->second.methods.count(memb)) {
                            addDiag(ma, DEEP_ERRORS::NO_SUCH_FIELD(
                                ma->member_token, recv.type.name, memb));
                            sv.type = Ty::Error;
                            return sv;
                        }
                    }
                }
                sv.type = recv.type.isAny() ? Ty::Any : Ty::Unknown;
                sv.dynamic = true;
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
                if (l.type == Ty::Error || r.type == Ty::Error) {
                    sv.type = Ty::Error;
                    return sv;
                }
                if (lumen_rules::mixedNumbers(l.type, r.type)) {
                    addDiag(n, DEEP_ERRORS::MIXED_NUMBERS(b->start, b->end,
                        l.type.toString(), r.type.toString()));
                    sv.type = Ty::Any;
                    sv.dynamic = true;
                    return sv;
                }
                if (n->type == NodeTypes::NodeBinaryShiftLeft && l.type.isStruct()) {
                    auto st = struct_syms.find(l.type.name);
                    if (st != struct_syms.end() && !st->second.has_generics) {
                        auto op = st->second.methods.find("__lshift__");
                        if (op != st->second.methods.end()) {
                            const auto* fn = resolveCall(op->second, {r}, true);
                            if (fn && fn->ret_known) {
                                sv.type = fn->ret;
                                return sv;
                            }
                        }
                    }
                }
                if (n->type == NodeTypes::NodeBinaryShiftLeft && isNumberType(l.type)
                        && r.type.isStruct() && !r.dynamic && !l.dynamic)
                    addDiag(n, DEEP_ERRORS::UNSUPPORTED_OPERATOR(
                        b->start, b->end, "<<", l.type.toString(), r.type.toString()));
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
                // error[72].
                if (n->type == NodeTypes::NodeBinaryAdditive) {
                    bool lc = l.type.isArray() || l.type.isTuple();
                    bool rc = r.type.isArray() || r.type.isTuple();
                    if (lc != rc)
                        addDiag(n, DEEP_ERRORS::UNSUPPORTED_OPERATOR(
                            b->start, b->end, String("+"),
                            l.type.toString(), r.type.toString()));
                }
                if (n->type == NodeTypes::NodeBinaryAdditive &&
                        (l.type.isArray() || l.type.isTuple()) && (r.type.isArray() || r.type.isTuple())) {
                    Type elem = Ty::Any;
                    bool pending = true;
                    auto collect = [&](const Type& seq) {
                        if (seq.pending_element) return;
                        for (const auto& t : seq.container_1) {
                            elem = pending ? t : commonElemType(elem, t);
                            pending = false;
                        }
                    };
                    collect(l.type);
                    collect(r.type);
                    int left = l.type.isArray() ? l.type.size : (int)l.type.container_1.size();
                    int right = r.type.isArray() ? r.type.size : (int)r.type.container_1.size();
                    int total = left < 0 || right < 0 || left > INT_MAX - right ? -1 : left + right;
                    sv.type = Type::ArrayType(elem, total);
                    sv.type.pending_element = pending;
                    sv.dynamic = sv.type.is_any || elem.is_any;
                    return sv;
                }
                sv.type = l.type == r.type && isNumberType(l.type) ? l.type : Ty::Any;
                sv.is_const = l.is_const && r.is_const;
                sv.dynamic = isAnyType(sv.type);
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
                if (lumen_rules::mixedNumbers(l.type, r.type)) {
                    addDiag(n, DEEP_ERRORS::MIXED_NUMBERS(b->start, b->end,
                        l.type.toString(), r.type.toString()));
                    sv.type = Ty::Any;
                    sv.dynamic = true;
                    return sv;
                }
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
                sv.dynamic = isAnyType(sv.type);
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
                    if (lt && lt->type == NodeBinaryScopeResolution) {
                        auto* scope = static_cast<struct NodeBinaryScopeResolution*>(lt);
                        Node* owner = unwrapMod(scope->l_node);
                        Node* member = unwrapMod(scope->r_node);
                        if (owner && owner->type == NodeVariable && member && member->type == NodeVariable)
                            reboundMethods.emplace(static_cast<struct NodeVariable*>(owner)->name,
                                                   static_cast<struct NodeVariable*>(member)->name);
                    }
                    Type target_t = Ty::Any;
                    String tname = "assignment";
                    bool check = false;

                    if (lt && lt->type == NodeTypes::NodeUnaryDereference) {
                        StaticValue pv = infer(static_cast<struct NodeUnaryDereference*>(lt)->node);
                        if (pv.readOnlyElement)
                            addDiag(a, DEEP_ERRORS::CONST_REASSIGNED(a->start_token, "element"));
                        if (!pv.pointer.owner.empty()) {
                            const auto& ptr = pv.pointer;
                            if (currentFunction && ptr.owner == "self")
                                effects[currentFunction].writesSelf = true;
                            auto* owner = lookup(ptr.owner);
                            if (owner && owner->immutable)
                                addDiag(a, DEEP_ERRORS::CONST_REASSIGNED(a->start_token, ptr.owner));
                            if (owner && owner->type.isStruct()) {
                                auto si = struct_syms.find(owner->type.name);
                                if (si != struct_syms.end() && si->second.fields.count(ptr.field)) {
                                    auto& mods = si->second.field_mods.at(ptr.field);
                                    auto ft = substStructArgs(si->second.fields.at(ptr.field), owner->type);
                                    if (hasModFlag(mods, "const"))
                                        addDiag(a, DEEP_ERRORS::CONST_REASSIGNED(a->start_token, ptr.field));
                                    if (hasModFlag(mods, "strict") && !isAnyType(ft) &&
                                            !isAnyType(rhs.type) && !lumen_rules::matches(ft, rhs.type, a->r_node))
                                        addDiag(a, DEEP_ERRORS::STRICT_TYPE_MISMATCH(a->start_token,
                                            ft.toString(), rhs.type.toString()));
                                }
                            }
                        }
                        if (pv.type.isPointer() && !pv.type.container_1.empty()) {
                            target_t = pv.type.container_1[0];
                            tname = "deref";
                            check = true;
                            if (!pv.pointer.owner.empty() && pv.pointer.field.empty()) {
                                auto* owner = lookup(pv.pointer.owner);
                                if (owner && !hasModFlag(owner->mods, "strict") && !hasModFlag(pv.mods, "strict")) {
                                    check = false;
                                    if (owner->soft && lumen_rules::warnOnWrite(owner->declared_type, rhs.type, a->r_node))
                                        addDiag(a, lumen_rules::annotationWarning(a->start_token, owner->declared_type, rhs.type));
                                }
                            }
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
                            Type wt = slot->has_declared_type ? slot->declared_type : slot->type;
                            if (slot->soft && !rhs.dynamic && lumen_rules::warnOnWrite(wt, rhs.type, a->r_node))
                                addDiag(a, lumen_rules::annotationWarning(a->start_token, wt, rhs.type));
                            // `final` не закрепляет тип: значение можно заменить,
                            // в том числе значением другого типа.
                            bool strict_typed = ::hasModFlag(slot->mods, "strict")
                                              && !isAnyType(wt) && !wt.is_auto;
                            if (strict_typed || slot->elementRef ||
                                    (wt.isArray() && (slot->explicit_declared_type || wt.fixed_extent))) {
                                target_t = wt;
                                check = true;
                            }
                        }
                    } else if (lt && lt->type == NodeTypes::NodeMemberAccess) {
                        auto* ma = static_cast<struct NodeMemberAccess*>(lt);
                        auto receiver = infer(ma->l_node);
                        auto base = receiver.type;
                        if (base.isPointer() && !base.container_1.empty()) base = Type(base.container_1.front());
                        auto found = struct_syms.find(base.name);
                        if (found != struct_syms.end()) {
                            auto& sym = found->second;
                            auto field = ma->member_token.value;
                            auto* root = unwrapMod(ma->l_node);
                            if (currentFunction && cur_ref_params.count("self") && root &&
                                    root->type == NodeVariable &&
                                    static_cast<struct NodeVariable*>(root)->name == "self")
                                effects[currentFunction].writesSelf = true;
                            if (sym.fields.count(field) &&
                                    ((receiver.immutable && !receiver.type.isPointer()) ||
                                     hasModFlag(sym.field_mods.at(field), "const")))
                                addDiag(a, DEEP_ERRORS::CONST_REASSIGNED(ma->member_token, field));
                            if (sym.fields.count(field) && hasModFlag(sym.field_mods[field], "strict")) {
                                Type ft = substStructArgs(sym.fields.at(field), base);
                                if (cur_generics.empty() && !lumen_rules::matches(ft, rhs.type, a->r_node))
                                    addDiag(a, DEEP_ERRORS::STRICT_TYPE_MISMATCH(ma->member_token,
                                        ft.toString(), rhs.type.toString()));
                            }
                        }
                    } else if (lt && lt->type == NodeTypes::NodeArrayAccess) {
                        target_t = lhs.type;
                        tname = "container element";
                        check = true;
                        if (lhs.immutable)
                            addDiag(a, DEEP_ERRORS::CONST_REASSIGNED(a->start_token, tname));
                    }
                    if (lhs.writeChoices && !isAnyType(rhs.type)) {
                        for (const auto& dest : *lhs.writeChoices)
                            if (!unresolvedType(dest) && !lumen_rules::matches(dest, rhs.type, a->r_node)) {
                                addDiag(a, DEEP_ERRORS::ASSIGNMENT_TYPE_MISMATCH(
                                    a->start_token, tname, dest.toString(), rhs.type.toString()));
                                break;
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
                            && !lumen_rules::matches(target_t, rhs.type, a->r_node)) {
                        addDiag(a, DEEP_ERRORS::ASSIGNMENT_TYPE_MISMATCH(
                            a->start_token, tname, target_t.toString(), rhs.type.toString()));
                    }
                }

                if ((lhs.type.isArray() || lhs.type.isTuple()) && rhs.type.isArray()) {
                    auto* plus = a->r_node && a->r_node->type == NodeBinaryAdditive
                        ? static_cast<struct NodeBinaryAdditive*>(a->r_node) : nullptr;
                    if (plus && plus->l_node == a->l_node) {
                        if (lhs.type.isTuple() || lhs.type.fixed_extent || (!lhs.type.pending_element &&
                                !lumen_rules::acceptsArray(lhs.type, rhs.type)))
                            addDiag(a, DEEP_ERRORS::ASSIGNMENT_TYPE_MISMATCH(a->start_token,
                                "array", lhs.type.toString(), rhs.type.toString()));
                        rhs.type = lumen_rules::withArrayContract(lhs.type, rhs.type);
                    } else if (lhs.declared_type.isArray() && (lhs.explicit_declared_type || lhs.declared_type.fixed_extent))
                        rhs.type = lumen_rules::withArrayContract(lhs.declared_type, rhs.type);
                }
                assignTo(a->l_node, rhs);
                if (lhs.type.isArray() && rhs.type.isArray())
                    recordArrayChange(a->l_node, rhs.type);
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
                    // `!arr` — кортеж из типов элементов.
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
                            CallMatch match;
                            match.bindings = std::move(sub);
                            auto specialized = checkInstance(*chosen, match, gv->generics);
                            std::vector<Type> ps;
                            for (const auto& p : chosen->params)
                                ps.push_back(substituteGenerics(p.type, match.bindings));
                            Type rt = specialized ? *specialized : substituteGenerics(chosen->ret, match.bindings);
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
                sv.writeChoices = pv.writeChoices;
                sv.immutable = pv.immutable;
                if (pv.type.isPointer() && !pv.type.container_1.empty()) {
                    sv.type = pv.type.container_1[0];
                    if (sv.type.isArray() && !pv.pointer.owner.empty() && pv.pointer.field.empty()) {
                        auto* owner = lookup(pv.pointer.owner);
                        if (owner && owner->type.isArray()) sv.type = owner->type;
                    }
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
                sv.dynamic = isAnyType(sv.type);
                return sv;
            }
            case NodeTypes::NodeUnaryAddressOf: {
                auto* u = static_cast<struct NodeUnaryAddressOf*>(n);
                Node* inner = unwrapScope(u->node);
                StaticValue ov = infer(u->node);
                if (inner && inner->type == NodeArrayAccess) {
                    Node* base = inner;
                    while (base && base->type == NodeArrayAccess)
                        base = unwrapMod(static_cast<struct NodeArrayAccess*>(base)->base);
                    if (!pathIsLvalue(base))
                        addDiag(u, DEEP_ERRORS::ADDRESS_OF_INVALID(u->token, ov.type.toString()));
                    sv.readOnlyElement = ov.immutable;
                    sv.writeChoices = ov.writeChoices;
                    sv.type = *ov.type;
                    if (ov.writeChoices) {
                        const auto& choices = *ov.writeChoices;
                        sv.type = *choices.front();
                        for (size_t i = 1; i < choices.size(); ++i)
                            sv.type = joinType(sv.type, *choices[i]);
                    }
                    return sv;
                }
                if (inner && inner->type == NodeVariable) {
                    auto name = static_cast<struct NodeVariable*>(inner)->name;
                    sv.pointer = {name, {}, ov.local};
                    if (hasModFlag(ov.mods, "strict") && ov.has_declared_type) ov.type = ov.declared_type;
                }
                if (inner && inner->type == NodeTypes::NodeMemberAccess) {
                    auto* ma = static_cast<struct NodeMemberAccess*>(inner);
                    auto* base = unwrapMod(ma->l_node);
                    if (base && base->type == NodeTypes::NodeVariable) {
                        auto name = static_cast<struct NodeVariable*>(base)->name;
                        auto* owner = lookup(name);
                        sv.pointer = {name, ma->member_token.value, owner && owner->local};
                    }
                }
                if (!isAnyType(ov.type)) sv.type = *ov.type;
                else { sv.type = Ty::Any; sv.dynamic = true; }
                return sv;
            }
            case NodeTypes::NodeNew: {
                auto* allocation = static_cast<struct NodeNew*>(n);
                Type pointee = allocation->value ? infer(allocation->value).type : Ty::Null;
                for (const auto& mod : allocation->modifiers) {
                    if (mod.name != "strict" || !mod.type_arg) continue;
                    Node* arg = unwrapScope(mod.type_arg);
                    if (arg && arg->type == NodeVariable &&
                        static_cast<struct NodeVariable*>(arg)->name == "auto") continue;
                    pointee = typeFromTypeExpr(mod.type_arg, &cur_generics);
                }
                sv.type = *pointee;
                return sv;
            }
            case NodeTypes::NodePtr: {
                auto* ptr = static_cast<struct NodePtr*>(n);
                infer(ptr->addr);
                typeFromTypeExpr(ptr->type, &cur_generics);
                sv.type = Ty::Unknown;
                sv.dynamic = true;
                return sv;

            }
            case NodeTypes::NodeNamespace: {
                auto* ns = static_cast<struct NodeNamespace*>(n);
                pushScope();
                statement(ns->body);
                popScope();
                sv.type = Ty::Namespace;
                return sv;
            }
            case NodeTypes::NodeFunctionType:
                typeFromTypeExpr(n, &cur_generics);
                sv.type = Ty::Type_;
                return sv;
            case NodeTypes::NodeInput:
                infer(static_cast<struct NodeInput*>(n)->prompt);
                sv.type = Ty::Str;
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
                // анализатором. Повторяем
                // дословно: переменная в области -> её модификаторы; поле структуры
                // -> модификаторы поля. `ref`-параметр делает проверку динамической.
                auto* nm = static_cast<struct NodeMod*>(n);
                if (returnProbe) { sv.type = Ty::Bool; return sv; }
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
                infer(static_cast<struct NodeSizeOf*>(n)->expr);
                sv.type = Ty::i64;
                return sv;
            case NodeTypes::NodeTypeOf: {
                auto* t = static_cast<struct NodeTypeOf*>(n);
                if (returnProbe) { sv.type = Ty::Type_; return sv; }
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
                if (lumen_rules::containsPending(st)) {
                    t->dynamic = true;
                    sv.type = Ty::Type_;
                    return sv;
                }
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
                // An inferred union describes possible values. The actual arm determines typeis.
                bool fold_static = t->is_static && !ref_decl_type
                        && (!st.isUnion() || inner.explicit_declared_type);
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

            // The right side of :: belongs to the owner, not the lexical scope.
            case NodeTypes::NodeBinaryScopeResolution: {
                auto* sr = static_cast<struct NodeBinaryScopeResolution*>(n);
                auto* root = unwrapScope(sr->l_node);
                String root_name;
                if (root && root->type == NodeVariable)
                    root_name = static_cast<struct NodeVariable*>(root)->name;
                StaticValue l = infer(sr->l_node);
                String rname;
                Node* r = unwrapMod(sr->r_node);
                if (r && r->type == NodeTypes::NodeVariable)
                    rname = static_cast<struct NodeVariable*>(r)->name;
                if (l.type == Ty::Namespace && namespace_roots.count(root_name) &&
                        !namespaceMembers[root_name].count(rname)) {
                    addDiag(sr, DEEP_ERRORS::SCOPE_RESOLUTION_INVALID_MEMBER(sr->member_token, rname));
                    sv.type = Ty::Error;
                    return sv;
                }
                if (l.type.isEnum() && enum_roots.count(root_name) &&
                        !enum_variants[root_name].count(rname)) {
                    addDiag(sr, DEEP_ERRORS::ENUM_VARIANT_NOT_FOUND(sr->member_token, rname, root_name));
                    sv.type = Ty::Error;
                    return sv;
                }
                if (scalarReceiver(l.type)) {
                    addDiag(sr, DEEP_ERRORS::SCOPE_RESOLUTION_NOT_NAMESPACE(sr->member_token, l.type.toString()));
                    sv.type = Ty::Error;
                    return sv;
                }
                if (isTypeValue(l.type) && rname == "size") { sv.type = Ty::i64; return sv; }
                if (isTypeValue(l.type) && rname == "type") { sv.type = Ty::Type_; return sv; }
                if (!root_name.empty() && l.type == symbolicBaseType("StructType")) {
                    auto owner = struct_syms.find(root_name);
                    if (owner != struct_syms.end() && owner->second.fields.count(rname)) {
                        const auto& mods = owner->second.field_mods.at(rname);
                        if (hasModFlag(mods, "static")) {
                            sv.type = owner->second.fields.at(rname);
                            sv.immutable = hasModFlag(mods, "const");
                            return sv;
                        }
                    }
                    if (owner != struct_syms.end() && !owner->second.methods.count(rname) &&
                            !owner->second.fields.count(rname) && !reboundMethods.count({root_name, rname})) {
                        addDiag(sr, DEEP_ERRORS::METHOD_NOT_FOUND(sr->member_token, rname, root_name));
                        sv.type = Ty::Error;
                        return sv;
                    }
                }
                if (l.type == Ty::Namespace && !root_name.empty()) {
                    auto member = namespace_constants.find({root_name, rname});
                    if (member != namespace_constants.end()) {
                        sv.type = member->second;
                        sv.immutable = true;
                        return sv;
                    }
                }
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
                for (auto* a : call->args) {
                    Node* value = callArgValueNode(unwrapScope(a));
                    argv.push_back(infer(value));
                    argv.back().argument = value;
                }
                Node* callee = unwrapScope(call->callee);
                diagnoseIndexedFunctionCall(callee);
                CallMatch match;
                auto choose = [&](const std::vector<FnSummary>& list, bool method) {
                    return resolveCall(list, argv, method, call, &match);
                };
                const FnSummary* resolved = nullptr;
                String dbg_name;
                std::vector<FnSummary> namedFiltered;
                {
                    if (callee && callee->type == NodeTypes::NodeVariable) {
                        auto* cn = static_cast<struct NodeVariable*>(callee);
                        const auto* symbol = lookup(cn->name);
                        if (symbol) noteAlias(cn->token, cn->name, *symbol);
                        if (symbol && symbol->functionTarget.empty() && symbol->type.isCallable())
                            return indirectCall(call, symbol->type, cn->name, argv);
                        const auto& target = symbol && !symbol->functionTarget.empty()
                            ? symbol->functionTarget : cn->name;
                        if (!symbol || !symbol->functionTarget.empty() || struct_syms.count(cn->name)) {
                            if (!call->param_names.empty()) {
                                auto fit = fn_summaries.find(target);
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
                                    resolved = choose(namedFiltered, false);
                                }
                            } else {
                                auto fit = fn_summaries.find(target);
                                if (fit != fn_summaries.end()) resolved = choose(fit->second, false);
                            }
                            if (!resolved) {
                                // структура как вызываемое значение: `Number(20)` -> __call__ (static)
                                auto sit = struct_syms.find(cn->name);
                                if (sit != struct_syms.end()) {
                                    auto mit = sit->second.methods.find("__call__");
                                    if (mit != sit->second.methods.end())
                                        resolved = choose(mit->second, false);
                                }
                            }
                            dbg_name = cn->name;
                            // M5: диагностика неразрешённого вызова. Консервативно:
                            // структуры/enum/встроенные имена не трогаем (у них своя
                            // семантика конструктора/приведения).
                            if (!resolved && !struct_syms.count(cn->name)
                                    && !isBuiltinName(cn->name)) {
                                auto fit = fn_summaries.find(target);
                                if (fit != fn_summaries.end()) {
                                    if (!anyAcceptsArity(fit->second, argv.size(), false))
                                        addDiag(call, DEEP_ERRORS::NO_MATCHING_OVERLOAD(
                                            call->open_token, call->close_token, cn->name,
                                            argsTypeStringOf(argv)));
                                } else if (resolvingNames && !visibleName(cn->name)) {
                                    if (diagnosed.insert(call).second)
                                        error_container.addError(DEEP_ERRORS::FUNCTION_NOT_FOUND(
                                            cn->token, cn->name));
                                    sv.type = Ty::Error;
                                    return sv;
                                }
                            }
                        }
                    } else if (callee && callee->type == NodeTypes::NodeGenericFnValue) {
                        // `S:[T](...)` — реифицированная generic-структура как
                        // callable: резолвим её static `__call__`.
                        auto* gv = static_cast<struct NodeGenericFnValue*>(callee);
                        Node* base = unwrapScope(gv->callee);
                        while (base && base->type == NodeTypes::NodeModifier)
                            base = unwrapScope(static_cast<struct NodeModifier*>(base)->node);
                        if (base && base->type == NodeTypes::NodeVariable) {
                            const String& name = static_cast<struct NodeVariable*>(base)->name;
                            auto sit = struct_syms.find(name);
                            if (sit != struct_syms.end()) {
                                auto mit = sit->second.methods.find(String(U"__call__"));
                                if (mit != sit->second.methods.end()) {
                                    Type receiver = infer(gv).type;
                                    if (receiver.isStruct())
                                        resolved = resolveCall(mit->second, argv, false, call, &match, &receiver);
                                }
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
                        if (scalarReceiver(recv.type) && !memb.empty()) {
                            addDiag(call, DEEP_ERRORS::MEMBER_OF_NON_STRUCT(ma->member_token, recv.type.toString(), memb));
                            sv.type = Ty::Error;
                            return sv;
                        }
                        if (recv.type.isStruct() && !memb.empty()) {
                            auto sit = struct_syms.find(recv.type.name);
                            if (sit != struct_syms.end()) {
                                auto mit = sit->second.methods.find(memb);
                                if (mit != sit->second.methods.end()) {
                                    resolved = resolveCall(mit->second, argv, true, call, &match, &recv.type);
                                    auto* base = unwrapMod(ma->l_node);
                                    if (resolved && effects.count(resolved->decl) && base &&
                                            base->type == NodeTypes::NodeVariable) {
                                        const auto& effect = effects.at(resolved->decl);
                                        if (effect.writesSelf && recv.immutable)
                                            addDiag(call, DEEP_ERRORS::CONST_REASSIGNED(ma->member_token, "self"));
                                        if (!effect.returnedField.empty())
                                            sv.pointer = {static_cast<struct NodeVariable*>(base)->name,
                                                          effect.returnedField, recv.local};
                                    }
                                    // M5: метод есть, но ни одна перегрузка не принимает
                                    // такое число аргументов.
                                    if (!resolved
                                            && !anyAcceptsArity(mit->second, argv.size(), true))
                                        addDiag(call, DEEP_ERRORS::NO_MATCHING_OVERLOAD(
                                            call->open_token, call->close_token, memb,
                                            argsTypeStringOf(argv)));
                                } else if (auto field = sit->second.fields.find(memb);
                                           field != sit->second.fields.end() && field->second.isCallable()) {
                                    return indirectCall(call, substStructArgs(field->second, recv.type), memb, argv);
                                } else if (!sit->second.fields.count(memb)) {
                                    // M5: у структуры нет ни поля, ни метода с таким именем.
                                    addDiag(call, DEEP_ERRORS::METHOD_NOT_FOUND(
                                        ma->member_token, memb, recv.type.name));
                                    sv.type = Ty::Error;
                                    return sv;
                                }
                            }
                        }
                        dbg_name = memb;
                    } else if (callee && (callee->type == NodeTypes::NodeArrayAccess ||
                                         callee->type == NodeTypes::NodeFunctionCall)) {
                        return indirectCall(call, infer(callee).type, "Func", argv);
                    } else if (callee && callee->type == NodeTypes::NodeBinaryScopeResolution) {
                        auto* sr = static_cast<struct NodeBinaryScopeResolution*>(callee);
                        Node* ln = unwrapMod(sr->l_node);
                        if (ln && (ln->type == NodeVariable || ln->type == NodeBinaryScopeResolution))
                            infer(sr);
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
                                    if (mit != sit->second.methods.end()) {
                                        Type receiver = infer(gv).type;
                                        if (receiver.isStruct())
                                            resolved = resolveCall(mit->second, argv, false, call, &match, &receiver);
                                    }
                                    dbg_name = sname + "::" + rname;
                                }
                            }
                        }
                        if (!lname.empty() && !rname.empty() && !reboundMethods.count({lname, rname})) {
                            auto sit = struct_syms.find(lname);
                            const auto* alias = lookup(lname);
                            const Type* receiver = alias && alias->is_type_value && alias->type.isStruct()
                                ? &alias->type : nullptr;
                            if (receiver) sit = struct_syms.find(receiver->name);
                            if (sit != struct_syms.end()) {
                                if (!sit->second.has_generics || receiver) {
                                    auto mit = sit->second.methods.find(rname);
                                    if (mit != sit->second.methods.end()) {
                                        resolved = resolveCall(mit->second, argv, false, call, &match, receiver);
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
                                    resolved = choose(it->second, false);
                            }
                            dbg_name = lname + "::" + rname;
                        }
                    }
                }
                if (resolved) {
                    auto specialized = checkInstance(*resolved, match, call->generics);
                    if (parameterHint || typeHint) hintArguments(call, match);
                    if (returnProbe && resolved->inferReturn && !resolved->ret_known)
                        pendingReturns.insert(resolved->decl);
                    resolved_calls[call] = resolved->decl;
                    // A ref call may resize the container. Retain the element
                    // contract, but stop using the pre-call length as a bound.
                    const size_t off = resolved->params.size() - match.slots.size();
                    for (size_t i = 0; i < match.slots.size(); ++i) {
                        int ai = match.slots[i];
                        if (ai < 0 || !resolved->params[off + i].byRef) continue;
                        const auto& arg = argv[ai];
                        if (arg.immutable && resolvingNames && !suppress_diag && !returnProbe) {
                            auto* fn = static_cast<struct NodeFunctionDeclaration*>(resolved->decl);
                            constRefCalls.push_back({call, fn, fn->params[off + i].name});
                        }
                        if (arg.type.isArray() && !arg.type.fixed_extent)
                            recordArrayChange(arg.argument, lumen_rules::storageType(arg.type));
                    }
                    if (debug_dump)
                        std::fprintf(stderr, "[types] call %s -> ret %s\n",
                                     dbg_name.to_utf8().c_str(), resolved->ret.toString().to_utf8().c_str());
                    if (specialized) {
                        sv.type = *specialized;
                        sv.dynamic = isAnyType(sv.type);
                        return sv;
                    }
                    if (resolved->ret_known) {
                        auto* decl = static_cast<struct NodeFunctionDeclaration*>(resolved->decl);
                        for (const auto& g : decl->generics)
                            if (genericParamIsType(g) && !match.bindings.count(g.name))
                                match.bindings.emplace(g.name, Ty::Unknown);
                        sv.type = match.bindings.empty() ? resolved->ret
                            : substituteGenerics(resolved->ret, match.bindings);
                        if (lumen_rules::containsPending(sv.type)) sv.type = Ty::Unknown;
                        sv.dynamic = isAnyType(sv.type);
                        return sv;
                    }
                }
                sv.type = Ty::Unknown;
                sv.dynamic = true;
                return sv;
            }

            default:
                sv.type = Ty::Unknown;
                sv.dynamic = true;
                return sv;
        }
    }

    // ---------- операторы/объявления (минимально, M1) ----------
    // A type factory can expose strict fields without calling user code.
    // Only summarize an unambiguous declaration followed by a direct return.
    std::map<const Node*, std::map<String, Type>> strictFactoryFields;

    void summarizeFactory(Node* decl, Node* rhs) {
        auto* expr = unwrapMod(rhs);
        if (!expr || expr->type != NodeTypes::NodeFunctionCall) return;
        auto* call = static_cast<struct NodeFunctionCall*>(expr);
        auto* callee = unwrapMod(call->callee);
        if (!callee || callee->type != NodeTypes::NodeVariable) return;
        auto it = fn_summaries.find(static_cast<struct NodeVariable*>(callee)->name);
        if (it == fn_summaries.end() || it->second.size() != 1) return;
        auto* fn = static_cast<struct NodeFunctionDeclaration*>(it->second.front().decl);
        auto* body = fn ? unwrapMod(fn->body) : nullptr;
        if (!body || body->type != NodeTypes::NodeStatementsScope) return;
        auto& nodes = static_cast<struct NodeStatementsScope*>(body)->nodes;
        if (nodes.size() != 2) return;
        auto* first = unwrapMod(nodes[0]);
        auto* last = unwrapMod(nodes[1]);
        if (!first || first->type != NodeTypes::NodeStructDeclaration ||
            !last || last->type != NodeTypes::NodeReturn) return;
        auto* sd = static_cast<struct NodeStructDeclaration*>(first);
        auto* ret = unwrapMod(static_cast<struct NodeReturn*>(last)->expr);
        if (!ret || ret->type != NodeTypes::NodeVariable ||
            static_cast<struct NodeVariable*>(ret)->name != sd->name) return;
        StructSym sym;
        std::set<String> params;
        for (auto& param : fn->params) params.insert(param.name);
        collectStructMembers(sd->body, {}, sym, params);
        for (auto& field : sym.fields) {
            if (!hasModFlag(sym.field_mods[field.first], "strict")) continue;
            for (size_t i = 0; i < fn->params.size() && i < call->args.size(); ++i) {
                if (field.second.name != fn->params[i].name) continue;
                Type bound = typeFromTypeExpr(call->args[i]);
                if (!isAnyType(bound)) strictFactoryFields[decl].emplace(field.first, bound);
            }
        }
    }

    // Only a straight-line prefix of literal allocations proves an upper
    // bound on the new arena. Discard facts across arbitrary side effects.
    std::map<String, size_t> literalPointers;
    size_t allocationCount = 0;
    void checkPointerFacts(Node* n) {
        n = unwrapMod(n);
        if (!n) return;
        if (n->type == NodeTypes::NodeEvalBlock) {
            checkPointerFacts(static_cast<struct NodeEvalBlock*>(n)->body);
            return;
        }
        if (n->type == NodeTypes::NodeStatementsScope) {
            for (auto* stmt : static_cast<struct NodeStatementsScope*>(n)->nodes)
                checkPointerFacts(stmt);
            literalPointers.clear();
            return;
        }
        if (n->type == NodeTypes::NodeVariableDeclaration) {
            auto* d = static_cast<struct NodeVariableDeclaration*>(n);
            auto* init = unwrapMod(d->value_node);
            if (init && init->type == NodeTypes::NodeNull) {
                literalPointers[d->name] = 0;
                return;
            }
            if (init && init->type == NodeTypes::NodeNew) {
                auto* val = unwrapMod(static_cast<struct NodeNew*>(init)->value);
                if (val && val->type == NodeTypes::NodeNumber) {
                    literalPointers[d->name] = ++allocationCount;
                    return;
                }
            }
        }
        if (n->type == NodeTypes::NodeEcho || n->type == NodeTypes::NodeBinaryAssignment) {
            auto* expr = unwrapMod(n->type == NodeTypes::NodeEcho
                ? static_cast<struct NodeEcho*>(n)->expr
                : static_cast<struct NodeBinaryAssignment*>(n)->l_node);
            if (expr && expr->type == NodeTypes::NodeUnaryDereference) {
                auto* deref = static_cast<struct NodeUnaryDereference*>(expr);
                Node* base = unwrapMod(deref->node);
                long long delta = 0;
                if (base && base->type == NodeTypes::NodeBinaryAdditive) {
                    auto* plus = static_cast<struct NodeBinaryAdditive*>(base);
                    base = staticIntLiteral(plus->r_node, delta) ? unwrapMod(plus->l_node) : nullptr;
                }
                if (base && base->type == NodeTypes::NodeVariable) {
                    auto it = literalPointers.find(static_cast<struct NodeVariable*>(base)->name);
                    if (it != literalPointers.end()) {
                        if (it->second && delta > 0 && uint64_t(delta) > allocationCount - it->second)
                            addDiag(expr, DEEP_ERRORS::NULL_DEREFERENCE(deref->token));
                        if (n->type == NodeTypes::NodeBinaryAssignment) literalPointers.clear();
                        return;
                    }
                }
            }
        }
        literalPointers.clear();
    }

    std::optional<Type> analyzeFunction(struct NodeFunctionDeclaration* fd,
                         struct NodeStructDeclaration* owner = nullptr,
                         const Type* instance = nullptr) {
        FunctionScope frame{scopes.size(), {}};
        auto* outerFrame = std::exchange(functionScope, &frame);
        auto* outerFunction = std::exchange(currentFunction, fd);
        auto savedRefs = std::exchange(cur_ref_params, {});
        auto savedGenerics = std::exchange(cur_generics, {});
        auto savedRet = cur_ret;
        bool savedKnown = cur_ret_known;
        bool savedSuppress = std::exchange(suppress_diag, owner && !instance);
        if (!instance) {
            if (owner) for (const auto& g : owner->generics) cur_generics.insert(g.name);
            for (const auto& g : fd->generics) cur_generics.insert(g.name);
        }
        pushScope();
        for (const auto& p : fd->params) {
            StaticValue pv;
            pv.type = owner && p.name == "self" ? (instance ? *instance : Type::StructType(owner->name))
                                                : parameterType(p.type, cur_generics);
            if (pv.type.is_auto) pv.type = Ty::Any;
            if (owner) {
                setDeclared(pv, pv.type);
                pv.explicit_declared_type = p.type != nullptr;
            }
            pv.mods = p.modifiers;
            pv.is_ref = ::hasModFlag(p.modifiers, "ref");
            pv.immutable = ::hasModFlag(p.modifiers, "const");
            if (p.default_value) infer(p.default_value);
            declare(p.name, pv);
            if (::hasModFlag(p.modifiers, "ref")) cur_ref_params.insert(p.name);
        }
        cur_ret = typeFromTypeExpr(fd->return_type, &cur_generics);
        cur_ret_known = !isAnyType(cur_ret);
        Node* annotation = unwrapScope(fd->return_type);
        auto* autoReturn = annotation && annotation->type == NodeVariable
            ? static_cast<struct NodeVariable*>(annotation) : nullptr;
        bool showResult = (returnProbe || typeHint) && autoReturn && autoReturn->name == "auto" &&
                          fd->body && !fd->is_extern && !fd->returns_ref;
        bool checkTail = instance && cur_ret_known && !fd->returns_ref;
        ResultHints results;
        bool fallsThrough = false;
        if (fd->body && !fd->is_extern) {
            bool savedResolution = std::exchange(resolvingNames, false);
            flow::Solver<TypeAnalyzer> solver(*this, fd);
            solver.run();
            resolvingNames = savedResolution;
            if (showResult || checkTail) fallsThrough = solver.collectResults(results.sites);
        }
        auto* outerHints = std::exchange(resultHints, (showResult || checkTail) ? &results : nullptr);
        statement(fd->body);
        resultHints = outerHints;
        std::optional<Type> inferred;
        if (instance && cur_ret_known) inferred = cur_ret;
        if (showResult && results.sites.empty() && results.result && !isAnyType(*results.result)) {
            inferred = fallsThrough ? (*results.result | Ty::Null) : *results.result;
            auto pos = autoReturn->token.position;
            pos.index += pos.size;
            if (typeHint) typeHint(pos, String(U" \u2261 ") + inferred->toString());
        }
        popScope();
        for (auto& entry : frame.original)
            scopes[entry.first.first][entry.first.second] = std::move(entry.second);
        functionScope = outerFrame;
        currentFunction = outerFunction;
        cur_ref_params = std::move(savedRefs);
        cur_generics = std::move(savedGenerics);
        cur_ret = savedRet;
        cur_ret_known = savedKnown;
        suppress_diag = savedSuppress;
        return inferred;
    }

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
            case NodeTypes::NodeEnumDeclaration: {
                auto* ed = static_cast<struct NodeEnumDeclaration*>(n);
                StaticValue value;
                value.type = Type::EnumType(ed->name);
                declare(ed->name, value);
                return;
            }
            case NodeTypes::NodeNamespace: {
                StaticValue ns;
                ns.type = Ty::Namespace;
                declare(static_cast<struct NodeNamespace*>(n)->name, ns);
                pushScope();
                statement(static_cast<struct NodeNamespace*>(n)->body);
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
                StaticValue structure;
                structure.type = symbolicBaseType("StructType");
                declare(sd->name, structure);
                pushScope();
                auto saved = cur_generics;
                for (const auto& g : sd->generics) cur_generics.insert(g.name);
                for (auto* member : ss->nodes) {
                    auto* u = unwrapMod(member);
                    if (!u) continue;
                    if (u->type == NodeVariableDeclaration) {
                        auto* d = static_cast<struct NodeVariableDeclaration*>(u);
                        StaticValue field;
                        field.type = typeFromTypeExpr(d->type_node, &cur_generics);
                        declare(d->name, field);
                    } else if (u->type == NodeFunctionDeclaration) {
                        declare(static_cast<struct NodeFunctionDeclaration*>(u)->name, StaticValue{});
                    }
                }
                for (Node* m : ss->nodes) {
                    Node* u = m;
                    while (u && u->type == NodeTypes::NodeModifier)
                        u = unwrapMod(static_cast<struct NodeModifier*>(u)->node);
                    u = unwrapMod(u);
                    if (!u) continue;
                    if (u->type == NodeFunctionDeclaration)
                        analyzeFunction(static_cast<struct NodeFunctionDeclaration*>(u), sd);
                    else if (u->type == NodeVariableDeclaration)
                        infer(static_cast<struct NodeVariableDeclaration*>(u)->value_node);
                }
                cur_generics = std::move(saved);
                popScope();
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
                    Node* tn = unwrapScope(d->type_node);
                    auto_typed = v.type.is_auto || (tn && tn->type == NodeVariable &&
                        static_cast<struct NodeVariable*>(tn)->name == "auto");
                }
                if (has_rhs) {
                    rhs = infer(d->value_node);
                    summarizeFactory(d, d->value_node);
                    v.factory = strictFactoryFields.count(d) ? d : rhs.factory;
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
                        if (struct_syms.count(nm)) v.type = symbolicBaseType("StructType");
                    }
                }
                auto prev = scopes.back().find(d->name);
                if (prev != scopes.back().end() && prev->second.final_decl)
                    addDiag(d, DEEP_ERRORS::FINAL_REDECLARED(d->name_token, d->name));
                bool strict = hasModFlag(decl_mods, "strict");
                bool ref = hasModFlag(decl_mods, "ref");
                v.type = lumen_rules::normalize(v.type);
                if (strict && auto_typed && !has_rhs)
                    addDiag(d, DEEP_ERRORS::STRICT_AUTO_REQUIRES_VALUE(d->name_token));
                if (d->type_node && !auto_typed && cur_generics.empty() && v.type != Ty::Error) {
                    if (strict && v.type.isAny() && d->type_node->type == NodeVariable &&
                        static_cast<struct NodeVariable*>(d->type_node)->name == "any")
                        addDiag(d, DEEP_ERRORS::STRICT_ANY_POINTLESS(d->name_token));
                    else if (strict && has_rhs && !rhs.dynamic &&
                             !lumen_rules::matches(v.type, rhs.type, d->value_node, ref))
                        addDiag(d, DEEP_ERRORS::STRICT_TYPE_MISMATCH(
                            d->name_token, v.type.toString(), rhs.type.toString()));
                    else if (!strict && has_rhs && !rhs.dynamic &&
                             lumen_rules::warnOnWrite(v.type, rhs.type, d->value_node))
                        addDiag(d, lumen_rules::annotationWarning(d->name_token, v.type, rhs.type));
                }
                if (v.type.is_auto) v.type = Ty::Unknown;
                if (v.type.isArray() && rhs.type.isArray() && d->type_node && !auto_typed) {
                    if (!strict && cur_generics.empty() && !lumen_rules::acceptsArray(v.type, rhs.type))
                        addDiag(d, DEEP_ERRORS::ASSIGNMENT_TYPE_MISMATCH(
                            d->name_token, d->name, v.type.toString(), rhs.type.toString()));
                    v.type = lumen_rules::withArrayContract(v.type, rhs.type);
                }
                setDeclared(v, lumen_rules::storageType(v.type));
                v.explicit_declared_type = d->type_node != nullptr;
                v.typeAlias = rhs.typeAlias;
                v.functionTarget = rhs.functionTarget;
                noteAlias(d->name_token, d->name, v);
                v.pointer = rhs.pointer;
                v.readOnlyElement = rhs.readOnlyElement;
                if (v.type.isArray()) v.arrayBinding = ref && rhs.arrayBinding ? rhs.arrayBinding : d;
                if (ref || rhs.type.isPointer()) v.writeChoices = rhs.writeChoices;
                if (ref && d->value_node) {
                    auto* target = unwrapScope(d->value_node);
                    v.elementRef = target->type == NodeArrayAccess || rhs.elementRef;
                }
                v.local = currentFunction && !hasModFlag(decl_mods, "ref");
                v.immutable = m_const;
                v.final_decl = m_final;
                v.mods = decl_mods;
                v.soft = d->type_node && !auto_typed && !strict;
                if (ref) {
                    v.immutable |= rhs.immutable;
                    if (hasModFlag(rhs.mods, "strict") && rhs.has_declared_type) {
                        v.mods.push_back("strict");
                        setDeclared(v, rhs.declared_type);
                        v.soft = false;
                    }
                }
                if (v.soft && has_rhs && lumen_rules::softAnnotation(v.type)) v.type = rhs.type;
                declare(d->name, v);

                if (d->value_node && !lumen_rules::containsPending(v.type)
                        && !lumen_rules::containsPending(rhs.type)) {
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
                if (!lookup(fd->name)) declare(fd->name, StaticValue{});
                // Header collection precedes executable declarations. Resolve
                // aliases again here, with exactly the bindings visible to fd.
                auto group = fn_summaries.find(fd->name);
                if (group != fn_summaries.end()) {
                    for (auto& signature : group->second) {
                        if (signature.decl != fd) continue;
                        FnSummary lexical;
                        fillSummary(lexical, fd);
                        if (signature.inferReturn && signature.ret_known) {
                            lexical.ret = signature.ret;
                            lexical.ret_known = true;
                            lexical.callable.container_3.front() = signature.ret;
                        }
                        signature = std::move(lexical);
                        break;
                    }
                }
                analyzeFunction(fd);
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
                bool savedSuppress = std::exchange(suppress_diag, false);
                auto* w = static_cast<struct NodeWhile*>(n);
                StaticValue cond = infer(w->condition);
                if (!isBoolLike(cond))
                    addDiag(n, DEEP_ERRORS::LOOP_CONDITION_NOT_BOOL(w->token, cond.type.toString()));
                // M3: один проход по телу + widening (join входа и выхода) —
                // тип переменной, меняющейся в теле, безопасно расширяется.
                auto base = scopes;
                pushScope(); statement(w->body); popScope();
                auto after = scopes;
                scopes = base;
                suppress_diag = savedSuppress;
                mergeBranches(base, after, base);
                return;
            }
            case NodeTypes::NodeFor: {
                bool savedSuppress = std::exchange(suppress_diag, false);
                auto* f = static_cast<struct NodeFor*>(n);
                auto base = scopes;
                pushScope();
                statement(f->init);
                StaticValue cond = infer(f->check);
                if (f->check && !isBoolLike(cond))
                    addDiag(n, DEEP_ERRORS::LOOP_CONDITION_NOT_BOOL(f->token, cond.type.toString()));
                pushScope(); statement(f->body); popScope();
                statement(f->update);
                auto after = scopes;
                scopes = base;
                suppress_diag = savedSuppress;
                mergeBranches(base, after, base);
                return;
            }
            case NodeTypes::NodeForEach: {
                bool savedSuppress = std::exchange(suppress_diag, false);
                auto* fe = static_cast<struct NodeForEach*>(n);
                StaticValue src = infer(fe->source);
                Type elem = Ty::Any;
                // `Any` = тип неизвестен (например, обобщённая структура, чей тип
                // не удалось вывести). Такие случаи НЕ диагностируем: сравнение
                // Type с Any всегда истинно, поэтому `src.type == Ty::Str` и т.п.
                // дают ложные срабатывания.
                const bool known = !isAnyType(src.type);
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
                // бесполезен (правка ушла бы в копию) — отклоняем.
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
                if (fe->decl) {
                    declare(fe->decl->name, ev);
                    auto pos = fe->decl->name_token.position;
                    local_types.emplace((uint64_t(uint32_t(pos.line)) << 32) | uint32_t(pos.index), ev.type);
                }
                pushScope(); statement(fe->body); popScope();
                auto after = scopes;
                scopes = base;
                suppress_diag = savedSuppress;
                mergeBranches(base, after, base);
                return;
            }
            case NodeTypes::NodeReturn: {
                auto* r = static_cast<struct NodeReturn*>(n);
                StaticValue v = infer(r->expr);
                if (resultHints) resultHints->record(n, r->expr ? v.type : Ty::Null);
                if (currentFunction) {
                    auto& effect = effects[currentFunction];
                    String field = v.pointer.owner == "self" ? v.pointer.field : String();
                    if (!effect.sawReturn) effect.returnedField = field;
                    else if (field != effect.returnedField) effect.returnedField = String();
                    effect.sawReturn = true;
                    // Retain the method-effect fallback only when CFG provenance is unknown.
                    if (v.pointer.local && !flowCheckedEscapes.count(r))
                        addDiag(r, DEEP_ERRORS::POINTER_ESCAPES_SCOPE(r->token, v.pointer.owner));
                    if (cur_ret.isPointer() && !isAnyType(v.type) && !v.type.isPointer()
                            && !v.type.isUnion() && v.type != Ty::Null && !v.dynamic)
                        addDiag(r, DEEP_ERRORS::RETURN_TYPE_MISMATCH(
                            r->token, cur_ret.toString(), v.type.toString()));
                }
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
                            && !lumen_rules::matches(cur_ret, v.type, r->expr, currentFunction && static_cast<struct NodeFunctionDeclaration*>(currentFunction)->returns_ref))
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
                if (!d->index) {
                    addDiag(n, DEEP_ERRORS::DELETE_WITHOUT_INDEX(d->token, base.type.toString()));
                    return;
                }
                auto index = infer(d->index);
                checkAssignTarget(d->expr, d->token, n);
                if (base.immutable) addDiag(n, DEEP_ERRORS::CONST_REASSIGNED(d->token, "array"));
                if (base.type.isTuple() || scalarReceiver(base.type))
                    addDiag(n, DEEP_ERRORS::DELETE_INVALID_TYPE(d->token, base.type.toString()));
                if (!base.type.isArray()) return;
                if (!unresolvedType(index.type) && !isIntegerType(index.type))
                    addDiag(n, DEEP_ERRORS::ARRAY_INDEX_NOT_INTEGER(d->token, index.type.toString()));
                long long pos;
                if (knownInteger(d->index, pos) && (pos < 0 || (base.type.size >= 0 && pos >= base.type.size)))
                    addDiag(n, DEEP_ERRORS::ARRAY_INDEX_OUT_OF_RANGE(d->token, pos, base.type.size));
                if (base.type.fixed_extent)
                    addDiag(n, DEEP_ERRORS::ASSIGNMENT_TYPE_MISMATCH(d->token, "del",
                        base.type.toString(), "shorter array"));
                if (!diagnosed.count(n)) {
                    if (base.type.size > 0) --base.type.size;
                    recordArrayChange(d->expr, base.type);
                }
                return;
            }
            case NodeTypes::NodeAppend: {
                auto* a = static_cast<struct NodeAppend*>(n);
                auto base = infer(a->array_expr);
                auto item = infer(a->value_expr);
                if (!pathIsLvalue(a->array_expr))
                    addDiag(a, DEEP_ERRORS::APPEND_TARGET_NOT_LVALUE(a->token, "expr"));
                if (base.immutable)
                    addDiag(a, DEEP_ERRORS::CONST_REASSIGNED(a->token, "array"));
                auto& type = base.type;
                if (!type.isArray()) {
                    if (!unresolvedType(type) && !type.isUnion())
                        addDiag(a, DEEP_ERRORS::APPEND_TARGET_NOT_ARRAY(a->token, type.toString()));
                    return;
                }
                auto& elem = type.container_1.front();
                if (type.fixed_extent || (!type.pending_element && !unresolvedType(elem) &&
                        !unresolvedType(item.type) && !lumen_rules::matches(elem, item.type))) {
                    addDiag(a, DEEP_ERRORS::ASSIGNMENT_TYPE_MISMATCH(a->token, "append",
                        type.toString(), Type::ArrayType(item.type, type.size < 0 ? -1 : type.size+1).toString()));
                    return;
                }
                if (!diagnosed.count(a)) {
                    if (type.pending_element) elem = item.type;
                    type.pending_element = false;
                    if (type.size >= 0 && type.size < INT_MAX) ++type.size;
                    recordArrayChange(a->array_expr, type);
                }
                return;
            }
            case NodeTypes::NodeReserve: {
                auto* r = static_cast<struct NodeReserve*>(n);
                if (!pathIsLvalue(r->array_expr))
                    addDiag(r, DEEP_ERRORS::RESERVE_TARGET_NOT_LVALUE(r->token, "expr"));
                auto base = infer(r->array_expr);
                auto count = infer(r->count_expr);
                if (base.immutable) addDiag(r, DEEP_ERRORS::CONST_REASSIGNED(r->token, "array"));
                if (!base.type.isArray() && !unresolvedType(base.type) && !base.type.isUnion())
                    addDiag(r, DEEP_ERRORS::RESERVE_TARGET_NOT_ARRAY(r->token, base.type.toString()));
                if (!unresolvedType(count.type) && !isIntegerType(count.type))
                    addDiag(r, DEEP_ERRORS::RESERVE_COUNT_NOT_INTEGER(r->token, count.type.toString()));
                long long cap;
                if (knownInteger(r->count_expr, cap) && cap < 0)
                    addDiag(r, DEEP_ERRORS::RESERVE_COUNT_NEGATIVE(r->token, cap));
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
                if (n->op == EX) {
                    auto value = infer(n);
                    if (instanceRoot && resultHints && resultHints->sites.count(n) && cur_ret_known &&
                            !unresolvedType(value.type) && !lumen_rules::matches(cur_ret, value.type, n))
                        addDiag(n, DEEP_ERRORS::RETURN_TYPE_MISMATCH(
                            n->statement_token ? *n->statement_token :
                                static_cast<struct NodeFunctionDeclaration*>(currentFunction)->name_token,
                            cur_ret.toString(), value.type.toString()));
                    if (resultHints) resultHints->record(n, value.type);
                }
                return;
        }
    }

    // Resolve auto returns before checking any call site. A callee changes
    // from unknown to known at most once. Cycles without evidence stay dynamic.
    void inferSignatures() {
        struct Job {
            FnSummary* signature;
            struct NodeStructDeclaration* owner;
        };
        std::map<Node*, Job> jobs;
        auto enqueue = [&](auto& groups, struct NodeStructDeclaration* owner) {
            for (auto& group : groups)
                for (auto& fn : group.second)
                    if (fn.inferReturn) jobs.emplace(fn.decl, Job{&fn, owner});
        };
        enqueue(fn_summaries, nullptr);
        for (auto& entry : struct_syms)
            enqueue(entry.second.methods, entry.second.declaration);
        if (jobs.empty()) return;

        // Isolate intermediate diagnostics, data-flow facts, editor hints
        // and codegen decisions from the final pass.
        ErrorContainer discarded;
        TypeAnalyzer probe({}, discarded);
        probe.returnProbe = true;
        probe.scopes = scopes;
        probe.fn_summaries.swap(fn_summaries);
        probe.struct_syms.swap(struct_syms);
        probe.namespace_roots = namespace_roots;
        probe.enum_roots = enum_roots;
        probe.known_scope_roots = known_scope_roots;
        std::map<Node*, std::set<Node*>> dependents;
        std::set<Node*> queued;
        std::deque<Node*> work;
        for (auto& job : jobs) {
            queued.insert(job.first);
            work.push_back(job.first);
        }
        while (!work.empty()) {
            auto* decl = work.front();
            queued.erase(decl);
            work.pop_front();
            auto job = jobs.at(decl);
            auto& fn = *job.signature;
            if (fn.ret_known) continue;
            discarded.errors.clear();
            probe.pendingReturns.clear();
            auto result = probe.analyzeFunction(static_cast<struct NodeFunctionDeclaration*>(decl), job.owner);
            if (!result) {
                for (auto* dep : probe.pendingReturns) dependents[dep].insert(decl);
                continue;
            }
            fn.ret = *result;
            fn.ret_known = true;
            fn.callable.container_3.front() = *result;
            for (auto* caller : dependents[decl])
                if (queued.insert(caller).second) work.push_back(caller);
        }
        probe.struct_syms.swap(struct_syms);
        probe.fn_summaries.swap(fn_summaries);
        for (auto& [name, group] : fn_summaries)
            if (!group.empty() && group.front().inferReturn) {
                auto& slot = scopes.front().at(name);
                slot.type = group.front().callable;
                setDeclared(slot, slot.type);
            }
    }

    void operator()() {
        debug_dump = std::getenv("LUMEN_TYPES") != nullptr;
        collectStructs(ast);
        // Resolve member types only after all structure headers are available.
        for (auto& entry : struct_syms) {
            auto& sym = entry.second;
            std::set<String> names;
            for (const auto& g : sym.generics) names.insert(g.name);
            collectStructMembers(sym.declaration->body, {}, sym, names);
        }
        collectFunctions(ast);   // M4: затем функции (до анализа вызовов)
        collectScopeRoots(ast);  // P2-13: enum/namespace как левая часть `::`
        pushScope();   // глобальная область
        // typeis(name) для имён, обозначающих типы.
        auto declareStatic = [&](const String& name, const Type& t) {
            StaticValue v;
            v.type = t;
            setDeclared(v, t);
            declare(name, v);
        };
        for (const auto& kv : struct_syms)
            declareStatic(kv.first, symbolicBaseType("StructType"));
        for (const auto& nm : enum_roots)
            declareStatic(nm, Type::EnumType(nm));
        for (const auto& nm : namespace_roots)
            declareStatic(nm, Ty::Namespace);
        for (const auto& kv : fn_summaries)
            if (!kv.second.empty()) {
                declareStatic(kv.first, kv.second[0].callable);
                scopes.front()[kv.first].functionTarget = kv.first;
            }
        inferSignatures();
        flow::Solver<TypeAnalyzer>(*this, nullptr).run();
        resolvingNames = true;
        for (Node* node : ast) {
            if (aborted) break;
            checkPointerFacts(node);
            statement(node);
        }
        if (debug_dump && !scopes.empty()) {
            std::fprintf(stderr, "[types] --- globals ---\n");
            for (const auto& kv : scopes.front())
                std::fprintf(stderr, "[types]   %s : %s%s\n",
                             kv.first.to_utf8().c_str(), kv.second.type.toString().to_utf8().c_str(),
                             kv.second.dynamic ? " (dynamic)" : "");
        }
        // Bodies may follow their call sites. Reject writes through ref only
        // after their effects are known, so a read-only use stays valid.
        for (const auto& site : constRefCalls) {
            if (effects[site.declaration].writtenRefs.count(site.parameter))
                addDiag(site.call, DEEP_ERRORS::CONST_REASSIGNED(site.call->open_token, site.parameter));
        }
        resolvingNames = false;
        publishInstanceErrors();
        globals = std::move(scopes.front());
        popScope();
    }
};
