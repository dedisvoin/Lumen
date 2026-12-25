#include "core/Tokens.cpp"
#include "types/TypeConversion.h"
#include "core/Walker.cpp"
#include "core/Nodes/NodeBase.cpp"
#include "core/Nodes/NodeNumber.cpp"
#include "core/Nodes/NodeUnaryExpression.cpp"
#include "core/Nodes/NodeBinaryExpression.cpp"
#include "core/Nodes/NodeScope.cpp"
#include "core/Nodes/NodeVariableDeclaration.cpp"
#include "core/Nodes/NodeVariable.cpp"
#include "core/Nodes/NodeModifier.cpp"
#include "core/Nodes/NodeBool.cpp"
#include "core/Nodes/NodeNull.cpp"
#include "core/Nodes/NodeString.cpp"
#include "core/Nodes/NodeOut.cpp"
#include "core/Nodes/NodeOutln.cpp"
#include "core/Nodes/NodeEcho.cpp"
#include "core/Nodes/NodeBinaryAssignment.cpp"
#include "core/Nodes/NodeIf.cpp"
#include "core/Nodes/NodeWhile.cpp"
#include "core/Nodes/NodeFor.cpp"
#include "core/Nodes/NodeForEach.cpp"
#include "core/Nodes/NodeBreak.cpp"
#include "core/Nodes/NodeContinue.cpp"
#include "core/Nodes/NodeArray.cpp"
#include "core/Nodes/NodeArrayAccess.cpp"
#include "core/Nodes/NodeSizeOf.cpp"
#include "core/Nodes/NodeCast.cpp"
#include "core/Nodes/NodeDelete.cpp"
#include "core/Nodes/NodeFunctionDeclaration.cpp"
#include "core/Nodes/NodeFunctionCall.cpp"
#include "core/Nodes/NodeGenericFnValue.cpp"
#include "core/Nodes/NodeNamedArgument.cpp"
#include "core/Nodes/NodeReturn.cpp"
#include "core/Nodes/NodeExit.cpp"
#include "core/Nodes/NodeAppend.cpp"
#include "core/Nodes/NodeReserve.cpp"
#include "core/Nodes/NodeEvalBlock.cpp"
#include "core/Nodes/NodeLambda.cpp"


#include "core/ErrorBase.cpp"
#include "ASTGenerator.cpp"
#include "utils/File.cpp"
#include <cstdio>
#include <map>
#include <set>
#include <functional>



// ================================================================
// M0-СЌРјРёС‚С‚РµСЂ: С‚СЂР°РЅСЃРїРёР»СЏС†РёСЏ РїРѕРґРјРЅРѕР¶РµСЃС‚РІР° СЃРµРјР°РЅС‚РёРєРё all_semantic.lm в†’
// out.cpp. Р Р°РЅС‚Р°Р№Рј (boxed-СЂР°РЅС‚Р°Р№Рј) РІС‹РЅРµСЃРµРЅ РІ РѕС‚РґРµР»СЊРЅС‹Р№ Р·Р°РіРѕР»РѕРІРѕРє
// compiler/runtime/lumen_rt.h Рё РџРћР”РљР›Р®Р§РђР•РўРЎРЇ РёРЅРєР»СѓРґРѕРј (#include "lumen_rt.h"),
// Р° РЅРµ РІСЃС‚СЂР°РёРІР°РµС‚СЃСЏ РІ РєРѕРґ. РџРѕРІРµРґРµРЅРёРµ С…РµР»РїРµСЂРѕРІ Р·РµСЂРєР°Р»РёСЂСѓРµС‚ DeepAnalizer
// (binaryMath/resultTypeOf/formatValue).
// ================================================================

namespace RT_Prelude {

const String PRELUDE = "#include \"lumen_rt.h\"\n";

} // namespace RT_Prelude



struct CodeGenUnit {
    AbstractTreeT tree;


    struct FnSig {
        struct NodeFunctionDeclaration* node = nullptr;
        String cpp;
        String ns;
        String owner;
        String label;
    };
    std::map<String, std::vector<FnSig>> fnRegistry;
    std::map<String, std::vector<FnSig>> instanceRegistry;
    std::map<String, std::vector<String>> enumMap;
    std::map<String, Node*> nsVars;
    std::map<Node*, FnSig> lambdaMap;
    std::vector<String> curParms;
    std::vector<String> curRefs;
    std::vector<String> refVars;
    std::map<String, long long> varModBits;
    std::map<Node*, long long> declarationBits;
    std::map<String, String> varTypeNames;
    std::map<String, String> typeAliasStructNames;
    std::map<String, std::map<String, long long>> fieldModBits;

    bool inFn = false;
    bool curReturnsRef = false;
    int lambdaSeq = 0;
    int gspecSeq = 0;
    int foreachSeq = 0;
    int capSeq = 0;
    std::map<String, int> fnCounts;
    std::map<String, int> methodSeq;
    String curNs;


    struct DunderReg {
        String name;
        String cpp;
        std::vector<String> tags;
    };
    std::map<String, std::vector<DunderReg>> structDunders;
    // Обычные (не-дюндерные) методы: struct -> [(имя, cpp, теги параметров после self)].
    // Регистрируются в g_methods, чтобы x.method() на типе-параметре функции
    // резолвился в рантайме по типу значения (см. recvNeedsDynCall).
    std::map<String, std::vector<DunderReg>> structMethods;
    std::map<String, std::vector<DunderReg>> structStaticMethods;

    // РїРѕР»СЏ СЃС‚СЂСѓРєС‚СѓСЂС‹: РёРјСЏ СЃС‚СЂСѓРєС‚СѓСЂС‹ -> [(РёРјСЏ РїРѕР»СЏ, default_node)], РґР»СЏ РјР°С‚РµСЂРёР°Р»РёР·Р°С†РёРё
    // РґРµС„РѕР»С‚РѕРІ РІ Р»РёС‚РµСЂР°Р»Р°С… (Р·РµСЂРєР°Р»Рѕ DeepAnalizer::materializeStruct).
    std::map<String, std::vector<std::pair<String, Node*>>> structFields;
    std::map<String, std::vector<std::pair<String, Node*>>> staticFields;
    std::map<String, std::map<String, Node*>> staticFieldTypes;
    // объявленные типы полей: struct -> [(имя поля, type_node)] — для typeis(...) поля
    // на generic-структурах (сохраняем реифицированный тип на инстансе в литерале).
    std::map<String, std::vector<std::pair<String, Node*>>> structFieldTypes;

    // generic-РїР°СЂР°РјРµС‚СЂС‹ СЃС‚СЂСѓРєС‚СѓСЂС‹: РёРјСЏ СЃС‚СЂСѓРєС‚СѓСЂС‹ -> [РёРјРµРЅР° РїР°СЂР°РјРµС‚СЂРѕРІ] (РїРѕСЂСЏРґРѕРє РѕР±СЉСЏРІР»РµРЅРёСЏ).
    std::map<String, std::vector<String>> structGenerics;
    std::map<String, std::vector<Node*>> structGenericDefaults; // для `S:[T]` с дефолтом N
    std::map<String, std::vector<bool>> structGenericIsType;    // T против SIZE: i64
    std::map<String, std::vector<String>> structRefFields;
    // СЃРІСЏР·С‹РІР°РЅРёРµ СЃС‚СЂСѓРєС‚СѓСЂРЅРѕРіРѕ generic-РїР°СЂР°РјРµС‚СЂР° СЃ РїРѕР»РµРј, С‚РёРїРёР·РёСЂРѕРІР°РЅРЅС‹Рј РёРј:
    // struct -> (genericName -> РїРµСЂРІРѕРµ РїРѕР»Рµ СЃ С‚Р°РєРёРј С‚РёРїРѕРј). РќСѓР¶РЅРѕ, С‡С‚РѕР±С‹ СЂР°РЅС‚Р°Р№Рј
    // РјРѕРі РІС‹РІРµСЃС‚Рё РєРѕРЅРєСЂРµС‚РЅС‹Р№ С‚РёРї `as T`/`as P` РёР· Р·РЅР°С‡РµРЅРёСЏ self.
    std::map<String, std::map<String, String>> structGenericField;
    // generic-РїСЂРёРІСЏР·РєРё С‚РµРєСѓС‰РµР№ С„СѓРЅРєС†РёРё: РёРјСЏ generic-РїР°СЂР°РјРµС‚СЂР° -> C++-Р·РЅР°С‡РµРЅРёРµ
    // rt::Box (typ): РєРѕРЅРєСЂРµС‚РёР·РёСЂСѓРµРјС‹Р№ С‚РёРї РёР· С„Р°РєС‚РёС‡РµСЃРєРѕРіРѕ Р°СЂРіСѓРјРµРЅС‚Р°/self.
    std::map<String, String> curGenericVars;
    // Функция, тело которой эмитится прямо сейчас: нужна, чтобы узнать объявленный
    // тип параметра-ресивера (x: T -> тег "generic") и решить, резолвить ли вызов
    // метода статически или в рантайме.
    struct NodeFunctionDeclaration* curFnDecl = nullptr;
    // Структура, метод которой эмитится ("" — обычная функция верхнего уровня):
    // нужна, чтобы опознать self.<field> как поле, объявленное через generic структуры.
    String curStructOwner;
    int genericSeq = 0;      // СЃС‡С‘С‚С‡РёРє СѓРЅРёРєР°Р»СЊРЅС‹С… C++-РёРјС‘РЅ РїСЂРёРІСЏР·РѕРє generic-РїР°СЂР°РјРµС‚СЂРѕРІ

    bool isCurRef(const String& n) const {
        for (const String& r : curRefs) if (r == n) return true;
        return false;
    }
    bool isParam(const String& n) const {
        for (const String& p : curParms) if (p == n) return true;
        return false;
    }

    static bool isBuiltinTypeName(const String& nm) {
        static const char* names[] = {
            "i8","i16","i32","i64","f16","f32","f64","bool","char","str",
            "Array","Tuple","any","auto","Type","TypeStruct","StructType",
            "Null","Namespace","Func"
        };
        for (const char* n : names)
            if (nm == String(n)) return true;
        return false;
    }

    // Можно ли вычислить тип-выражение в текущем кадре: все имена должны быть
    // доступны как значения (параметры-типы, generic-привязки, встроенные или
    // объявленные типы). Собственные generic-параметры локальной структуры в
    // рантайме не существуют, поэтому такие поля пропускаются.
    bool typeExprResolvable(Node* n, const String& structFull) {
        if (!n) return false;
        bool ok = true;
        std::set<String> own;
        auto git = structGenerics.find(structFull);
        if (git != structGenerics.end())
            for (const String& g : git->second) own.insert(g);
        collectGenericTypeNames(n, [&](const String& nm) {
            if (!ok) return;
            if (own.count(nm)) { ok = false; return; }
            if (isParam(nm) || curGenericVars.count(nm) || isBuiltinTypeName(nm)) return;
            if (structFields.count(nm) || structGenerics.count(nm)
                || staticFields.count(nm) || nsVars.count(nm)) return;
            ok = false;
        });
        if (!ok) return false;
        Node* u = n;
        while (u && (u->type == NodeTypes::NodeScope || u->type == NodeTypes::NodeModifier))
            u = (u->type == NodeTypes::NodeScope)
                    ? static_cast<struct NodeScope*>(u)->node
                    : static_cast<struct NodeModifier*>(u)->node;
        // Array/Tuple с generic-именами: emitExpr строит текст типа статически
        // ("Array[T]"), подстановки конкретного аргумента здесь нет.
        if (u && (u->type == NodeTypes::NodeArrayType || u->type == NodeTypes::NodeTupleType))
            return false;
        return true;
    }

    // C++-РІС‹СЂР°Р¶РµРЅРёРµ: rt::Box СЃРѕ Р·РЅР°С‡РµРЅРёРµРј Type (typ-Р±РѕРєСЃ) РґР»СЏ generic-РїР°СЂР°РјРµС‚СЂР° g
    // С‚РµРєСѓС‰РµР№ С„СѓРЅРєС†РёРё. РџСЂР°РІРёР»Р° СЃРІСЏР·С‹РІР°РЅРёСЏ (self РёРґС‘С‚ РІ РїРѕР·РёС†РёРё 0):
    //   a: T            -> С‚РёРї СЃР°РјРѕРіРѕ Р°СЂРіСѓРјРµРЅС‚Р°
    //   a: Root[T]      -> С‚РёРї "СЃР»РѕС‚Р°" T СЃС‚СЂСѓРєС‚СѓСЂС‹ Root: РїРѕР»Рµ Root, С‚РёРїРёР·РёСЂРѕРІР°РЅРЅРѕРµ
    //                      struct-РіРµРЅРµСЂР°Р№Р·РµСЂРѕРј СЃ С‚РѕР№ Р¶Рµ РїРѕР·РёС†РёРё (Root[T] -> РїРѕР»Рµ x)
    // Р’РѕР·РІСЂР°С‰Р°РµС‚ "" РµСЃР»Рё РїР°СЂР°РјРµС‚СЂ РЅРµ РЅР°Р№РґРµРЅ (РєР°СЃС‚ РѕСЃС‚Р°С‘С‚СЃСЏ С‚РѕР¶РґРµСЃС‚РІРµРЅРЅС‹Рј).
    String genericArgCpp(const String& g, struct NodeFunctionDeclaration* fn, bool has_self = false) {
        for (size_t i = has_self ? 1 : 0; i < fn->params.size(); ++i) {
            Node* t = fn->params[i].type;
            while (t && t->type == NodeTypes::NodeScope)
                t = static_cast<struct NodeScope*>(t)->node;
            if (!t) continue;
            if (t->type == NodeTypes::NodeVariable) {
                if (static_cast<struct NodeVariable*>(t)->name == g)
                    return "rt::Box::typ(rt::tyname(" + fn->params[i].name + "))";
                continue;
            }
            if (t->type == NodeTypes::NodeArrayAccess) {
                auto* aa = static_cast<struct NodeArrayAccess*>(t);
                Node* base = aa->base;
                while (base && base->type == NodeTypes::NodeScope)
                    base = static_cast<struct NodeScope*>(base)->node;
                if (!base || base->type != NodeTypes::NodeVariable) continue;
                String root = static_cast<struct NodeVariable*>(base)->name;
                auto git = structGenerics.find(root);
                if (git == structGenerics.end()) continue;
                for (size_t j = 0; j < aa->indices.size() && j < git->second.size(); ++j) {
                    Node* gx = aa->indices[j];
                    while (gx && gx->type == NodeTypes::NodeScope)
                        gx = static_cast<struct NodeScope*>(gx)->node;
                    if (!gx || gx->type != NodeTypes::NodeVariable) continue;
                    if (static_cast<struct NodeVariable*>(gx)->name != g) continue;
                    String sg = git->second[j];
                    auto fit = structGenericField.find(root);
                    if (fit == structGenericField.end()) continue;
                    auto gf = fit->second.find(sg);
                    if (gf == fit->second.end()) continue;
                    return "rt::Box::typ(rt::tyname(rt::field(" + fn->params[i].name
                         + ", " + quote(gf->second) + ")))";
                }
            }
        }
        return String();
    }
    bool isRefVar(const String& n) const {
        for (const String& r : refVars) if (r == n) return true;
        return false;
    }

    // Bare `T` and `T: Type` are type params; `N: i64` is a value param.
    static bool genericParamIsTypeNode(const GenericParam& gp) {
        if (!gp.type) return true;
        if (gp.type->type != NodeTypes::NodeVariable) return false;
        return static_cast<struct NodeVariable*>(gp.type)->name == String("Type");
    }

    // Текст generic-аргумента для имени реифицированного типа.
    // Числа (включая `-1`) печатаются как целые, типы — через declaredTypeName.
    static String genericArgText(Node* g, bool is_type) {
        while (g && g->type == NodeTypes::NodeModifier)
            g = static_cast<struct NodeModifier*>(g)->node;
        while (g && g->type == NodeTypes::NodeScope)
            g = static_cast<struct NodeScope*>(g)->node;
        if (is_type) return declaredTypeName(g);
        if (!g) return String();
        if (g->type == NodeTypes::NodeNumber) {
            auto* num = static_cast<struct NodeNumber*>(g);
            if (num->is_integer) return std::to_string(num->int_value);
        }
        if (g->type == NodeTypes::NodeUnaryMinus) {
            auto* u = static_cast<struct NodeUnaryMinus*>(g);
            Node* inner = u->node;
            while (inner && inner->type == NodeTypes::NodeScope)
                inner = static_cast<struct NodeScope*>(inner)->node;
            if (inner && inner->type == NodeTypes::NodeNumber) {
                auto* num = static_cast<struct NodeNumber*>(inner);
                if (num->is_integer) return std::to_string(-num->int_value);
            }
        }
        return declaredTypeName(g);
    }

    // `S:[T, N]` — имя реифицированного типа, когда 'S' — generic-структура.
    String genericStructTypeName(struct NodeGenericFnValue* gv, const String& name) {
        auto git = structGenerics.find(name);
        if (git == structGenerics.end() || git->second.empty()) return String();
        const auto& params = git->second;
        if (gv->generics.size() > params.size()) return String();
        auto dit = structGenericDefaults.find(name);
        auto tit = structGenericIsType.find(name);
        String s = name + String("[");
        for (size_t i = 0; i < params.size(); ++i) {
            if (i) s += ", ";
            Node* arg = i < gv->generics.size() ? gv->generics[i] : nullptr;
            if (!arg && dit != structGenericDefaults.end() && i < dit->second.size())
                arg = dit->second[i];
            bool is_type = tit == structGenericIsType.end() || i >= tit->second.size()
                           || tit->second[i];
            s += genericArgText(arg, is_type);
        }
        return s + "]";
    }

    String emitGenericStructType(struct NodeGenericFnValue* gv, const String& name) {
        String s = genericStructTypeName(gv, name);
        if (s.empty()) return String();
        return "rt::Box::struct_type(" + quote(s) + ")";
    }

    // `let V = S:[T, N]` запоминает каноническое имя реифицированного типа,
    // чтобы `V{...}` в -build не превращался в структуру с именем `V`.
    void rememberTypeAlias(const String& var, Node* value) {
        if (!value || value->type != NodeTypes::NodeGenericFnValue) return;
        auto* gv = static_cast<struct NodeGenericFnValue*>(value);
        Node* base = gv->callee;
        while (base && base->type == NodeTypes::NodeScope)
            base = static_cast<struct NodeScope*>(base)->node;
        while (base && base->type == NodeTypes::NodeModifier)
            base = static_cast<struct NodeModifier*>(base)->node;
        if (!base || base->type != NodeTypes::NodeVariable) return;
        String canonical = genericStructTypeName(
            gv, static_cast<struct NodeVariable*>(base)->name);
        if (!canonical.empty()) typeAliasStructNames[var] = canonical;
    }

    String resolveStructTypeAlias(const String& name) const {
        auto it = typeAliasStructNames.find(name);
        return it == typeAliasStructNames.end() ? name : it->second;
    }

    // Полное имя `A::B` из левой части scope resolution (для статик-полей).
    String scopePathName(Node* n) const {
        while (n && n->type == NodeTypes::NodeScope)
            n = static_cast<struct NodeScope*>(n)->node;
        if (!n) return String();
        if (n->type == NodeTypes::NodeVariable)
            return static_cast<struct NodeVariable*>(n)->name;
        if (n->type == NodeTypes::NodeBinaryScopeResolution) {
            auto* sr = static_cast<struct NodeBinaryScopeResolution*>(n);
            String l = scopePathName(sr->l_node);
            Node* r = sr->r_node;
            while (r && r->type == NodeTypes::NodeScope)
                r = static_cast<struct NodeScope*>(r)->node;
            if (!r || r->type != NodeTypes::NodeVariable) return String();
            String rn = static_cast<struct NodeVariable*>(r)->name;
            return l.empty() ? rn : l + String("::") + rn;
        }
        return String();
    }

    // "Struct::field" для `S::x` / `Ns::S::x`; "" для прочих узлов.
    String scopeStaticKey(Node* a) const {
        while (a && a->type == NodeTypes::NodeScope)
            a = static_cast<struct NodeScope*>(a)->node;
        if (!a || a->type != NodeTypes::NodeBinaryScopeResolution) return String();
        auto* sr = static_cast<struct NodeBinaryScopeResolution*>(a);
        String prefix = scopePathName(sr->l_node);
        Node* r = sr->r_node;
        while (r && r->type == NodeTypes::NodeScope)
            r = static_cast<struct NodeScope*>(r)->node;
        if (prefix.empty() || !r || r->type != NodeTypes::NodeVariable) return String();
        return prefix + String("::") + static_cast<struct NodeVariable*>(r)->name;
    }

    // Биты модификаторов поля для ref-аргумента вида `obj.field` / `self.field`
    // / `Struct::static`.
    long long memberArgModBits(Node* a) const {
        while (a && a->type == NodeTypes::NodeScope)
            a = static_cast<struct NodeScope*>(a)->node;
        if (!a) return 0;
        if (a->type == NodeTypes::NodeBinaryScopeResolution) {
            String key = scopeStaticKey(a);
            if (key.empty()) return 0;
            size_t p = key.rfind(String(U"::"));
            if (p == std::u32string::npos) return 0;
            auto fit = fieldModBits.find(key.substr(0, p));
            if (fit == fieldModBits.end()) return 0;
            auto mit = fit->second.find(key.substr(p + 2));
            return mit == fit->second.end() ? 0 : mit->second;
        }
        if (a->type != NodeTypes::NodeMemberAccess) return 0;
        auto* ma = static_cast<struct NodeMemberAccess*>(a);
        Node* rf = ma->r_node;
        while (rf && rf->type == NodeTypes::NodeScope)
            rf = static_cast<struct NodeScope*>(rf)->node;
        if (!rf || rf->type != NodeTypes::NodeVariable) return 0;
        String field = static_cast<struct NodeVariable*>(rf)->name;
        Node* lb = ma->l_node;
        while (lb && lb->type == NodeTypes::NodeScope)
            lb = static_cast<struct NodeScope*>(lb)->node;
        String st;
        if (lb && lb->type == NodeTypes::NodeVariable) {
            String root = static_cast<struct NodeVariable*>(lb)->name;
            if (root == String(U"self") && !curStructOwner.empty()) st = curStructOwner;
            else {
                auto vit = varTypeNames.find(root);
                if (vit != varTypeNames.end()) st = vit->second;
            }
        }
        auto fit = fieldModBits.find(st);
        if (fit == fieldModBits.end()) return 0;
        auto mit = fit->second.find(field);
        return mit == fit->second.end() ? 0 : mit->second;
    }

    // скрытые generic-value аргументы вызова: дописываются ПОСЛЕ обычных параметров,
    // позиционно соответствуют fn->generics. Выводимые (неуказанные) генерики передаём
    // null-заглушкой — каллируемый выводит значение из параметров сам. Это позволяет
    // рантайму узнать значение генерика там, где вывод из параметров невозможен
    // (ноль-арг `CompileTime::from[VT]()`, генерик только в return-типе).
    String genericHiddenArgs(struct NodeFunctionDeclaration* fn, struct NodeFunctionCall* n) {
        if (fn->generics.empty()) return String();
        String s;
        for (size_t gi = 0; gi < fn->generics.size(); ++gi) {
            if (gi) s += ", ";
            if (gi < n->generics.size() && n->generics[gi])
                s += emitExpr(n->generics[gi]);
            else
                s += "rt::Box::null()";
        }
        return s;
    }
    // refSourceBase: РІС‹СЂР°Р¶РµРЅРёРµ Box& РґР»СЏ СЏС‡РµР№РєРё-РЅРѕСЃРёС‚РµР»СЏ РїРµСЂРµРјРµРЅРЅРѕР№ (С†РµР»СЊ СЃСѓС‰РµСЃС‚РІСѓСЋС‰РёС… ref).
    // "" РµСЃР»Рё СѓР·РµР» РЅРµ СЏРІР»СЏРµС‚СЃСЏ РїРµСЂРµРјРµРЅРЅРѕР№-РёСЃС‚РѕС‡РЅРёРєРѕРј.
    String refSourceBase(Node* base) {
        while (base && base->type == NodeTypes::NodeScope)
            base = static_cast<struct NodeScope*>(base)->node;
        if (!base || base->type != NodeTypes::NodeVariable) return String();
        auto* v = static_cast<struct NodeVariable*>(base);
        if (isCurRef(v->name) && isParam(v->name)) return "*rt::refaddr(" + v->name + ")";
        if (isRefVar(v->name)) return "*rt::refaddr(" + envVar() + ".get(" + quote(v->name) + "))";
        if (isParam(v->name)) return v->name;
        return envVar() + ".get(" + quote(v->name) + ")";
    }

    // Р–РёРІРѕР№ Р°Р»РёР°СЃ РґР»СЏ ref let x = <РёСЃС‚РѕС‡РЅРёРє>: РїСѓС‚СЊ obj.a.b, ref-of-ref, РїРµСЂРµРјРµРЅРЅР°СЏ/РїР°СЂР°РјРµС‚СЂ.
    // "" -> СЃРЅРёРјРѕРє Р·РЅР°С‡РµРЅРёРµРј (РґР»СЏ Р°РґСЂРµСЃР°С‚РѕРІ СЃ РЅРµСЃС‚Р°Р±РёР»СЊРЅРѕР№ СЏС‡РµР№РєРѕР№ РёР»Рё РІС‹Р·РѕРІРѕРІ).
    // refSourceCell: shared_ptr<Box> РЅР° СЏС‡РµР№РєСѓ-РЅРѕСЃРёС‚РµР»СЊ РєРѕРЅС‚РµР№РЅРµСЂР° (РґР»СЏ element-Р°Р»РёР°СЃРѕРІ a[i]).
    // Р Р°Р·СЂРµС€Р°РµС‚СЃСЏ РЅР° РєР°Р¶РґС‹Р№ РґРѕСЃС‚СѓРї: Р±РµР·РѕРїР°СЃРЅРѕ РїСЂРё РїРµСЂРµРЅР°Р·РЅР°С‡РµРЅРёРё РєРѕРЅС‚РµР№РЅРµСЂР°. "" РµСЃР»Рё РЅРµ РїРµСЂРµРјРµРЅРЅР°СЏ.
    String refSourceCell(Node* base) {
        while (base && base->type == NodeTypes::NodeScope)
            base = static_cast<struct NodeScope*>(base)->node;
        if (!base || base->type != NodeTypes::NodeVariable) return String();
        auto* v = static_cast<struct NodeVariable*>(base);
        if (isCurRef(v->name) && isParam(v->name)) return v->name + ".sp";
        if (isRefVar(v->name)) return "rt::refcell_ptr(*rt::refaddr(" + envVar() + ".get(" + quote(v->name) + ")))";
        if (isParam(v->name)) return "rt::refcell_ptr(" + v->name + ")";
        return "rt::refcell_ptr(" + envVar() + ".get(" + quote(v->name) + "))";
    }
    // Путь полей obj.a.b -> базовое выражение-ячейка + список имён. "" если не путь.
    String memberPathBase(Node* src, std::vector<String>& path) {
        while (src && src->type == NodeTypes::NodeMemberAccess) {
            auto* ma = static_cast<struct NodeMemberAccess*>(src);
            Node* rr = ma->r_node;
            while (rr && rr->type == NodeTypes::NodeScope)
                rr = static_cast<struct NodeScope*>(rr)->node;
            if (!rr || rr->type != NodeTypes::NodeVariable) return String();
            path.insert(path.begin(), static_cast<struct NodeVariable*>(rr)->name);
            src = ma->l_node;
        }
        return refSourceBase(src);
    }
    bool isAddressableRefSource(Node* src) {
        while (src && src->type == NodeTypes::NodeScope)
            src = static_cast<struct NodeScope*>(src)->node;
        if (!src) return false;
        switch (src->type) {
            case NodeTypes::NodeVariable: return true;
            case NodeTypes::NodeMemberAccess: {
                auto* ma = static_cast<struct NodeMemberAccess*>(src);
                return isAddressableRefSource(ma->l_node);
            }
            case NodeTypes::NodeArrayAccess: {
                auto* aa = static_cast<struct NodeArrayAccess*>(src);
                return isAddressableRefSource(aa->base);
            }
            case NodeTypes::NodeUnaryDereference: return true;
            case NodeTypes::NodeBinaryScopeResolution: return true;
            case NodeTypes::NodeFunctionCall: {
                Node* call = src;
                if (resolved_calls) {
                    auto rit = resolved_calls->find(call);
                    if (rit != resolved_calls->end() && rit->second
                            && rit->second->type == NodeTypes::NodeFunctionDeclaration)
                        return static_cast<struct NodeFunctionDeclaration*>(rit->second)->returns_ref;
                }
                return false;
            }
            default: return false;
        }
    }

