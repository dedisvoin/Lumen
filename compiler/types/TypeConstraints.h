#pragma once
#include "TypeRelations.h"
namespace lumen_rules {
inline bool annotatedScalar(const Type& t) {
    if (t.type != BASE || unknown(t)) return false;
    auto name = t.name.to_utf8();
    return intWidth(name) || precision(name) || t == Ty::Bool || t == Ty::Char || t == Ty::Str;
}
inline bool softAnnotation(const Type& t) {
    if (!t.isUnion()) return annotatedScalar(t);
    for (auto& m : t.container_1) if (!(m == Ty::Null) && !annotatedScalar(m)) return false;
    return true;
}
inline BaseError annotationWarning(const Token& token, const Type& target, const Type& source) {
    return BaseError(String("Value of type '") + source.toString() + "' differs from annotation '" +
                     target.toString() + "'", token).withType(MessageType::Warning).withCode(225)
        .asWarning().withHint("Use 'any' for a dynamic binding or 'strict' to enforce the annotation.");
}
}
