#pragma once
#include <limits>
#include "../ASTGenerator.cpp"
#include "../core/TypeSystem.cpp"
#define LUMEN_NUMERIC_ONLY
#include "../runtime/lumen_rt.h"
#undef LUMEN_NUMERIC_ONLY

namespace lumen_rules {
inline Node* unwrap(Node* n) {
    while (n && n->type == NodeScope) n = static_cast<struct NodeScope*>(n)->node;
    return n;
}
inline bool mixedNumbers(const Type& left, const Type& right) {
    return left.isBase() && right.isBase() && left != right
        && isNumberType(left) && isNumberType(right);
}
}