    String refSourceAlias(Node* src) {
        while (src && src->type == NodeTypes::NodeScope)
            src = static_cast<struct NodeScope*>(src)->node;
        if (!src) return String();
        if (src->type == NodeTypes::NodeMemberAccess) {
            std::vector<String> path;
            String base = memberPathBase(src, path);
            if (base.empty() || path.empty()) return String();
            String list;
            for (auto& p : path) { if (!list.empty()) list += ", "; list += quote(p); }
            return "rt::refpath(" + base + ", {" + list + "})";
        }
        if (src->type == NodeTypes::NodeArrayAccess) {
            auto* aa = static_cast<struct NodeArrayAccess*>(src);
            Node* ab = aa->base;
            if (aa->indices.size() == 1) {
                String cell = refSourceCell(ab);
                if (!cell.empty())
                    return "rt::refindex_cell(" + cell + ", " + emitExpr(aa->indices[0]) + ")";
                // obj.a[i]: ячейка поля-контейнера + индекс (ref-возврат элемента)
                std::vector<String> path;
                String base = memberPathBase(ab, path);
                if (!base.empty() && !path.empty()) {
                    String list;
                    for (auto& p : path) { if (!list.empty()) list += ", "; list += quote(p); }
                    return "rt::refindex_path(" + base + ", {" + list + "}, " + emitExpr(aa->indices[0]) + ")";
                }
            }
            return String();
        }
        if (src->type == NodeTypes::NodeBinaryScopeResolution) {
            // `Struct::static` — живой алиас на ячейку в g_ctx/ctx.
            String key = scopeStaticKey(src);
            if (!key.empty() && isStructStatic(key))
                return "rt::env_ref(" + envVar() + ", " + quote(key) + ")";
            return String();
        }
        if (src->type == NodeTypes::NodeVariable) {
            auto* v = static_cast<struct NodeVariable*>(src);
            if (isCurRef(v->name) && isParam(v->name)) return "rt::refalias(" + v->name + ")";
            if (isRefVar(v->name)) return "rt::refalias(" + envVar() + ".get(" + quote(v->name) + "))";
            if (isParam(v->name)) return "rt::Box::refcell(" + v->name + ")";
            return "rt::env_ref(" + envVar() + ", " + quote(v->name) + ")";
        }
        return String();
    }
    static bool argIsRef(const FuncArg& a) {
        for (const String& m : a.modifiers) if (m == String(U"ref")) return true;
        return false;
    }

    // бит модификатора для рантайм-проверки `mod(refParam, m)` (совпадает с lumen_rt.h)
    static long long modBit(const String& name) {
        if (name == String(U"ref"))     return 1LL << 0;
        if (name == String(U"static"))  return 1LL << 1;
        if (name == String(U"const"))   return 1LL << 2;
        if (name == String(U"final"))   return 1LL << 3;
        if (name == String(U"strict"))  return 1LL << 4;
        if (name == String(U"private")) return 1LL << 5;
        if (name == String(U"public"))  return 1LL << 6;
        return 0;
    }

    // "private,static,ref" -> биты rt::MOD_*; `public` — отсутствие private.
    static long long modListBits(const String& mods) {
        long long bits = 0;
        size_t pos = 0;
        while (pos <= mods.size()) {
            size_t sep = mods.find(String(U","), pos);
            String one = mods.substr(pos, sep == std::u32string::npos ? sep : sep - pos);
            if (!one.empty()) bits |= modBit(one);
            if (sep == std::u32string::npos) break;
            pos = sep + 1;
        }
        if (!(bits & modBit(String(U"private")))) bits |= modBit(String(U"public"));
        return bits;
    }

    // Box&-ссылка на ячейку-носитель append-цели (зеркало writePathValue-путей):
    // переменная, параметр, путь полей, Ns::member, *p, a[i]... и их комбинации.
    String appendLvalueRef(Node* n) {
        while (n && n->type == NodeTypes::NodeScope)
            n = static_cast<struct NodeScope*>(n)->node;
        if (!n) return String();
        if (n->type == NodeTypes::NodeVariable) {
            String nm = static_cast<struct NodeVariable*>(n)->name;
            if (isParam(nm) || isCurRef(nm)) return nm;
            return envVar() + ".get(" + quote(nm) + ")";
        }
        if (n->type == NodeTypes::NodeUnaryDereference) {
            Node* p = static_cast<struct NodeUnaryDereference*>(n)->node;
            return "*rt::box_addr(" + emitExpr(p) + ")";
        }
        if (n->type == NodeTypes::NodeBinaryScopeResolution) {
            auto* sr = static_cast<struct NodeBinaryScopeResolution*>(n);
            Node* ll = sr->l_node;
            while (ll && ll->type == NodeTypes::NodeScope)
                ll = static_cast<struct NodeScope*>(ll)->node;
            Node* rr = sr->r_node;
            while (rr && rr->type == NodeTypes::NodeScope)
                rr = static_cast<struct NodeScope*>(rr)->node;
            if (ll && ll->type == NodeTypes::NodeVariable
                && rr && rr->type == NodeTypes::NodeVariable) {
                String key = static_cast<struct NodeVariable*>(ll)->name + "::"
                           + static_cast<struct NodeVariable*>(rr)->name;
                if (nsVars.find(key) != nsVars.end())
                    return envVar() + ".get(" + quote(key) + ")";
            }
            return String();
        }
        if (n->type == NodeTypes::NodeMemberAccess) {
            std::vector<String> names;
            Node* cur = n;
            while (cur && cur->type == NodeTypes::NodeMemberAccess) {
                auto* ma = static_cast<struct NodeMemberAccess*>(cur);
                Node* rr = ma->r_node;
                while (rr && rr->type == NodeTypes::NodeScope)
                    rr = static_cast<struct NodeScope*>(rr)->node;
                if (!rr || rr->type != NodeTypes::NodeVariable) return String();
                names.insert(names.begin(), static_cast<struct NodeVariable*>(rr)->name);
                cur = ma->l_node;
            }
            String base = appendLvalueRef(cur);
            if (base.empty()) return String();
            if (names.empty()) return base;
            String list;
            for (auto& p : names) { if (!list.empty()) list += ", "; list += quote(p); }
            return "*rt::fieldpath(" + base + ", {" + list + "})";
        }
        if (n->type == NodeTypes::NodeArrayAccess) {
            auto* aa = static_cast<struct NodeArrayAccess*>(n);
            String cell = appendLvalueRef(aa->base);
            if (cell.empty()) return String();
            for (auto* idx : aa->indices)
                cell = "*rt::arr_cell(" + cell + ", " + emitExpr(idx) + ")";
            return cell;
        }
        return String();
    }

    // &obj.a.b -> rt::fieldptr(base, {"a","b"}): указатель на ПУТЬ (владелец + имена
    // полей), а не на готовую ячейку std::map. Иначе переприсваивание владельца
    // (`s = p{...}`) оставляло бы указатель в отброшенной структуре: чтение давало
    // старое значение, а запись через него терялась. Интерпретатор резолвит путь
    // заново при каждом обращении - здесь тот же контракт.
    String appendFieldPtr(Node* n) {
        while (n && (n->type == NodeTypes::NodeScope
                  || n->type == NodeTypes::NodePostfixUnwrap))
            n = static_cast<struct NodeScope*>(n)->node;
        if (!n || n->type != NodeTypes::NodeMemberAccess) return String();
        std::vector<String> names;
        Node* cur = n;
        while (cur && cur->type == NodeTypes::NodeMemberAccess) {
            auto* ma = static_cast<struct NodeMemberAccess*>(cur);
            Node* rr = ma->r_node;
            while (rr && rr->type == NodeTypes::NodeScope)
                rr = static_cast<struct NodeScope*>(rr)->node;
            if (!rr || rr->type != NodeTypes::NodeVariable) return String();
            names.insert(names.begin(), static_cast<struct NodeVariable*>(rr)->name);
            cur = ma->l_node;
        }
        String base = appendLvalueRef(cur);
        if (base.empty() || names.empty()) return String();
        String list;
        for (auto& p : names) { if (!list.empty()) list += ", "; list += quote(p); }
        return "rt::fieldptr(" + base + ", {" + list + "})";
    }

    // Имя поля из правой части MemberAccess.
    String memberNameOf(Node* r) {
        while (r && r->type == NodeTypes::NodeScope)
            r = static_cast<struct NodeScope*>(r)->node;
        if (r && r->type == NodeTypes::NodeVariable)
            return static_cast<struct NodeVariable*>(r)->name;
        return String();
    }

    // Запись значения в не-переменную lvalue-цель ++/--. Повторяет пути
    // NodeBinaryAssignment: поле -> putf_dispatch (сквозь ref-поля и __assign__),
    // a[i] -> setindex_dispatch/setindex_chain (сквозь __set_index__ и ref-элементы),
    // *p -> setptr_dispatch, вызов -> setref_call (живая ссылка),
    // ns::x -> ячейка контекста / scope_put_or_set. Пусто — форма не поддержана.
    String emitIncDecStore(Node* op, const String& val) {
        if (!op) return String();
        if (op->type == NodeTypes::NodeMemberAccess) {
            auto* ma = static_cast<struct NodeMemberAccess*>(op);
            String member = memberNameOf(ma->r_node);
            if (member.empty()) return String();
            return "rt::putf_dispatch(" + envVar() + ", " + emitExpr(ma->l_node) + ", "
                 + quote(member) + ", " + val + ");";
        }
        if (op->type == NodeTypes::NodeUnaryDereference) {
            Node* p = static_cast<struct NodeUnaryDereference*>(op)->node;
            return "rt::setptr_dispatch(" + envVar() + ", " + emitExpr(p) + ", " + val + ");";
        }
        if (op->type == NodeTypes::NodeFunctionCall) {
            // ++/-- через вызов, возвращающий живую ссылку (`fn get() -> ref T`):
            // пишем в цель ссылки, как это делает `get() = v`.
            return "rt::setref_call("
                 + buildCall(static_cast<struct NodeFunctionCall*>(op)) + ", " + val + ");";
        }
        if (op->type == NodeTypes::NodeBinaryScopeResolution) {
            auto* sr = static_cast<struct NodeBinaryScopeResolution*>(op);
            Node* ll = sr->l_node;
            while (ll && ll->type == NodeTypes::NodeScope)
                ll = static_cast<struct NodeScope*>(ll)->node;
            Node* rr = sr->r_node;
            while (rr && rr->type == NodeTypes::NodeScope)
                rr = static_cast<struct NodeScope*>(rr)->node;
            if (ll && ll->type == NodeTypes::NodeVariable
                && rr && rr->type == NodeTypes::NodeVariable) {
                String key = static_cast<struct NodeVariable*>(ll)->name + "::"
                           + static_cast<struct NodeVariable*>(rr)->name;
                // Известный на этапе компиляции Ns::x / Struct::static — пишем в
                // ячейку контекста; динамический namespace-значение (`n::x`, где
                // n получен из функции) — в его собственную область.
                if (nsVars.find(key) != nsVars.end() || isStructStatic(key))
                    return "rt::setref_dispatch(" + envVar() + ", " + envVar() + ".get("
                         + quote(key) + "), " + val + ");";
                return "rt::scope_put_or_set(" + envVar() + ", " + emitExpr(ll) + ", "
                     + quote(static_cast<struct NodeVariable*>(rr)->name) + ", "
                     + quote(key) + ", " + val + ");";
            }
            return String();
        }
        if (op->type == NodeTypes::NodeArrayAccess) {
            std::vector<Node*> allIdx;
            Node* cur = op;
            while (cur && cur->type == NodeTypes::NodeArrayAccess) {
                auto* a2 = static_cast<struct NodeArrayAccess*>(cur);
                for (auto it = a2->indices.rbegin(); it != a2->indices.rend(); ++it)
                    allIdx.push_back(*it);
                cur = a2->base;
            }
            std::reverse(allIdx.begin(), allIdx.end());
            if (allIdx.empty()) return String();
            String baseRef = appendLvalueRef(cur);
            String base = baseRef.empty() ? emitExpr(cur) : baseRef;
            if (allIdx.size() == 1)
                return "rt::setindex_dispatch(" + envVar() + ", " + base + ", "
                     + emitExpr(allIdx[0]) + ", " + val + ");";
            String idxs = "std::vector<rt::Box>{";
            for (size_t i = 0; i < allIdx.size(); ++i) {
                if (i) idxs += ", ";
                idxs += emitExpr(allIdx[i]);
            }
            idxs += "}";
            return "rt::setindex_chain(" + envVar() + ", " + base + ", " + idxs + ", " + val + ");";
        }
        return String();
    }

    // Полный эмит ++/-- для не-переменной цели. want_value=false — statement.
    // Постфикс возвращает старое значение, префикс — перечитанное новое
    // (как интерпретатор: execute(operand) до записи / после).
    bool emitIncDecWriteback(Node* op, bool is_inc, bool is_prefix, bool want_value, String& out) {
        if (!op) return false;
        // Читаем значение цели: для живого алиаса (`-> ref`-вызов, ref-поле,
        // ref-элемент) derefval даёт значение ДО записи, иначе постфикс вернул бы
        // новое значение. Для обычных значений это no-op (копия самой ячейки).
        String read = "rt::derefval(" + emitExpr(op) + ")";
        String opChar = is_inc ? String("+") : String("-");
        auto delta = [&](const String& cur) {
            return String("rt::op_dispatch('") + opChar + "', " + envVar() + ", " + cur
                 + ", rt::Box::i64(1))";
        };
        if (!want_value) {
            String store = emitIncDecStore(op, delta(read));
            if (store.empty()) return false;
            out = store;
            return true;
        }
        if (is_prefix) {
            String store = emitIncDecStore(op, delta(read));
            if (store.empty()) return false;
            out = "([&]() -> rt::Box { " + store + " return " + read + "; }())";
            return true;
        }
        String store = emitIncDecStore(op, delta("__lo"));
        if (store.empty()) return false;
        out = "([&]() -> rt::Box { rt::Box __lo = " + read + "; " + store + " return __lo; }())";
        return true;
    }

CodeGenUnit(AbstractTreeT tree, bool dbg = false,
            const std::vector<String>& cpp_includes = std::vector<String>(),
            const std::map<Node*, Node*>* resolved_calls = nullptr,
            ErrorContainer* errors = nullptr) noexcept
        : tree(tree), dbg(dbg), cpp_includes(cpp_includes),
          resolved_calls(resolved_calls), error_container(errors) {}

    // Абсолютные пути C++-файлов из #cppinclude (эмитятся #include-директивами)
    std::vector<String> cpp_includes;

    // Решения резолва перегрузок от deep-анализатора: узел вызова -> узел
    // объявления выбранной функции. null, если deep-проход не запускался (-noanalize).
    // Приоритетный источник для resolveForCall/resolveForMethod: он вычислен на
    // настоящих Type, поэтому union-параметры (Numeric и любые объявленные синонимы)
    // резолвятся так же, как в интерпретаторе.
    const std::map<Node*, Node*>* resolved_calls = nullptr;
    ErrorContainer* error_container = nullptr;

    bool dbg = false;                 // -d: РїРµС‡Р°С‚Р°С‚СЊ СЃРІРѕРґРєСѓ РєРѕРґРѕРіРµРЅРµСЂР°С†РёРё
    int tbdCount = 0;                 // С‡РёСЃР»Рѕ РЅРµРѕР±СЂР°Р±РѕС‚Р°РЅРЅС‹С… СѓР·Р»РѕРІ (TBD-Р·Р°РіР»СѓС€РµРє)
    int envDefineCount = 0;           // С‡РёСЃР»Рѕ РѕРїСЂРµРґРµР»РµРЅРёР№ РїРµСЂРµРјРµРЅРЅС‹С… РІ env
    long long codeBytes = 0;          // СЂР°Р·РјРµСЂ СЃРіРµРЅРµСЂРёСЂРѕРІР°РЅРЅРѕРіРѕ C++

    // РіРґРµ Р¶РёРІСѓС‚ РїРµСЂРµРјРµРЅРЅС‹Рµ: РІ С‚РµР»Рµ С„СѓРЅРєС†РёРё вЂ” СЃРІРѕР№ Ctx (РєР°Р¶РґС‹Р№ РІС‹Р·РѕРІ СЃРѕР·РґР°С‘С‚ РЅРѕРІС‹Р№),
    // РІ main вЂ” РіР»РѕР±Р°Р»СЊРЅС‹Р№ rt::g_ctx
    String envVar() const { return inFn ? String("ctx") : String("rt::g_ctx"); }

    // Есть ли у структуры с именем sn статическое поле fn? staticFields индексирован
    // по имени структуры, а резолвится полный ключ "Struct::field".
    bool isStructStatic(const String& key) const {
        size_t p = key.rfind(String(U"::"));
        if (p == std::u32string::npos) return false;
        String sn = key.substr(0, p);
        String fn = key.substr(p + 2);
        auto it = staticFields.find(sn);
        if (it == staticFields.end()) return false;
        for (size_t i = 0; i < it->second.size(); ++i)
            if (it->second[i].first == fn) return true;
        return false;
    }

    // Статические поля структуры (`static let x = ...` в теле `struct`) — это
    // значения уровня типа, а НЕ поля экземпляра: экземпляр структуры не
    // существует, а имя структуры в рантайме указывает на Type-объект, поэтому
    // `rt::field(g_ctx.get("Test"), "a")` всегда даёт null. Храним их в том же
    // контексте под ключом "Struct::field", что и переменные namespace'а
    // ("Ns::var"), — тогда `Test::a` резолвится обычным ctx.get().
    String emitStructStatics(Node* n, const String& nsPrefix) {
        Node* u = unwrapMod(n);
        if (!u) return String();
        if (u->type == NodeTypes::NodeStructDeclaration) {
            auto* st = static_cast<struct NodeStructDeclaration*>(u);
            String full = nsPrefix.empty() ? st->name : nsPrefix + String("::") + st->name;
            // Метаданные типа для локальных структур: объявленные типы полей,
            // дефолты и strict-биты. Конкретная специализация может зависеть от
            // type-параметров объемлющей функции (`fn f(T)` + `struct S { let x: T; }`),
            // поэтому выражения вычисляются в рантайме в текущем кадре.
            String meta;
            if (inFn) {
                String decls, defs, stricts;
                auto ftit = structFieldTypes.find(full);
                if (ftit != structFieldTypes.end()) {
                    for (auto& fp : ftit->second) {
                        if (!fp.second || !typeExprResolvable(fp.second, full)) continue;
                        String v = emitExpr(fp.second);
                        if (v.find(String(U"/* TBD")) != std::u32string::npos) continue;
                        if (!decls.empty()) decls += ", ";
                        decls += "{ " + quote(fp.first) + ", rt::typename_of(" + v + ") }";
                    }
                }
                auto fit = structFields.find(full);
                if (fit != structFields.end()) {
                    for (auto& fp : fit->second) {
                        if (!fp.second) continue;
                        String v = emitExpr(fp.second);
                        if (v.find(String(U"/* TBD")) != std::u32string::npos) continue;
                        if (!defs.empty()) defs += ", ";
                        defs += "{ " + quote(fp.first) + ", " + v + " }";
                    }
                }
                auto mit = fieldModBits.find(full);
                if (mit != fieldModBits.end()) {
                    for (auto& km : mit->second) {
                        if (!(km.second & modBit(String(U"strict")))) continue;
                        if (!stricts.empty()) stricts += ", ";
                        stricts += quote(km.first);
                    }
                }
                if (!decls.empty())
                    meta += ", std::map<std::string, std::string>{" + decls + "}";
                if (!defs.empty() || !stricts.empty()) {
                    if (defs.empty())
                        meta += ", std::map<std::string, rt::Box>{}";
                    else
                        meta += ", std::map<std::string, rt::Box>{" + defs + "}";
                    if (stricts.empty())
                        meta += ", std::set<std::string>{}";
                    else
                        meta += ", std::set<std::string>{" + stricts + "}";
                }
            }
            String s = envVar() + ".define(" + quote(full) + ", rt::Box::struct_type("
                     + quote(full) + meta + "));\n";
            auto it = staticFields.find(full);
            if (it != staticFields.end()) {
                for (size_t i = 0; i < it->second.size(); ++i) {
                    String key = full + String("::") + it->second[i].first;
                    s += envVar() + ".define(" + quote(key) + ", "
                       + (it->second[i].second ? emitExpr(it->second[i].second)
                                               : String("rt::Box::null()"))
                       + ");\n";
                }
            }
            return s;
        }
        if (u->type == NodeTypes::NodeStatementsScope) {
            String s;
            auto* scope = static_cast<struct NodeStatementsScope*>(u);
            for (size_t i = 0; i < scope->nodes.size(); ++i)
                s += emitStructStatics(scope->nodes[i], nsPrefix);
            return s;
        }
        return String();
    }

    // cpp-РёРјСЏ РёР· scope: "::" -> "_" (Point::origin -> Point_origin)
    static String cppName(const String& scope) {
        String s;
        for (auto c : scope) s += (c == U':') ? U'_' : c;
        return s;
    }

    // Полное имя левой части `::`: для вложенного scope-resolution собирает
    // "A::B::C". Пустая строка — если слева не имя/цепочка имён (напр. вызов),
    // тогда вызывающий уходит в ветку rt::field(...).
    String scopeLeftName(Node* n) {
        while (n && n->type == NodeTypes::NodeScope)
            n = static_cast<struct NodeScope*>(n)->node;
        if (!n) return String();
        if (n->type == NodeTypes::NodeVariable)
            return static_cast<struct NodeVariable*>(n)->name;
        if (n->type == NodeTypes::NodeBinaryScopeResolution) {
            auto* sr = static_cast<struct NodeBinaryScopeResolution*>(n);
            String l = scopeLeftName(sr->l_node);
            String r = scopeLeftName(sr->r_node);
            if (l.empty()) return r;
            if (r.empty()) return l;
            return l + String("::") + r;
        }
        return String();
    }

    static String escapeString(const String& s) {
        String out;
        for (size_t i = 0; i < s.size(); ++i) {
            char32_t ch = s[i];
            if (ch == U'\\') out += "\\\\";
            else if (ch == U'"') out += "\\\"";
            else if (ch == U'\n') out += "\\n";
            else if (ch == U'\r') out += "\\r";
            else if (ch == U'\t') out += "\\t";
            else out += ch;
        }
        return out;
    }

    static String nodeName(Node* node) {
        if (!node) return "null";
        return String(/* РЅР°Р·РІР°РЅРёРµ РЅРѕРґС‹ РїРѕ enum */);
    }

    static String floatLiteral(long double value) {
        char buf[64];
        std::snprintf(buf, sizeof(buf), "%.17g", static_cast<double>(value));
        return String(buf);
    }

    // ------------------- РІС‹СЂР°Р¶РµРЅРёСЏ -------------------

    String emitArrayElement(Node* el) {
        while (el && el->type == NodeTypes::NodeScope)
            el = static_cast<struct NodeScope*>(el)->node;
        if (el && el->type == NodeTypes::NodeVariable) {
            auto* v = static_cast<struct NodeVariable*>(el);
            if (isCurRef(v->name) && isParam(v->name))
                return "rt::refalias(" + v->name + ")";
            if (isRefVar(v->name))
                return "rt::refalias(" + envVar() + ".get(" + quote(v->name) + "))";
        }
        return emitExpr(el);
    }

    // Числовой литерал (`NodeNumber`) — возможно, под оболочкой скопа.
    static bool isNumericLiteralNode(Node* n) {
        while (n && n->type == NodeTypes::NodeScope)
            n = static_cast<struct NodeScope*>(n)->node;
        return n && n->type == NodeTypes::NodeNumber;
    }

    static bool isFloatLiteral(Node* n) {
        while (n && n->type == NodeTypes::NodeScope)
            n = static_cast<struct NodeScope*>(n)->node;
        return n && n->type == NodeTypes::NodeNumber
            && !static_cast<struct NodeNumber*>(n)->is_integer;
    }

    // Тег rt::Box для числового имени типа (`i32` -> "T_i32"); "" если не число.
    static String numericTagOf(Node* t) {
        while (t && t->type == NodeTypes::NodeScope)
            t = static_cast<struct NodeScope*>(t)->node;
        if (!t || t->type != NodeTypes::NodeVariable) return "";
        const String& nm = static_cast<struct NodeVariable*>(t)->name;
        if (nm == "i8")  return "Box::T_i8";
        if (nm == "i16") return "Box::T_i16";
        if (nm == "i32") return "Box::T_i32";
        if (nm == "i64") return "Box::T_i64";
        if (nm == "f16") return "Box::T_f16";
        if (nm == "f32") return "Box::T_f32";
        if (nm == "f64") return "Box::T_f64";
        return "";
    }

