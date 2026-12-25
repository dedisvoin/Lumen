#pragma once
#include "TypeConversion.h"

namespace lumen_rules {
inline Type normalize(const Type& t) {
    if (!t.isUnion() || t.container_1.empty()) return t;
    Type result = normalize(t.container_1.front());
    for (size_t i = 1; i < t.container_1.size(); ++i)
        result = result | normalize(t.container_1[i]);
    return result;
}
inline bool unknown(const Type& t) { return t.isAny() || t.isAuto(); }
}
