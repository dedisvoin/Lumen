#pragma once
#include "TypeAnalyzer.cpp"

// Editor metadata. A symbol describes a declaration, never an executed value.
struct SymbolModifiers {
    bool Strict = false, Const = false, Private = false, Static = false, Final = false, Ref = false;
    std::vector<String> order;
};

struct Function {
    String name;
    std::vector<FuncArg> arguments;
    std::vector<GenericParam> generics;
    Node* body;
    Node* return_type;
    Node* decl = nullptr;
    Token decl_token;
    String doc_comment;
    bool returns_ref = false, is_const = false, is_static = false;
    std::vector<Type> reified_params;
    Type reified_ret = Ty::Any;
    Function(String id, const std::vector<FuncArg>& args, const std::vector<GenericParam>& params,
             Node* block, Node* result)
        : name(id), arguments(args), generics(params), body(block), return_type(result) {}
};

struct FunctionContainer {
    std::vector<Function> functions;
};

struct SymbolScope;
struct EditorSymbol {
    Type type = Ty::Unknown;
    Type typeTarget = Ty::Unknown;
    SymbolModifiers modifiers;
    String doc_comment;
    bool is_type_decl = false;
    std::optional<long long> ordinal;
    std::shared_ptr<SymbolScope> members;
    FunctionContainer overloads;
};
struct SymbolScope {
    std::map<String, EditorSymbol> variables;
    bool has_variable(const String& name) const { return variables.count(name) != 0; }
};

struct StructFieldDef {
    String name;
    Token token;
    Node* type_node = nullptr;
    Node* default_node = nullptr;
    SymbolModifiers mods;
    String doc_comment;
};

struct StructSymbol {
    String name;
    Token name_token;
    std::vector<GenericParam> generics;
    std::vector<StructFieldDef> fields;
    std::map<String, FunctionContainer> methods;
    SymbolScope decl_context;
    Token decl_token;
    std::vector<String> static_fields;
    Node* decl_node = nullptr;
    bool final = false;

    bool is_implicit_generic(const GenericParam& gp) const {
        return std::find(gp.modifiers.begin(), gp.modifiers.end(), String(U"implicit"))
               != gp.modifiers.end();
    }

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

struct EnumSymbol {
    String name;
    Token name_token;
    Token decl_token;
    SymbolScope enum_context;
    Node* decl_node = nullptr;
};


// Adapt static declarations to the symbol records consumed by editor queries.
// No call frames, runtime heap or expression evaluator are needed.
struct StaticSymbols {
    TypeAnalyzer& types;
    SymbolScope global;
    std::map<String, StructSymbol> structs;
    std::map<String, EnumSymbol> enums;

    explicit StaticSymbols(TypeAnalyzer& ta) : types(ta) {}

    void collect(const std::vector<Node*>& tree) {
        for (auto* node : tree) visit(node, global);
    }

    void visit(Node* n, SymbolScope& ctx, StructSymbol* owner = nullptr,
               SymbolModifiers mods = {}) {
        n = types.unwrapScope(n);
        while (n && n->type == NodeTypes::NodeModifier) {
            auto* m = static_cast<struct NodeModifier*>(n);
            mods.order.push_back(m->name);
            if (m->name == "const") mods.Const = true;
            if (m->name == "strict") mods.Strict = true;
            if (m->name == "static") mods.Static = true;
            if (m->name == "final") mods.Final = true;
            if (m->name == "private") mods.Private = true;
            if (m->name == "public") mods.Private = false;
            if (m->name == "ref") mods.Ref = true;
            n = types.unwrapScope(m->node);
        }
        if (!n) return;
        auto bind = [&](const String& name, const Type& type) -> EditorSymbol& {
            auto& symbol = ctx.variables[name];
            symbol.type = type;
            symbol.modifiers = mods;
            if (type.isBase() && type.name == Ty::Namespace.name && !symbol.members)
                symbol.members = std::make_shared<SymbolScope>();
            return symbol;
        };
        switch (n->type) {
        case NodeTypes::NodeStatementsScope:
            for (auto* child : static_cast<struct NodeStatementsScope*>(n)->nodes)
                visit(child, ctx, owner);
            break;
        case NodeTypes::NodeNamespace: {
            auto* ns = static_cast<struct NodeNamespace*>(n);
            auto& symbol = bind(ns->name, Ty::Namespace);
            visit(ns->body, *symbol.members);
            break;
        }
        case NodeTypes::NodeStructDeclaration: {
            auto* d = static_cast<struct NodeStructDeclaration*>(n);
            auto& sym = structs[d->name];
            sym.name = d->name;
            sym.decl_node = d;
            sym.name_token = sym.decl_token = d->name_token;
            sym.generics = d->generics;
            sym.final = mods.Final;
            auto& entry = bind(d->name, Ty::Type_);
            entry.is_type_decl = true;
            entry.typeTarget = Type::StructType(d->name);
            visit(d->body, sym.decl_context, &sym);
            break;
        }
        case NodeTypes::NodeEnumDeclaration: {
            auto* d = static_cast<struct NodeEnumDeclaration*>(n);
            auto& sym = enums[d->name];
            sym.name = d->name;
            sym.decl_node = d;
            sym.name_token = sym.decl_token = d->name_token;
            Type t = Type::EnumType(d->name);
            auto& entry = bind(d->name, Ty::Type_);
            entry.is_type_decl = true;
            entry.typeTarget = t;
            long long index = 0;
            for (const auto& tok : d->variants) {
                auto& variant = sym.enum_context.variables[tok.value];
                variant.type = t;
                variant.ordinal = index++;
            }
            break;
        }
        case NodeTypes::NodeVariableDeclaration: {
            auto* d = static_cast<struct NodeVariableDeclaration*>(n);
            if (owner) {
                owner->fields.push_back({d->name, d->name_token, d->type_node,
                                         d->value_node, mods, d->doc_comment});
                if (mods.Static) owner->static_fields.push_back(d->name);
                break;
            }
            auto it = types.globals.find(d->name);
            Type t = &ctx == &global && it != types.globals.end()
                ? it->second.type : types.typeFromTypeExpr(d->type_node);
            auto& entry = bind(d->name, t);
            if (t.isBase() && t.name == Ty::Type_.name)
                entry.typeTarget = types.typeFromTypeExpr(d->value_node);
            entry.doc_comment = d->doc_comment;
            break;
        }
        case NodeTypes::NodeFunctionDeclaration: {
            auto* d = static_cast<struct NodeFunctionDeclaration*>(n);
            Function fn(d->name, d->params, d->generics, d->body, d->return_type);
            fn.decl = d;
            fn.decl_token = d->name_token;
            fn.doc_comment = d->doc_comment;
            fn.returns_ref = d->returns_ref;
            fn.is_const = mods.Const;
            fn.is_static = mods.Static;
            std::set<String> generics;
            if (owner) for (auto& g : owner->generics) generics.insert(g.name);
            for (auto& g : d->generics) generics.insert(g.name);
            for (auto& p : d->params)
                fn.reified_params.push_back(types.typeFromTypeExpr(p.type, &generics));
            fn.reified_ret = types.typeFromTypeExpr(d->return_type, &generics);
            if (owner) {
                owner->methods[d->name].functions.push_back(std::move(fn));
            } else {
                auto& entry = bind(d->name, Type::FunctionType(fn.reified_params, fn.reified_ret));
                entry.overloads.functions.push_back(std::move(fn));
            }
            break;
        }
        default: break;
        }
    }
};
