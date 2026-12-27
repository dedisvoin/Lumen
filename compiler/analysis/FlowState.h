#pragma once
#include "../types/TypeNormalization.h"
#include <map>
#include <set>

namespace flow {
enum class Nullness { Unknown, Null, NonNull, MaybeNull };

struct Fact {
    Type type = Ty::Unknown;
    Nullness nulls = Nullness::Unknown;
    bool assigned = true;
    bool refined = false;
    // Local storage roots, keyed by declaration, never by variable spelling.
    std::set<int> owners;
    bool otherOrigin = true;
    bool outOfScope = false;
    bool freshAllocation = false;

    bool merge(const Fact& rhs) {
        bool changed = false;
        auto count = owners.size();
        owners.insert(rhs.owners.begin(), rhs.owners.end());
        changed |= owners.size() != count;
        if (rhs.otherOrigin && !otherOrigin) { otherOrigin = true; changed = true; }
        if (rhs.outOfScope && !outOfScope) { outOfScope = true; changed = true; }
        if (freshAllocation && !rhs.freshAllocation) { freshAllocation = false; changed = true; }
        if (type != rhs.type && type != Ty::Unknown) {
            Type combined = lumen_rules::pending(rhs.type) ? Ty::Unknown : type | rhs.type;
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