    String emitExpr(Node* node) {
        if (!node) return "rt::Box::null()";
        if (dbg) std::cout << "         " << Style("+ ", TerminalStyle::BRIGHT_GREEN) << "[cg::expr] " << nodeName(node->type) << std::endl;
        switch (node->type) {
            case NodeTypes::NodeNumber: {
                auto* n = static_cast<struct NodeNumber*>(node);
                if (n->is_integer) return "rt::Box::i64(" + String(std::to_string(n->int_value)) + ")";
                return "rt::Box::f64(" + floatLiteral(n->float_value) + ")";
            }
            case NodeTypes::NodeBool: {
                auto* n = static_cast<struct NodeBool*>(node);
                return n->value ? "rt::Box::boo(true)" : "rt::Box::boo(false)";
            }
            case NodeTypes::NodeNull:
                return "rt::Box::null()";
            case NodeTypes::NodeString: {
                auto* n = static_cast<struct NodeString*>(node);
                if (n->is_char && n->value.size() == 1) {
                    // char хранит полную кодовую точку Unicode — эмитим число,
                    // чтобы не зависеть от кодировки исходника (например 'я').
                    char32_t ch = n->value[0];
                    return "rt::Box::chr(" + String(std::to_string(static_cast<unsigned long long>(ch))) + ")";
                }
                return "rt::Box::str(\"" + escapeString(n->value) + "\")";
            }
            case NodeTypes::NodeVariable: {
                auto* v = static_cast<struct NodeVariable*>(node);
                auto git = curGenericVars.find(v->name);
                if (git != curGenericVars.end()) return git->second;
                if (isCurRef(v->name)) return "rt::derefval(" + v->name + ")";  // ref-РїР°СЂР°РјРµС‚СЂ (C++-Р»РѕРєР°Р»СЊ)
                for (const String& p : curParms)
                    if (p == v->name) return v->name;      // C++-Р»РѕРєР°Р»СЊ (РїР°СЂР°РјРµС‚СЂ С„СѓРЅРєС†РёРё)
                if (isRefVar(v->name))
                    return "rt::derefval(" + envVar() + ".get(" + quote(v->name) + "))";
                // Неквалифицированная ссылка на статическое поле внутри метода
                // (`Integer` вместо `Number::Integer`): поле лежит в контексте
                // под полным ключом "Struct::field".
                if (!curStructOwner.empty()) {
                    String full = curStructOwner + String(U"::") + v->name;
                    if (isStructStatic(full))
                        return envVar() + ".get(" + quote(full) + ")";
                }
                if (!curNs.empty()) {
                    String full = curNs + "::" + v->name;
                    if (nsVars.find(full) != nsVars.end())
                        return envVar() + ".get(" + quote(full) + ")";
                }
                auto it = fnRegistry.find(v->name);
                if (it != fnRegistry.end() && !it->second.empty()) {
                    if (it->second.size() == 1)
                        return "rt::Box::fn(&" + it->second[0].cpp + ", "
                             + quote(functionSignature(it->second[0].node)) + ")";
                    String ov = "rt::Box::fn_ovbox(std::vector<std::pair<std::vector<std::string>, rt::FnPtr>>{";
                    for (size_t i2 = 0; i2 < it->second.size(); ++i2) {
                        if (i2) ov += ", ";
                        ov += "{std::vector<std::string>{";
                        struct NodeFunctionDeclaration* f2 = it->second[i2].node;
                        for (size_t pi = 0; pi < f2->params.size(); ++pi) {
                            if (pi) ov += ", ";
                            ov += quote(mangledDunderTag(f2->params[pi], f2, nullptr));
                        }
                        ov += "}, &" + it->second[i2].cpp + "}";
                    }
                    ov += "}, " + quote(functionSignature(it->second[0].node)) + ")";
                    return ov;
                }
                // в транспилере эмитятся как тип-значения (Box::typ).
                static const char* builtinTypes[] = {
                    "i8","i16","i32","i64","f16","f32","f64","bool","char","str",
                    "Array","Tuple",
                    "any","auto","Type","TypeStruct","StructType","Null","Namespace","Func"
                };
                String uname = v->name;
                for (const char* bt : builtinTypes)
                    if (uname == String(bt)) return "rt::Box::typ(" + quote(v->name) + ")";
                return envVar() + ".get(" + quote(v->name) + ")";
            }
            case NodeTypes::NodeFunctionCall: {
                auto* n = static_cast<struct NodeFunctionCall*>(node);
                String r = buildCall(n);
                if (r.empty()) return "/* TBD call */ rt::Box::null()";
                return r;
            }
            case NodeTypes::NodeLambda: {
                auto it = lambdaMap.find(node);
                if (it == lambdaMap.end()) return "rt::Box::null()";
                return "rt::Box::fn(&" + it->second.cpp + ", "
                     + quote(functionSignature(it->second.node)) + ")";
            }
            case NodeTypes::NodeGenericFnValue: {
                auto* gv = static_cast<struct NodeGenericFnValue*>(node);
                Node* base = gv->callee;
                while (base && base->type == NodeTypes::NodeScope)
                    base = static_cast<struct NodeScope*>(base)->node;
                while (base && base->type == NodeTypes::NodeModifier)
                    base = static_cast<struct NodeModifier*>(base)->node;
                if (base && base->type == NodeTypes::NodeVariable) {
                    String structType = emitGenericStructType(
                        gv, static_cast<struct NodeVariable*>(base)->name);
                    if (!structType.empty()) return structType;
                }
                auto it = lambdaMap.find(node);
                if (it == lambdaMap.end()) return "rt::Box::null()";
                return "rt::Box::fn(&" + it->second.cpp + ", "
                     + quote(functionSignature(it->second.node)) + ")";
            }
            case NodeTypes::NodeScope:
                return emitExpr(static_cast<struct NodeScope*>(node)->node);
            case NodeTypes::NodeUnaryMinus:
                return "rt::unary_dispatch('-', " + envVar() + ", "
                     + emitExpr(static_cast<struct NodeUnaryMinus*>(node)->node) + ")";
            case NodeTypes::NodeUnaryPlus:
                return "rt::unary_dispatch('+', " + envVar() + ", "
                     + emitExpr(static_cast<struct NodeUnaryPlus*>(node)->node) + ")";
            case NodeTypes::NodeBinaryAdditive:
                return binOf('+', static_cast<struct NodeBinaryAdditive*>(node)->l_node,
                                   static_cast<struct NodeBinaryAdditive*>(node)->r_node);
            case NodeTypes::NodeBinarySubtraction:
                return binOf('-', static_cast<struct NodeBinarySubtraction*>(node)->l_node,
                                   static_cast<struct NodeBinarySubtraction*>(node)->r_node);
            case NodeTypes::NodeBinaryMultiplicative:
                return binOf('*', static_cast<struct NodeBinaryMultiplicative*>(node)->l_node,
                                   static_cast<struct NodeBinaryMultiplicative*>(node)->r_node);
            case NodeTypes::NodeBinaryDivision:
                return binOf('/', static_cast<struct NodeBinaryDivision*>(node)->l_node,
                                   static_cast<struct NodeBinaryDivision*>(node)->r_node);
            case NodeTypes::NodeBinaryRemainder:
                return binOf('%', static_cast<struct NodeBinaryRemainder*>(node)->l_node,
                                   static_cast<struct NodeBinaryRemainder*>(node)->r_node);
            case NodeTypes::NodeBinaryEqual:
                return cmpOf('e', static_cast<struct NodeBinaryEqual*>(node)->l_node,
                                    static_cast<struct NodeBinaryEqual*>(node)->r_node);
            case NodeTypes::NodeBinaryNotEqual:
                return cmpOf('n', static_cast<struct NodeBinaryNotEqual*>(node)->l_node,
                                    static_cast<struct NodeBinaryNotEqual*>(node)->r_node);
            case NodeTypes::NodeBinaryLess:
                return cmpOf('<', static_cast<struct NodeBinaryLess*>(node)->l_node,
                                    static_cast<struct NodeBinaryLess*>(node)->r_node);
            case NodeTypes::NodeBinaryGreater:
                return cmpOf('>', static_cast<struct NodeBinaryGreater*>(node)->l_node,
                                    static_cast<struct NodeBinaryGreater*>(node)->r_node);
            case NodeTypes::NodeBinaryLessEqual:
                return cmpOf('L', static_cast<struct NodeBinaryLessEqual*>(node)->l_node,
                                    static_cast<struct NodeBinaryLessEqual*>(node)->r_node);
            case NodeTypes::NodeBinaryGreaterEqual:
                return cmpOf('G', static_cast<struct NodeBinaryGreaterEqual*>(node)->l_node,
                                    static_cast<struct NodeBinaryGreaterEqual*>(node)->r_node);
            case NodeTypes::NodeBinaryLogicalAnd:
                return "rt::land(" + envVar() + ", " + emitExpr(static_cast<struct NodeBinaryLogicalAnd*>(node)->l_node)
                     + ", [&]() -> rt::Box { return "
                     + emitExpr(static_cast<struct NodeBinaryLogicalAnd*>(node)->r_node) + "; })";
            case NodeTypes::NodeBinaryLogicalOr:
                return "rt::lor(" + envVar() + ", " + emitExpr(static_cast<struct NodeBinaryLogicalOr*>(node)->l_node)
                     + ", [&]() -> rt::Box { return "
                     + emitExpr(static_cast<struct NodeBinaryLogicalOr*>(node)->r_node) + "; })";
            case NodeTypes::NodeBinaryNullCoalesce:
                return "rt::coalesce(" + emitExpr(static_cast<struct NodeBinaryNullCoalesce*>(node)->l_node)
                     + ", [&]() -> rt::Box { return "
                     + emitExpr(static_cast<struct NodeBinaryNullCoalesce*>(node)->r_node) + "; })";
            case NodeTypes::NodeUnaryNegation: {
                auto* un = static_cast<struct NodeUnaryNegation*>(node);
                if (un->token.value == "?") {
                    return "rt::typnullable(" + emitExpr(un->node) + ")";
                }
                return "rt::unary_dispatch('!', " + envVar() + ", " + emitExpr(un->node) + ")";
            }
            case NodeTypes::NodeUnaryDereference:
                return "rt::deref_checked(" + emitExpr(static_cast<struct NodeUnaryDereference*>(node)->node) + ")";
            case NodeTypes::NodeUnaryAddressOf: {
                // &var → указатель на живой ячейку. Для ref-параметра (C++-локальная
                // T_REF Box) и ref-переменной (`ref let x = t;`) целевой является *sp той
                // же ячейки, иначе refptr(derefval(x)) — вырожденная копия (нельзя связать).
                // Для &obj.field путь полей — уже lvalue (*rt::fieldpath(...)), поэтому
                // refptr() получает настоящий слот, а не временную копию.
                Node* ao = static_cast<struct NodeUnaryAddressOf*>(node)->node;
                while (ao && (ao->type == NodeTypes::NodeScope
                           || ao->type == NodeTypes::NodePostfixUnwrap))
                    ao = static_cast<struct NodeScope*>(ao)->node;
                if (ao && ao->type == NodeTypes::NodeMemberAccess) {
                    String fp = appendFieldPtr(ao);
                    if (!fp.empty()) return fp;
                }
                if (ao && ao->type == NodeTypes::NodeVariable) {
                    String an = static_cast<struct NodeVariable*>(ao)->name;
                    if (isCurRef(an))
                        return "rt::refptr(*" + an + ".sp)";
                    if (isRefVar(an))
                        return "rt::refptr(*" + envVar() + ".get(" + quote(an) + ").sp)";
                }
                String slot = appendLvalueRef(ao);
                if (!slot.empty()) return "rt::refptr(" + slot + ")";
                return "rt::refptr(" + emitExpr(static_cast<struct NodeUnaryAddressOf*>(node)->node) + ")";
            }
            case NodeTypes::NodeUnaryPostfixIncrement:
            case NodeTypes::NodeUnaryPostfixDecrement:
            case NodeTypes::NodeUnaryPrefixIncrement:
            case NodeTypes::NodeUnaryPrefixDecrement: {
                auto* n = static_cast<struct NodeUnaryPostfixIncrement*>(node);
                bool is_inc = (node->type == NodeTypes::NodeUnaryPostfixIncrement
                            || node->type == NodeTypes::NodeUnaryPrefixIncrement);
                bool is_prefix = (node->type == NodeTypes::NodeUnaryPrefixIncrement
                              || node->type == NodeTypes::NodeUnaryPrefixDecrement);
                Node* operand = n->node;
                while (operand && operand->type == NodeTypes::NodeScope)
                    operand = static_cast<struct NodeScope*>(operand)->node;
                String delta = String("rt::op_dispatch('") + (is_inc ? "+" : "-")
                             + String("', ") + envVar() + ", "
                             + emitExpr(operand) + ", rt::Box::i64(1))";
                if (operand && operand->type == NodeTypes::NodeVariable) {
                    String nm = static_cast<struct NodeVariable*>(operand)->name;
                    String cell;
                    if (isCurRef(nm) || isParam(nm)) cell = nm;
                    else cell = envVar() + ".get(" + quote(nm) + ")";
                    bool is_ref = (isRefVar(nm) || isCurRef(nm));
                    String read = is_ref ? ("rt::derefval(" + cell + ")") : cell;
                    String op = is_inc ? String("+") : String("-");
                    String delta = "rt::op_dispatch('" + op + "', " + envVar()
                                 + ", " + read + ", rt::Box::i64(1))";
                    String write;
                    if (is_ref)
                        write = "rt::setref_dispatch(" + envVar() + ", " + cell + ", " + delta + ")";
                    else
                        write = "rt::assign_dispatch(" + envVar() + ", " + cell + ", " + delta + ")";
                    if (is_prefix)
                        // РїСЂРµС„РёРєСЃРЅС‹Р№: РїСЂРёСЃРІР°РёРІР°РЅРёРµ РєР°Рє РІС‹СЂР°Р¶РµРЅРёРµ РІРѕР·РІСЂР°С‰Р°РµС‚ РЅРѕРІРѕРµ Р·РЅР°С‡РµРЅРёРµ
                        return String("(") + write + ")";
                    // РїРѕСЃС‚С„РёРєСЃРЅС‹Р№: СЃРѕС…СЂР°РЅСЏРµРј СЃС‚Р°СЂРѕРµ Р”Рћ Р·Р°РїРёСЃРё
                    return String("([&]() -> rt::Box { ") + "rt::Box __lo = " + read + "; "
                         + write + "; return __lo; }())";
                }
                // РќР•-РїРµСЂРµРјРµРЅРЅР°СЏ (member-access Рё РїСЂ.): Р·РЅР°С‡РµРЅРёРµ-РґРѕРІРµСЃРѕРє РѕС‚Р±СЂР°СЃС‹РІР°РµРј
                // (СЃРµРјР°РЅС‚РёРєР° Р·РЅР°С‡РµРЅРёСЏ РїРѕСЃС‚С„РёРєСЃР° РґР»СЏ С‡Р»РµРЅРѕРІ РЅРµ РіР°СЂР°РЅС‚РёСЂСѓРµС‚СЃСЏ)
                // НЕ-переменная цель (поле, a[i], *p): emitExpr даёт значение-копию,
                // поэтому присваивание терялось. Пишем обратно путями присваивания.
                String wb;
                if (emitIncDecWriteback(operand, is_inc, is_prefix, true, wb))
                    return wb;
                String lval = emitExpr(n->node);
                return String("(") + lval + " = " + delta + ")";
            }
            // постфиксный ? : rt::auto_get вызывает __get__, если он есть, и
            // возвращает само значение без изменений, если метода нет.
            case NodeTypes::NodePostfixUnwrap: {
                auto* n = static_cast<struct NodePostfixUnwrap*>(node);
                return "rt::auto_get(" + envVar() + ", " + emitExpr(n->node) + ")";
            }
            case NodeTypes::NodePtr:
                return "rt::Box::ptr(" + emitExpr(static_cast<struct NodePtr*>(node)->addr) + ")";
            case NodeTypes::NodeArray: {
                auto* n = static_cast<struct NodeArray*>(node);
                String s = "rt::Box::arr(std::vector<rt::Box>{";
                for (size_t i = 0; i < n->elements.size(); ++i) {
                    if (i) s += ", ";
                    s += emitArrayElement(n->elements[i]);
                }
                s += "})";
                return s;
            }
            case NodeTypes::NodeArrayAccess: {
                auto* n = static_cast<struct NodeArrayAccess*>(node);
                String s = emitExpr(n->base);
                for (auto* idx : n->indices)
                    s = "rt::index_dispatch(" + envVar() + ", " + s + ", " + emitExpr(idx) + ")";
                return s;
            }
            case NodeTypes::NodeSizeOf: {
                auto* n = static_cast<struct NodeSizeOf*>(node);
                return "rt::szof_dispatch(" + envVar() + ", " + emitExpr(n->expr) + ")";
            }
            case NodeTypes::NodeInput: {
                auto* n = static_cast<struct NodeInput*>(node);
                if (n->prompt)
                    return "rt::input(" + emitExpr(n->prompt) + ")";
                return "rt::input(rt::Box::str(\"\"))";
            }
            case NodeTypes::NodeTypeOf: {
                auto* n = static_cast<struct NodeTypeOf*>(node);
                // typeis(refParam): объявленный тип принесён вызовом в rt::Box::dtype.
                if (n->is_static && n->dynamic) {
                    Node* e = n->expr;
                    while (e && e->type == NodeTypes::NodeScope)
                        e = static_cast<struct NodeScope*>(e)->node;
                    if (e && e->type == NodeTypes::NodeVariable) {
                        String vn = static_cast<struct NodeVariable*>(e)->name;
                        if (isCurRef(vn)) return "rt::decltype_of(" + vn + ")";
                    }
                }
                // P2-14: static_type == "Type" означает typeof(самого значения
                // типа) — интерпретатор возвращает хранимый тип (i64, Null, ...),
                // поэтому здесь нужен runtime-dispatch, а не константа "Type".
                if (n->has_static_type && !n->static_type_ambiguous
                        && n->static_type != "Type"
                        && !(n->is_static && n->static_type == "any"
                             && !n->declared_static_type)) {
                    // typeof/typeis оба дают type-значение (T_TYPE): так `typeof(x) == i64`
                    // сравнивается с типовым литералом (Box::typ), а не со строкой.
                    if (n->static_type == "StructType") {
                        // Struct type values have kind T_STRUCTTYPE; keep distinct
                        return "rt::Box::typ(\"StructType\")";
                    }
                    return "rt::Box::typ(" + quote(n->static_type) + ")";
                }
                // typeis поля на generic-структуре: узел неоднозначен (разные инстансы),
                // но объявленный тип сохранён на самом инстансе -> читаем его в рантайме.
                if (n->is_static) {
                    Node* e = n->expr;
                    while (e && e->type == NodeTypes::NodeScope)
                        e = static_cast<struct NodeScope*>(e)->node;
                    // typeis(Struct::Static): объявленный тип статического поля
                    // (например `Type`), а не рантайм-вид его значения.
                    if (e && e->type == NodeTypes::NodeBinaryScopeResolution) {
                        auto* sr = static_cast<struct NodeBinaryScopeResolution*>(e);
                        Node* r = sr->r_node;
                        while (r && r->type == NodeTypes::NodeScope)
                            r = static_cast<struct NodeScope*>(r)->node;
                        if (r && r->type == NodeTypes::NodeVariable) {
                            String key = scopeLeftName(sr->l_node);
                            String fnm = static_cast<struct NodeVariable*>(r)->name;
                            auto fit = staticFieldTypes.find(key);
                            if (fit != staticFieldTypes.end()) {
                                auto tit = fit->second.find(fnm);
                                if (tit != fit->second.end()) return emitExpr(tit->second);
                            }
                        }
                    }
                    if (e && e->type == NodeTypes::NodeMemberAccess) {
                        auto* ma = static_cast<struct NodeMemberAccess*>(e);
                        Node* r = ma->r_node;
                        while (r && r->type == NodeTypes::NodeScope)
                            r = static_cast<struct NodeScope*>(r)->node;
                        if (r && r->type == NodeTypes::NodeVariable)
                            return "rt::field_decltype(" + emitExpr(ma->l_node) + ", "
                                 + quote(static_cast<struct NodeVariable*>(r)->name) + ")";
                    }
                }
                return "rt::typeof_dispatch(" + envVar() + ", " + emitExpr(n->expr) + ")";
            }
            case NodeTypes::NodeMod: {
                auto* n = static_cast<struct NodeMod*>(node);
                // ref-параметр: модификаторы принадлежат аргументу и переносятся
                // значением (rt::Box::mods) из места вызова — читаем их в рантайме.
                if (n->dynamic) {
                    Node* e = n->expr;
                    while (e && e->type == NodeTypes::NodeScope)
                        e = static_cast<struct NodeScope*>(e)->node;
                    if (e && e->type == NodeTypes::NodeVariable) {
                        String vn = static_cast<struct NodeVariable*>(e)->name;
                        return "rt::Box::boo(rt::mod_has(" + vn + ", "
                             + String(std::to_string(modBit(n->modifier))) + "LL))";
                    }
                }
                // модификатор — свойство компиляционного времени; анализатор
                // сохранил результат в узле, здесь выдаём константу.
                return n->value ? "rt::Box::boo(true)" : "rt::Box::boo(false)";
            }
            case NodeTypes::NodeUnaryBitwiseNot:
                return "rt::unary_dispatch('~', " + envVar() + ", "
                     + emitExpr(static_cast<struct NodeUnaryBitwiseNot*>(node)->node) + ")";
            case NodeTypes::NodeCast: {
                auto* n = static_cast<struct NodeCast*>(node);
                Node* tgt = n->r_node;
                while (tgt && tgt->type == NodeTypes::NodeScope)
                    tgt = static_cast<struct NodeScope*>(tgt)->node;
                if (tgt && tgt->type == NodeTypes::NodeUnaryDereference) {
                    // `expr as *T`: парсер строит правую часть как NodeUnaryDereference.
                    // Интерпретатор (DeepAnalizer::evalTypeExpr) получает тип-указатель
                    // `*(T)`; эмиттер должен передать то же тип-значение, иначе
                    // cast_dispatch видит пустую цель и возвращает null (-r/-build расхождение).
                    String targetExpr = "rt::Box::typ(" + quote(declaredTypeName(tgt)) + ")";
                    return "rt::cast_dispatch(" + envVar() + ", " + emitExpr(n->l_node) + ", " + targetExpr + ")";
                }
                if (tgt && tgt->type == NodeTypes::NodeBinaryScopeResolution) {
                    // `x as Number::Integer`: цель — статическое поле-тип,
                    // хранящееся в контексте под ключом "Struct::field".
                    return "rt::cast_dispatch(" + envVar() + ", " + emitExpr(n->l_node)
                         + ", " + emitExpr(tgt) + ")";
                }
                if (tgt && tgt->type == NodeTypes::NodeVariable) {
                    String tn = static_cast<struct NodeVariable*>(tgt)->name;
                    // Р¦РµР»СЊ: 1) generic-РїСЂРёРІСЏР·РєР° С‚РµРєСѓС‰РµР№ С„СѓРЅРєС†РёРё/СЃС‚СЂСѓРєС‚СѓСЂС‹ (`as T`);
                    // 2) РїР°СЂР°РјРµС‚СЂ/РїРµСЂРµРјРµРЅРЅР°СЏ СЃРѕ Р·РЅР°С‡РµРЅРёРµРј Type (`type: Type`) вЂ” Р±РµСЂС‘Рј
                    // С‚РёРї РёР· СЂР°РЅС‚Р°Р№Рј-Р·РЅР°С‡РµРЅРёСЏ; 3) РёРЅР°С‡Рµ вЂ” СЃС‚Р°С‚РёС‡РµСЃРєРѕРµ РёРјСЏ С‚РёРїР°.
                    String targetExpr;
                    auto git = curGenericVars.find(tn);
                    if (git != curGenericVars.end())
                        targetExpr = git->second;
                    else if (isParam(tn))
                        targetExpr = tn;   // параметр — C++-локальная, несущая значение Type
                    else
                        targetExpr = String("rt::Box::typ(") + quote(tn) + ")";
                    return "rt::cast_dispatch(" + envVar() + ", " + emitExpr(n->l_node) + ", " + targetExpr + ")";
                }
                // Прочие выражения-типы (`N::Alias`, `typeof(x)`, вызов
                // generic-фабрики): цель вычисляется в рантайме как Type-значение.
                String targetExpr = emitExpr(tgt);
                if (!tgt || targetExpr.find(String(U"/* TBD")) == std::u32string::npos)
                    return "rt::cast_dispatch(" + envVar() + ", " + emitExpr(n->l_node)
                         + ", " + targetExpr + ")";
                return "/* TBD cast target */ rt::Box::null()";
            }
            case NodeTypes::NodeIf: {
                auto* n = static_cast<struct NodeIf*>(node);
                String tb = branchValue(n->then_body);
                String eb = branchValue(n->else_body);
                String s = "[&]() -> rt::Box {";
                s += "\n    if (rt::truthy(" + envVar() + ", " + emitExpr(n->condition) + ")) {";
                s += "\n        " + tb;
                s += "\n    } else {";
                s += "\n        " + eb;
                s += "\n    }";
                // Обе ветки уже возвращают значение — выход из лямбды после if недостижим.
                if (!endsWithReturn(tb) || !endsWithReturn(eb)) s += "\n    return rt::Box::null();";
                s += "\n}()";
                return s;
            }
            case NodeTypes::NodeBinaryBitwiseAnd:
                return binOf('&', static_cast<struct NodeBinaryBitwiseAnd*>(node)->l_node,
                                   static_cast<struct NodeBinaryBitwiseAnd*>(node)->r_node);
            case NodeTypes::NodeBinaryBitwiseXor:
                return binOf('^', static_cast<struct NodeBinaryBitwiseXor*>(node)->l_node,
                                   static_cast<struct NodeBinaryBitwiseXor*>(node)->r_node);
            case NodeTypes::NodeBinaryBitwiseOr:
                return binOf('|', static_cast<struct NodeBinaryBitwiseOr*>(node)->l_node,
                                   static_cast<struct NodeBinaryBitwiseOr*>(node)->r_node);
            case NodeTypes::NodeBinaryShiftLeft: {
                auto* shift = static_cast<struct NodeBinaryShiftLeft*>(node);
                // В списке инициализации C++ вычисляет операнды слева направо.
                String left = emitExpr(shift->l_node);
                String right = emitExpr(shift->r_node);
                return "rt::shift_left(" + envVar() + ", {" + left + ", " + right + "})";
            }
            case NodeTypes::NodeBinaryShiftRight:
                return binOf('r', static_cast<struct NodeBinaryShiftRight*>(node)->l_node,
                                   static_cast<struct NodeBinaryShiftRight*>(node)->r_node);
            case NodeTypes::NodeMemberAccess: {
                auto* n = static_cast<struct NodeMemberAccess*>(node);
                Node* r = n->r_node;
                while (r && r->type == NodeTypes::NodeScope)
                    r = static_cast<struct NodeScope*>(r)->node;
                String member;
                if (r && r->type == NodeTypes::NodeVariable)
                    member = static_cast<struct NodeVariable*>(r)->name;
                else
                    member = String(U"?");
                // `obj.StaticField`: статические поля структуры живут в
                // контексте под ключом "Struct::field", а не в экземпляре.
                return "rt::scope_field(" + envVar() + ", " + emitExpr(n->l_node)
                     + ", " + quote(member) + ")";
            }
            case NodeTypes::NodeBinaryScopeResolution: {
                auto* n = static_cast<struct NodeBinaryScopeResolution*>(node);
                // левая часть может быть цепочкой (`N::E::B`): собираем полное имя
                String lname = scopeLeftName(n->l_node);
                Node* r = n->r_node;
                while (r && r->type == NodeTypes::NodeScope)
                    r = static_cast<struct NodeScope*>(r)->node;
                String rname;
                if (r && r->type == NodeTypes::NodeVariable)
                    rname = static_cast<struct NodeVariable*>(r)->name;
                // typeof(<массив>)::type / ::size — статические члены типа-массива.
                // ::type — элемент (анализатор сохранил строку), ::size — реальная
                // длина массива в рантайме (как sizeof).
                Node* l = n->l_node;
                while (l && l->type == NodeTypes::NodeScope)
                    l = static_cast<struct NodeScope*>(l)->node;
                if (l && l->type == NodeTypes::NodeTypeOf) {
                    auto* tn = static_cast<struct NodeTypeOf*>(l);
                    if (rname == "size")
                        return "rt::szof_dispatch(" + envVar() + ", "
                             + emitExpr(tn->expr) + ")";
                    if (rname == "type" && tn->has_static_elem)
                        return "rt::Box::typ(" + quote(tn->static_type_elem) + ")";
                }
                String key = lname + "::" + rname;
                auto ei = enumMap.find(lname);
                if (ei != enumMap.end()) {
                    for (size_t i = 0; i < ei->second.size(); ++i)
                        if (ei->second[i] == rname)
                            return "rt::Box::i64(" + String(std::to_string(i)) + ")";
                    return "rt::Box::i64(-1)";
                }
                auto fi = fnRegistry.find(key);
                if (fi != fnRegistry.end() && !fi->second.empty())
                    return "rt::Box::fn(&" + fi->second[0].cpp + ", "
                         + quote(functionSignature(fi->second[0].node)) + ")";
                // С‡С‚РµРЅРёРµ namespace-РїРµСЂРµРјРµРЅРЅРѕР№: Ns::var
                if (nsVars.find(key) != nsVars.end())
                    return envVar() + ".get(" + quote(key) + ")";
                // С‡Р»РµРЅ-РґРѕСЃС‚СѓРї Рє namespace-Р·РЅР°С‡РµРЅРёСЋ (namespace-Р»РёС‚РµСЂР°Р» РІ РїРµСЂРµРјРµРЅРЅРѕР№): `my_str::testificate`
                if (isStructStatic(key))
                    return envVar() + ".get(" + quote(key) + ")";
                if (!rname.empty())
                    return "rt::scope_field(" + envVar() + ", " + emitExpr(n->l_node) + ", " + quote(rname) + ")";
                return "/* TBD scope res */ rt::Box::null()";
            }
            case NodeTypes::NodeStructLiteral: {
                auto* n = static_cast<struct NodeStructLiteral*>(node);
                String tn = "?";
                Node* te = n->type_expr;
                while (te && te->type == NodeTypes::NodeScope)
                    te = static_cast<struct NodeScope*>(te)->node;
                if (te && te->type == NodeTypes::NodeVariable)
                    tn = static_cast<struct NodeVariable*>(te)->name;
                // Имя, вычисленное анализатором: covers `mk(){…}`,
                // `get_struct(i64){…}` и структуры, объявленные в функции
                // (в type_expr там не имя, а выражение-вызов).
                if (!n->struct_name.empty()) tn = n->struct_name;
                tn = resolveStructTypeAlias(tn);
                // Литерал по значению-типу, а не по имени: `test_i{…}`, где
                // `test_i` — специализированный тип из generic-фабрики. Имя,
                // специализация и объявленные типы полей известны только в
                // рантайме, поэтому strct("test_i", …) дал бы неверный тип.
                bool typed_literal = n->struct_name.empty() && n->generics.empty()
                                     && n->type_expr != nullptr;
                if (typed_literal) {
                    bool known = structFields.count(tn) || structGenerics.count(tn)
                                 || staticFields.count(tn) || structRefFields.count(tn);
                    if (known) typed_literal = false;
                }
                std::vector<String> genExprs;
                for (Node* g : n->generics) genExprs.push_back(emitExpr(g));
                // Реифицированное имя (`Number[i64]`) нужно только для typeof:
                // tname остаётся базовым, чтобы object(...), дюндеры и
                // статические поля продолжали работать по имени структуры.
                String reified;
                if (!typed_literal && !genExprs.empty()) {
                    String args;
                    for (size_t gi = 0; gi < genExprs.size(); ++gi) {
                        if (gi) args += ", ";
                        args += "rt::type_arg_name(" + genExprs[gi] + ")";
                    }
                    reified = "rt::reified_type_name(" + quote(tn) + ", {" + args + "})";
                }
                String s = typed_literal
                    ? "rt::strct_typed(" + emitExpr(n->type_expr)
                          + ", std::map<std::string, rt::Box>{"
                    : "rt::Box::strct(" + quote(tn) + ", std::map<std::string, rt::Box>{";
                // СѓР¶Рµ Р·Р°РґР°РЅРЅС‹Рµ РёРЅРёС†РёР°Р»РёР·Р°С‚РѕСЂР°РјРё РїРѕР»СЏ
                std::map<String, String> inited;
                auto rfit = structRefFields.find(tn);
                auto isRefField = [&](const String& fnm)->bool {
                    if (rfit == structRefFields.end()) return false;
                    for (auto& rf : rfit->second) if (rf == fnm) return true;
                    return false;
                };
                std::vector<std::pair<String,String>> refInits;
                for (size_t i = 0; i < n->inits.size(); ++i) {
                    if (isRefField(n->inits[i].name)) {
                        String alias = refSourceAlias(n->inits[i].value);
                        if (alias.empty()) alias = emitExpr(n->inits[i].value);
                        refInits.push_back({n->inits[i].name, alias});
                        inited[n->inits[i].name] = String(U"__ref__");
                        if (!s.empty() && s[s.size()-1] != U'{') s += ", ";
                        s += "{ " + quote(n->inits[i].name) + ", rt::Box::null() }";
                        continue;
                    }
                    if (i) s += ", ";
                    String val = emitExpr(n->inits[i].value);
                    auto field = n->inits[i].name;
                    auto mods = fieldModBits.find(tn);
                    if (mods != fieldModBits.end() && mods->second.count(field)) {
                        auto flags = mods->second.at(field);
                        if (flags & (modBit("strict") | modBit("const"))) {
                            String type;
                            if (flags & modBit("strict"))
                                for (auto& entry : structFieldTypes[tn])
                                    if (entry.first == field) type = declaredTypeName(entry.second);
                            val = "rt::bind_value(rt::value_of(" + val + "), " + quote(type)
                                + (flags & modBit("const") ? ", true" : ", false") + literalFlag(n->inits[i].value) + ")";
                        }
                    }
                    s += "{ " + quote(n->inits[i].name) + ", " + val + " }";
                    inited[n->inits[i].name] = val;
                }
                // РјР°С‚РµСЂРёР°Р»РёР·Р°С†РёСЏ РґРµС„РѕР»С‚РЅС‹С… РїРѕР»РµР№ (Р·РµСЂРєР°Р»Рѕ DeepAnalizer::materializeStruct):
                // РїСЂРѕРїСѓСЃРєР°РµРј СѓР¶Рµ Р·Р°РґР°РЅРЅС‹Рµ Рё РґРµС„РѕР»С‚С‹, РЅРµ СЌРјРёС‚РёСЂСѓРµРјС‹Рµ РєРѕРґРѕРіРµРЅРµСЂР°С‚РѕСЂРѕРј (TBD-Р·Р°РіР»СѓС€РєРё)
                // bind the literal's generic args so field defaults referencing
                // struct generics (`type: Type = T`) reify to their values instead
                // of a runtime ctx.get("T") lookup (which is null at runtime).
                std::map<String, String> genBind;
                auto sgit = structGenerics.find(tn);
                if (sgit != structGenerics.end())
                    for (size_t gi = 0; gi < n->generics.size() && gi < sgit->second.size(); ++gi) {
                        const String& gname = sgit->second[gi];
                        genBind[gname] = genExprs[gi];
                    }
                std::map<String, String> savedGen = curGenericVars;
                for (auto& gb : genBind) curGenericVars[gb.first] = gb.second;
                size_t cnt = n->inits.size();
                auto it = structFields.find(tn);
                if (it != structFields.end()) {
                    for (auto& f : it->second) {
                        if (inited.find(f.first) != inited.end()) continue;
                        if (!f.second) continue;
                        String val = emitExpr(f.second);
                        if (val.find(String(U"/* TBD")) != std::u32string::npos) continue;
                        if (cnt) s += ", ";
                        s += "{ " + quote(f.first) + ", " + val + " }";
                        ++cnt;
                    }
                }
                // Объявленные типы generic-полей (для typeis(...) поля): вычисляем
                // реифицированный тип поля в момент создания инстанса (curGenericVars
                // уже содержит тип-аргументы литерала) и сохраняем его в структуре.
                String decls;
                if (!typed_literal) {
                    std::vector<String> stg;
                    auto sgit2 = structGenerics.find(tn);
                    if (sgit2 != structGenerics.end()) stg = sgit2->second;
                    auto ftit = structFieldTypes.find(tn);
                    if (ftit != structFieldTypes.end() && !stg.empty()) {
                        for (auto& fp : ftit->second) {
                            if (!fp.second) continue;
                            bool usesGeneric = false;
                            collectGenericTypeNames(fp.second, [&](const String& gn) {
                                for (auto& gg : stg) if (gg == gn) { usesGeneric = true; break; }
                            });
                            if (!usesGeneric) continue;
                            String val = emitExpr(fp.second);
                            if (val.find(String(U"/* TBD")) != std::u32string::npos) continue;
                            if (!decls.empty()) decls += ", ";
                            decls += "{ " + quote(fp.first) + ", rt::typename_of(" + val + ") }";
                        }
                    }
                }
                curGenericVars = savedGen;
                s += "}";
                if (!decls.empty())
                    s += ", std::map<std::string, std::string>{" + decls + "}";
                // Позиция литерала для runtime-диагностики strict-полей.
                if (typed_literal && !n->open_token.position.file_path.empty()) {
                    s += ", " + quote(n->open_token.position.file_path)
                       + ", " + String(std::to_string(n->open_token.position.line + 1))
                       + ", " + String(std::to_string(n->open_token.position.index));
                }
                if (!reified.empty()) s += ", " + reified;
                s += ")";
                if (!refInits.empty()) {
                    String wrap = String(U"([&](){ auto __s=") + s + ";";
                    for (auto& ri : refInits)
                        wrap += " (*__s.sm)[" + quote(ri.first) + "]=" + ri.second + ";";
                    wrap += " return __s; })()";
                    return wrap;
                }
                return s;
            }
            case NodeTypes::NodeNew: {
                auto* n = static_cast<struct NodeNew*>(node);
                if (!n->value) return "rt::Box::null()";
                return "rt::make_new(" + emitExpr(n->value) + ")";
            }
            case NodeTypes::NodeNamespace: {
                auto* nsp = static_cast<struct NodeNamespace*>(node);
                Node* b = nsp->body;
                while (b && b->type == NodeTypes::NodeModifier)
                    b = static_cast<struct NodeModifier*>(b)->node;
                // Имя типа должно совпадать с интерпретатором (`Namespace`),
                // иначе typeof() в native печатает "namespace".
                String s = "rt::nslit(" + envVar() + ", " + quote(String("Namespace"))
                         + ", std::map<std::string, rt::Box>{";
                bool first = true;
                if (b && b->type == NodeTypes::NodeStatementsScope) {
                    for (auto* m : static_cast<struct NodeStatementsScope*>(b)->nodes) {
                        Node* u = m;
                        while (u && u->type == NodeTypes::NodeModifier)
                            u = static_cast<struct NodeModifier*>(u)->node;
                        if (!u) continue;
                        if (u->type == NodeTypes::NodeVariableDeclaration) {
                            auto* vd = static_cast<struct NodeVariableDeclaration*>(u);
                            if (!first) s += ", ";
                            s += "{ " + quote(vd->name) + ", "
                               + (vd->value_node ? emitExpr(vd->value_node) : "rt::Box::null()") + " }";
                            first = false;
                        } else if (u->type == NodeTypes::NodeNamespace) {
                            // вложенный namespace — член внешнего (зеркало live-контекста
                            // интерпретатора): значение строится рекурсивно тем же nslit.
                            auto* inner = static_cast<struct NodeNamespace*>(u);
                            if (inner->name.empty()) continue;
                            if (!first) s += ", ";
                            s += "{ " + quote(inner->name) + ", " + emitExpr(u) + " }";
                            first = false;
                        }
                    }
                }
                // анонимный namespace наследует видимую область (интерпретатор: parent-цепочка):
                // параметры текущей функции живут как C++-локали и в ctx не входят — захватываем их
                s += "}, std::map<std::string, rt::Box>{";
                bool cfirst = true;
                for (const String& p : curParms) {
                    if (!cfirst) s += ", ";
                    // ref-параметр захватывается ЖИВЫМ алиасом (T_REF): namespace
                    // сохраняет связь с ячейкой вызывающего и после return. value-
                    // параметр уже развёрнут преамбулой и копируется по значению.
                    s += "{ " + quote(p) + ", " + p + " }";
                    cfirst = false;
                }
                s += "})";
                return s;
            }
            case NodeTypes::NodeTupleType: {
                auto* n = static_cast<struct NodeTupleType*>(node);
                if (!n->has_body) {
                    String s = "rt::Box::typ(std::string(\"Tuple[\")";
                    for (size_t i = 0; i < n->types.size(); ++i) {
                        s += " + " + typeText(n->types[i]);
                        if (i + 1 == n->types.size()) s += " + \"]\"";
                        else s += " + \", \"";
                    }
                    s += ")";
                    return s;
                }
                // Typed tuple constructor: Tuple[T,U]{a,b}
                String s = "rt::Box::tup(std::vector<rt::Box>{";
                for (size_t i = 0; i < n->items.size(); ++i) {
                    if (i) s += ", ";
                    String el = emitArrayElement(n->items[i]);
                    if (i < n->types.size()) {
                        String lit_tag = numericTagOf(n->types[i]);
                        if (!lit_tag.empty() && isNumericLiteralNode(n->items[i])
                            && isFloatLiteral(n->items[i]))
                            el = "rt::make_f(rt::" + lit_tag + ", " + el + ".f)";
                        else if (!lit_tag.empty() && isNumericLiteralNode(n->items[i]))
                            el = "rt::make_i(rt::" + lit_tag + ", (long long)(" + el + ").i)";
                    }
                    s += el;
                }
                s += "})";
                return s;
            }
            case NodeTypes::NodeArrayType: {
                auto* n = static_cast<struct NodeArrayType*>(node);
                if (!n->has_body)
                    return "rt::Box::typ(std::string(\"Array[\") + " + typeText(n->element_type) + " + \"]\")";
                // `Array[T, N]{}` — пустой массив (длина 0), элементы не создаются.
                if (n->items.empty())
                    return "rt::Box::arr(std::vector<rt::Box>{})";
                // Числовой литерал на месте элемента приводится к объявленному
                // типу контейнера: `Array[i32, 3]{1, 2, 3}` хранит i32, а не i64
                // (иначе тип контейнера врал бы относительно содержимого).
                String lit_tag = numericTagOf(n->element_type);
                String s = "rt::Box::arr(std::vector<rt::Box>{";
                for (size_t i = 0; i < n->items.size(); ++i) {
                    if (i) s += ", ";
                    String el = emitArrayElement(n->items[i]);
                    if (!lit_tag.empty() && isNumericLiteralNode(n->items[i])
                        && isFloatLiteral(n->items[i]))
                        el = "rt::make_f(rt::" + lit_tag + ", " + el + ".f)";
                    else if (!lit_tag.empty() && isNumericLiteralNode(n->items[i]))
                        el = "rt::make_i(rt::" + lit_tag + ", (long long)(" + el + ").i)";
                    s += el;
                }
                s += "})";
                return s;
            }
            case NodeTypes::NodeFunctionType: {
                auto* n = static_cast<struct NodeFunctionType*>(node);
                String s = "rt::Box::typ(std::string(\"Func[\")";
                for (size_t i = 0; i < n->params.size(); ++i) {
                    if (i) s += " + \", \"";
                    s += " + " + typeText(n->params[i]);
                }
                s += " + \"] -> \" + " + typeText(n->return_type) + ")";
                return s;
            }
            default:
                if (dbg) tbdCount++;
                return "/* TBD expr " + typeName(node->type) + " */ rt::Box::null()";
        }
    }

