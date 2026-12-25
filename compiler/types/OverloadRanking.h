#pragma once
#include <vector>
#include <utility>

namespace lumen_rules {
    // Both evaluators rank arguments in source order, even for named calls.
    // The second pass checks candidates skipped as incomparable in the first.
    template<class Candidate>
    Candidate* uniqueBest(std::vector<Candidate>& viable) {
        if (viable.empty()) return nullptr;
        auto better = [](const Candidate& a, const Candidate& b) {
            bool strict = false;
            for (size_t i = 0; i < a.ranks.size(); ++i) {
                if (a.ranks[i] > b.ranks[i]) return false;
                strict |= a.ranks[i] < b.ranks[i];
            }
            return strict;
        };
        // A unique winner must dominate every other candidate, including
        // earlier incomparable ones. Two linear passes suffice.
        auto* best = &viable.front();
        for (auto& c : viable) if (better(c, *best)) best = &c;
        for (auto& c : viable)
            if (&c != best && !better(*best, c)) return nullptr;
        return best;
    }
}
