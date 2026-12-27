#pragma once
#include "CFGBuilder.h"
#include "FlowDiagnostics.h"
#include <deque>

namespace flow {
inline bool permitsNull(const Type& type) {
    if (lumen_rules::unknown(type) || type == Ty::Null) return true;
    if (type.isUnion())
        for (auto& t : type.container_1) if (permitsNull(t)) return true;
    return false;
}

inline void restrictEdge(State& state, const Edge& edge) {
    auto it = state.vars.find(edge.id);
    if (it == state.vars.end() || lumen_rules::unknown(edge.tested)) return;
    Fact& f = it->second;
    if (edge.tested == Ty::Null) {
        if ((edge.equal && f.nulls == Nullness::NonNull) ||
            (!edge.equal && f.nulls == Nullness::Null)) {
            state.reachable = false;
            return;
        }
        f.nulls = edge.equal ? Nullness::Null : Nullness::NonNull;
    }
    // Preserve pointer types on null checks; nullability is tracked separately.
    if (!f.type.isUnion()) return;
    Type result = Ty::Any;
    bool matched = false;
    for (auto& member : f.type.container_1) {
        bool same = member == edge.tested;
        matched |= same;
        if (same == edge.equal) result = result.isAny() ? member : result | member;
    }
    if (matched && !result.isAny()) {
        f.type = result;
        f.refined = true;
    }
}

template<class Types>
class Solver {
    Types& types;
    struct NodeFunctionDeclaration* fn;
    Graph graph;
    std::vector<State> incoming;
    bool requiresValue;
    std::set<Node*> reported;

    static void invalidate(Fact& f) {
        // Consecutive calls can invalidate the same fact many times.
        if (f.type != Ty::Unknown) f.type = Ty::Unknown;
        f.nulls = Nullness::Unknown;
        f.refined = false;
        f.owners.clear();
        f.outOfScope = false;
        f.otherOrigin = true;
        f.freshAllocation = false;
    }

    void transfer(State& state, const Op& op, bool publish) {
        switch (op.kind) {
        case Kind::Write: {
            Fact next = op.fact;
            auto src = state.vars.find(op.source);
            if (src != state.vars.end()) {
                next = src->second;
                next.assigned = true;
            }
            state.vars.insert_or_assign(op.id, std::move(next));
            break;
        }
        case Kind::Drop:
            state.vars.erase(op.id);
            if (graph.addressTaken.count(op.id))
                for (auto& [id, fact] : state.vars)
                    if (fact.owners.count(op.id)) fact.outOfScope = true;
            break;
        case Kind::Escape: {
            if (!publish) break;
            auto source = state.vars.find(op.source);
            const auto& fact = source == state.vars.end() ? op.fact : source->second;
            if (fact.freshAllocation) types.flowCheckedEscapes.insert(op.node);
            if (fact.owners.empty()) break;
            const Token& tok = op.node->type == NodeReturn
                ? static_cast<struct NodeReturn*>(op.node)->token
                : op.node->statement_token ? *op.node->statement_token : fn->name_token;
            types.flowCheckedEscapes.insert(op.node);
            if (fact.otherOrigin)
                types.error_container.addError(possibleEscape(tok));
            else
                types.error_container.addError(DEEP_ERRORS::POINTER_ESCAPES_SCOPE(
                    tok, graph.addressTaken.at(*fact.owners.begin())));
            break;
        }
        case Kind::Invalidate:
            for (auto& pair : state.vars) invalidate(pair.second);
            break;
        case Kind::Forget:
            if (state.vars.count(op.id)) invalidate(state.vars.at(op.id));
            break;
        case Kind::Read: case Kind::Deref: {
            if (!publish) break;
            auto it = state.vars.find(op.id);
            if (it == state.vars.end()) break;
            auto& fact = it->second;
            if (op.kind == Kind::Read) {
                auto* v = static_cast<struct NodeVariable*>(op.node);
                if (!fact.assigned && reported.insert(v).second)
                    types.error_container.addError(unassigned(v->token));
                bool changedType = graph.reassigned.count(op.id) && !lumen_rules::unknown(fact.type)
                    && !(fact.type == Ty::Null);
                if (fact.refined || fact.type.isUnion() || changedType) {
                    types.flowTypes.insert_or_assign(v, fact.type);
                    auto& pos = v->token.position;
                    types.flowHints[pos.file_path].insert_or_assign(
                        (uint64_t(uint32_t(pos.line)) << 32) | uint32_t(pos.index), fact.type);
                }
            } else if (fact.assigned && reported.insert(op.node).second) {
                auto& tok = static_cast<struct NodeUnaryDereference*>(op.node)->token;
                if (fact.outOfScope) types.error_container.addError(expiredAddress(tok));
                if (fact.nulls == Nullness::Null) types.error_container.addError(definiteNull(tok));
                if (fact.nulls == Nullness::MaybeNull) types.error_container.addError(possibleNull(tok));
            }
            break;
        }
        case Kind::BareReturn:
            if (publish && requiresValue)
                types.error_container.addError(missingReturn(static_cast<struct NodeReturn*>(op.node)->token));
            break;
        case Kind::Statement: break;
        }
    }

