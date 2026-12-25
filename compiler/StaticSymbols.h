#pragma once
#include "Symbols.h"

// Adapt static declarations to the symbol records consumed by editor queries.
// No call frames, runtime heap or expression evaluator are needed.
struct StaticSymbols {
    TypeAnalyzer& types;
    Context global;
    std::map<String, StructSymbol> structs;
    std::map<String, EnumSymbol> enums;

    explicit StaticSymbols(TypeAnalyzer& ta) : types(ta) {}

    void collect(const std::vector<Node*>& tree) {
        for (auto* node : tree) visit(node, global);
    }

    void visit(Node* n, Context& ctx, StructSymbol* owner = nullptr,
               ContextObject::Modifiers mods = {}) {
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
        auto bind = [&](const String& name, Value value, bool typeDecl = false) {
            ContextObject co(name, value, value.T);
            co.is_type_decl = typeDecl;
            co.modifiers = mods;
            ctx.add_variable(name, std::move(co));
        };
        switch (n->type) {
        case NodeTypes::NodeStatementsScope:
            for (auto* child : static_cast<struct NodeStatementsScope*>(n)->nodes)
                visit(child, ctx, owner);
            break;
        case NodeTypes::NodeNamespace: {
            auto* ns = static_cast<struct NodeNamespace*>(n);
            if (!ctx.has_variable_local(ns->name)) bind(ns->name, new_namespace());
            auto& v = ctx.get_variable_local(ns->name).value;
            if (v.raw().type() == typeid(Namespace))
                visit(ns->body, v.get_ref<Namespace>().context);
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
            bind(d->name, new_type(Type::StructType(d->name)), true);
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
            bind(d->name, new_type(t), true);
            long long index = 0;
            for (const auto& tok : d->variants)
                sym.enum_context.add_variable(tok.value, ContextObject(tok.value, Value(t, index++)));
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
            if (t.type == TypeType::BASE && t.name == Ty::Namespace.name)
                bind(d->name, new_namespace());
            else if (t.type == TypeType::BASE && t.name == Ty::Type_.name)
                bind(d->name, new_type(types.typeFromTypeExpr(d->value_node)));
            else if (t.isCallable())
                bind(d->name, Value(t, FunctionContainer(d->name)));
            else bind(d->name, Value(t, std::any{}));
            ctx.get_variable_local(d->name).doc_comment = d->doc_comment;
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
                owner->methods.try_emplace(d->name, d->name).first->second.add_function(fn);
            } else {
                if (!ctx.has_function_container_local(d->name))
                    ctx.add_function_container(d->name, FunctionContainer(d->name));
                ctx.get_function_container_local(d->name).add_function(fn);
            }
            break;
        }
        default: break;
        }
    }
};
