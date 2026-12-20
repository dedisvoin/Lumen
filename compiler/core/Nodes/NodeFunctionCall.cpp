#include "NodeBase.cpp"

#pragma once

struct NodeFunctionCall final: Node {
    Node* callee;
    std::vector<Node*> generics;
    std::vector<Node*> args;
    Token name_token;      // токен имени функции (начало спана вызова для диагностик)
    Token open_token;      // токен '(' вызова
    Token close_token;     // токен ')' вызова
    Token gen_open_token;  // токен '[' генерик-аргументов
    Token gen_close_token; // токен ']' генерик-аргументов
    std::vector<String> param_names; // имена из :<name, ...> для выбора перегрузки
    Token names_open;               // токен '<' — для диагностик селектора

    NodeFunctionCall(Node* callee, std::vector<Node*> args, std::vector<Node*> generics = {},
                     Token open_token = Token(), Token close_token = Token(),
                     Token gen_open_token = Token(), Token gen_close_token = Token(),
                     Token name_token = Token(),
                     std::vector<String> param_names = {}, Token names_open = Token()) :
        Node(NodeTypes::NodeFunctionCall, EX), callee(callee), generics(generics), args(args),
        name_token(name_token), open_token(open_token), close_token(close_token),
        gen_open_token(gen_open_token), gen_close_token(gen_close_token),
        param_names(std::move(param_names)), names_open(names_open) {}
};
