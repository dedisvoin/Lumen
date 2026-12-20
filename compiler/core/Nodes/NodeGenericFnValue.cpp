#include "NodeBase.cpp"

#pragma once

// `id:[i64]` в позиции значения: callable-значение функции с явными
// generic-аргументами (без вызова). Прямой вызов `id:[i64](x)` по-прежнему
// разбирается как NodeFunctionCall с pending_generics.
struct NodeGenericFnValue final: Node {
    Node* callee;
    std::vector<Node*> generics;
    Token token;                    // токен '[' — для диагностик
    std::vector<String> param_names; // имена из :<name, ...> (пусто — выбор по числу генериков)
    Token names_open;               // токен '<' — для диагностик селектора

    NodeGenericFnValue(Node* callee, std::vector<Node*> generics, Token token,
                       std::vector<String> param_names = {}, Token names_open = Token()) :
        Node(NodeTypes::NodeGenericFnValue, EX),
        callee(callee), generics(std::move(generics)), token(token),
        param_names(std::move(param_names)), names_open(names_open) {}
};