    String binOf(char op, Node* l, Node* r) {
        String s = "rt::op_dispatch('";
        s += op;
        s += "', ";
        s += envVar();
        s += ", ";
        s += emitExpr(l);
        s += ", ";
        s += emitExpr(r);
        s += ")";
        return s;
    }

    String cmpOf(char op, Node* l, Node* r) {
        String s = "rt::op_dispatch('";
        s += op;
        s += "', ";
        s += envVar();
        s += ", ";
        s += emitExpr(l);
        s += ", ";
        s += emitExpr(r);
        s += ")";
        return s;
    }

    // СЃРїРѕСЃРѕР±РµРЅ Р»Рё СѓР·РµР» Р±С‹С‚СЊ C++-РІС‹СЂР°Р¶РµРЅРёРµРј (РґР»СЏ РІРµС‚РѕРє if-РІС‹СЂР°Р¶РµРЅРёСЏ Рё С€Р°РіРѕРІ for)
    static bool isValueNode(Node* n) {
        if (!n) return false;
        switch (n->type) {
            case NodeTypes::NodeNumber:
            case NodeTypes::NodeString:
            case NodeTypes::NodeBool:
            case NodeTypes::NodeNull:
            case NodeTypes::NodeVariable:
            case NodeTypes::NodeBinaryAdditive:
            case NodeTypes::NodeBinarySubtraction:
            case NodeTypes::NodeBinaryMultiplicative:
            case NodeTypes::NodeBinaryDivision:
            case NodeTypes::NodeBinaryRemainder:
            case NodeTypes::NodeBinaryEqual:
            case NodeTypes::NodeBinaryNotEqual:
            case NodeTypes::NodeBinaryLess:
            case NodeTypes::NodeBinaryGreater:
            case NodeTypes::NodeBinaryLessEqual:
            case NodeTypes::NodeBinaryGreaterEqual:
            case NodeTypes::NodeBinaryShiftLeft:
            case NodeTypes::NodeBinaryLogicalAnd:
            case NodeTypes::NodeBinaryLogicalOr:
            case NodeTypes::NodeBinaryNullCoalesce:
            case NodeTypes::NodeUnaryMinus:
            case NodeTypes::NodeUnaryPlus:
            case NodeTypes::NodeUnaryNegation:
            case NodeTypes::NodeUnaryDereference:
            case NodeTypes::NodeUnaryAddressOf:
            case NodeTypes::NodePtr:
            case NodeTypes::NodeArray:
            case NodeTypes::NodeArrayAccess:
            case NodeTypes::NodeSizeOf:
            case NodeTypes::NodeMod:
            case NodeTypes::NodeCast:
            case NodeTypes::NodeFunctionCall:
            case NodeTypes::NodeLambda:
            case NodeTypes::NodeGenericFnValue:
            case NodeTypes::NodeIf:
            case NodeTypes::NodeScope:
            case NodeTypes::NodeMemberAccess:
            case NodeTypes::NodeBinaryScopeResolution:
            case NodeTypes::NodeStructLiteral:
            case NodeTypes::NodeNew:
                return true;
            default:
                return false;
        }
    }

    // Р·РЅР°С‡РµРЅРёРµ РІРµС‚РєРё (РїРѕСЃР»РµРґРЅСЏСЏ РЅРѕРґР° СЃРєРѕСѓРїР° вЂ” РІС‹СЂР°Р¶РµРЅРёРµ): `return <expr>;`
    String branchValue(Node* node, bool functionBody = false) {
        if (!node) return "return rt::Box::null(); // возврат без значения";
        if (node->type == NodeTypes::NodeScope)
            return branchValue(static_cast<struct NodeScope*>(node)->node, functionBody);
        if (node->type == NodeTypes::NodeStatementsScope) {
            auto* sc = static_cast<struct NodeStatementsScope*>(node);
            if (sc->nodes.empty()) return "return rt::Box::null(); // возврат без значения";
            String s;
            for (size_t i = 0; i + 1 < sc->nodes.size(); ++i) {
                String st = emitStmt(sc->nodes[i]);
                if (!st.empty()) { s += st; s += "\n"; }
            }
            Node* last = sc->nodes.back();
            if (isValueNode(last)) {
                s += "return " + (functionBody ? returnValue(last) : "rt::value_of(" + emitExpr(last) + ")") + ";";
            } else {
                String st = emitStmt(last);
                if (!st.empty()) { s += st; s += "\n"; }
                // Явный `ret` уже завершает ветку: повторный null-return мёртвый.
                if (last->type != NodeTypes::NodeReturn) s += "return rt::Box::null();";
            }
            return s;
        }
        if (isValueNode(node)) {
            return "return " + (functionBody ? returnValue(node) : "rt::value_of(" + emitExpr(node) + ")") + ";";
        }
        String st = emitStmt(node);
        if (!st.empty()) st += "\n";
        return st + (node->type == NodeTypes::NodeReturn ? String() : String("return rt::Box::null();"));
    }

    // init/step РІ for: СѓР·РµР»-РґРµРєР»Р°СЂР°С†РёСЋ РёР»Рё РїСЂРёСЃРІР°РёРІР°РЅРёРµ РїСЂРµРІСЂР°С‰Р°РµРј РІ C++-РІС‹СЂР°Р¶РµРЅРёРµ
    String emitInitOrStep(Node* n) {
        if (!n) return String();
        while (n->type == NodeTypes::NodeScope)
            n = static_cast<struct NodeScope*>(n)->node;
        if (n->type == NodeTypes::NodeModifier)
            return emitInitOrStep(static_cast<struct NodeModifier*>(n)->node);
        if (n->type == NodeTypes::NodeVariableDeclaration) {
            auto* v = static_cast<struct NodeVariableDeclaration*>(n);
            return envVar() + ".define(" + quote(v->name) + ", "
                 + (v->value_node ? "rt::value_of(" + emitExpr(v->value_node) + ")"
                                  : "rt::Box::null()") + ")";
        }
        if (n->type == NodeTypes::NodeBinaryAssignment) {
            auto* a = static_cast<struct NodeBinaryAssignment*>(n);
            Node* l = a->l_node;
            while (l && l->type == NodeTypes::NodeScope)
                l = static_cast<struct NodeScope*>(l)->node;
            if (l && l->type == NodeTypes::NodeVariable)
                return envVar() + ".get(" + quote(static_cast<struct NodeVariable*>(l)->name)
                     + ") = rt::value_of(" + emitExpr(a->r_node) + ")";
            return "/* TBD forstep */ rt::Box::null()";
        }
        String s = emitStmt(n);
        if (s.size() >= 2 && s[s.size() - 1] == U';') s = s.substr(0, s.size() - 1);
        return s;
    }

    static String quote(const String& s) {
        return "\"" + escapeString(s) + "\"";
    }

    // ------------------- statements -------------------

    // Statement-набор namespace: определить само значение и его членов.
    // Вложенные namespace обрабатываются рекурсивно (ключ "outer::inner::...").
    String emitNamespaceStmt(struct NodeNamespace* nsp, const String& full) {
        String s;
        if (!full.empty())
            s += envVar() + ".define(" + quote(full) + ", " + emitExpr(nsp)
               + "); // namespace-значение " + full + "\n";
        Node* b = nsp->body;
        while (b && b->type == NodeTypes::NodeModifier)
            b = static_cast<struct NodeModifier*>(b)->node;
        if (b && b->type == NodeTypes::NodeStatementsScope) {
            for (auto* m : static_cast<struct NodeStatementsScope*>(b)->nodes) {
                Node* u = m;
                while (u && u->type == NodeTypes::NodeModifier)
                    u = static_cast<struct NodeModifier*>(u)->node;
                if (!u) continue;
                if (u->type == NodeTypes::NodeVariableDeclaration) {
                    auto* vd = static_cast<struct NodeVariableDeclaration*>(u);
                    s += envVar() + ".define(" + quote(full + "::" + vd->name) + ", "
                       + (vd->value_node ? "rt::value_of(" + emitExpr(vd->value_node) + ")" : "rt::Box::null()")
                       + ");\n";
                } else if (u->type == NodeTypes::NodeStructDeclaration) {
                    // структура внутри namespace: static-поля живут
                    // под ключом "Ns::Struct::field"
                    s += emitStructStatics(u, full);
                } else if (u->type == NodeTypes::NodeNamespace) {
                    auto* inner = static_cast<struct NodeNamespace*>(u);
                    if (inner->name.empty()) continue;
                    s += emitNamespaceStmt(inner, full + "::" + inner->name);
                }
            }
        }
        return s;
    }

