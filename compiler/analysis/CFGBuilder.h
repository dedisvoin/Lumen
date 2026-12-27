#pragma once
#include "ControlFlowGraph.h"
#include <set>

namespace flow {
// Lower one executable scope at a time. Nested functions get their own
// graph when TypeAnalyzer enters the declaration.
template<class Types>
class Builder {
    Types& types;
    Graph graph;
    int here = Graph::entry, nextId = 0;
    struct Loop { int stop, step; size_t depth; };
    struct NodeFunctionDeclaration* function = nullptr;
    std::set<int> external;
    std::map<int, int> borrowedRoot;
    std::vector<Loop> loops;
    std::map<int, int> aliases;
    std::vector<std::map<String, int>> names{1};

    static Node* unwrap(Node* n) { return Types::unwrapMod(n); }
    int lookup(Node* n) const {
        n = unwrap(n);
        if (!n || n->type != NodeVariable) return -1;
        const auto& name = static_cast<struct NodeVariable*>(n)->name;
        for (auto it = names.rbegin(); it != names.rend(); ++it) {
            auto slot = it->find(name);
            if (slot != it->end()) {
                auto alias = aliases.find(slot->second);
                return alias == aliases.end() ? slot->second : alias->second;
            }
        }
        return -1;
    }
    int declare(const String& name) { return names.back()[name] = nextId++; }
    void op(Op action) { graph.blocks[here].ops.push_back(std::move(action)); }
    void dropFrom(size_t depth) {
        for (size_t i = names.size(); i > depth; --i)
            for (auto& pair : names[i-1]) op({Kind::Drop, nullptr, pair.second});
    }
    void leave() {
        dropFrom(names.size() - 1);
        names.pop_back();
    }
    void scoped(Node* n, bool tail = false) {
        names.emplace_back();
        statement(n, tail);
        leave();
    }
    void jump(int target) {
        graph.link(here, target);
        here = graph.block(); // disconnected until linked from another path
    }

    int storageRoot(Node* n) {
        n = unwrap(n);
        while (n && (n->type == NodeMemberAccess || n->type == NodeArrayAccess)) {
            n = unwrap(n->type == NodeMemberAccess
                ? static_cast<struct NodeMemberAccess*>(n)->l_node
                : static_cast<struct NodeArrayAccess*>(n)->base);
        }
        int id = lookup(n);
        if (borrowedRoot.count(id)) return borrowedRoot.at(id);
        if (id < 0 || external.count(id)) return -1;
        graph.addressTaken.emplace(id, static_cast<struct NodeVariable*>(n)->name);
        return id;
    }
    Fact address(Node* n) {
        Fact f{Ty::Unknown, Nullness::NonNull};
        int id = storageRoot(n);
        if (id >= 0) {
            f.owners.insert(id);
            f.otherOrigin = false;
        }
        return f;
    }
    void escape(Node* site, Node* expr) {
        if (!function || !expr) return;
        auto* n = unwrap(expr);
        if (function->returns_ref && n && n->type == NodeUnaryDereference)
            n = unwrap(static_cast<struct NodeUnaryDereference*>(n)->node);
        else if (function->returns_ref) {
            op({Kind::Escape, site, -1, -1, address(n)});
            return;
        }
        if (n && (n->type == NodeVariable || n->type == NodeUnaryAddressOf))
            op({Kind::Escape, site, -1, lookup(n), value(n)});
    }

    // Only literal and address facts are inferred here. Never evaluate an
    // initializer or re-run overload resolution while solving the graph.
    Fact value(Node* n) {
        n = unwrap(n);
        if (!n) return {};
        switch (n->type) {
        case NodeNull: return {Ty::Null, Nullness::Null};
        case NodeNumber: return {static_cast<struct NodeNumber*>(n)->is_integer ? Ty::i64 : Ty::f64, Nullness::NonNull};
        case NodeString: return {static_cast<struct NodeString*>(n)->is_char ? Ty::Char : Ty::Str, Nullness::NonNull};
        case NodeBool: return {Ty::Bool, Nullness::NonNull};
        case NodeNew: {
            Fact f{Ty::Unknown, Nullness::NonNull};
            f.freshAllocation = true;
            return f;
        }
        case NodeUnaryAddressOf: return address(static_cast<struct NodeUnaryAddressOf*>(n)->node);
        default: return {};
        }
    }

