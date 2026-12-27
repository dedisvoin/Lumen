#pragma once
#include "TypeConversion.h"

// Analyzer-only identities. Neither is a type name in Lumen.
namespace Ty {
inline const Type Unknown(BASE, "<unknown>");
inline const Type Error(BASE, "<error>");
}

namespace lumen_rules {
inline bool pending(const Type& t) {
    return t.type == BASE && (t.id == Ty::Unknown.id || t.id == Ty::Error.id);
}
inline bool containsPending(const Type& t) {
    if (t.type == BASE) return pending(t);
    for (const auto* group : {&t.container_1, &t.container_2, &t.container_3})
        for (const auto& part : *group) if (containsPending(part)) return true;
    return false;
}
inline Type normalize(const Type& t) {
    if (!t.isUnion() || t.container_1.empty()) return t;
    Type result = normalize(t.container_1.front());
    for (size_t i = 1; i < t.container_1.size(); ++i)
        result = result | normalize(t.container_1[i]);
    return result;
}
inline bool unknown(const Type& t) { return t.isAny() || t.isAuto() || pending(t); }
}
