#include "NodeBase.cpp"
#pragma once

struct NodeTupleType final: Node {
    std::vector<Node*> types;
    // Конструктор `Tuple[T, U]{…}`: элементы, переданные в '{}'. has_body
    // отличает `Tuple[T, U]` (тип-аннотация) от `Tuple[T, U]{}` (конструктор с
    // пустым телом) — без него пустой список неотличим от отсутствия тела.
    std::vector<Node*> items;
    bool has_body = false;
    Token open_token, close_token;
    NodeTupleType(std::vector<Node*> types) :
        Node(NodeTypes::NodeTupleType, EX),
        types(types) {}
};