    void comparison(Node* left, Node* right, bool equal, int yes, int no) {
        left = unwrap(left);
        right = unwrap(right);
        int id = -1;
        Type tested = Ty::Any;
        for (int side = 0; side < 2 && left && right; ++side) {
            if (right->type == NodeNull) {
                id = lookup(left);
                tested = Ty::Null;
                break;
            }
            if (left->type == NodeTypeOf) {
                auto* t = static_cast<struct NodeTypeOf*>(left);
                // typeis reports the declared type even when the value changes.
                if (!t->is_static && lookup(right) < 0) {
                    id = lookup(t->expr);
                    tested = types.typeFromTypeExpr(right);
                }
                break;
            }
            std::swap(left, right);
        }
        graph.blocks[here].edges.push_back({yes, id, equal, tested});
        graph.blocks[here].edges.push_back({no, id, !equal, tested});
    }
    void condition(Node* n, int yes, int no) {
        n = unwrap(n);
        if (!n) { graph.link(here, yes); graph.link(here, no); return; }
        switch (n->type) {
        case NodeNumber: {
            auto* num = static_cast<struct NodeNumber*>(n);
            bool truth = num->is_integer ? num->int_value != 0 : num->float_value != 0;
            graph.link(here, truth ? yes : no);
            return;
        }
        case NodeBool:
            graph.link(here, static_cast<struct NodeBool*>(n)->value ? yes : no);
            return;
        case NodeUnaryNegation: {
            auto* u = static_cast<struct NodeUnaryNegation*>(n);
            if (u->token.value == "!") { condition(u->node, no, yes); return; }
            break;
        }
        case NodeBinaryLogicalAnd: {
            auto* b = static_cast<struct NodeBinaryLogicalAnd*>(n);
            int rhs = graph.block();
            condition(b->l_node, rhs, no);
            here = rhs;
            condition(b->r_node, yes, no);
            return;
        }
        case NodeBinaryLogicalOr: {
            auto* b = static_cast<struct NodeBinaryLogicalOr*>(n);
            int rhs = graph.block();
            condition(b->l_node, yes, rhs);
            here = rhs;
            condition(b->r_node, yes, no);
            return;
        }
        case NodeBinaryEqual: {
            auto* b = static_cast<struct NodeBinaryEqual*>(n);
            expression(n);
            comparison(b->l_node, b->r_node, true, yes, no);
            return;
        }
        case NodeBinaryNotEqual: {
            auto* b = static_cast<struct NodeBinaryNotEqual*>(n);
            expression(n);
            comparison(b->l_node, b->r_node, false, yes, no);
            return;
        }
        default: break;
        }
        expression(n);
        graph.link(here, yes);
        graph.link(here, no);
    }

