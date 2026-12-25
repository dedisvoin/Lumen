#pragma once
#include "TypeConstraints.h"
namespace lumen_rules {
inline bool warnOnWrite(const Type& declared, const Type& actual, Node* expr) {
    return softAnnotation(declared) && relation(actual, declared, expr) == Match::Incompatible;
}
inline bool matches(const Type& declared, const Type& actual, Node* expr=nullptr, bool ref=false) {
    return relation(actual, declared, expr, ref) != Match::Incompatible;
}
}
