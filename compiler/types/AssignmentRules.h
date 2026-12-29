#pragma once
#include "TypeConstraints.h"
namespace lumen_rules {
inline bool warnOnWrite(const Type& declared, const Type& actual, Node* expr) {
    return softAnnotation(declared) && relation(actual, declared, expr) == Match::Incompatible;
}
inline bool matches(const Type& declared, const Type& actual, Node* expr=nullptr, bool ref=false) {
    return relation(actual, declared, expr, ref) != Match::Incompatible;
}
// A literal's observed length is not a storage constraint.
inline Type storageType(Type type) {
    if (type.isArray() && !type.fixed_extent) type.size = -1;
    return type;
}
inline bool acceptsArray(const Type& expected, const Type& actual) {
    if (!expected.isArray() || !actual.isArray()) return true;
    if (expected.fixed_extent && actual.size >= 0 && expected.size != actual.size) return false;
    return expected.container_1.empty() || actual.container_1.empty() || actual.pending_element ||
           matches(expected.container_1.front(), actual.container_1.front());
}
inline Type withArrayContract(const Type& expected, Type actual) {
    if (expected.isArray() && actual.isArray() && !expected.pending_element &&
            !expected.container_1.empty()) {
        actual.container_1 = expected.container_1;
        actual.fixed_extent = expected.fixed_extent;
        actual.pending_element = false;
    }
    return actual;
}
}
