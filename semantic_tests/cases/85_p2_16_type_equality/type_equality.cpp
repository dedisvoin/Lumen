// @name: P2-16 Type::operator== is strict; operator>> keeps wildcard assignability
// C++-unit case: compiled and run by semantic_tests/run_semantic_tests.py.
#include <cstdint>
#include "../../../compiler/core/TypeSystem.cpp"

#include <iostream>

int main() {
    int fails = 0;
    auto check = [&](bool ok, const char* what) {
        if (!ok) {
            std::cerr << "FAIL: " << what << "\n";
            ++fails;
        }
    };

    // Equality is structural: any/auto match only themselves.
    check(Ty::Any == Ty::Any, "any == any");
    check(!(Ty::Any == Ty::i64), "any == i64 must be false");
    check(!(Ty::i64 == Ty::Any), "i64 == any must be false");
    check(Ty::Auto == Ty::Auto, "auto == auto");
    check(!(Ty::Auto == Ty::i64), "auto == i64 must be false");
    check(!(Ty::i64 == Ty::Auto), "i64 == auto must be false");
    check(!(Ty::Any == Ty::Auto), "any == auto must be false");

    // Distinct unions are not equal even though they share members.
    check(Ty::Integer == Ty::Integer, "Integer == Integer");
    check(!(Ty::Integer == Ty::Numeric), "Integer == Numeric must be false");

    // Assignability still uses the wildcard rules from operator>>.
    check(Ty::i64 >> Ty::Any, "i64 >> any (any target accepts everything)");
    check(!(Ty::Any >> Ty::i64), "any >> i64 must be false");
    check(Ty::i64 >> Ty::Auto, "i64 >> auto (auto target accepts everything)");
    check((Ty::Any | Ty::i64).isAny(), "any | i64 stays any");

    if (fails) {
        std::cerr << fails << " assertion(s) failed\n";
        return 1;
    }
    std::cout << "type equality ok\n";
    return 0;
}