    String emitStmt(Node* node) {
        if (!node) return "";
        if (dbg) std::cout << "         " << Style("+ ", TerminalStyle::BRIGHT_GREEN) << "[cg::stmt] " << nodeName(node->type) << std::endl;
        switch (node->type) {
            case NodeTypes::NodeModifier: {
                auto* mod = static_cast<struct NodeModifier*>(node);
                // Запоминаем модификаторы объявления: при передаче переменной в
                // ref-параметр они едут в rt::Box::mods (mod(param, const) и др.).
                {
                    Node* mv = mod->node;
                    while (mv && mv->type == NodeTypes::NodeScope)
                        mv = static_cast<struct NodeScope*>(mv)->node;
                    while (mv && mv->type == NodeTypes::NodeModifier)
                        mv = static_cast<struct NodeModifier*>(mv)->node;
                    if (mv && mv->type == NodeTypes::NodeVariableDeclaration) {
                        declarationBits[mv] |= modBit(mod->name);
                        auto& bits = varModBits[static_cast<struct NodeVariableDeclaration*>(mv)->name];
                        bits = modListBits(String(U"")) | bits | modBit(mod->name);
                        // public — отсутствие private, пересчитываем после каждого модификатора
                        if (bits & modBit(String(U"private")))
                            bits &= ~modBit(String(U"public"));
                        else
                            bits |= modBit(String(U"public"));
                    }
                }
                if (mod->name == String(U"ref")) {
                    Node* inner = mod->node;
                    while (inner && inner->type == NodeTypes::NodeScope)
                        inner = static_cast<struct NodeScope*>(inner)->node;
                    if (inner && inner->type == NodeTypes::NodeVariableDeclaration) {
                        auto* vd = static_cast<struct NodeVariableDeclaration*>(inner);
                        Node* src = vd->value_node;
                        while (src && src->type == NodeTypes::NodeScope)
                            src = static_cast<struct NodeScope*>(src)->node;
                        String expr;
                        bool addr = src ? isAddressableRefSource(src) : false;
                        if (addr && src) expr = refSourceAlias(src);
                        if (expr.empty() && addr && src && src->type == NodeTypes::NodeArrayAccess) {
                            auto* aa = static_cast<struct NodeArrayAccess*>(src);
                            Node* ab = aa->base;
                            String base = refSourceCell(ab);
                            if (!base.empty() && aa->indices.size() == 1)
                                expr = "rt::refindex_cell(" + base + ", " + emitExpr(aa->indices[0]) + ")";
                        }
                        if (!addr && src) {
                            if (error_container)
                                error_container->addError(SEMANTIC_ERRORS::REF_BAD_TARGET(vd->name_token, vd->name));
                            return envVar() + ".define(" + quote(vd->name) + ", rt::Box::null()); // invalid ref bind";
                        }
                        String s = envVar() + ".define(" + quote(vd->name) + ", ";
                        if (!expr.empty()) s += expr + ");";
                        else if (src) s += emitExpr(src) + ");";
                        else s += "rt::Box::null());";
                        refVars.push_back(vd->name);
                        return s;
                    }
                }return emitStmt(mod->node);
            }
            case NodeTypes::NodeStatementsScope: {
                auto* sc = static_cast<struct NodeStatementsScope*>(node);
                String s;
                for (auto* child : sc->nodes) {
                    String cs = emitStmt(child);
                    if (!cs.empty()) { s += cs; s += "\n"; }
                }
                return s;
            }
            case NodeTypes::NodeEvalBlock: {
                // M7: тело eval эмитится как прозрачный блок. Заморозка значений
                // на этапе анализа — задача драйвера eval (M8).
                auto* ev = static_cast<struct NodeEvalBlock*>(node);
                return ev->body ? emitStmt(ev->body) : String("");
            }
            case NodeTypes::NodeVariableDeclaration: {
                auto* n = static_cast<struct NodeVariableDeclaration*>(node);
                String s;
                // namespace-значение (`let X = namespace { ... }`): переменные тела кладём в env
                // под "X::var" — их читают ns-функции тела (аналог ветки NodeNamespace),
                // сама X остаётся struct-значением.
                Node* nv = n->value_node;
                while (nv && nv->type == NodeTypes::NodeScope)
                    nv = static_cast<struct NodeScope*>(nv)->node;
                nv = unwrapMod(nv);
                rememberTypeAlias(n->name, nv);
                if (nv && nv->type == NodeTypes::NodeNamespace) {
                    Node* nsb = unwrapMod(static_cast<struct NodeNamespace*>(nv)->body);
                    if (nsb && nsb->type == NodeTypes::NodeStatementsScope) {
                        for (auto* m : static_cast<struct NodeStatementsScope*>(nsb)->nodes) {
                            Node* u = m;
                            if (u && u->type == NodeTypes::NodeModifier)
                                u = static_cast<struct NodeModifier*>(u)->node;
                            u = unwrapMod(u);
                            if (!u || u->type != NodeTypes::NodeVariableDeclaration) continue;
                            auto* inner = static_cast<struct NodeVariableDeclaration*>(u);
                            String key = n->name + "::" + inner->name;
                            s += envVar() + ".define(" + quote(key) + ", "
                               + (inner->value_node ? "rt::value_of(" + emitExpr(inner->value_node) + ")" : "rt::Box::null()")
                               + "); // ns-переменная namespace-значения\n";
                        }
                    }
                }
                // Имя структуры для `let obj = S{...}` — нужно, чтобы ref-аргумент
                // `obj.field` нёс модификаторы поля (mod(refParam, private)).
                if (nv && nv->type == NodeTypes::NodeStructLiteral) {
                    auto* sl = static_cast<struct NodeStructLiteral*>(nv);
                    String tn = sl->struct_name;
                    if (tn.empty()) {
                        Node* te = sl->type_expr;
                        while (te && te->type == NodeTypes::NodeScope)
                            te = static_cast<struct NodeScope*>(te)->node;
                        if (te && te->type == NodeTypes::NodeVariable)
                            tn = static_cast<struct NodeVariable*>(te)->name;
                    }
                    tn = resolveStructTypeAlias(tn);
                    if (!tn.empty()) varTypeNames[n->name] = tn;
                } else if (n->type_node) {
                    varTypeNames[n->name] = declaredTypeName(n->type_node);
                } else if (nv) {
                    // Выведенный тип (`let b = 20` -> i64): нужен, чтобы
                    // `typeis(refParam)` мог показать его для переданной переменной.
                    String vt = exprTag(nv);
                    if (vt != "unknown") varTypeNames[n->name] = vt;
                    else if (nv->type == NodeTypes::NodeVariable) {
                        auto sit = varTypeNames.find(static_cast<struct NodeVariable*>(nv)->name);
                        if (sit != varTypeNames.end()) varTypeNames[n->name] = sit->second;
                    }
                }
                s += envVar() + ".define(";
                s += quote(n->name);
                s += ", ";
                auto bits = declarationBits[n];
                bool strict = bits & modBit("strict");
                bool immutable = bits & modBit("const");
                if (strict || immutable) s += "rt::bind_value(";
                if (n->value_node) s += "rt::value_of(" + emitExpr(n->value_node) + ")";
                else s += "rt::Box::null()";
                if (strict || immutable) {
                    String target = strict ? (n->type_node ? declaredTypeName(n->type_node) : String("auto")) : String();
                    s += ", " + quote(target) + (immutable ? ", true" : ", false") + literalFlag(n->value_node) + ")";
                }
                s += "); // объявление переменной " + n->name;
                if (dbg) envDefineCount++;
                return s;
            }
            case NodeTypes::NodeFunctionDeclaration:
                return inFn ? emitNestedFn(static_cast<struct NodeFunctionDeclaration*>(node)) : "";
            case NodeTypes::NodeBinaryAssignment: {
                auto* n = static_cast<struct NodeBinaryAssignment*>(node);
                Node* l = n->l_node;
                while (l && l->type == NodeTypes::NodeScope)
                    l = static_cast<struct NodeScope*>(l)->node;
                // каноническая форма `a += b` / `a = a + b` (RHS-бинарь с тем же LHS)
                // → in-place rt::arr_plus_assign для обычной переменной-массива
                struct NodeBinaryAdditive* add = nullptr;
                Node* rw = n->r_node;
                while (rw && rw->type == NodeTypes::NodeScope)
                    rw = static_cast<struct NodeScope*>(rw)->node;
                if (rw && rw->type == NodeTypes::NodeBinaryAdditive) {
                    Node* all = static_cast<struct NodeBinaryAdditive*>(rw)->l_node;
                    while (all && all->type == NodeTypes::NodeScope)
                        all = static_cast<struct NodeScope*>(all)->node;
                    if (all == l)
                        add = static_cast<struct NodeBinaryAdditive*>(rw);
                }
                String rhs = emitExpr(n->r_node);
                long long literal;
                if (lumen_rules::integerLiteral(n->r_node, literal)) rhs = "rt::literal_arg(" + rhs + ")";
                if (l && l->type == NodeTypes::NodeVariable) {
                    String nm = static_cast<struct NodeVariable*>(l)->name;
                    if (isCurRef(nm))
                        return "rt::setref_dispatch(" + envVar() + ", " + nm + ", " + rhs + ");";
                    if (isRefVar(nm))
                        return "rt::setref_dispatch(" + envVar() + ", " + envVar() + ".get(" + quote(nm) + "), " + rhs + "); // присваивание";
                    if (isParam(nm))
                        return "rt::assign_dispatch(" + envVar() + ", " + nm + ", " + rhs + "); // присваивание";
                    if (add)
                        return "rt::arr_plus_assign(" + envVar() + ", " + envVar() + ".get("
                             + quote(nm) + "), " + emitExpr(add->r_node) + "); // вливание массива";
                    return "rt::assign_dispatch(" + envVar() + ", " + envVar() + ".get("
                         + quote(nm) + "), " + rhs + "); // присваивание";
                }
                if (l && l->type == NodeTypes::NodeMemberAccess) {
                    auto* ma = static_cast<struct NodeMemberAccess*>(l);
                    Node* mr = ma->r_node;
                    while (mr && mr->type == NodeTypes::NodeScope)
                        mr = static_cast<struct NodeScope*>(mr)->node;
                    String member;
                    if (mr && mr->type == NodeTypes::NodeVariable)
                        member = static_cast<struct NodeVariable*>(mr)->name;
                    return "rt::putf_dispatch(" + envVar() + ", " + emitExpr(ma->l_node) + ", "
                         + quote(member) + ", " + rhs + "); // присваивание поля";
                }
                if (l && l->type == NodeTypes::NodeFunctionCall) {
                    // Р·Р°РїРёСЃСЊ РІ РІРѕР·РІСЂР°С‰С‘РЅРЅСѓСЋ СЃСЃС‹Р»РєСѓ: slot_get() = ...
                    // lf_...() РІРѕР·РІСЂР°С‰Р°РµС‚ T_REF Box (РІСЂРµРјРµРЅРЅС‹Р№); СЂР°Р·С‹РјРµРЅРѕРІС‹РІР°РµРј .sp РЅР°РїСЂСЏРјСѓСЋ
                    String callExpr = buildCall(static_cast<struct NodeFunctionCall*>(l));
                    return "rt::setref_call(" + callExpr + ", " + rhs + ");";
                }
                if (l && l->type == NodeTypes::NodeUnaryDereference) {
                    // *p = v вЂ” Р·Р°РїРёСЃСЊ С‡РµСЂРµР· СѓРєР°Р·Р°С‚РµР»СЊ
                    Node* p = static_cast<struct NodeUnaryDereference*>(l)->node;
                    while (p && p->type == NodeTypes::NodeScope)
                        p = static_cast<struct NodeScope*>(p)->node;
                    return "rt::setptr_dispatch(" + envVar() + ", " + emitExpr(p) + ", " + rhs + "); // запись через указатель";
                }
                if (l && l->type == NodeTypes::NodeBinaryScopeResolution) {
                    // Ns::var = v вЂ” write-back namespace-РїРµСЂРµРјРµРЅРЅРѕР№
                    auto* sr = static_cast<struct NodeBinaryScopeResolution*>(l);
                    Node* ll = sr->l_node;
                    while (ll && ll->type == NodeTypes::NodeScope)
                        ll = static_cast<struct NodeScope*>(ll)->node;
                    Node* rr = sr->r_node;
                    while (rr && rr->type == NodeTypes::NodeScope)
                        rr = static_cast<struct NodeScope*>(rr)->node;
                    if (ll && ll->type == NodeTypes::NodeVariable
                        && rr && rr->type == NodeTypes::NodeVariable) {
                        String key = static_cast<struct NodeVariable*>(ll)->name + "::"
                                   + static_cast<struct NodeVariable*>(rr)->name;
                        if (nsVars.find(key) != nsVars.end())
                            return "rt::assign_dispatch(" + envVar() + ", " + envVar() + ".get("
                                 + quote(key) + "), " + rhs + ");";
                        if (isStructStatic(key))
                            return "rt::assign_dispatch(" + envVar() + ", " + envVar() + ".get("
                                 + quote(key) + "), " + rhs + ");";
                        // Динамическое namespace-значение (`var::member = ...`, в т.ч.
                        // namespace, возвращённый из функции): пишем в собственное
                        // поле/захваченную область значения. Для типа/именованного
                        // namespace-var helper откатывается на прежний env.set(key).
                        return "rt::scope_put_or_set(" + envVar() + ", "
                             + emitExpr(ll) + ", "
                             + quote(static_cast<struct NodeVariable*>(rr)->name) + ", "
                             + quote(key) + ", " + rhs + ");";
                    }
                    return "/* TBD scope-res lhs */(void)(0);";
                }
                if (l && l->type == NodeTypes::NodeArrayAccess) {
                    // a[i] = v / nested index write-back (flatten nested NodeArrayAccess)
                    std::vector<Node*> allIdx;
                    Node* cur = l;
                    while (cur && cur->type == NodeTypes::NodeArrayAccess) {
                        auto* a2 = static_cast<struct NodeArrayAccess*>(cur);
                        for (auto it = a2->indices.rbegin(); it != a2->indices.rend(); ++it) allIdx.push_back(*it);
                        cur = a2->base;
                    }
                    std::reverse(allIdx.begin(), allIdx.end());
                    String baseRef = appendLvalueRef(cur);
                    String base = baseRef.empty() ? emitExpr(cur) : baseRef;
                    if (allIdx.size() == 1) {
                        if (!baseRef.empty())
                            return "rt::setindex_dispatch(" + envVar() + ", " + base + ", "
                                 + emitExpr(allIdx[0]) + ", " + rhs + "); // index writeback";
                        return "([&]() -> rt::Box { rt::Box __bi = " + base + "; "
                             + "rt::setindex_dispatch(" + envVar() + ", __bi, "
                             + emitExpr(allIdx[0]) + ", " + rhs + "); return __bi; }()); // index writeback via temp";
                    }
                    String idxs = "std::vector<rt::Box>{";
                    for (size_t i = 0; i < allIdx.size(); ++i) {
                        if (i) idxs += ", ";
                        idxs += emitExpr(allIdx[i]);
                    }
                    idxs += "}";
                    if (!baseRef.empty())
                        return "rt::setindex_chain(" + envVar() + ", " + base + ", " + idxs + ", " + rhs + "); // nested index writeback";
                    return "([&]() -> rt::Box { rt::Box __bi = " + base + "; "
                         + "rt::setindex_chain(" + envVar() + ", __bi, " + idxs + ", " + rhs + "); return __bi; }()); // nested index writeback via temp";
                }
                return "/* TBD lhs " + typeName(n->l_node->type) + " */";
            }
            case NodeTypes::NodeEcho: {
                auto* n = static_cast<struct NodeEcho*>(node);
                if (n->expr) return "rt::println(rt::auto_get(rt::g_ctx, " + emitExpr(n->expr) + ")); // вывод значения\n";
                return "";
            }
            case NodeTypes::NodeOut: {
                auto* n = static_cast<struct NodeOut*>(node);
                String s;
                for (auto* e : n->exprs) {
                    s += "rt::print(rt::auto_get(rt::g_ctx, " + emitExpr(e) + ")); // вывод без перевода строки\n";
                }
                return s;
            }
            case NodeTypes::NodeOutln: {
                auto* n = static_cast<struct NodeOutln*>(node);
                String s;
                for (auto* e : n->exprs) {
                    s += "rt::println(rt::auto_get(rt::g_ctx, " + emitExpr(e) + ")); // вывод с новой строкой\n";
                }
                return s;
            }
            case NodeTypes::NodeIf: {
                auto* n = static_cast<struct NodeIf*>(node);
                String s = "if (rt::truthy(" + envVar() + ", " + emitExpr(n->condition) + ")) { // ветвление if/else";
                String then_s = emitStmt(n->then_body);
                if (!then_s.empty()) { s += "\n"; s += then_s; }
                s += "\n}";
                if (n->else_body) {
                    if (n->else_body->type == NodeTypes::NodeIf) {
                        s += " else ";
                        s += emitStmt(n->else_body);
                    } else {
                        s += " else {";
                        String else_s = emitStmt(n->else_body);
                        if (!else_s.empty()) { s += "\n"; s += else_s; }
                        s += "\n}";
                    }
                }
                return s;
            }
            case NodeTypes::NodeWhile: {
                auto* n = static_cast<struct NodeWhile*>(node);
                String s = "while (rt::truthy(" + envVar() + ", " + emitExpr(n->condition) + ")) { // цикл while";
                String body = emitStmt(n->body);
                if (!body.empty()) { s += "\n"; s += body; }
                s += "\n}";
                return s;
            }
            case NodeTypes::NodeFor: {
                auto* n = static_cast<struct NodeFor*>(node);
                String s = "for (";
                s += emitInitOrStep(n->init);
                s += ";";
                if (n->check) {
                    s += " rt::truthy(" + envVar() + ", " + emitExpr(n->check) + ")";
                }
                s += ";";
                String upd = emitInitOrStep(n->update);
                if (!upd.empty()) { s += " "; s += upd; }
                s += ") { // цикл for";
                String body = emitStmt(n->body);
                if (!body.empty()) { s += "\n"; s += body; }
                s += "\n}";
                return s;
            }
            case NodeTypes::NodeForEach: {
                auto* n = static_cast<struct NodeForEach*>(node);
                String name = n->decl ? n->decl->name : String();
                int id = foreachSeq++;
                String cvar = "__fe" + String(std::to_string(id));
                String hvar = "__ofh" + String(std::to_string(id));
                String ivar = "__fei" + String(std::to_string(id));

                // Ячейка-носитель контейнера (для ref-элементов и стабильного
                // однократного вычисления источника). Если источник — переменная,
                // берём её живую ячейку; иначе материализуем значение в локаль.
                // `foreach_host` разворачивает `__of__` (обёртка-структура ->
                // внутренний контейнер) и отдаёт ячейку-носитель результата.
                String src_cell = refSourceCell(n->source);   // shared_ptr<Box> или ""
                bool owns = src_cell.empty();
                String container;                              // C++-выражение Box&
                String s;
                if (owns) {
                    s += "rt::Box " + cvar + " = rt::derefval(" + emitExpr(n->source) + ");\n";
                    s += "auto " + hvar + " = rt::foreach_host(" + envVar() + ", " + cvar + ");\n";
                } else {
                    s += "auto " + hvar + " = rt::foreach_host(" + envVar() + ", *" + src_cell + ");\n";
                }
                container = "*" + hvar;

                String host_cell = hvar;

                s += "for (size_t " + ivar + " = 0; " + ivar + " < (size_t)rt::num(rt::szof("
                     + container + ")); ++" + ivar + ") { // цикл for-each";

                String elem_bind;
                if (n->by_ref) {
                    // Живой алиас на элемент: ячейка-носитель контейнера + индекс.
                    elem_bind = envVar() + ".define(" + quote(name) + ", rt::refindex_cell("
                              + host_cell + ", rt::Box::i64((long long)" + ivar + ")));";
                    refVars.push_back(name);
                } else {
                    elem_bind = envVar() + ".define(" + quote(name) + ", rt::value_of(rt::index(rt::derefval("
                              + container + "), rt::Box::i64((long long)" + ivar + "))));";
                }
                s += "\n" + elem_bind;
                String body = emitStmt(n->body);
                if (!body.empty()) { s += "\n"; s += body; }
                if (n->by_ref) refVars.pop_back();
                s += "\n}";
                return s;
            }
            case NodeTypes::NodeBreak:
                return "break; // выход из цикла";
            case NodeTypes::NodeContinue:
                return "continue; // следующая итерация";
            case NodeTypes::NodeFunctionCall: {
                auto* n = static_cast<struct NodeFunctionCall*>(node);
                String r = buildCall(n);
                if (r.empty()) return "/* TBD call stmt */;";
                return r + "; // вызов функции";
            }
            case NodeTypes::NodeReturn: {
                auto* n = static_cast<struct NodeReturn*>(node);
                if (n->expr && curReturnsRef) {
                    Node* e = n->expr;
                    while (e && e->type == NodeTypes::NodeScope)
                        e = static_cast<struct NodeScope*>(e)->node;
                    String al = refSourceAlias(e);
                    if (!al.empty()) return "return " + al + "; // live ref return";
                    return "return rt::retpromote(" + emitExpr(n->expr) + "); // ref return (стабильная ячейка)";
                }
                if (n->expr)
                    return "return " + returnValue(n->expr) + "; // возврат значения (глубокая копия)";
                return "return rt::Box::null(); // возврат без значения";
            }
            case NodeTypes::NodeAssert: {
                auto* n = static_cast<struct NodeAssert*>(node);
                // assert cond; -> if (!truthy(cond)) { abort }.
                // Раньше здесь стоял `if (rt::truthy(...))` БЕЗ отрицания, хотя
                // комментарий и DeepAnalizer (DEEP_ERRORS::ASSERT_FAILED при !ok)
                // задают обратную полярность: срабатывание происходило на ИСТИННОМ
                // условии, а на ложном assert молчал. Теперь polarity совпадает.
                return "if (!rt::truthy(" + envVar() + ", " + emitExpr(n->check) + ")) { std::cout << \"assertion failed"
                     + (n->message ? " (\" << rt::fmt(" + emitExpr(n->message) + ") << \")\" " : " \"")
                     + "<< std::endl; std::abort(); } // проверка assert";
            }
            case NodeTypes::NodeExit: {
                auto* n = static_cast<struct NodeExit*>(node);
                if (n->expr)
                    return "::exit((int)rt::num(" + emitExpr(n->expr) + ")); // завершение программы с кодом";
                return "::exit(0); // завершение программы";
            }
            case NodeTypes::NodeAppend: {
                auto* an = static_cast<struct NodeAppend*>(node);
                String target = appendLvalueRef(an->array_expr);
                if (target.empty())
                    return "/* TBD append lhs */;";
                return "rt::append_dispatch(" + envVar() + ", " + target + ", "
                     + emitExpr(an->value_expr) + "); // append элемент в массив";
            }
            case NodeTypes::NodeReserve: {
                auto* rn = static_cast<struct NodeReserve*>(node);
                String target = appendLvalueRef(rn->array_expr);
                if (target.empty())
                    return "/* TBD reserve lhs */;";
                return "rt::reserve_dispatch(" + envVar() + ", " + target + ", "
                     + emitExpr(rn->count_expr) + "); // reserve ёмкость массива";
            }
            case NodeTypes::NodeDelete: {
                auto* n = static_cast<struct NodeDelete*>(node);
                if (!n->index) {
                    // del РїРµСЂРµРјРµРЅРЅР°СЏ вЂ” РѕСЃРІРѕР±РѕР¶РґРµРЅРёРµ СЏС‡РµР№РєРё (СЃР±СЂРѕСЃ РІ null)
                    Node* host = n->expr;
                    while (host && host->type == NodeTypes::NodeScope)
                        host = static_cast<struct NodeScope*>(host)->node;
                    if (host && host->type == NodeTypes::NodeVariable) {
                        String nm = static_cast<struct NodeVariable*>(host)->name;
                        return envVar() + ".get(" + quote(nm) + ") = rt::Box::null(); // освобождение переменной";
                    }
                    return "/* TBD del erase for compound host */";
                }
                Node* host = n->expr;
                while (host && host->type == NodeTypes::NodeScope)
                    host = static_cast<struct NodeScope*>(host)->node;
                if (host && host->type == NodeTypes::NodeVariable) {
                    String nm = static_cast<struct NodeVariable*>(host)->name;
                    return envVar() + ".get(" + quote(nm) + ") = rt::del(" + emitExpr(host)
                            + ", " + emitExpr(n->index) + ");";
                }
                // P1-11: `del s.a, i` / `del s.inner.a, i` — массив живёт в ячейке
                // по пути полей. Пишем результат rt::del обратно через живую
                // lvalue-ссылку, как это уже делает append/reserve.
                String ref = appendLvalueRef(host);
                if (!ref.empty())
                    return ref + " = rt::del(" + ref + ", " + emitExpr(n->index) + ");";
                return "/* TBD del write-back for compound host */";
            }
case NodeTypes::NodeStructDeclaration:
                return emitStructStatics(node, String());
            case NodeTypes::NodeEnumDeclaration: {
                // Имя enum — тип-значение, как в интерпретаторе: typeof(E) == E.
                auto* ed = static_cast<struct NodeEnumDeclaration*>(node);
                return envVar() + ".define(" + quote(ed->name) + ", rt::Box::typ("
                     + quote(ed->name) + "));";
            }
            case NodeTypes::NodeNamespace: {
                auto* nsp = static_cast<struct NodeNamespace*>(node);
                return emitNamespaceStmt(nsp, nsp->name);
            }
            case NodeTypes::NodeUnaryPostfixIncrement:
            case NodeTypes::NodeUnaryPostfixDecrement:
            case NodeTypes::NodeUnaryPrefixIncrement:
            case NodeTypes::NodeUnaryPrefixDecrement: {
                // i++ / ++i / i-- / --i РєР°Рє СЃР°РјРѕСЃС‚РѕСЏС‚РµР»СЊРЅС‹Р№ statement:
                // РїРѕР±РѕС‡РЅРѕРµ РґРµР№СЃС‚РІРёРµ вЂ” i = i + 1 (РёР»Рё i - 1), Р·РЅР°С‡РµРЅРёРµ РѕС‚Р±СЂР°СЃС‹РІР°РµС‚СЃСЏ
                auto* n = static_cast<struct NodeUnaryPostfixIncrement*>(node);
                bool is_inc = (node->type == NodeTypes::NodeUnaryPostfixIncrement
                            || node->type == NodeTypes::NodeUnaryPrefixIncrement);
                Node* operand = n->node;
                while (operand && operand->type == NodeTypes::NodeScope)
                    operand = static_cast<struct NodeScope*>(operand)->node;
                String delta = String("rt::op_dispatch('") + (is_inc ? "+" : "-")
                             + String("', ") + envVar() + ", "
                             + emitExpr(operand) + ", rt::Box::i64(1))";
                if (operand && operand->type == NodeTypes::NodeVariable) {
                    String nm = static_cast<struct NodeVariable*>(operand)->name;
                    if (isCurRef(nm))
                        return "rt::setref_dispatch(" + envVar() + ", " + nm + ", " + delta + ");";
                    if (isRefVar(nm))
                        return "rt::setref_dispatch(" + envVar() + ", " + envVar() + ".get(" + quote(nm) + "), " + delta + ");";
                    if (isParam(nm))
                        return "rt::assign_dispatch(" + envVar() + ", " + nm + ", " + delta + ");";
                    return "rt::assign_dispatch(" + envVar() + ", " + envVar() + ".get("
                         + quote(nm) + "), " + delta + ");";
                }
                // member access / Р·Р°РїРёСЃСЊ С‡РµСЂРµР· СѓРєР°Р·Р°С‚РµР»СЊ
                // НЕ-переменная цель (поле, a[i], *p): пишем обратно в реальную
                // ячейку путями присваивания, а не в значение-копию.
                String wb;
                if (emitIncDecWriteback(operand, is_inc, false, false, wb))
                    return wb;
                String lval = emitExpr(n->node);
                return lval + " = " + delta + ";";
            }
            default:
                if (node->op == EX) {
                    // РІС‹СЂР°Р¶РµРЅРёРµ-РІС‹СЂР°Р¶РµРЅРёРµ (РЅР°РїСЂ. i++, typeof(x) РєР°Рє stmt)
                    String e = emitExpr(node);
                    if (!e.empty() && e != "/* TBD expr 55 */ rt::Box::null()")
                        return e + ";";
                }
                if (dbg) tbdCount++;
                return "/* TBD stmt " + typeName(node->type) + " */";
        }
    }

    static String typeName(NodeTypes t) {
        return String(std::to_string(static_cast<int>(t)));
    }

    // Имя типа ноды для отладочной трассировки кодогенерации (-d).
    static String nodeName(NodeTypes t) {
        switch (t) {
            case NodeTypes::NodeNumber: return "Number";
            case NodeTypes::NodeString: return "String";
            case NodeTypes::NodeBool: return "Bool";
            case NodeTypes::NodeScope: return "Scope";
            case NodeTypes::NodeStatementsScope: return "StatementsScope";
            case NodeTypes::NodeModifier: return "Modifier";
            case NodeTypes::NodeNamespace: return "Namespace";
            case NodeTypes::NodeIf: return "If";
            case NodeTypes::NodeWhile: return "While";
            case NodeTypes::NodeFor: return "For";
            case NodeTypes::NodeForEach: return "ForEach";
            case NodeTypes::NodeBreak: return "Break";
            case NodeTypes::NodeContinue: return "Continue";
            case NodeTypes::NodeReturn: return "Return";
            case NodeTypes::NodeOut: return "Out";
            case NodeTypes::NodeOutln: return "Outln";
            case NodeTypes::NodeEcho: return "Echo";
            case NodeTypes::NodeInput: return "Input";
            case NodeTypes::NodeDelete: return "Delete";
            case NodeTypes::NodeNull: return "Null";
            case NodeTypes::NodeVariable: return "Variable";
            case NodeTypes::NodeUnaryMinus: return "UnaryMinus";
            case NodeTypes::NodeUnaryPlus: return "UnaryPlus";
            case NodeTypes::NodeUnaryNegation: return "UnaryNegation";
            case NodeTypes::NodeUnaryDereference: return "UnaryDereference";
            case NodeTypes::NodeUnaryBitwiseNot: return "UnaryBitwiseNot";
            case NodeTypes::NodeUnaryAddressOf: return "UnaryAddressOf";
            case NodeTypes::NodeBinaryMultiplicative: return "Binary*";
            case NodeTypes::NodeBinaryDivision: return "Binary/";
            case NodeTypes::NodeBinaryRemainder: return "Binary%";
            case NodeTypes::NodeBinaryAdditive: return "Binary+";
            case NodeTypes::NodeBinarySubtraction: return "Binary-";
            case NodeTypes::NodeBinaryShiftLeft: return "Binary<<";
            case NodeTypes::NodeBinaryShiftRight: return "Binary>>";
            case NodeTypes::NodeBinaryEqual: return "Binary==";
            case NodeTypes::NodeBinaryNotEqual: return "Binary!=";
            case NodeTypes::NodeBinaryLess: return "Binary<";
            case NodeTypes::NodeBinaryGreater: return "Binary>";
            case NodeTypes::NodeBinaryLessEqual: return "Binary<=";
            case NodeTypes::NodeBinaryGreaterEqual: return "Binary>=";
            case NodeTypes::NodeBinaryBitwiseAnd: return "Binary&";
            case NodeTypes::NodeBinaryBitwiseXor: return "Binary^";
            case NodeTypes::NodeBinaryBitwiseOr: return "Binary|";
            case NodeTypes::NodeBinaryLogicalAnd: return "Binary&&";
            case NodeTypes::NodeBinaryLogicalOr: return "Binary||";
            case NodeTypes::NodeBinaryNullCoalesce: return "Binary??";
            case NodeTypes::NodeBinaryScopeResolution: return "ScopeResolution";
            case NodeTypes::NodeBinaryAssignment: return "Assignment";
            case NodeTypes::NodeCast: return "Cast";
            case NodeTypes::NodeMemberAccess: return "MemberAccess";
            case NodeTypes::NodeFunctionCall: return "FunctionCall";
            case NodeTypes::NodeNamedArgument: return "NamedArgument";
            case NodeTypes::NodeFunctionType: return "FunctionType";
            case NodeTypes::NodeTupleType: return "TupleType";
            case NodeTypes::NodeArrayType: return "ArrayType";
            case NodeTypes::NodeArray: return "Array";
            case NodeTypes::NodeArrayAccess: return "ArrayAccess";
            case NodeTypes::NodeLambda: return "Lambda";
            case NodeTypes::NodeGenericFnValue: return "GenericFnValue";
            case NodeTypes::NodeNew: return "New";
            case NodeTypes::NodeTypeOf: return "TypeOf";
            case NodeTypes::NodeMod: return "Mod";
            case NodeTypes::NodeSizeOf: return "SizeOf";
            case NodeTypes::NodePtr: return "Ptr";
            case NodeTypes::NodeVariableDeclaration: return "VarDecl";
            case NodeTypes::NodeFunctionDeclaration: return "FnDecl";
            case NodeTypes::NodeStructDeclaration: return "StructDecl";
            case NodeTypes::NodeEnumDeclaration: return "EnumDecl";
            case NodeTypes::NodeStructLiteral: return "StructLiteral";
            case NodeTypes::NodeUnaryPostfixIncrement: return "Postfix++";
            case NodeTypes::NodeUnaryPostfixDecrement: return "Postfix--";
            case NodeTypes::NodePostfixUnwrap: return "PostfixUnwrap";
            case NodeTypes::NodeUnaryPrefixIncrement: return "Prefix++";
            case NodeTypes::NodeUnaryPrefixDecrement: return "Prefix--";
            case NodeTypes::NodeAssert: return "Assert";
            case NodeTypes::NodeExit: return "Exit";
            case NodeTypes::NodeAppend: return "Append";
            case NodeTypes::NodeReserve: return "Reserve";
            default: return String("T") + std::to_string(static_cast<int>(t));
        }
    }

    // C++-РІС‹СЂР°Р¶РµРЅРёРµ, РґР°СЋС‰РµРµ СЃС‚СЂРѕРєРѕРІРѕРµ РёРјСЏ С‚РёРїР° (РґР»СЏ СЂРµРёС„Р°Р№ С‚РёРїР° РєР°Рє Р·РЅР°С‡РµРЅРёСЏ).
    // P2-14: имя объявленного типа как строка Lumen (для сигнатуры typeof(fn)).
    static String literalFlag(Node* expr) {
        long long ignored;
        return lumen_rules::integerLiteral(expr, ignored) ? ", true" : ", false";
    }

    String returnValue(Node* expr) {
        String val = "rt::value_of(" + emitExpr(expr) + ")";
        if (!curFnDecl || !curFnDecl->return_type || curReturnsRef) return val;
        return "rt::checked(" + val + ", " + quote(declaredTypeName(curFnDecl->return_type)) + literalFlag(expr) + ")";
    }

    static String declaredTypeName(Node* t) {
        for (;;) {
            if (!t) return "any";
            if (t->type == NodeTypes::NodeScope) {
                t = static_cast<struct NodeScope*>(t)->node;
                continue;
            }
            Node* m = unwrapMod(t);
            if (m != t) { t = m; continue; }
            break;
        }
        if (t->type == NodeTypes::NodeVariable)
            return static_cast<struct NodeVariable*>(t)->name;
        if (t->type == NodeTypes::NodeUnaryNegation && static_cast<struct NodeUnaryNegation*>(t)->token.value == "?")
            return declaredTypeName(static_cast<struct NodeUnaryNegation*>(t)->node) + " | Null";
        if (t->type == NodeTypes::NodeUnaryDereference)
            return String("*(") + declaredTypeName(static_cast<struct NodeUnaryDereference*>(t)->node) + ")";
        if (t->type == NodeTypes::NodeNull) return "Null";
        if (t->type == NodeTypes::NodeBinaryBitwiseOr) {
            auto* b = static_cast<struct NodeBinaryBitwiseOr*>(t);
            return declaredTypeName(b->l_node) + " | " + declaredTypeName(b->r_node);
        }
        if (t->type == NodeTypes::NodeArrayType) {
            auto* at = static_cast<struct NodeArrayType*>(t);
            String s = "Array[" + declaredTypeName(at->element_type);
            // Фиксированная длина — часть имени типа, как и в Type::toString().
            if (at->count && at->count->type == NodeTypes::NodeNumber) {
                auto* num = static_cast<struct NodeNumber*>(at->count);
                if (num->is_integer) s += String(", ") + std::to_string(num->int_value);
            }
            return s + "]";
        }
        if (t->type == NodeTypes::NodeTupleType) {
            auto* tt = static_cast<struct NodeTupleType*>(t);
            String s = "Tuple[";
            for (size_t i = 0; i < tt->types.size(); ++i) {
                if (i) s += ", ";
                s += declaredTypeName(tt->types[i]);
            }
            return s + "]";
        }
        if (t->type == NodeTypes::NodeFunctionType) {
            auto* ft = static_cast<struct NodeFunctionType*>(t);
            String s = "(Function[";
            for (size_t i = 0; i < ft->generics.size(); ++i) {
                if (i) s += ", ";
                s += declaredTypeName(ft->generics[i]);
            }
            s += "](";
            for (size_t i = 0; i < ft->params.size(); ++i) {
                if (i) s += ", ";
                s += declaredTypeName(ft->params[i]);
            }
            return s + ") -> " + declaredTypeName(ft->return_type) + ")";
        }
        return "any";
    }

