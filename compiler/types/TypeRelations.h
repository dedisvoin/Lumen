#pragma once
#include "TypeNormalization.h"

namespace lumen_rules {
enum class Match { Exact, Convertible, RuntimeCheck, Incompatible };

// Compatibility is directional. Mutable views must not change the
// representation of the underlying storage.
inline Match relation(const Type& src, const Type& dst, Node* expr = nullptr, bool byRef = false) {
    if (unknown(dst) || src == dst) return Match::Exact;
    if (unknown(src)) return Match::RuntimeCheck;
    if (src.isUnion()) {
        Match result = Match::Exact;
        for (auto& arm : src.container_1) {
            Match m = relation(arm, dst, nullptr, byRef);
            if (m == Match::Incompatible) return m;
            if (m != Match::Exact) result = m;
        }
        return result;
    }
    if (src.isPointer() && dst.isPointer() && !src.container_1.empty() && !dst.container_1.empty()) {
        const auto& from = src.container_1.front();
        const auto& to = dst.container_1.front();
        if (!unknown(to) && !unknown(from) && !(from == to) && !(from == Ty::Null))
            return Match::Incompatible;
    }
    if (src >> dst) return Match::Exact;
    if (src == Ty::Null && dst.isPointer()) return Match::Exact;
    if (dst.isUnion()) {
        Match best = Match::Incompatible;
        for (auto& arm : dst.container_1) {
            Match m = relation(src, arm, expr, byRef);
            if (m < best) best = m;
        }
        return best;
    }
    if (!byRef && canConvert(src, dst, expr)) return Match::Convertible;
    return Match::Incompatible;
}
inline bool adapt(Value& v, const Type& dst, Node* expr=nullptr, bool byRef=false) {
    auto m = relation(v.T, dst, expr, byRef);
    if (m == Match::Incompatible) return false;
    if (m == Match::Convertible) {
        if (dst.isUnion()) {
            for (auto& member : dst.container_1)
                if (canConvert(v.T, member, expr)) { v = converted(v, member); break; }
        } else v = converted(v, dst);
    }
    return true;
}
}