    // Backward liveness keeps each incoming state proportional to the
    // variables actually used downstream, including loop-carried reads.
    std::vector<std::set<int>> liveInputs() const {
        const int count = int(graph.blocks.size());
        std::vector<std::vector<int>> parents(count);
        std::vector<std::set<int>> live(count);
        std::vector<bool> queued(count, true);
        std::deque<int> work;
        for (int i = count - 1; i >= 0; --i) {
            for (auto& edge : graph.blocks[i].edges) parents[edge.target].push_back(i);
            work.push_back(i);
        }
        while (!work.empty()) {
            int i = work.front();
            work.pop_front();
            queued[i] = false;
            auto& block = graph.blocks[i];
            std::set<int> needed;
            for (auto& edge : block.edges) {
                auto& child = live[edge.target];
                needed.insert(child.begin(), child.end());
                if (edge.id >= 0) needed.insert(edge.id);
            }
            for (auto it = block.ops.rbegin(); it != block.ops.rend(); ++it) {
                if (it->kind == Kind::Write || it->kind == Kind::Drop) needed.erase(it->id);
                if (it->kind == Kind::Read || it->kind == Kind::Deref) needed.insert(it->id);
                if (it->source >= 0) needed.insert(it->source);
            }
            if (needed == live[i]) continue;
            live[i] = std::move(needed);
            for (int parent : parents[i]) {
                if (queued[parent]) continue;
                work.push_back(parent);
                queued[parent] = true;
            }
        }
        return live;
    }

public:
    Solver(Types& t, struct NodeFunctionDeclaration* f)
        : types(t), fn(f), graph(Builder<Types>(t).build(f)), incoming(graph.blocks.size()),
          requiresValue(f && f->return_type && !f->is_extern &&
              (f->returns_ref || !permitsNull(t.typeFromTypeExpr(f->return_type)))) {}

    // Query only after run(), when the reachability worklist has converged.
    bool collectResults(std::set<Node*>& sites) const {
        for (size_t i = 0; i < graph.blocks.size(); ++i)
            if (incoming[i].reachable && graph.blocks[i].result)
                sites.insert(graph.blocks[i].result);
        return incoming[Graph::fallthrough].reachable;
    }

    void run() {
        // Monotone joins over a finite set of source types. No iteration
        // count, recursion or execution of the analyzed program is involved.
        auto live = liveInputs();
        std::deque<int> work{Graph::entry};
        std::vector<bool> queued(graph.blocks.size());
        incoming[Graph::entry].reachable = true;
        while (!work.empty()) {
            int i = work.front();
            work.pop_front();
            queued[i] = false;
            auto& block = graph.blocks[i];
            if (block.edges.empty()) continue;
            State out = incoming[i];
            for (auto& action : block.ops) transfer(out, action, false);
            for (const auto& edge : block.edges) {
                State candidate;
                candidate.reachable = true;
                for (int id : live[edge.target]) {
                    auto it = out.vars.find(id);
                    if (it != out.vars.end()) candidate.vars.emplace(id, it->second);
                }
                // A condition can prove an edge impossible even when its
                // operand has no further uses on that edge.
                if (edge.id >= 0 && !live[edge.target].count(edge.id)) {
                    auto it = out.vars.find(edge.id);
                    if (it != out.vars.end()) candidate.vars.emplace(edge.id, it->second);
                    restrictEdge(candidate, edge);
                    candidate.vars.erase(edge.id);
                } else restrictEdge(candidate, edge);
                if (incoming[edge.target].merge(candidate) && !queued[edge.target]) {
                    queued[edge.target] = true;
                    work.push_back(edge.target);
                }
            }
        }
        // Emit only after convergence, never on a speculative loop pass.
        for (size_t i = 0; i < graph.blocks.size(); ++i) {
            auto& state = incoming[i];
            if (!state.reachable && graph.blocks[i].result)
                types.flowCheckedEscapes.insert(graph.blocks[i].result);
            for (auto& action : graph.blocks[i].ops) {
                if (state.reachable) transfer(state, action, true);
                else if (action.kind == Kind::Statement) {
                    types.error_container.addError(unreachable(*action.node->statement_token));
                    break;
                }
            }
        }
        if (requiresValue && incoming[Graph::fallthrough].reachable)
            types.error_container.addError(missingReturn(fn->name_token));
    }
};
}
