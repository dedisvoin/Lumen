#pragma once
#include "../core/TypeSystem.cpp"
#include <map>

namespace flow {
enum class Nullness { Unknown, Null, NonNull, MaybeNull };

struct Fact {
    Type type = Ty::Any;
    Nullness nulls = Nullness::Unknown;
    bool assigned = true;
    bool refined = false;

    bool merge(const Fact& rhs) {
        bool changed = false;
        if (!(type == rhs.type) && !type.isAny()) {
            Type combined = rhs.type.isAny() ? Ty::Any : type | rhs.type;
            if (!(combined == type)) {
                type = std::move(combined);
                changed = true;
            }
        }
        if (nulls != rhs.nulls && nulls != Nullness::Unknown) {
            Nullness next = rhs.nulls == Nullness::Unknown ? Nullness::Unknown : Nullness::MaybeNull;
            if (next != nulls) { nulls = next; changed = true; }
        }
        if (assigned && !rhs.assigned) { assigned = false; changed = true; }
        if (refined && !rhs.refined) { refined = false; changed = true; }
        return changed;
    }
};

// Identities belong to declarations, not spellings. Unreachable is the
// bottom state; unknown data in a reachable block is a different fact.
struct State {
    bool reachable = false;
    std::map<int, Fact> vars;
    bool merge(const State& rhs) {
        if (!rhs.reachable) return false;
        if (!reachable) { *this = rhs; return true; }
        bool changed = false;
        for (auto& [id, fact] : rhs.vars) {
            auto [it, added] = vars.try_emplace(id, fact);
            if (added || it->second.merge(fact)) changed = true;
        }
        return changed;
    }
};
}
