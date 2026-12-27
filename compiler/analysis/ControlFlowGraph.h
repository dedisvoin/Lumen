#pragma once
#include "FlowState.h"
#include <vector>
#include <set>

namespace flow {
enum class Kind { Statement, Read, Deref, Write, Invalidate, Forget, Drop, BareReturn, Escape };
struct Op {
    Kind kind;
    Node* node;
    int id = -1;
    int source = -1;
    Fact fact;
};
struct Edge {
    int target;
    int id = -1;
    bool equal = false;
    Type tested = Ty::Any;
};
struct Block {
    std::vector<Op> ops;
    std::vector<Edge> edges;
    Node* result = nullptr;  // explicit return or implicit tail expression
};
struct Graph {
    std::set<int> reassigned;
    std::map<int, String> addressTaken;
    static constexpr int entry = 0, fallthrough = 1, returned = 2, terminated = 3;
    std::vector<Block> blocks = std::vector<Block>(4);
    int block() {
        blocks.emplace_back();
        return int(blocks.size()) - 1;
    }
    void link(int from, int to) { blocks[from].edges.push_back({to}); }
};
}