    void expression(Node* n) {
        n = unwrap(n);
        if (!n) return;
        switch (n->type) {
        case NodeVariable:
            if (int id = lookup(n); id >= 0) op({Kind::Read, n, id});
            break;
        case NodeUnaryDereference: {
            auto* u = static_cast<struct NodeUnaryDereference*>(n);
            expression(u->node);
            if (int id = lookup(u->node); id >= 0) op({Kind::Deref, n, id});
            break;
        }
        case NodeUnaryAddressOf: {
            auto* u = static_cast<struct NodeUnaryAddressOf*>(n);
            if (int id = lookup(u->node); id >= 0) op({Kind::Forget, n, id});
            else expression(u->node);
            break;
        }
        case NodeBinaryAssignment: {
            auto* a = static_cast<struct NodeBinaryAssignment*>(n);
            int dest = lookup(a->l_node);
            if (dest < 0) expression(a->l_node);
            expression(a->r_node);
            if (dest >= 0) {
                graph.reassigned.insert(dest);
                op({Kind::Write, n, dest, lookup(a->r_node), value(a->r_node)});
            }
            else op({Kind::Invalidate, n});
            break;
        }
        case NodeBinaryLogicalAnd: case NodeBinaryLogicalOr: {
            int join = graph.block();
            condition(n, join, join);
            here = join;
            break;
        }
        case NodeBinaryNullCoalesce: {
            auto* b = static_cast<struct NodeBinaryNullCoalesce*>(n);
            expression(b->l_node);
            int rhs = graph.block(), join = graph.block(), id = lookup(b->l_node);
            graph.blocks[here].edges.push_back({rhs, id, true, Ty::Null});
            graph.blocks[here].edges.push_back({join, id, false, Ty::Null});
            here = rhs;
            expression(b->r_node);
            graph.link(here, join);
            here = join;
            break;
        }
        case NodeFunctionCall: {
            auto* c = static_cast<struct NodeFunctionCall*>(n);
            expression(c->callee);
            for (auto* arg : c->args) expression(callArgValueNode(arg));
            op({Kind::Invalidate, n});
            break;
        }
        case NodeMemberAccess: expression(static_cast<struct NodeMemberAccess*>(n)->l_node); break;
        case NodeBinaryScopeResolution: expression(static_cast<struct NodeBinaryScopeResolution*>(n)->l_node); break;
        case NodeTypeOf: {
            auto* t = static_cast<struct NodeTypeOf*>(n);
            if (!t->is_static) expression(t->expr);
            break;
        }
        case NodeSizeOf: expression(static_cast<struct NodeSizeOf*>(n)->expr); break;
        case NodePtr: expression(static_cast<struct NodePtr*>(n)->addr); break;
        case NodeNew: expression(static_cast<struct NodeNew*>(n)->value); break;
        case NodeCast: expression(static_cast<struct NodeCast*>(n)->l_node); break;
        case NodeArray:
            for (auto* elem : static_cast<struct NodeArray*>(n)->elements) expression(elem);
            break;
        case NodeArrayAccess: {
            auto* a = static_cast<struct NodeArrayAccess*>(n);
            expression(a->base);
            for (auto* idx : a->indices) expression(idx);
            break;
        }
        case NodeStructLiteral:
            for (auto& init : static_cast<struct NodeStructLiteral*>(n)->inits) expression(init.value);
            break;
        case NodeIf: statement(n); break;
#define FLOW_UNARY(K) case K: expression(static_cast<struct K*>(n)->node); break
        FLOW_UNARY(NodeUnaryMinus);
        FLOW_UNARY(NodeUnaryPlus);
        FLOW_UNARY(NodeUnaryNegation);
        FLOW_UNARY(NodeUnaryBitwiseNot);
        FLOW_UNARY(NodeUnaryPrefixIncrement);
        FLOW_UNARY(NodeUnaryPrefixDecrement);
        FLOW_UNARY(NodeUnaryPostfixIncrement);
        FLOW_UNARY(NodeUnaryPostfixDecrement);
        FLOW_UNARY(NodePostfixUnwrap);
#undef FLOW_UNARY
#define FLOW_BINARY(K) case K: { auto* b = static_cast<struct K*>(n); expression(b->l_node); expression(b->r_node); break; }
        FLOW_BINARY(NodeBinaryMultiplicative)
        FLOW_BINARY(NodeBinaryDivision)
        FLOW_BINARY(NodeBinaryRemainder)
        FLOW_BINARY(NodeBinaryAdditive)
        FLOW_BINARY(NodeBinarySubtraction)
        FLOW_BINARY(NodeBinaryShiftLeft)
        FLOW_BINARY(NodeBinaryShiftRight)
        FLOW_BINARY(NodeBinaryEqual)
        FLOW_BINARY(NodeBinaryNotEqual)
        FLOW_BINARY(NodeBinaryLess)
        FLOW_BINARY(NodeBinaryGreater)
        FLOW_BINARY(NodeBinaryLessEqual)
        FLOW_BINARY(NodeBinaryGreaterEqual)
        FLOW_BINARY(NodeBinaryBitwiseAnd)
        FLOW_BINARY(NodeBinaryBitwiseXor)
        FLOW_BINARY(NodeBinaryBitwiseOr)
#undef FLOW_BINARY
        default: break;
        }
    }