    String functionSignature(struct NodeFunctionDeclaration* fn) {
        String s = "(Function[](";
        if (fn) {
            for (size_t i = 0; i < fn->params.size(); ++i) {
                if (i) s += ", ";
                s += declaredTypeName(fn->params[i].type);
            }
            s += ") -> " + (fn->return_type ? declaredTypeName(fn->return_type) : "<unknown>") + ")";
        } else {
            s += ") -> <unknown>)";
        }
        return s;
    }

    static String typeText(Node* n) {
        // Один источник имени типа для type-литералов и сигнатур: раньше любые
        // вложенные типы (юнионы, Array/Tuple) превращались в "?type"/"any".
        return quote(declaredTypeName(n));
    }

    // ------------------- С„СѓРЅРєС†РёРё -------------------

    // РіСЂСѓР±С‹Р№ СЃС‚Р°С‚РёС‡РµСЃРєРёР№ С‚РµРі РІС‹СЂР°Р¶РµРЅРёСЏ вЂ” РґР»СЏ СЂР°Р·СЂРµС€РµРЅРёСЏ РїРµСЂРµРіСЂСѓР·РѕРє
    static String exprTag(Node* n) {
        if (!n) return "unknown";
        switch (n->type) {
            case NodeTypes::NodeScope:
                return exprTag(static_cast<struct NodeScope*>(n)->node);
            case NodeTypes::NodeNumber: {
                auto* num = static_cast<struct NodeNumber*>(n);
                return num->is_integer ? String("i64") : String("f64");
            }
            case NodeTypes::NodeString:  return static_cast<struct NodeString*>(n)->is_char ? "char" : "str";
            case NodeTypes::NodeBool:    return "bool";
            case NodeTypes::NodeNull:    return "null";
            default:                     return "unknown";
        }
    }

    // С‚РµРі РѕР±СЉСЏРІР»РµРЅРЅРѕРіРѕ С‚РёРїР° РїР°СЂР°РјРµС‚СЂР°; "generic" вЂ” РёРјСЏ РёР· generic-СЃРїРёСЃРєР° С„СѓРЅРєС†РёРё
    static bool primitiveUnion(Node* n) {
        n = lumen_rules::unwrap(n);
        if (!n) return false;
        if (n->type == NodeBinaryBitwiseOr) {
            auto* u = static_cast<struct NodeBinaryBitwiseOr*>(n);
            return primitiveUnion(u->l_node) && primitiveUnion(u->r_node);
        }
        return isBaseTag(declaredTypeName(n));
    }

    static String paramTag(const FuncArg& a, struct NodeFunctionDeclaration* fn) {
        Node* t = a.type;
        while (t && t->type == NodeTypes::NodeScope)
            t = static_cast<struct NodeScope*>(t)->node;
        if (t && t->type == NodeBinaryBitwiseOr && primitiveUnion(t)) return declaredTypeName(t);
        if (!t || t->type != NodeTypes::NodeVariable) return "unknown";
        String tn = static_cast<struct NodeVariable*>(t)->name;
        for (auto& g : fn->generics)
            if (g.name == tn) return "generic";
        // auto / any вЂ” РїСЂРёРЅРёРјР°СЋС‚ Р·РЅР°С‡РµРЅРёРµ Р»СЋР±РѕРіРѕ С‚РёРїР°
        if (tn == "auto" || tn == "any") return "generic";
        return tn;
    }

    String mangledDunderTag(const FuncArg& a, struct NodeFunctionDeclaration* fn,
                            struct NodeStructDeclaration* st) {
        Node* t = a.type;
        while (t && t->type == NodeTypes::NodeScope)
            t = static_cast<struct NodeScope*>(t)->node;
        if (t && t->type == NodeBinaryBitwiseOr && primitiveUnion(t)) return declaredTypeName(t);
        if (!t || t->type != NodeTypes::NodeVariable) return "unknown";
        String tn = static_cast<struct NodeVariable*>(t)->name;
        // generic-РїР°СЂР°РјРµС‚СЂ РјРѕР¶РµС‚ РїСЂРёРЅР°РґР»РµР¶Р°С‚СЊ С„СѓРЅРєС†РёРё РР›Р СЃС‚СЂСѓРєС‚СѓСЂРµ (Ref[T].__assign__(self, T))
        for (auto& g : fn->generics)   if (g.name == tn) return "generic";
        if (st) for (auto& g : st->generics) if (g.name == tn) return "generic";
        if (tn == "auto" || tn == "any") return "generic";
        return tn;
    }

    // Базовые (листовые) типы языка: единственные теги, для которых несовпадение
    // с тегом аргумента точно означает «другая перегрузка». Всё остальное (union-типы
    // вроде Numeric, составные `Pair[i64]`, `ref T`, `auto`) в строковом виде не
    // разбирается, поэтому такие параметры здесь не отсекаются.
    static bool isBaseTag(const String& t) {
        static const char* kBase[] = {
            "i8", "i16", "i32", "i64", "f16", "f32", "f64",
            "bool", "char", "str", "byte", "Null", "Type", "Namespace", "Fn", "void"
        };
        for (const char* b : kBase) if (t == b) return true;
        return false;
    }

    // Группы Numeric/Integer/Float не хардкодим: их раскрывает настоящий
    // TypeSystem (см. compiler/core/TypeSystem.cpp), а этот fallback сознательно
    // оставлен только для мест без решения анализатора (-noanalize, тело
    // невызванной функции) и отвечает «в принципе подходит ли», а не «точное ли
    // совпадение». Неизвестные/составные теги считаются кандидатом с низким
    // приоритетом; точное совпадение по-прежнему выигрывает по скорингу.
    bool argCompatible(const String& at, const String& pt, Node* origin, bool ref) const {
        long long value = 0;
        bool literal = lumen_rules::integerLiteral(origin, value);
        if (!ref && lumen_rules::numeric(at.to_utf8(), pt.to_utf8(), literal, value)) return true;
        if (pt == "generic") return true;
        if (at == "unknown" || pt == "unknown") return true;
        if (at == pt) return true;
        return !isBaseTag(pt);
    }

    // Решение deep-анализатора для конкретного узла вызова -> FnSig с тем же
    // узлом объявления. null, если анализатор этот вызов не разбирал.
    FnSig* sigFromResolvedCall(Node* call) const {
        if (!resolved_calls || !call) return nullptr;
        auto rit = resolved_calls->find(call);
        if (rit == resolved_calls->end()) return nullptr;
        for (auto& reg : fnRegistry)
            for (const FnSig& sig : reg.second)
                if (sig.node == rit->second)
                    return const_cast<FnSig*>(&sig);
        for (auto& reg : instanceRegistry)
            for (const FnSig& sig : reg.second)
                if (sig.node == rit->second)
                    return const_cast<FnSig*>(&sig);
        return nullptr;
    }

    // выбор перегрузки по аргументам и типам; детали закоплены в buildCall
    FnSig* resolveForCall(const String& name, const std::vector<Node*>& args, Node* call = nullptr) {
        if (FnSig* decided = sigFromResolvedCall(call)) return decided;
        auto it = fnRegistry.find(name);
        if (it == fnRegistry.end()) return nullptr;
        std::vector<CallArgMeta> metas = buildCallArgMetas(args);
        FnSig* best = nullptr;
        int bestScore = -1;
        for (auto& sig : it->second) {
            struct NodeFunctionDeclaration* fn = sig.node;
            std::vector<String> pnames;
            pnames.reserve(fn->params.size());
            for (const FuncArg& p : fn->params) pnames.push_back(p.name);
            // `:<name, ...>` жёстко выбирает перегрузку. Синтезированная
            // обёртка value-позиции несёт тот же селектор.
            auto* callNode = (call && call->type == NodeTypes::NodeFunctionCall)
                ? static_cast<struct NodeFunctionCall*>(call) : nullptr;
            if (callNode && !callNode->param_names.empty()
                && pnames != callNode->param_names) continue;
            std::vector<int> afp;
            if (!placeCallArgs(pnames, metas, afp)) continue;
            bool missingOk = true;
            for (size_t j = 0; j < fn->params.size() && missingOk; ++j)
                if (afp[j] < 0 && !fn->params[j].default_value) missingOk = false;
            if (!missingOk) continue;
            int score = 0;
            bool ok = true;
            for (size_t j = 0; j < fn->params.size() && ok; ++j) {
                int ai = afp[j];
                if (ai < 0) continue;
                String pt = paramTag(fn->params[j], fn);
                String at = exprTag(callArgValueNode(args[ai]));
                if (!argCompatible(at, pt, callArgValueNode(args[ai]), argIsRef(fn->params[j]))) { ok = false; break; }
                score += (pt == "generic") ? 1 : 3;
                if (at == pt) score += 2;
            }
            if (!ok) continue;
            for (size_t j = 0; j < fn->params.size(); ++j)
                if (afp[j] < 0)
                    score += (paramTag(fn->params[j], fn) == "generic") ? 1 : 2;
            if (score > bestScore) { bestScore = score; best = &sig; }
        }
        return best;
    }

    // РІС‹Р±РѕСЂ РїРµСЂРµРіСЂСѓР·РєРё РјРµС‚РѕРґР° (params[0] = self/recv; args РЈР–Р• Р±РµР· self)
    FnSig* resolveForMethod(const String& name, const std::vector<Node*>& args, Node* call = nullptr) {
        if (FnSig* decided = sigFromResolvedCall(call)) return decided;
        auto it = instanceRegistry.find(name);
        if (it == instanceRegistry.end()) return nullptr;
        std::vector<CallArgMeta> metas = buildCallArgMetas(args);
        metas.insert(metas.begin(), CallArgMeta());   // ресивер = позиционный слот self
        FnSig* best = nullptr;
        int bestScore = -1;
        for (auto& sig : it->second) {
            struct NodeFunctionDeclaration* fn = sig.node;
            std::vector<String> pnames;
            pnames.reserve(fn->params.size());
            for (const FuncArg& p : fn->params) pnames.push_back(p.name);
            std::vector<int> afp;
            if (!placeCallArgs(pnames, metas, afp)) continue;
            bool missingOk = true;
            for (size_t j = 0; j < fn->params.size() && missingOk; ++j)
                if (afp[j] < 0 && !fn->params[j].default_value) missingOk = false;
            if (!missingOk) continue;
            int score = 0;
            bool ok = true;
            for (size_t j = 1; j < fn->params.size() && ok; ++j) {   // self не скорим
                int ai = afp[j];
                if (ai < 0 || ai == 0) continue;   // дефолт / ресивер
                String pt = paramTag(fn->params[j], fn);
                String at = exprTag(callArgValueNode(args[ai - 1]));
                if (!argCompatible(at, pt, callArgValueNode(args[ai - 1]), argIsRef(fn->params[j]))) { ok = false; break; }
                score += (pt == "generic") ? 1 : 3;
                if (at == pt) score += 2;
            }
            if (!ok) continue;
            for (size_t j = 1; j < fn->params.size(); ++j)
                if (afp[j] < 0)
                    score += (paramTag(fn->params[j], fn) == "generic") ? 1 : 2;
            if (score > bestScore) { bestScore = score; best = &sig; }
        }
        return best;
    }

    // СЌРјРёСЃСЃРёСЏ РІС‹Р·РѕРІР° С„СѓРЅРєС†РёРё/С„СѓРЅРєС†РёРё-Р·РЅР°С‡РµРЅРёСЏ/РјРµС‚РѕРґР°/scope-РІС‹Р·РѕРІР°
    // Ресивер-тип-параметр: конкретная структура на этапе кодогенерации неизвестна,
    // поэтому вызов x.method() нельзя запекать в один mf_*_метод — иначе все
    // instantiations получают тело последней найденной структуры. Такие вызовы
    // уходят в rt::method_dispatch и резолвятся по типу значения в рантайме.
    //   recvDynVar  — ресивер- переменная типа-генерика (x: T, x: any, generic-значение)
    //   recvDynField— ресивер self.<field>, поле generic-структуры (self.v в struct[T] Box)
    bool recvDynVar = false;
    bool recvDynField = false;
    void classifyRecv(Node* recv) {
        recvDynVar = recvDynField = false;
        if (!recv) return;
        Node* r = recv;
        while (r && r->type == NodeTypes::NodeScope)
            r = static_cast<struct NodeScope*>(r)->node;
        if (!r) return;
        if (r->type == NodeTypes::NodeVariable) {
            const String& nm = static_cast<struct NodeVariable*>(r)->name;
            if (curGenericVars.count(nm)) { recvDynVar = true; return; }
            if (!curFnDecl) return;
            for (const FuncArg& p : curFnDecl->params)
                if (p.name == nm) { recvDynVar = (paramTag(p, curFnDecl) == "generic"); return; }
            return;
        }
        // self.<field>: тип поля = параметр типа текущей структуры
        if (r->type != NodeTypes::NodeMemberAccess) return;
        if (curStructOwner.empty() || !curFnDecl || curFnDecl->params.empty()) return;
        auto* ma = static_cast<struct NodeMemberAccess*>(r);
        Node* base = ma->l_node;
        while (base && base->type == NodeTypes::NodeScope)
            base = static_cast<struct NodeScope*>(base)->node;
        Node* fld = ma->r_node;
        while (fld && fld->type == NodeTypes::NodeScope)
            fld = static_cast<struct NodeScope*>(fld)->node;
        if (!base || base->type != NodeTypes::NodeVariable) return;
        if (!fld || fld->type != NodeTypes::NodeVariable) return;
        if (static_cast<struct NodeVariable*>(base)->name != curFnDecl->params[0].name) return;
        auto git = structGenericField.find(curStructOwner);
        if (git == structGenericField.end()) return;
        const String& fname = static_cast<struct NodeVariable*>(fld)->name;
        for (const auto& kv : git->second)
            if (kv.second == fname) { recvDynField = true; return; }
    }

    String buildCall(struct NodeFunctionCall* n) {
        Node* callee = n->callee;
        while (callee && callee->type == NodeTypes::NodeScope)
            callee = static_cast<struct NodeScope*>(callee)->node;
        if (callee && callee->type == NodeTypes::NodeFunctionCall) {
            // С†РµРїРѕС‡РµС‡РЅС‹Р№ РІС‹Р·РѕРІ: f(...)(...) вЂ” Р·РЅР°С‡РµРЅРёРµ РІС‹Р·РѕРІР° СЃРЅРѕРІР° РІС‹Р·С‹РІР°РµРј РґРёРЅР°РјРёС‡РµСЃРєРё
            String args = argVectorText(n->args);
            return "rt::call(" + emitExpr(callee) + ", " + envVar()
                 + ", std::vector<rt::Box>{" + args + "})";
        }
        if (callee && callee->type == NodeTypes::NodeVariable) {
            String name = static_cast<struct NodeVariable*>(callee)->name;
            bool isParam = false;
            for (const String& p : curParms) if (p == name) { isParam = true; break; }
            // Тип структуры вызван как функция: `Number(20)` -> статический
            // __call__ этой структуры. Имени типа нет в fnRegistry (это не
            // функция), поэтому ниже сработала бы ветка rt::call по ЗНАЧЕНИЮ
            // типа — такой вызов всегда возвращает null. Решение deep-анализатора
            // уже указывает на нужную перегрузку __call__, сверяемся с ней.
            if (!isParam) {
                // A computed argument may select a different union arm on each call.
                auto overloads = fnRegistry.find(name + "::__call__");
                if (overloads != fnRegistry.end() && overloads->second.size() > 1 && n->args.size() == 1) {
                    bool unions = true;
                    for (auto& sig : overloads->second) {
                        auto& params = sig.node->params;
                        if (params.size() != 1 || argIsRef(params.front()) || !params.front().type ||
                            params.front().type->type != NodeBinaryBitwiseOr || !primitiveUnion(params.front().type)) unions = false;
                    }
                    if (unions)
                        return "rt::static_call(" + envVar() + ", rt::Box::typ(" + quote(name) + "), "
                             + quote("__call__") + ", std::vector<rt::Box>{" + argVectorText(n->args, overloads->second.front().node) + "})";
                }
                if (FnSig* decided = sigFromResolvedCall(n)) {
                    FnSig* tsig = resolveForCall(name + "::__call__", n->args, nullptr);
                    if (tsig && tsig->node == decided->node) {
                        String targs = argVectorText(n->args, tsig->node);
                        String tgh = genericHiddenArgs(tsig->node, n);
                        String tal = targs.empty() ? tgh : (tgh.empty() ? targs : targs + ", " + tgh);
                        return tsig->cpp + "(rt::Ctx(&rt::g_ctx), std::vector<rt::Box>{" + tal + "})";
                    }
                }
            }
            // Имя структуры, вызванное как функция: `Ok(...)` / `Ok:[T](...)` —
            // статический __call__. Без этого попадаем в ветку "переменная хранит
            // функцию" и эмитим rt::call(ctx.get("Ok"),...), а T_STRUCTTYPE не
            // вызываем в rt::call => null.
            if (!isParam) {
                String structKey = name;
                if (structStaticMethods.count(structKey) == 0 && structFields.count(structKey) == 0
                    && structGenerics.count(structKey) == 0 && !curNs.empty()) {
                    String q = curNs + "::" + name;
                    if (structStaticMethods.count(q) || structFields.count(q) || structGenerics.count(q))
                        structKey = q;
                }
                bool knownStruct = structStaticMethods.count(structKey) || structFields.count(structKey)
                                || structGenerics.count(structKey);
                if (knownStruct) {
                    FnSig* csig = resolveForCall(structKey + "::__call__", n->args, n);
                    if (csig) {
                        String cargs = argVectorText(n->args, csig->node);
                        String cgh = genericHiddenArgs(csig->node, n);
                        String cal = cargs.empty() ? cgh : (cgh.empty() ? cargs : cargs + ", " + cgh);
                        return csig->cpp + "(rt::Ctx(&rt::g_ctx), std::vector<rt::Box>{" + cal + "})";
                    }
                    String cargs = argVectorText(n->args);
                    return "rt::static_call(" + envVar() + ", rt::Box::typ(" + quote(structKey) + "), "
                         + quote("__call__") + ", std::vector<rt::Box>{" + cargs + "})";
                }
            }
            // РІС‹Р·РѕРІ С‡РµСЂРµР· РїРµСЂРµРјРµРЅРЅСѓСЋ, С…СЂР°РЅСЏС‰СѓСЋ С„СѓРЅРєС†РёСЋ-Р·РЅР°С‡РµРЅРёРµ (let f = fn_name)
            if (!isParam && fnRegistry.find(name) == fnRegistry.end()
                && (curNs.empty() || fnRegistry.find(curNs + "::" + name) == fnRegistry.end())) {
                String args = argVectorText(n->args);
                return "rt::call(" + envVar() + ".get(" + quote(name) + "), "
                     + envVar() + ", std::vector<rt::Box>{" + args + "})";
            }
            // РїР°СЂР°РјРµС‚СЂ С„СѓРЅРєС†РёРѕРЅР°Р»СЊРЅРѕРіРѕ С‚РёРїР°: РІС‹Р·С‹РІР°РµРј Р·РЅР°С‡РµРЅРёРµ (Func[...]) РґРёРЅР°РјРёС‡РµСЃРєРё
            if (isParam) {
                String args = argVectorText(n->args);
                return "rt::call(" + emitExpr(callee) + ", "
                     + envVar() + ", std::vector<rt::Box>{" + args + "})";
            }
            FnSig* sig = nullptr;
            if (!isParam) {
                sig = resolveForCall(name, n->args, n);
                // соседняя функция namespace, вызванная голым именем из ns-функции
                // (Geometry::centroid вызывает sum_all(vs)): в реестре она лежит как "Ns::name"
                if (!sig && !curNs.empty())
                    sig = resolveForCall(curNs + "::" + name, n->args, n);
            }
            if (!sig) return "";
            String args = argVectorText(n->args, sig->node);
            String gh = genericHiddenArgs(sig->node, n);
            String al = args.empty() ? gh : (gh.empty() ? args : args + ", " + gh);
            return sig->cpp + "(rt::Ctx(&rt::g_ctx), std::vector<rt::Box>{" + al + "})";
        }
        if (callee && callee->type == NodeTypes::NodeMemberAccess) {
            auto* ma = static_cast<struct NodeMemberAccess*>(callee);
            Node* mr = ma->r_node;
            while (mr && mr->type == NodeTypes::NodeScope)
                mr = static_cast<struct NodeScope*>(mr)->node;
            String method;
            if (mr && mr->type == NodeTypes::NodeVariable)
                method = static_cast<struct NodeVariable*>(mr)->name;
            FnSig* sig = resolveForMethod(method, n->args, n);
            if (!sig) {
                // P1-9: нет метода с таким именем — пробуем Func-поле. Вызываем
                // сохранённое значение динамически, как `let g = s.op; g(...)`.
                String args = argVectorText(n->args);
                return "rt::call(" + emitExpr(ma) + ", " + envVar()
                     + ", std::vector<rt::Box>{" + args + "})";
            }
            // Р°СЂРіСѓРјРµРЅС‚С‹ РјРµС‚РѕРґР°: recv РІСЃРµРіРґР° РїРµСЂРІС‹Р№; РґР°Р»РµРµ вЂ” СЏРІРЅС‹Рµ Р°СЂРіСѓРјРµРЅС‚С‹ + РґРµС„РѕР»С‚С‹
            struct NodeFunctionDeclaration* fn = sig->node;
            String recv = emitExpr(ma->l_node);
            classifyRecv(ma->l_node);
            bool dynRecv = recvDynVar || recvDynField;
            // ref self: ресивер оборачиваем в живой алиас (как ref-аргумент в argVectorText), чтобы
            // self внутри метода был T_REF на ячейку ресивера, а &self указывал на неё же.
            if (!fn->params.empty() && argIsRef(fn->params[0])) {
                Node* rl = ma->l_node;
                while (rl && rl->type == NodeTypes::NodeScope)
                    rl = static_cast<struct NodeScope*>(rl)->node;
                if (rl && rl->type == NodeTypes::NodeVariable) {
                    String rnm = static_cast<struct NodeVariable*>(rl)->name;
                    if (isCurRef(rnm)) {
                        recv = rnm;  // C++-локальная ref-переменная (уже T_REF)
                    } else if (isRefVar(rnm)) {
                        recv = envVar() + ".get(" + quote(rnm) + ")"; // ref-ячейка в env (уже T_REF)
                    } else {
                        recv = "rt::Box::rref(rt::refcell_ptr(" + envVar() + ".get(" + quote(rnm) + ")))";
                    }
                } else if (rl) {
                    String al = refSourceAlias(rl);
                    if (!al.empty()) recv = al;
                }
            }
            // ref self для тип-параметра- переменной: ресивер — C++-локаль
            // (rt::Box x = args_[0]), а не ячейка в env, поэтому алиас строим прямо
            // на неё. Для self.<field> ресивер уже собран выше как живой refpath.
            if (recvDynVar && !fn->params.empty() && argIsRef(fn->params[0]))
                recv = "rt::Box::rref(rt::refcell_ptr(" + emitExpr(ma->l_node) + "))";
            std::vector<String> parts;
            parts.push_back(recv);             // self всегда первый
            std::vector<CallArgMeta> mmetas = buildCallArgMetas(n->args);
            mmetas.insert(mmetas.begin(), CallArgMeta());   // ресивер = слот self
            std::vector<String> mpnames;
            mpnames.reserve(fn->params.size());
            for (const FuncArg& p : fn->params) mpnames.push_back(p.name);
            std::vector<int> mafp;
            if (placeCallArgs(mpnames, mmetas, mafp)) {
                for (size_t j = 1; j < fn->params.size(); ++j) {
                    if (mafp[j] >= 0) {
                        if (mafp[j] == 0) continue;   // ресивер уже добавлен
                        parts.push_back(emitExpr(callArgValueNode(n->args[mafp[j] - 1])));
                    } else if (fn->params[j].default_value) {
                        parts.push_back(emitExpr(fn->params[j].default_value));
                    }
                }
            } else {
                for (auto* a : n->args)
                    parts.push_back(emitExpr(callArgValueNode(a)));
                for (size_t i = n->args.size() + 1; i < fn->params.size(); ++i)
                    if (fn->params[i].default_value)
                        parts.push_back(emitExpr(fn->params[i].default_value));
            }
            String argsStr;
            for (size_t i = 0; i < parts.size(); ++i) {
                if (i) argsStr += ", ";
                argsStr += parts[i];
            }
            String gh = genericHiddenArgs(fn, n);
            if (!gh.empty()) {
                if (!argsStr.empty()) argsStr += ", ";
                argsStr += gh;
            }
            if (dynRecv)
                return "rt::method_dispatch(rt::g_ctx, " + quote(method)
                     + ", std::vector<rt::Box>{" + argsStr + "}, "
                     + String(std::to_string(fn->params.size())) + ")";
            return sig->cpp + "(rt::Ctx(&rt::g_ctx), std::vector<rt::Box>{" + argsStr + "})";
        }
        if (callee && callee->type == NodeTypes::NodeBinaryScopeResolution) {
            auto* sr = static_cast<struct NodeBinaryScopeResolution*>(callee);
            Node* l = sr->l_node;
            while (l && l->type == NodeTypes::NodeScope)
                l = static_cast<struct NodeScope*>(l)->node;
            Node* r = sr->r_node;
            while (r && r->type == NodeTypes::NodeScope)
                r = static_cast<struct NodeScope*>(r)->node;
            String lname, rname;
            if (l && l->type == NodeTypes::NodeVariable)
                lname = static_cast<struct NodeVariable*>(l)->name;
            if (r && r->type == NodeTypes::NodeVariable)
                rname = static_cast<struct NodeVariable*>(r)->name;
            String key = lname + "::" + rname;
            FnSig* sig = resolveForCall(key, n->args, n);
            bool structStatic = structStaticMethods.find(lname) != structStaticMethods.end();
            if (!sig) {
                // Try full qualified nested scope lookup (A::B::v) before dynamic fallback.
                String q = scopeLeftName(sr);
                size_t sep = q.rfind("::");
                if (sep != (size_t)-1) {
                    String qname = q.substr(sep + 2);
                    String qscope = q.substr(0, sep);
                    FnSig* qsig = resolveForCall(q, n->args, n);
                    bool qStructStatic = structStaticMethods.find(qscope) != structStaticMethods.end();
                    if (qsig && !qStructStatic) {
                        String args2 = argVectorText(n->args, qsig->node);
                        String gh2 = genericHiddenArgs(qsig->node, n);
                        String al2 = args2.empty() ? gh2 : (gh2.empty() ? args2 : args2 + ", " + gh2);
                        return qsig->cpp + "(rt::Ctx(&rt::g_ctx), std::vector<rt::Box>{" + al2 + "})";
                    }
                    String args = argVectorText(n->args);
                    // P1-10: левая часть — значение (в т.ч. namespace из функции),
                    // а не обязательно имя типа. scope_call сначала смотрит в значение.
                    return "rt::scope_call(" + envVar() + ", " + emitExpr(sr->l_node) + ", "
                         + quote(qname) + ", std::vector<rt::Box>{" + args + "})";
                }
                if (rname.empty()) return "";
                String args = argVectorText(n->args);
                if (structStatic)
                    return "rt::static_call(" + envVar() + ", rt::Box::typ(" + quote(lname) + "), "
                         + quote(rname) + ", std::vector<rt::Box>{" + args + "})";
                return "rt::scope_call(" + envVar() + ", " + emitExpr(sr->l_node) + ", "
                     + quote(rname) + ", std::vector<rt::Box>{" + args + "})";
            }
            if (structStatic) {
                String args = argVectorText(n->args);
                return "rt::static_call(" + envVar() + ", rt::Box::typ(" + quote(lname) + "), "
                     + quote(rname) + ", std::vector<rt::Box>{" + args + "})";
            }
            String args = argVectorText(n->args, sig->node);
            String gh = genericHiddenArgs(sig->node, n);
            String al = args.empty() ? gh : (gh.empty() ? args : args + ", " + gh);
            return sig->cpp + "(rt::Ctx(&rt::g_ctx), std::vector<rt::Box>{" + al + "})";
        }
        // Динамический вызов значения (объект-литерал {Test{a:10}()}, лямбда
        // как выражение): rt::call сам находит __call__ по типу значения.
        String args = argVectorText(n->args);
        return "rt::call(" + emitExpr(callee) + ", " + envVar()
             + ", std::vector<rt::Box>{" + args + "})";
    }

