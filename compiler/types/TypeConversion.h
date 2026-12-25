#pragma once
#include <limits>
#include "../ASTGenerator.cpp"
#include "../runtime/Values.cpp"
#define LUMEN_NUMERIC_ONLY
#include "../runtime/lumen_rt.h"
#undef LUMEN_NUMERIC_ONLY

namespace lumen_rules {
inline Node* unwrap(Node* n) {
    while (n && n->type == NodeScope) n = static_cast<struct NodeScope*>(n)->node;
    return n;
}
inline bool integerLiteral(Node* expr, long long& value) {
    Node* n = unwrap(expr);
    if (!n) return false;
    if (n->type == NodeNumber) {
        auto* v = static_cast<struct NodeNumber*>(n);
        if (!v->is_integer) return false;
        value = v->int_value;
        return true;
    }
    if (n->type == NodeUnaryMinus && integerLiteral(static_cast<struct NodeUnaryMinus*>(n)->node, value)) {
        if (value == (std::numeric_limits<long long>::min)()) return false;
        value = -value;
        return true;
    }
    if (n->type == NodeUnaryPlus) return integerLiteral(static_cast<struct NodeUnaryPlus*>(n)->node, value);
    return false;
}
inline bool canConvert(const Type& src, const Type& dst, Node* expr) {
    if (src.type != BASE || dst.type != BASE) return false;
    long long value = 0;
    bool literal = integerLiteral(expr, value);
    return numeric(src.name.to_utf8(), dst.name.to_utf8(), literal, value);
}
inline Value converted(const Value& v, const Type& t) {
    if (v.T == t) return v;
    if (t == Ty::i8) return new_i8(getNumberFromType<int64_t>(v));
    if (t == Ty::i16) return new_i16(getNumberFromType<int64_t>(v));
    if (t == Ty::i32) return new_i32(getNumberFromType<int64_t>(v));
    if (t == Ty::i64) return new_i64(getNumberFromType<int64_t>(v));
    if (t == Ty::f16) return new_f16(getNumberFromType<double>(v));
    if (t == Ty::f32) return new_f32(getNumberFromType<double>(v));
    if (t == Ty::f64) return new_f64(getNumberFromType<double>(v));
    return v;
}
}