    void statement(Node* raw, bool tail = false) {
        Node* n = unwrap(raw);
        if (!n) return;
        if (n->type == NodeStatementsScope) {
            auto& nodes = static_cast<struct NodeStatementsScope*>(n)->nodes;
            names.emplace_back();
            for (size_t i = 0; i < nodes.size(); ++i)
                statement(nodes[i], tail && i + 1 == nodes.size());
            leave();
            return;
        }
        if (n->type == NodeFunctionDeclaration || n->type == NodeStructDeclaration ||
            n->type == NodeEnumDeclaration) return;
        if (raw->statement_token) op({Kind::Statement, raw});
        switch (n->type) {
        case NodeVariableDeclaration: {
            auto* d = static_cast<struct NodeVariableDeclaration*>(n);
            expression(d->value_node);
            int src = lookup(d->value_node);
            int root = -1;
            bool ref = false, global = false;
            for (auto* mod = raw; mod && mod->type == NodeModifier; ) {
                auto* m = static_cast<struct NodeModifier*>(mod);
                ref |= m->name == "ref";
                global |= m->name == "global";
                mod = m->node;
            }
            if (ref && src < 0) root = storageRoot(d->value_node);
            auto fact = value(d->value_node);
            fact.assigned = d->value_node != nullptr;
            Type annotation = types.typeFromTypeExpr(d->type_node);
            if (!lumen_rules::unknown(annotation) && !lumen_rules::containsPending(annotation))
                fact.type = annotation;
            int id = declare(d->name);
            if (global || (!function && names.size() == 1)) external.insert(id);
            if (ref && src >= 0) {
                aliases.emplace(id, src);
                return;
            }
            if (ref) borrowedRoot.emplace(id, root);
            op({Kind::Write, n, id, src, fact});
            break;
        }
        case NodeIf: {
            auto* branch = static_cast<struct NodeIf*>(n);
            int yes = graph.block(), no = graph.block(), join = graph.block();
            condition(branch->condition, yes, no);
            here = yes;
            scoped(branch->then_body, tail);
            graph.link(here, join);
            here = no;
            scoped(branch->else_body, tail);
            graph.link(here, join);
            here = join;
            break;
        }
        case NodeWhile: case NodeFor: case NodeForEach: {
            names.emplace_back();
            Node *test = nullptr, *body = nullptr, *step = nullptr;
            struct NodeForEach* each = nullptr;
            if (n->type == NodeWhile) {
                auto* w = static_cast<struct NodeWhile*>(n);
                test = w->condition;
                body = w->body;
            } else if (n->type == NodeFor) {
                auto* f = static_cast<struct NodeFor*>(n);
                statement(f->init);
                test = f->check;
                step = f->update;
                body = f->body;
            } else {
                each = static_cast<struct NodeForEach*>(n);
                expression(each->source);
                body = each->body;
            }
            int head = graph.block(), enter = graph.block(), done = graph.block();
            int update = step ? graph.block() : head;
            graph.link(here, head);
            here = head;
            if (!test && !each) graph.link(head, enter);
            else condition(test, enter, done);
            here = enter;
            if (each && each->decl) op({Kind::Write, each->decl, declare(each->decl->name)});
            loops.push_back({done, update, names.size()});
            scoped(body);
            loops.pop_back();
            graph.link(here, update);
            if (step) {
                here = update;
                expression(step);
                graph.link(here, head);
            }
            here = done;
            leave();
            break;
        }
        case NodeBreak: case NodeContinue:
            if (!loops.empty()) {
                dropFrom(loops.back().depth);
                jump(n->type == NodeBreak ? loops.back().stop : loops.back().step);
            }
            break;
        case NodeReturn: {
            auto* r = static_cast<struct NodeReturn*>(n);
            if (!r->expr) op({Kind::BareReturn, n});
            expression(r->expr);
            escape(n, r->expr);
            graph.blocks[here].result = n;
            jump(Graph::returned);
            break;
        }
        case NodeExit:
            expression(static_cast<struct NodeExit*>(n)->expr);
            jump(Graph::terminated);
            break;
        case NodeEcho: expression(static_cast<struct NodeEcho*>(n)->expr); break;
        case NodeOut:
            for (auto* x : static_cast<struct NodeOut*>(n)->exprs) expression(x);
            break;
        case NodeOutln:
            for (auto* x : static_cast<struct NodeOutln*>(n)->exprs) expression(x);
            break;
        case NodeAssert: {
            auto* a = static_cast<struct NodeAssert*>(n);
            int pass = graph.block(), fail = graph.block();
            condition(a->check, pass, fail);
            here = fail;
            expression(a->message);
            graph.link(here, Graph::terminated);
            here = pass;
            break;
        }
        case NodeAppend: {
            auto* a = static_cast<struct NodeAppend*>(n);
            expression(a->array_expr); expression(a->value_expr);
            break;
        }
        case NodeReserve: {
            auto* r = static_cast<struct NodeReserve*>(n);
            expression(r->array_expr); expression(r->count_expr);
            break;
        }
        case NodeDelete: {
            auto* d = static_cast<struct NodeDelete*>(n);
            expression(d->expr); expression(d->index);
            break;
        }
        case NodeEvalBlock: statement(static_cast<struct NodeEvalBlock*>(n)->body); break;
        case NodeNamespace: scoped(static_cast<struct NodeNamespace*>(n)->body); break;
        default:
            expression(n);
            if (tail && n->type != NodeBinaryAssignment) {
                escape(raw, n);
                graph.blocks[here].result = n;
                jump(Graph::returned);
            }
            break;
        }
    }

public:
    explicit Builder(Types& t) : types(t) {}
    Graph build(struct NodeFunctionDeclaration* fn) {
        function = fn;
        if (fn) {
            for (auto& p : fn->params) {
                Fact fact;
                fact.type = types.typeFromTypeExpr(p.type);
                if (lumen_rules::containsPending(fact.type)) fact.type = Ty::Unknown;
                if (fact.type.isUnion())
                    for (auto& member : fact.type.container_1)
                        if (member == Ty::Null) fact.nulls = Nullness::MaybeNull;
                int id = declare(p.name);
                if (std::find(p.modifiers.begin(), p.modifiers.end(), "ref") != p.modifiers.end())
                    external.insert(id);
                op({Kind::Write, nullptr, id, -1, fact});
            }
            statement(fn->body, fn->return_type && !fn->returns_ref);
        } else {
            for (auto* n : types.ast) statement(n);
        }
        graph.link(here, Graph::fallthrough);
        return std::move(graph);
    }
};
}