    String argVectorText(const std::vector<Node*>& args, struct NodeFunctionDeclaration* fn = nullptr) {
        String s;
        std::vector<Node*> filled;
        if (fn) {
            // Раскладываем фактические аргументы (в т.ч. именованные) по параметрам
            // выбранного кандидата и заполняем дефолтами пропущенные слоты.
            std::vector<String> pnames;
            pnames.reserve(fn->params.size());
            for (const FuncArg& p : fn->params) pnames.push_back(p.name);
            std::vector<CallArgMeta> metas = buildCallArgMetas(args);
            std::vector<int> afp;
            if (placeCallArgs(pnames, metas, afp)) {
                filled.resize(fn->params.size(), nullptr);
                for (size_t j = 0; j < fn->params.size(); ++j) {
                    if (afp[j] >= 0) filled[j] = callArgValueNode(args[afp[j]]);
                    else if (fn->params[j].default_value) filled[j] = fn->params[j].default_value;
                    else return "";
                }
            } else {
                // Некорректная раскладка уже заблокирована интерпретатором
                filled = args;
                for (size_t i = filled.size(); i < fn->params.size(); ++i)
                    if (fn->params[i].default_value) filled.push_back(fn->params[i].default_value);
            }
        } else {
            filled = args;
        }
        for (size_t i = 0; i < filled.size(); ++i) {
            if (i) s += ", ";
            Node* a = callArgValueNode(filled[i]);
            while (a && a->type == NodeTypes::NodeScope)
                a = static_cast<struct NodeScope*>(a)->node;
            // ref-параметр: если аргумент — lvalue-переменная, оборачиваем в rref(refcell_ptr(...)).
            // Для динамического вызова (fn == nullptr) оборачиваем ВСЕ переменные-аргументы:
            // преамбула каллируемого снимает rref с value-параметров (копия), а ref-параметры
            // получают живую ячейку — write-back к вызывающему (как в интерпретаторе).
            bool want_ref = (fn != nullptr) && (i < fn->params.size()) && argIsRef(fn->params[i]);
            if (!fn) want_ref = true;
            if (want_ref && a && a->type == NodeTypes::NodeVariable) {
                String nm = static_cast<struct NodeVariable*>(a)->name;
                // Модификаторы объявления аргумента едут в rt::Box::mods:
                // `mod(refParam, const)` должен видеть const-аргумент, а не
                // модификаторы самого ref-параметра.
                String ae;
                if (isCurRef(nm)) {
                    ae = nm;  // C++-локальная ref-переменная (уже T_REF)
                } else if (isRefVar(nm)) {
                    ae = envVar() + ".get(" + quote(nm) + ")"; // ref-ячейка в env (уже T_REF)
                } else if (isParam(nm)) {
                    ae = "rt::Box::rref(rt::refcell_ptr(" + nm + "))";   // C++-локаль
                } else {
                    auto fit = fnRegistry.find(nm);
                    if (fit != fnRegistry.end() && !fit->second.empty()) {
                        String fnv;
                        if (fit->second.size() == 1)
                            fnv = "rt::Box::fn(&" + fit->second[0].cpp + ", "
                                + quote(functionSignature(fit->second[0].node)) + ")";
                        else {
                            fnv = "rt::Box::fn_ovbox(std::vector<std::pair<std::vector<std::string>, rt::FnPtr>>{";
                            for (size_t i2 = 0; i2 < fit->second.size(); ++i2) {
                                if (i2) fnv += ", ";
                                fnv += "{std::vector<std::string>{";
                                struct NodeFunctionDeclaration* f2 = fit->second[i2].node;
                                for (size_t pi = 0; pi < f2->params.size(); ++pi) {
                                    if (pi) fnv += ", ";
                                    fnv += quote(mangledDunderTag(f2->params[pi], f2, nullptr));
                                }
                                fnv += "}, &" + fit->second[i2].cpp + "}";
                            }
                            fnv += "}, " + quote(functionSignature(fit->second[0].node)) + ")";
                        }
                        if (fn) ae = "rt::Box::refcell(" + fnv + ")";
                        else ae = fnv;
                    } else {
                        ae = "rt::Box::rref(rt::refcell_ptr(" + envVar() + ".get(" + quote(nm) + ")))";
                    }
                }
                long long mbits = 0;
                if (isCurRef(nm)) {
                    // Транзитивность: ref-параметр уже несёт биты аргумента.
                    mbits = 0; // не перезаписываем его Box
                } else if (isRefVar(nm)) {
                    mbits = modBit(String(U"ref"));
                    auto it = varModBits.find(nm);
                    if (it != varModBits.end()) mbits |= it->second;
                } else {
                    auto it = varModBits.find(nm);
                    if (it != varModBits.end()) mbits = it->second;
                }
                if (mbits) ae = "rt::refmods(" + ae + ", " + std::to_string(mbits) + "LL)";
                if (!isCurRef(nm)) {
                    // Объявленный тип аргумента (не параметра `any`) едет в
                    // rt::Box::dtype — typeis(refParam) читает его в теле.
                    auto vit = varTypeNames.find(nm);
                    if (vit != varTypeNames.end() && !vit->second.empty())
                        ae = "rt::reftype(" + ae + ", " + quote(vit->second) + ")";
                }
                s += ae;
                continue;
            }
            if (want_ref && a) {
                String al = refSourceAlias(a);
                if (!al.empty()) {
                    long long mbits = memberArgModBits(a);
                    if (mbits) al = "rt::refmods(" + al + ", " + std::to_string(mbits) + "LL)";
                    s += al;
                    continue;
                }
            }
            long long value;
            String val = emitExpr(callArgValueNode(filled[i]));
            if (fn && !want_ref && lumen_rules::integerLiteral(callArgValueNode(filled[i]), value))
                val = "rt::literal_arg(" + val + ")";
            s += val;
        }
        return s;
    }

    // лямбда РєР°Рє Р°РЅРѕРЅРёРјРЅР°СЏ С„СѓРЅРєС†РёСЏ (С„РёРєСЃРёСЂРѕРІР°РЅРЅС‹Р№, РЅРѕ СѓРЅРёРєР°Р»СЊРЅС‹Р№ cpp-РёРјСЏ)
    struct NodeFunctionDeclaration* makeLambdaAsFunction(struct NodeLambda* n, const String& cpp) {
        String name = cpp;   // РёРјСЏ РЅРµ РєРѕРЅС„Р»РёРєС‚СѓРµС‚: СЂРµРіРёСЃС‚СЂ СЃ лямбдаРјРё РѕС‚РґРµР»СЊРЅС‹Р№
        struct NodeFunctionDeclaration* f = new struct NodeFunctionDeclaration(name, {}, n->params, n->return_type, n->body);
        (void)cpp;
        return f;
    }

    // Р»СЏРјР±РґС‹ РІСЃС‚СЂРµС‡Р°СЋС‚СЃСЏ РїРѕ СЃРёРЅС‚Р°РєСЃРёСЃСѓ С‚РѕР»СЊРєРѕ РєР°Рє РёРЅРёС†РёР°Р»РёР·Р°С‚РѕСЂС‹ `let x = lambda ...`
    // (Р·РЅР°С‡РёС‚, РІ value_node РїРµСЂРµРјРµРЅРЅС‹С…). Р РµРіРёСЃС‚СЂРёСЂСѓРµРј Р·Р°СЂР°РЅРµРµ, РґРѕ РїСЂРѕС…РѕРґР° РѕРїСЂРµРґРµР»РµРЅРёР№.
    void collectLambdas() {
        for (auto* node : tree) {
            Node* n = node;
            while (n && n->type == NodeTypes::NodeModifier)
                n = static_cast<struct NodeModifier*>(n)->node;
            if (!n || n->type != NodeTypes::NodeVariableDeclaration) continue;
            Node* v = static_cast<struct NodeVariableDeclaration*>(n)->value_node;
            while (v && v->type == NodeTypes::NodeScope)
                v = static_cast<struct NodeScope*>(v)->node;
            if (v && v->type == NodeTypes::NodeLambda) {
                String cpp = "lf_lambda_" + String(std::to_string(lambdaSeq++));
                struct NodeFunctionDeclaration* f = makeLambdaAsFunction(static_cast<struct NodeLambda*>(v), cpp);
                lambdaMap[v] = FnSig{f, cpp};
            }
        }
    }

    // СЂРµРіРёСЃС‚СЂРёСЂСѓРµРј С„СѓРЅРєС†РёРё (РїСЂРµРїР°СЃСЃ): top-level, static-РјРµС‚РѕРґС‹ СЃС‚СЂСѓРєС‚СѓСЂ, С„СѓРЅРєС†РёРё namespace,
    // Р° С‚Р°РєР¶Рµ instance-РјРµС‚РѕРґС‹ РІ instanceRegistry, enum'С‹ РІ enumMap, ns-РїРµСЂРµРјРµРЅРЅС‹Рµ РІ nsVars
    // Подстановка generic-имён в дереве типа: T -> i64, Array[T] -> Array[i64].
    Node* substituteGenericType(Node* tn, const std::map<String, Node*>& sub) {
        if (!tn) return nullptr;
        switch (tn->type) {
            case NodeTypes::NodeVariable: {
                auto* v = static_cast<struct NodeVariable*>(tn);
                auto it = sub.find(v->name);
                return it != sub.end() ? it->second : tn;
            }
            case NodeTypes::NodeScope:
                return substituteGenericType(static_cast<struct NodeScope*>(tn)->node, sub);
            case NodeTypes::NodeArrayType: {
                auto* a = static_cast<struct NodeArrayType*>(tn);
                Node* el = substituteGenericType(a->element_type, sub);
                if (el == a->element_type) return tn;
                auto* out = new struct NodeArrayType(el, a->count, a->count_token);
                out->items = a->items;
                out->has_body = a->has_body;
                return out;
            }
            case NodeTypes::NodeTupleType: {
                auto* t = static_cast<struct NodeTupleType*>(tn);
                bool changed = false;
                std::vector<Node*> ts;
                for (auto* e : t->types) {
                    Node* s = substituteGenericType(e, sub);
                    changed |= (s != e);
                    ts.push_back(s);
                }
                return changed ? static_cast<struct Node*>(new struct NodeTupleType(ts)) : tn;
            }
            case NodeTypes::NodeFunctionType: {
                auto* f = static_cast<struct NodeFunctionType*>(tn);
                bool changed = false;
                std::vector<Node*> ps;
                for (auto* p : f->params) {
                    Node* s = substituteGenericType(p, sub);
                    changed |= (s != p);
                    ps.push_back(s);
                }
                Node* rt = substituteGenericType(f->return_type, sub);
                changed |= (rt != f->return_type);
                return changed ? static_cast<struct Node*>(new struct NodeFunctionType(f->generics, ps, rt)) : tn;
            }
            default: return tn;
        }
    }

    // `id:[i64]` в value-позиции: синтезируем функцию-обёртку с конкретными
    // типами и телом `ret id:[i64](x);`, кладём её в lambdaMap — generate()
    // сам эмитит forward declaration и definition.
    void registerGenericFnValue(struct NodeGenericFnValue* gv) {
        if (lambdaMap.count(gv)) return;
        Node* base = gv->callee;
        while (base && base->type == NodeTypes::NodeScope)
            base = static_cast<struct NodeScope*>(base)->node;
        if (!base || base->type != NodeTypes::NodeVariable) return;
        String name = static_cast<struct NodeVariable*>(base)->name;
        auto fit = fnRegistry.find(name);
        if (fit == fnRegistry.end() || fit->second.empty()) return;

        FnSig* chosen = nullptr;
        for (auto& sig : fit->second) {
            if (!sig.node || sig.node->generics.size() != gv->generics.size()) continue;
            if (!gv->param_names.empty()) {
                if (sig.node->params.size() != gv->param_names.size()) continue;
                bool match = true;
                for (size_t i = 0; i < gv->param_names.size(); ++i)
                    if (sig.node->params[i].name != gv->param_names[i]) { match = false; break; }
                if (!match) continue;
            }
            chosen = &sig;
            break;
        }
        if (!chosen) return;

        std::map<String, Node*> sub;
        for (size_t gi = 0; gi < gv->generics.size()
                && gi < chosen->node->generics.size(); ++gi)
            sub[chosen->node->generics[gi].name] = gv->generics[gi];

        std::vector<FuncArg> wparams;
        for (const auto& p : chosen->node->params)
            wparams.push_back(FuncArg(p.name, p.modifiers,
                                      substituteGenericType(p.type, sub),
                                      p.default_value));
        Node* wret = substituteGenericType(chosen->node->return_type, sub);

        std::vector<Node*> wargs;
        for (const auto& p : wparams)
            wargs.push_back(new struct NodeVariable(p.name, Token()));
        auto* call = new struct NodeFunctionCall(gv->callee, wargs, gv->generics,
                                                 Token(), Token(), Token(), Token(), Token(),
                                                 gv->param_names, gv->names_open);
        auto* ret = new struct NodeReturn(Token(), call);
        auto* body = new struct NodeStatementsScope({ret});

        String cpp = "lf_gspec_" + cppName(name) + "_" + std::to_string(gspecSeq++);
        auto* wrapper = new struct NodeFunctionDeclaration(cpp, {}, wparams, wret, body);
        String label = "специализация " + name;
        if (!gv->param_names.empty()) {
            label += ":<";
            for (size_t i = 0; i < gv->param_names.size(); ++i) {
                if (i) label += ", ";
                label += gv->param_names[i];
            }
            label += ">";
        }
        label += "[";
        for (size_t i = 0; i < gv->generics.size(); ++i) {
            if (i) label += ", ";
            label += declaredTypeName(gv->generics[i]);
        }
        label += "]";
        lambdaMap[gv] = FnSig{wrapper, cpp, "", "", label};
    }

    // Дочерние узлы выражений: помимо «STRUCTURED» узлов (вызов, return, echo…)
    // специализация может быть спрятана внутри бинарного/унарного выражения —
    // без обхода этих узлов обёртка не регистрируется и emitExpr даёт null.
    template <typename T>
    static void pushBinaryChildren(std::vector<Node*>& out, Node* node) {
        auto* b = static_cast<T*>(node);
        out.push_back(b->l_node);
        out.push_back(b->r_node);
    }

    template <typename T>
    static void pushUnaryChild(std::vector<Node*>& out, Node* node) {
        out.push_back(static_cast<T*>(node)->node);
    }

    // Обход дерева в поисках value-позиционных специализаций.
    void scanGenericFnValues(Node* node) {
        if (!node) return;
        std::vector<Node*> children;
        switch (node->type) {
            case NodeTypes::NodeGenericFnValue: {
                registerGenericFnValue(static_cast<struct NodeGenericFnValue*>(node));
                auto* gv = static_cast<struct NodeGenericFnValue*>(node);
                children.push_back(gv->callee);
                for (auto* g : gv->generics) children.push_back(g);
                break;
            }
            case NodeTypes::NodeScope:
                children.push_back(static_cast<struct NodeScope*>(node)->node); break;
            case NodeTypes::NodeStatementsScope:
                for (auto* c : static_cast<struct NodeStatementsScope*>(node)->nodes) children.push_back(c);
                break;
            case NodeTypes::NodeNamespace:
                children.push_back(static_cast<struct NodeNamespace*>(node)->body); break;
            case NodeTypes::NodeStructDeclaration:
                children.push_back(static_cast<struct NodeStructDeclaration*>(node)->body); break;
            case NodeTypes::NodeModifier:
                children.push_back(static_cast<struct NodeModifier*>(node)->node); break;
            case NodeTypes::NodeVariableDeclaration: {
                auto* v = static_cast<struct NodeVariableDeclaration*>(node);
                children.push_back(v->type_node);
                children.push_back(v->value_node);
                break;
            }
            case NodeTypes::NodeFunctionDeclaration: {
                auto* f = static_cast<struct NodeFunctionDeclaration*>(node);
                for (auto& p : f->params) { children.push_back(p.type); children.push_back(p.default_value); }
                for (auto& g : f->generics) { children.push_back(g.type); children.push_back(g.default_value); }
                children.push_back(f->return_type);
                children.push_back(f->body);
                break;
            }
            case NodeTypes::NodeFunctionCall: {
                auto* c = static_cast<struct NodeFunctionCall*>(node);
                children.push_back(c->callee);
                for (auto* a : c->args) children.push_back(a);
                for (auto* g : c->generics) children.push_back(g);
                break;
            }
            case NodeTypes::NodeArrayAccess: {
                auto* a = static_cast<struct NodeArrayAccess*>(node);
                children.push_back(a->base);
                for (auto* i : a->indices) children.push_back(i);
                break;
            }
            case NodeTypes::NodeArray:
                for (auto* e : static_cast<struct NodeArray*>(node)->elements) children.push_back(e);
                break;
            case NodeTypes::NodeStructLiteral: {
                auto* s = static_cast<struct NodeStructLiteral*>(node);
                children.push_back(s->type_expr);
                for (auto* g : s->generics) children.push_back(g);
                for (auto& in : s->inits) children.push_back(in.value);
                break;
            }
            case NodeTypes::NodeLambda: {
                auto* l = static_cast<struct NodeLambda*>(node);
                for (auto& p : l->params) { children.push_back(p.type); children.push_back(p.default_value); }
                children.push_back(l->return_type);
                children.push_back(l->body);
                break;
            }
            case NodeTypes::NodeIf: {
                auto* i = static_cast<struct NodeIf*>(node);
                children.push_back(i->condition);
                children.push_back(i->then_body);
                children.push_back(i->else_body);
                break;
            }
            case NodeTypes::NodeWhile: {
                auto* w = static_cast<struct NodeWhile*>(node);
                children.push_back(w->condition);
                children.push_back(w->body);
                break;
            }
            case NodeTypes::NodeFor: {
                auto* f = static_cast<struct NodeFor*>(node);
                children.push_back(f->init);
                children.push_back(f->check);
                children.push_back(f->update);
                children.push_back(f->body);
                break;
            }
            case NodeTypes::NodeForEach: {
                auto* f = static_cast<struct NodeForEach*>(node);
                children.push_back(f->decl);
                children.push_back(f->source);
                children.push_back(f->body);
                break;
            }
            case NodeTypes::NodeReturn:
                children.push_back(static_cast<struct NodeReturn*>(node)->expr); break;
            case NodeTypes::NodeOut:
                for (auto* e : static_cast<struct NodeOut*>(node)->exprs) children.push_back(e);
                break;
            case NodeTypes::NodeOutln:
                for (auto* e : static_cast<struct NodeOutln*>(node)->exprs) children.push_back(e);
                break;
            case NodeTypes::NodeEcho:
                children.push_back(static_cast<struct NodeEcho*>(node)->expr); break;
            case NodeTypes::NodeCast: {
                auto* c = static_cast<struct NodeCast*>(node);
                children.push_back(c->l_node);
                children.push_back(c->r_node);
                break;
            }
            case NodeTypes::NodeMemberAccess: {
                auto* m = static_cast<struct NodeMemberAccess*>(node);
                children.push_back(m->l_node);
                children.push_back(m->r_node);
                break;
            }
            case NodeTypes::NodeBinaryScopeResolution: {
                auto* b = static_cast<struct NodeBinaryScopeResolution*>(node);
                children.push_back(b->l_node);
                children.push_back(b->r_node);
                break;
            }
            case NodeTypes::NodeBinaryAssignment: {
                auto* b = static_cast<struct NodeBinaryAssignment*>(node);
                children.push_back(b->l_node);
                children.push_back(b->r_node);
                break;
            }
            // Бинарные выражения: оба операнда могут содержать `:[...]`.
            case NodeTypes::NodeBinaryMultiplicative:
                pushBinaryChildren<struct NodeBinaryMultiplicative>(children, node); break;
            case NodeTypes::NodeBinaryDivision:
                pushBinaryChildren<struct NodeBinaryDivision>(children, node); break;
            case NodeTypes::NodeBinaryRemainder:
                pushBinaryChildren<struct NodeBinaryRemainder>(children, node); break;
            case NodeTypes::NodeBinaryAdditive:
                pushBinaryChildren<struct NodeBinaryAdditive>(children, node); break;
            case NodeTypes::NodeBinarySubtraction:
                pushBinaryChildren<struct NodeBinarySubtraction>(children, node); break;
            case NodeTypes::NodeBinaryShiftLeft:
                pushBinaryChildren<struct NodeBinaryShiftLeft>(children, node); break;
            case NodeTypes::NodeBinaryShiftRight:
                pushBinaryChildren<struct NodeBinaryShiftRight>(children, node); break;
            case NodeTypes::NodeBinaryEqual:
                pushBinaryChildren<struct NodeBinaryEqual>(children, node); break;
            case NodeTypes::NodeBinaryNotEqual:
                pushBinaryChildren<struct NodeBinaryNotEqual>(children, node); break;
            case NodeTypes::NodeBinaryLess:
                pushBinaryChildren<struct NodeBinaryLess>(children, node); break;
            case NodeTypes::NodeBinaryGreater:
                pushBinaryChildren<struct NodeBinaryGreater>(children, node); break;
            case NodeTypes::NodeBinaryLessEqual:
                pushBinaryChildren<struct NodeBinaryLessEqual>(children, node); break;
            case NodeTypes::NodeBinaryGreaterEqual:
                pushBinaryChildren<struct NodeBinaryGreaterEqual>(children, node); break;
            case NodeTypes::NodeBinaryBitwiseAnd:
                pushBinaryChildren<struct NodeBinaryBitwiseAnd>(children, node); break;
            case NodeTypes::NodeBinaryBitwiseXor:
                pushBinaryChildren<struct NodeBinaryBitwiseXor>(children, node); break;
            case NodeTypes::NodeBinaryBitwiseOr:
                pushBinaryChildren<struct NodeBinaryBitwiseOr>(children, node); break;
            case NodeTypes::NodeBinaryLogicalAnd:
                pushBinaryChildren<struct NodeBinaryLogicalAnd>(children, node); break;
            case NodeTypes::NodeBinaryLogicalOr:
                pushBinaryChildren<struct NodeBinaryLogicalOr>(children, node); break;
            case NodeTypes::NodeBinaryNullCoalesce:
                pushBinaryChildren<struct NodeBinaryNullCoalesce>(children, node); break;
            // Унарные выражения: один дочерний узел.
            case NodeTypes::NodeUnaryMinus:
                pushUnaryChild<struct NodeUnaryMinus>(children, node); break;
            case NodeTypes::NodeUnaryPlus:
                pushUnaryChild<struct NodeUnaryPlus>(children, node); break;
            case NodeTypes::NodeUnaryNegation:
                pushUnaryChild<struct NodeUnaryNegation>(children, node); break;
            case NodeTypes::NodeUnaryDereference:
                pushUnaryChild<struct NodeUnaryDereference>(children, node); break;
            case NodeTypes::NodeUnaryBitwiseNot:
                pushUnaryChild<struct NodeUnaryBitwiseNot>(children, node); break;
            case NodeTypes::NodeUnaryAddressOf:
                pushUnaryChild<struct NodeUnaryAddressOf>(children, node); break;
            case NodeTypes::NodeUnaryPostfixIncrement:
                pushUnaryChild<struct NodeUnaryPostfixIncrement>(children, node); break;
            case NodeTypes::NodeUnaryPostfixDecrement:
                pushUnaryChild<struct NodeUnaryPostfixDecrement>(children, node); break;
            case NodeTypes::NodePostfixUnwrap:
                pushUnaryChild<struct NodePostfixUnwrap>(children, node); break;
            case NodeTypes::NodeUnaryPrefixIncrement:
                pushUnaryChild<struct NodeUnaryPrefixIncrement>(children, node); break;
            case NodeTypes::NodeUnaryPrefixDecrement:
                pushUnaryChild<struct NodeUnaryPrefixDecrement>(children, node); break;
            default: break;
        }
        for (auto* c : children) scanGenericFnValues(c);
    }

    void collectGenericFnValues() {
        for (auto* node : tree) scanGenericFnValues(node);
    }

    void collectFunctions() {
        for (auto* node : tree)
            collectFrom(node, String());
    }

    void registerFn(struct NodeFunctionDeclaration* fn, const String& scope, const String& ns) {
        String key = scope.empty() ? fn->name : scope + "::" + fn->name;
        int idx = fnCounts[key]++;
        String suffix = idx ? "_" + String(std::to_string(idx)) : String("");
        String cpp;
        if (scope.empty()) cpp = "lf_" + fn->name + suffix;
        else               cpp = "lf_" + cppName(scope) + "_" + fn->name + suffix;
        fnRegistry[key].push_back(FnSig{fn, cpp, ns});
    }

    static Node* unwrapMod(Node* n) {
        while (n && n->type == NodeTypes::NodeModifier)
            n = static_cast<struct NodeModifier*>(n)->node;
        return n;
    }

    // РѕР±С…РѕРґ РЅРѕРґС‹-С‚РёРїР°: РІС‹Р·С‹РІР°РµС‚ cb(РёРјСЏ) РґР»СЏ РєР°Р¶РґРѕРіРѕ РІСЃС‚СЂРµС‡РµРЅРЅРѕРіРѕ NodeVariable
    // (generic-РёРјРµРЅР° Рё РїСЂРёРјРёС‚РёРІС‹), СЂРµРєСѓСЂСЃРёРІРЅРѕ РїРѕРіСЂСѓР¶Р°СЏСЃСЊ РІ РєРѕРЅС‚РµР№РЅРµСЂС‹ С‚РёРїРѕРІ.
    static void collectGenericTypeNames(Node* n,
                                        const std::function<void(const String&)>& cb) {
        if (!n) return;
        switch (n->type) {
            case NodeTypes::NodeScope:
                collectGenericTypeNames(static_cast<struct NodeScope*>(n)->node, cb);
                break;
            case NodeTypes::NodeVariable:
                cb(static_cast<struct NodeVariable*>(n)->name);
                break;
            case NodeTypes::NodeUnaryDereference:
                collectGenericTypeNames(static_cast<struct NodeUnaryDereference*>(n)->node, cb);
                break;
            case NodeTypes::NodeUnaryNegation:
                // `?T` (nullable-тип): обходим вложенный тип.
                collectGenericTypeNames(static_cast<struct NodeUnaryNegation*>(n)->node, cb);
                break;
            case NodeTypes::NodeBinaryBitwiseOr:
                // `A|B` (union-тип): обходим обе ветви.
                collectGenericTypeNames(static_cast<struct NodeBinaryBitwiseOr*>(n)->l_node, cb);
                collectGenericTypeNames(static_cast<struct NodeBinaryBitwiseOr*>(n)->r_node, cb);
                break;
            case NodeTypes::NodeArrayType:
                collectGenericTypeNames(static_cast<struct NodeArrayType*>(n)->element_type, cb);
                break;
            case NodeTypes::NodeArrayAccess:
                collectGenericTypeNames(static_cast<struct NodeArrayAccess*>(n)->base, cb);
                for (auto* ix : static_cast<struct NodeArrayAccess*>(n)->indices)
                    collectGenericTypeNames(ix, cb);
                break;
            case NodeTypes::NodeTupleType:
                for (auto* t : static_cast<struct NodeTupleType*>(n)->types)
                    collectGenericTypeNames(t, cb);
                break;
            case NodeTypes::NodeFunctionType: {
                auto* ft = static_cast<struct NodeFunctionType*>(n);
                for (auto* g : ft->generics) collectGenericTypeNames(g, cb);
                for (auto* p : ft->params)  collectGenericTypeNames(p, cb);
                collectGenericTypeNames(ft->return_type, cb);
                break;
            }
            default: break;
        }
    }

    // рекурсивный обход членов структуры/неймспейса: разворачивает NodeModifier,
    // NodeStatementsScope и NodeScope; для каждого члена вызывает cb(член, модификатор).
    // Модификаторы накапливаются по всей цепочке NodeModifier: у члена их может быть
    // несколько (`private static let x`), и потеря внутренних делала поле статическим
    // или наоборот — так `private static let` уезжал в structFields вместо staticFields.
    static void collectStructMembers(Node* n,
                                     const std::function<void(Node*, const String&)>& cb,
                                     const String& inheritedMod = String()) {
        n = unwrapMod(n);
        if (!n) return;
        if (n->type == NodeTypes::NodeStatementsScope) {
            for (auto* ch : static_cast<struct NodeStatementsScope*>(n)->nodes) {
                String mods = inheritedMod;
                for (Node* cc = ch; cc && cc->type == NodeTypes::NodeModifier;
                     cc = static_cast<struct NodeModifier*>(cc)->node) {
                    String nm = static_cast<struct NodeModifier*>(cc)->name;
                    if (!nm.empty() && mods.find(nm) == (size_t)-1)
                        mods += mods.empty() ? nm : String(",") + nm;
                }
                collectStructMembers(unwrapMod(ch), cb, mods);
            }
            return;
        }
        if (n->type == NodeTypes::NodeScope) {
            collectStructMembers(static_cast<struct NodeScope*>(n)->node, cb, inheritedMod);
            return;
        }
        cb(n, inheritedMod);
    }

