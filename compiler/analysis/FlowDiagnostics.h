#pragma once
#include "../core/ErrorBase.cpp"

namespace flow {
inline BaseError expiredAddress(const Token& token) {
    return BaseError("Pointer may refer to a variable outside its scope", token)
        .withType(MessageType::Warning).withCode(226).asWarning()
        .withHint("Keep the owner in scope until the last dereference.");
}
inline BaseError possibleEscape(const Token& token) {
    return BaseError("Returned address may refer to local storage", token)
        .withType(MessageType::Warning).withCode(227).asWarning()
        .withHint("Return a value or an address that outlives the function on every path.");
}
inline BaseError unreachable(const Token& token) {
    return BaseError("Unreachable code", token).withType(MessageType::Warning)
        .withCode(220).asWarning().withHint("No control-flow path reaches this statement.");
}
inline BaseError missingReturn(const Token& token) {
    return BaseError("Not all control paths return a value", token)
        .withType(MessageType::ExecutableError).withCode(221)
        .withHint("Return a value on every path that reaches the end of the function.");
}
inline BaseError unassigned(const Token& token) {
    return BaseError(String("Variable '") + token.value + "' may be uninitialized", token)
        .withType(MessageType::Warning).withCode(222).asWarning()
        .withHint("Assign a value on every path before reading this variable.");
}
inline BaseError possibleNull(const Token& token) {
    return BaseError("Pointer may be null on this path", token)
        .withType(MessageType::Warning).withCode(223).asWarning()
        .withHint("Check the pointer against null before dereferencing it.");
}
inline BaseError definiteNull(const Token& token) {
    return BaseError("Operator '*' cannot be applied to type 'Null'", token)
        .withType(MessageType::ExecutableError).withCode(224)
        .withHint("The pointer is null on every path reaching this dereference.");
}
}