    // содержит ли модификатор "static" (для отделения static-полей/методов)
    static bool hasStaticMod(const String& mods) {
        size_t pos = mods.find(String(U"static"));
        return pos != (size_t)-1;
    }

    void collectFrom(Node* top, const String& ns) {
        Node* n = unwrapMod(top);
        if (!n) return;
        if (n->type == NodeTypes::NodeEnumDeclaration) {
            auto* e = static_cast<struct NodeEnumDeclaration*>(n);
            std::vector<String> vs;
            for (auto& tok : e->variants) vs.push_back(tok.value);
            String qn = ns.empty() ? e->name : ns + "::" + e->name;
            enumMap[qn] = vs;
            enumMap[e->name] = std::move(vs);
            return;
        }
        if (n->type == NodeTypes::NodeNamespace) {
            auto* nsNode = static_cast<struct NodeNamespace*>(n);
            String full = ns.empty() ? nsNode->name : ns + "::" + nsNode->name;
            Node* body = unwrapMod(nsNode->body);
            if (body && body->type == NodeTypes::NodeStatementsScope) {
                for (auto* m : static_cast<struct NodeStatementsScope*>(body)->nodes) {
                    Node* u = m;
                    String mod;
                    if (u && u->type == NodeTypes::NodeModifier) {
                        mod = static_cast<struct NodeModifier*>(u)->name;
                        u   = static_cast<struct NodeModifier*>(u)->node;
                    }
                    u = unwrapMod(u);
                    if (u && u->type == NodeTypes::NodeVariableDeclaration) {
                        auto* vd = static_cast<struct NodeVariableDeclaration*>(u);
                        nsVars[full + "::" + vd->name] = vd;
                    } else if (u && u->type == NodeTypes::NodeFunctionDeclaration) {
                        registerFn(static_cast<struct NodeFunctionDeclaration*>(u), full, full);
                    } else {
                        collectFrom(m, full);
                    }
                }
            }
            return;
        }
        // namespace-значение в переменной (`let X = namespace { ... }`): функции и
        // переменные тела регистрируются как члены "X::" (зеркало ветки NodeNamespace)
        if (n->type == NodeTypes::NodeVariableDeclaration) {
            auto* vd = static_cast<struct NodeVariableDeclaration*>(n);
            Node* val = vd->value_node;
            while (val && val->type == NodeTypes::NodeScope)
                val = static_cast<struct NodeScope*>(val)->node;
            val = unwrapMod(val);
            if (val && val->type == NodeTypes::NodeNamespace) {
                String full = ns.empty() ? vd->name : ns + "::" + vd->name;
                Node* body = unwrapMod(static_cast<struct NodeNamespace*>(val)->body);
                if (body && body->type == NodeTypes::NodeStatementsScope) {
                    for (auto* m : static_cast<struct NodeStatementsScope*>(body)->nodes) {
                        Node* u = m;
                        if (u && u->type == NodeTypes::NodeModifier)
                            u = static_cast<struct NodeModifier*>(u)->node;
                        u = unwrapMod(u);
                        if (u && u->type == NodeTypes::NodeVariableDeclaration) {
                            auto* inner = static_cast<struct NodeVariableDeclaration*>(u);
                            nsVars[full + "::" + inner->name] = inner;
                        } else if (u && u->type == NodeTypes::NodeFunctionDeclaration) {
                            registerFn(static_cast<struct NodeFunctionDeclaration*>(u), full, full);
                        } else {
                            collectFrom(u, full);
                        }
                    }
                }
            }
            return;
        }
        if (n->type == NodeTypes::NodeStructDeclaration) {
            auto* st = static_cast<struct NodeStructDeclaration*>(n);
            String full = ns.empty() ? st->name : ns + "::" + st->name;
            Node* body = unwrapMod(st->body);
            if (body && body->type == NodeTypes::NodeStatementsScope) {
                // СЃР±РѕСЂ РїРѕР»РµР№ (РґР»СЏ РґРµС„РѕР»С‚РѕРІ РІ Р»РёС‚РµСЂР°Р»Р°С…)
                std::vector<std::pair<String, Node*>>& fields = structFields[full];
                std::vector<String>& stg = structGenerics[full];
                if (stg.empty() && !st->generics.empty())
                    for (auto& gp : st->generics) stg.push_back(gp.name);
                std::vector<Node*>& gdefaults = structGenericDefaults[full];
                if (gdefaults.empty() && !st->generics.empty())
                    for (auto& gp : st->generics) gdefaults.push_back(gp.default_value);
                std::vector<bool>& gisType = structGenericIsType[full];
                if (gisType.empty() && !st->generics.empty())
                    for (auto& gp : st->generics) gisType.push_back(genericParamIsTypeNode(gp));
                auto& gfm = structGenericField[full];
                collectStructMembers(body, [&](Node* m, const String& mod) {
                    if (m->type != NodeTypes::NodeVariableDeclaration) return;
                    auto* vd = static_cast<struct NodeVariableDeclaration*>(m);
                    // Биты модификаторов нужны и для static-полей: ref-аргумент
                    // `Struct::field` передаёт их в callee (`mod(param, const)`).
                    fieldModBits[full][vd->name] = modListBits(mod);
                    if (hasStaticMod(mod)) {
                        staticFields[full].push_back({vd->name, vd->value_node});
                        if (vd->type_node) staticFieldTypes[full][vd->name] = vd->type_node;
                        return;
                    }
                    if (mod.find(String(U"ref")) != std::u32string::npos) structRefFields[full].push_back(vd->name);
                    fields.push_back({vd->name, vd->value_node});
                    if (vd->type_node) structFieldTypes[full].push_back({vd->name, vd->type_node});
                    // generic-поле: тип поля содержит generic-имя структуры →
                    // запоминаем первое поле, типизированное этим параметром.
                    String fnme = vd->name;
                    collectGenericTypeNames(vd->type_node, [&](const String& gn) {
                        for (auto& gg : stg) if (gg == gn) {
                            if (!gfm.count(gn)) gfm[gn] = fnme;
                            break;
                        }
                    });
                });
                collectStructMembers(body, [&](Node* m, const String& mod) {
                    if (m->type != NodeTypes::NodeFunctionDeclaration) return;
                    auto* fn = static_cast<struct NodeFunctionDeclaration*>(m);
                    if (hasStaticMod(mod)) {
                        registerFn(fn, full, ns);
                        auto& sigs = fnRegistry[full + "::" + fn->name];
                        for (auto& sig : sigs) {
                            if (sig.node != fn) continue;
                            std::vector<String> tags;
                            for (auto& p : fn->params)
                                tags.push_back(mangledDunderTag(p, fn, st));
                            structStaticMethods[full].push_back(DunderReg{fn->name, sig.cpp, tags});
                            break;
                        }
                    } else {
                        int idx = methodSeq[full + "::" + fn->name]++;
                        String suffix = idx ? "_" + String(std::to_string(idx)) : String("");
                        String cppm = "mf_" + cppName(full) + "_" + fn->name + suffix;
                        instanceRegistry[fn->name].push_back(FnSig{fn, cppm, ns, full});
                        // РґСЋРЅРґРµСЂС‹ (РёРјСЏ РЅР°С‡РёРЅР°РµС‚СЃСЏ Рё Р·Р°РєР°РЅС‡РёРІР°РµС‚СЃСЏ РЅР° __) в†’ СЂРµРіРёСЃС‚СЂРёСЂСѓРµРј
                        // РґР»СЏ РґРёСЃРїРµС‚С‡РµСЂР°. РЎРїРёСЃРѕРє РїРµСЂРµРіСЂСѓР·РѕРє + С‚РµРіРё РїР°СЂР°РјРµС‚СЂРѕРІ РїРѕСЃР»Рµ self:
                        // СЂР°РЅС‚Р°Р№Рј РІС‹Р±РёСЂР°РµС‚ РїРµСЂРµРіСЂСѓР·РєСѓ РїРѕ С„Р°РєС‚РёС‡РµСЃРєРёРј С‚РёРїР°Рј Р°СЂРіСѓРјРµРЅС‚РѕРІ.
                        String nm = fn->name;
                        bool isDunder = nm.size() >= 4
                                     && nm.substr(0, 2) == String(U"__")
                                     && nm.substr(nm.size() - 2) == String(U"__");
                        if (!isDunder) {
                            // Обычный метод: теги параметров после self нужны
                            // g_methods, чтобы rt::method_dispatch подобрал
                            // перегрузку по рантайм-типам аргументов.
                            std::vector<String> tags;
                            for (size_t ai = 1; ai < fn->params.size(); ++ai)
                                tags.push_back(mangledDunderTag(fn->params[ai], fn, st));
                            structMethods[full].push_back(DunderReg{nm, cppm, tags});
                        }
                        if (isDunder) {
                            std::vector<String> tags;
                            for (size_t ai = 1; ai < fn->params.size(); ++ai)
                                tags.push_back(mangledDunderTag(fn->params[ai], fn, st));
                            structDunders[full].push_back(DunderReg{nm, cppm, tags});
                        }
                    }
                });
            }
            return;
        }
        if (n->type == NodeTypes::NodeFunctionDeclaration) {
            auto* fn = static_cast<struct NodeFunctionDeclaration*>(n);
            registerFn(fn, String(), ns);
            collectLocalStructs(fn->body);
        }
    }

    // Локальные структуры (объявленные в теле функции): collectFrom обходит только
    // верхний уровень и namespace'ы, поэтому их поля и generic-параметры не
    // попадают в structFields/structGenerics, и литерал не получает значения по
    // умолчанию (поле выходит null). Регистрируем под голым именем — именно его
    // анализатор кладёт в NodeStructLiteral::struct_name.
    void collectLocalStructs(Node* body) {
        if (!body) return;
        Node* n = unwrapMod(body);
        if (!n) return;
        if (n->type == NodeTypes::NodeStructDeclaration) {
            collectFrom(n, String());
            return;
        }
        if (n->type == NodeTypes::NodeStatementsScope) {
            for (auto* m : static_cast<struct NodeStatementsScope*>(n)->nodes)
                collectLocalStructs(m);
        }
    }

    // С‚РµР»Рѕ С„СѓРЅРєС†РёРё: РѕР±С‰Р°СЏ С‡Р°СЃС‚СЊ СЌРјРёСЃСЃРёРё (РїР°СЂР°РјРµС‚СЂС‹ вЂ” C++-Р»РѕРєР°Р»СЊРЅС‹Рµ, Р»РѕРєР°Р»СЊРЅС‹Рµ
    // РїРµСЂРµРјРµРЅРЅС‹Рµ вЂ” СЃРІРѕР№ Ctx). РСЃРїРѕР»СЊР·СѓРµС‚СЃСЏ РґР»СЏ top-level С„СѓРЅРєС†РёР№ Рё Р·Р°РјС‹РєР°РЅРёР№.
    String fnBody(struct NodeFunctionDeclaration* fn, const String& ns, const String& owner = String()) {
        std::vector<String> savedParms = curParms;
        std::vector<String> savedRefs = curRefs;
        std::map<String, String> savedGen = curGenericVars;
          curParms.clear();
          curRefs.clear();
          curGenericVars.clear();
          struct NodeFunctionDeclaration* savedFnDecl = curFnDecl;
          curFnDecl = fn;
          String savedOwner = curStructOwner;
          curStructOwner = owner;
        String savedNs = curNs;
        curNs = ns;
        curReturnsRef = fn->returns_ref;
        String s;
        for (size_t i = 0; i < fn->params.size(); ++i) {
            s += "\n    rt::Box " + fn->params[i].name + " = args_[" + String(std::to_string(i)) + "];";
            curParms.push_back(fn->params[i].name);
            if (argIsRef(fn->params[i])) {
                curRefs.push_back(fn->params[i].name);
            } else if (i == 0 && !owner.empty()) {
                // self по значению: снимаем верхнюю ссылку, но НЕ клонируем поля —
                // мутации self видны получателю (copy-in/copy-out через общую sm-карту).
                s += "\n    if (" + fn->params[i].name + ".t == rt::Box::T_REF || "
                     + fn->params[i].name + ".t == rt::Box::T_REFI) "
                     + fn->params[i].name + " = rt::derefval(" + fn->params[i].name + ");";
            } else {
                // value-параметр: динамический вызов передаёт переменные как живые rref;
                // снимаем их и глубоко копируем значение (зеркало интерпретатора).
                s += "\n    " + fn->params[i].name + " = rt::value_of(std::move("
                     + fn->params[i].name + "));";
                if (fn->params[i].type)
                    s += "\n    " + fn->params[i].name + " = rt::checked(std::move(" + fn->params[i].name
                       + "), " + quote(declaredTypeName(fn->params[i].type)) + ", args_[" + String(std::to_string(i)) + "].integer_literal);";
            }
        }
        // РїСЂРёРІСЏР·РєРё generic-РїР°СЂР°РјРµС‚СЂРѕРІ (`as T` РІРЅСѓС‚СЂРё generic-РјРµС‚РѕРґРѕРІ): РєРѕРЅРєСЂРµС‚РЅС‹Р№ С‚РёРї
        // РІС‹РІРѕРґРёРј РёР· С„Р°РєС‚РёС‡РµСЃРєРёС… Р°СЂРіСѓРјРµРЅС‚РѕРІ вЂ” T СЃС‚СЂСѓРєС‚СѓСЂС‹ РёР· РїРѕР»СЏ self, P РёР· РїРѕР»СЏ
        // Р°СЂРіСѓРјРµРЅС‚Р° (Р·РµСЂРєР°Р»Рѕ РёРЅС‚РµСЂРїСЂРµС‚Р°С‚РѕСЂР°: СѓРЅРёС„РёРєР°С†РёСЏ РїРѕ С‚РёРїСѓ Р°СЂРіСѓРјРµРЅС‚Р°/РїРѕР»СЏ).
        if (!owner.empty()) {
            auto git = structGenerics.find(owner);
            if (git != structGenerics.end()) {
                auto gfm = structGenericField.find(owner);
                for (auto& g : git->second) {
                    if (gfm == structGenericField.end() || !gfm->second.count(g) || fn->params.empty())
                        continue;
                    String v = "gen_g" + String(std::to_string(genericSeq++));
                    s += "\n    rt::Box " + v + " = rt::Box::typ(rt::tyname(rt::field("
                       + fn->params[0].name + ", " + quote(gfm->second[g]) + ")));";
                    curGenericVars[g] = v;
                }
            }
        }
        // Привязка generic-параметров ФУНКЦИИ в порядке приоритета:
        //   (1) скрытый generic-value аргумент от call-site (явный `f[f64]()` или
        //       переданный по дедукции); null-заглушка означает «выведи сам»;
        //   (2) вывод из типизированного параметра (`x: T`);
        //   (3) зеркало resolve_function_call (Functions.cpp): если остался ровно
        //       ОДИН непривязанный тип-дженерик, берём тип первого нетипизированного
        //       параметра (`CompileTime::from[VT](value)` -> VT = типу value).
        std::vector<String> underived;
        for (auto& gp : fn->generics)
            if (!curGenericVars.count(gp.name) && genericArgCpp(gp.name, fn, !owner.empty()).empty())
                underived.push_back(gp.name);
        String untypedDerive;
        if (underived.size() == 1)
            for (size_t pi = (owner.empty() ? 0 : 1); pi < fn->params.size(); ++pi) {
                Node* pt = fn->params[pi].type;
                while (pt && pt->type == NodeTypes::NodeScope)
                    pt = static_cast<struct NodeScope*>(pt)->node;
                bool untyped = !pt || (pt->type == NodeTypes::NodeVariable
                    && (static_cast<struct NodeVariable*>(pt)->name == "auto"
                     || static_cast<struct NodeVariable*>(pt)->name == "any"));
                if (untyped) {
                    untypedDerive = "rt::Box::typ(rt::tyname(" + fn->params[pi].name + "))";
                    break;
                }
            }
        for (size_t gi = 0; gi < fn->generics.size(); ++gi) {
            const String& gname = fn->generics[gi].name;
            if (curGenericVars.count(gname)) continue;
            size_t hidx = fn->params.size() + gi;
            String idx = String(std::to_string(hidx));
            String cond = "args_.size() > " + idx + " && args_[" + idx + "].t != rt::Box::T_NULL";
            String ld = genericArgCpp(gname, fn, !owner.empty());
            String fall;
            if (!ld.empty()) fall = ld;
            else if (!underived.empty() && underived[0] == gname) fall = untypedDerive;
            String v = "gen_" + cppName(gname) + "_" + String(std::to_string(genericSeq++));
            if (fall.empty())
                s += "\n    rt::Box " + v + " = " + cond + " ? args_[" + idx + "] : rt::Box::null();";
            else
                s += "\n    rt::Box " + v + " = (" + cond + ") ? args_[" + idx + "] : " + fall + ";";
            curGenericVars[gname] = v;
        }
        bool savedFn = inFn;
        inFn = true;
        String body;
        if (fn->body && fn->body->type == NodeTypes::NodeStatementsScope) {
            if (fn->return_type && !fn->returns_ref)
                body = branchValue(fn->body, true);   // неявный return последнего выражения (как у lambda)
            else
                body = emitStmt(fn->body);
        }
        else if (fn->body)
            body = branchValue(fn->body, true);
        inFn = savedFn;
        curNs = savedNs;
        curReturnsRef = false;
        if (!body.empty()) { s += "\n"; s += body; }
        curParms = savedParms;
        curRefs = savedRefs;
        curGenericVars = savedGen;
        curFnDecl = savedFnDecl;
        curStructOwner = savedOwner;
        return s;
    }

    // Последняя непустая строка блока уже является `return ...;` — fallback не нужен.
    static bool endsWithReturn(const String& s) {
        if (s.empty()) return false;
        size_t end = s.size();
        while (end > 0) {
            char32_t c = s[end - 1];
            if (c == ' ' || c == '\t' || c == '\r' || c == '\n') --end;
            else break;
        }
        if (end == 0) return false;
        size_t lineStart = end;
        while (lineStart > 0 && s[lineStart - 1] != '\n') --lineStart;
        while (lineStart < end && (s[lineStart] == ' ' || s[lineStart] == '\t')) ++lineStart;
        if (end - lineStart < 7) return false;
        return s.substr(lineStart, 7) == String("return ");
    }

    // Единый стиль отступов: 4 пробела на уровень. Скобки внутри строк,
    // символьных литералов и //-комментариев не влияют на глубину.
    static String formatCpp(const String& code) {
        String out;
        int depth = 0;
        size_t pos = 0;
        while (pos < code.size()) {
            size_t e = code.find('\n', pos);
            size_t lineEnd = (e == std::u32string::npos) ? code.size() : e;
            String line = code.substr(pos, lineEnd - pos);
            size_t f = 0;
            while (f < line.size() && (line[f] == ' ' || line[f] == '\t' || line[f] == '\r')) ++f;
            String trimmed = (f == line.size()) ? String() : line.substr(f);
            int open = 0, close = 0;
            if (!trimmed.empty()) {
                bool in_str = false, esc = false;
                char32_t quote = 0;
                for (size_t i = 0; i < trimmed.size(); ++i) {
                    char32_t c = trimmed[i];
                    if (in_str) {
                        if (esc) esc = false;
                        else if (c == '\\') esc = true;
                        else if (c == quote) in_str = false;
                        continue;
                    }
                    if (c == '/' && i + 1 < trimmed.size() && trimmed[i + 1] == '/') break;
                    if (c == '"' || c == '\'') { in_str = true; quote = c; continue; }
                    if (c == '{') ++open;
                    else if (c == '}') ++close;
                }
                int leadClose = 0;
                for (size_t i = 0; i < trimmed.size(); ++i) {
                    char32_t lc = trimmed[i];
                    if (lc == '}') ++leadClose;
                    else if (lc == ' ' || lc == '\t' || lc == '\r') continue;
                    else break;
                }
                int lead = depth - leadClose;
                if (lead < 0) lead = 0;
                if (lead > 0) out += String::RepeatFrom(' ', (size_t)lead * 4);
                out += trimmed;
            }
            out += '\n';
            depth += open - close;
            if (depth < 0) depth = 0;
            if (e == std::u32string::npos) break;
            pos = e + 1;
        }
        return out;
    }

    String emitFn(struct NodeFunctionDeclaration* fn, const String& cpp,
                  const String& ns = String(), const String& owner = String()) {
        if (dbg) std::cout << "         " << Style("+ ", TerminalStyle::BRIGHT_GREEN)
        << "[cg::fn] " << cpp << " (owner=" << (owner.empty() ? "top" : owner) << ")" << std::endl;
        String s = "static rt::Box " + cpp + "(rt::Ctx ctx, const std::vector<rt::Box>& args_) {";
        s += fnBody(fn, ns, owner);
        if (!endsWithReturn(s)) s += "\n    return rt::Box::null();";
        s += "\n}";
        return s;
    }


    String emitNestedFn(struct NodeFunctionDeclaration* fn) {
        String s;
        for (const String& pm : curParms)
            s += "\n    " + envVar() + ".define(" + quote(pm) + ", " + pm + ");";
        String cap = "cap" + String(std::to_string(capSeq++));
        // Снимок владеет копиями всех кадров цепочки (root g_ctx заимствуется),
        // поэтому замыкание переживает выход из объемлющих функций.
        s += "\n    auto " + cap + " = rt::scope_snapshot(" + envVar() + ", {});";
        s += "\n    " + envVar() + ".define(" + quote(fn->name) + ", rt::Box::clos([" + cap
           + "](rt::Ctx, const std::vector<rt::Box>& args_) -> rt::Box {";
        s += "\n        rt::Ctx ctx(" + cap + ");";
        s += fnBody(fn, curNs);
        if (!endsWithReturn(s)) s += "\n        return rt::Box::null();";
        s += "\n    }, " + quote(functionSignature(fn)) + "));";
        return s;
    }

    // ------------------- СЃР±РѕСЂРєР° С„Р°Р№Р»Р° -------------------

    void generate(const String& out_path) {
        String code;
        code += RT_Prelude::PRELUDE;
        // C++-файлы, подключённые #cppinclude: их определения реализуют extern fn.
        // Инклудим сразу после lumen_rt.h, до всех объявлений, чтобы имена lf_* были видны.
        std::set<String> emitted_includes;
        for (const auto& inc : cpp_includes)
            if (emitted_includes.insert(inc).second)
                code += "#include \"" + inc + "\"\n";
        collectFunctions();
        collectLambdas();
        collectGenericFnValues();
        // РіР»РѕР±Р°Р»СЊРЅС‹Р№ РєРѕРЅС‚РµРєСЃС‚ (СЂРѕРґРёС‚РµР»СЊ РІСЃРµС… call-РєРѕРЅС‚РµРєСЃС‚РѕРІ)
        code += "\nnamespace rt { Ctx g_ctx; } // глобальный контекст программы (родитель всех call-контекстов)\n";
        // forward-РѕР±СЉСЏРІР»РµРЅРёСЏ РІСЃРµС… С„СѓРЅРєС†РёР№ (РІР·Р°РёРјРЅР°СЏ СЂРµРєСѓСЂСЃРёСЏ)
        code += "// forward-объявления всех функций (для взаимной рекурсии)\n";
        for (auto& kv : fnRegistry)
            for (auto& sig : kv.second)
                code += (sig.node && sig.node->is_extern ? String() : String("static "))
                      + "rt::Box " + sig.cpp + "(rt::Ctx, const std::vector<rt::Box>&);\n";
        for (auto& kv : lambdaMap)
            code += "static rt::Box " + kv.second.cpp + "(rt::Ctx, const std::vector<rt::Box>&);\n";
        for (auto& kv : instanceRegistry)
            for (auto& sig : kv.second)
                code += "static rt::Box " + sig.cpp + "(rt::Ctx, const std::vector<rt::Box>&);\n";
        // РѕРїСЂРµРґРµР»РµРЅРёСЏ
for (auto& kv : fnRegistry)
            for (auto& sig : kv.second) {
                if (sig.node && sig.node->is_extern) continue; // определение — в #cppinclude-файле
                code += "// функция " + kv.first + "\n";
                code += emitFn(sig.node, sig.cpp, sig.ns);
                code += "\n";
            }
        for (auto& kv : lambdaMap) {
            code += "// " + (kv.second.label.empty() ? String("лямбда") : kv.second.label) + "\n";
            code += emitFn(kv.second.node, kv.second.cpp);
            code += "\n";
        }
        for (auto& kv : instanceRegistry)
            for (auto& sig : kv.second) {
                code += "// метод " + kv.first + "\n";
                code += emitFn(sig.node, sig.cpp, sig.ns, sig.owner);
                code += "\n";
            }
        code += "\nint main() {\n";
        // СЂРµРіРёСЃС‚СЂР°С†РёСЏ РґСЋРЅРґРµСЂРѕРІ РІ g_dunders (РґРѕ Р»СЋР±РѕРіРѕ РёСЃРїРѕР»СЊР·РѕРІР°РЅРёСЏ РѕРїРµСЂР°С‚РѕСЂРѕРІ);
        // РїРµСЂРµРіСЂСѓР·РєРё вЂ” РѕС‚РґРµР»СЊРЅС‹РјРё Р·Р°РїРёСЃСЏРјРё СЃ С‚РµРіР°РјРё С‚РёРїРѕРІ РїР°СЂР°РјРµС‚СЂРѕРІ
        for (auto& sd : structDunders)
            for (auto& d : sd.second) {
                String tags = "std::vector<std::string>{";
                for (size_t ti = 0; ti < d.tags.size(); ++ti) {
                    if (ti) tags += ", ";
                    tags += quote(d.tags[ti]);
                }
                tags += "}";
                code += "    rt::reg_dunder(" + quote(sd.first) + ", " + quote(d.name)
                      + ", " + tags + ", &" + d.cpp + ");\n";
            }
        for (auto& sd : structMethods)
            for (auto& d : sd.second) {
                String tags = "std::vector<std::string>{";
                for (size_t ti = 0; ti < d.tags.size(); ++ti) {
                    if (ti) tags += ", ";
                    tags += quote(d.tags[ti]);
                }
                tags += "}";
                code += "    rt::reg_method(" + quote(sd.first) + ", " + quote(d.name)
                      + ", " + tags + ", &" + d.cpp + ");\n";
            }
        for (auto& sd : structStaticMethods)
            for (auto& d : sd.second) {
                String tags = "std::vector<std::string>{";
                for (size_t ti = 0; ti < d.tags.size(); ++ti) {
                    if (ti) tags += ", ";
                    tags += quote(d.tags[ti]);
                }
                tags += "}";
                code += "    rt::reg_static_method(" + quote(sd.first) + ", " + quote(d.name)
                      + ", " + tags + ", &" + d.cpp + ");\n";
            }
        for (auto* node : tree) {
            // С„СѓРЅРєС†РёРё, СЃС‚СЂСѓРєС‚СѓСЂС‹ Рё enum СѓР¶Рµ СЌРјРёС‡РµРЅС‹ РѕС‚РґРµР»СЊРЅРѕ
            Node* n = node;
            while (n && n->type == NodeTypes::NodeModifier)
                n = static_cast<struct NodeModifier*>(n)->node;
            if (n && (n->type == NodeTypes::NodeFunctionDeclaration
                   || n->type == NodeTypes::NodeEnumDeclaration)) continue;
            String s = emitStmt(node);
            if (!s.empty()) {
                code += "    ";
                code += s;
                if (s[s.size() - 1] != U'\n') code += "\n";
            }
        }
        code += "    return 0;\n";
        code += "}\n";
        code = formatCpp(code);
        codeBytes = (long long)code.size();
        saveFile(out_path, code);
        if (dbg) printDebugSummary(out_path);
    }

    // РЎРІРѕРґРєР° РєРѕРґРѕРіРµРЅРµСЂР°С†РёРё РґР»СЏ -d: СЃРѕСЃС‚Р°РІ Рё TBD-Р·Р°РіР»СѓС€РєРё.
    void printDebugSummary(const String& out_path) {
        (void)out_path;
        if (tbdCount > 0) {
            std::cout << Style("warning: ", TerminalStyle::BRIGHT_YELLOW)
                      << Style(String(std::to_string(tbdCount))
                              + String(" unresolved codegen nodes remain (TBD); "
                                       "generated code may be partial.\n"), TerminalStyle::DIM_WHITE);
        }
    }

    // Сводка для строки "Emitting C++": число функций и объём кода.
    String emitStats() const {
        return String(std::to_string(fnRegistry.size() + lambdaMap.size() + instanceRegistry.size()))
             + String(" fn, ") + String(std::to_string(codeBytes)) + String(" bytes");
    }
};
