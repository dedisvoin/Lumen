// Shared by the compiler and standalone generated programs. Keep this
// section independent of Box and the AST so lumen_rt.h remains portable.
#ifndef LUMEN_NUMERIC_RULES
#define LUMEN_NUMERIC_RULES
#include <string_view>
namespace lumen_rules {
inline int intWidth(std::string_view t) {
    return t=="i8" ? 8 : t=="i16" ? 16 : t=="i32" ? 32 : t=="i64" ? 64 : 0;
}
inline int precision(std::string_view t) {
    return t=="f16" ? 11 : t=="f32" ? 24 : t=="f64" ? 53 : 0;
}

}
#endif

#ifndef LUMEN_NUMERIC_ONLY
#pragma once

#include <string>
#include <map>
#include <unordered_map>
#include <iostream>
#include <cmath>
#include <vector>
#include <memory>
#include <functional>
#include <cstdlib>
#include <cstring>
#include <cstdio>
#include <algorithm>
#include <set>
#include <cstdint>
#include <type_traits>

namespace rt {

[[noreturn]] static inline void rt_fatal(const std::string& msg) {
    std::cerr << "runtime error: " << msg << std::endl;
    std::exit(1);
}

struct Ctx;
struct Box;
using FnPtr = Box (*)(Ctx, const std::vector<Box>&);
using ClosFn = std::function<Box(Ctx, const std::vector<Box>&)>;

// char в Lumen — полный Unicode-символ (кодовая точка), поэтому хранится как
// char32_t, а строки (str) — как UTF-8. Эти два помощника конвертируют кодовая
// точка <-> UTF-8, чтобы 'я'/'中'/'🙂' не обрезались до одного байта.
static inline std::string utf8_encode(char32_t cp) {
    std::string r;
    if (cp < 0x80) {
        r.push_back(static_cast<char>(cp));
    } else if (cp < 0x800) {
        r.push_back(static_cast<char>(0xC0 | (cp >> 6)));
        r.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
    } else if (cp < 0x10000) {
        r.push_back(static_cast<char>(0xE0 | (cp >> 12)));
        r.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
        r.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
    } else if (cp <= 0x10FFFF) {
        r.push_back(static_cast<char>(0xF0 | (cp >> 18)));
        r.push_back(static_cast<char>(0x80 | ((cp >> 12) & 0x3F)));
        r.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
        r.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
    }
    return r;
}

// Декодирование одной кодовой точки UTF-8 из позиции pos; len — сколько байт занято.
static inline char32_t utf8_decode(const std::string& s, size_t pos, size_t& len) {
    unsigned char c = static_cast<unsigned char>(s[pos]);
    if ((c & 0x80) == 0) { len = 1; return c; }
    char32_t cp; size_t n;
    if ((c & 0xE0) == 0xC0) { cp = c & 0x1F; n = 2; }
    else if ((c & 0xF0) == 0xE0) { cp = c & 0x0F; n = 3; }
    else if ((c & 0xF8) == 0xF0) { cp = c & 0x07; n = 4; }
    else { len = 1; return c; }
    if (pos + n > s.size()) { len = 1; return c; }
    for (size_t j = 1; j < n; ++j)
        cp = (cp << 6) | (static_cast<unsigned char>(s[pos + j]) & 0x3F);
    len = n;
    return cp;
}

// Число кодовых точек в UTF-8-строке.
static inline long long utf8_length(const std::string& s) {
    long long n = 0; size_t p = 0;
    while (p < s.size()) { size_t len; utf8_decode(s, p, len); p += len; ++n; }
    return n;
}

// i-я кодовая точка UTF-8-строки; найден=true, если индекс в пределах.
static inline char32_t utf8_nth(const std::string& s, long long i, bool& found) {
    found = false;
    long long k = 0; size_t p = 0;
    while (p < s.size()) {
        size_t len; char32_t cp = utf8_decode(s, p, len);
        if (k == i) { found = true; return cp; }
        p += len; ++k;
    }
    return 0;
}

// IEEE-754 binary16 (half): значение хранится как 16-битные биты.
// double <-> half с округлением к ближайшему чётному (round-to-nearest-even).
static inline unsigned short tohalf(double value) {
    float f = static_cast<float>(value);
    unsigned int bits;
    std::memcpy(&bits, &f, sizeof(bits));
    unsigned short sign = (unsigned short)((bits >> 16) & 0x8000u);
    unsigned int e = (bits >> 23) & 0xFFu;
    unsigned int m = bits & 0x7FFFFFu;
    if (e == 0xFF)  // inf/nan -> half inf/nan (nan сохраняет quiet-бит)
        return (unsigned short)(sign | 0x7C00u | (m ? 0x200u : 0u));
    int exp = (int)e - 127 + 15;
    if (exp >= 0x1F) return (unsigned short)(sign | 0x7C00u);  // переполнение -> inf
    if (exp <= 0) {
        if (exp < -10) return sign;                             // недостаточность -> signed zero
        m |= 0x800000u;                                        // неявная ведущая 1
        unsigned int shift = (unsigned int)(14 - exp);
        unsigned int mant = m >> shift;
        unsigned int rem  = m & ((1u << shift) - 1u);
        unsigned int half = 1u << (shift - 1);
        if (rem > half || (rem == half && (mant & 1))) ++mant;
        if (mant > 0x3FFu) mant = 0x400u;
        return (unsigned short)(sign | (unsigned short)mant);
    }
    m >>= 13;
    unsigned int rem = bits & 0x1FFFu;
    if (rem > 0x1000u || (rem == 0x1000u && (m & 1))) ++m;
    if (m > 0x3FFu) { m = 0; ++exp; }
    if (exp >= 0x1F) return (unsigned short)(sign | 0x7C00u);
    return (unsigned short)(sign | ((unsigned short)exp << 10) | (unsigned short)m);
}

static inline double fromhalf(unsigned short h) {
    unsigned short sign = (unsigned short)(h & 0x8000u);
    unsigned short exp  = (unsigned short)((h >> 10) & 0x1Fu);
    unsigned short mant = (unsigned short)(h & 0x3FFu);
    unsigned int bits;
    if (exp == 0x1F) {
        bits = ((unsigned int)sign << 16) | 0x7F800000u | ((unsigned int)mant << 13);
    } else if (exp == 0) {
        if (mant == 0) {
            bits = (unsigned int)sign << 16;                   // signed zero
        } else {
            int e = -15;                                       // subnormal -> normalize
            unsigned int b = mant;
            while (!(b & 0x400u)) { b <<= 1; --e; }
            e += 127;
            bits = ((unsigned int)sign << 16) | ((unsigned int)(e & 0xFF) << 23) | ((b & 0x3FFu) << 13);
        }
    } else {
        bits = ((unsigned int)sign << 16) | ((unsigned int)(exp - 15 + 127) << 23) | ((unsigned int)mant << 13);
    }
    float f;
    std::memcpy(&f, &bits, sizeof(f));
    return (double)f;
}

// Array payloads are shared until a write. Heterogeneous and reference elements
// retain full cells. Tuples continue to use their per-position contracts.
struct NativeBuffer;
struct ListItems {
    std::vector<Box> boxed;
    std::shared_ptr<NativeBuffer> packed;
    size_t reserved = 0;

    size_t size() const;
    bool empty() const { return size() == 0; }
    Box operator[](size_t i) const;
    operator std::vector<Box>() const;
    ListItems& operator=(std::vector<Box>&& values);
    NativeBuffer& write();
    void reserve(size_t n);
    void compact();
    void erase(size_t i);
};

struct Box {
    enum Tag { T_NULL, T_i8, T_i16, T_i32,
               T_i64, T_f16, T_f32, T_f64, T_BOOL,
               T_CHAR, T_STR, T_ARR, T_TUP, T_FN, T_CLOSURE,
               T_TYPE, T_STRUCTTYPE, T_STRUCT,
               T_PTR, T_REF, T_REFI, T_FN_OV } t = T_NULL;
    long long    i = 0;
    double       f = 0;
    bool         b = false;
    char32_t     c = 0;
    std::string  s;
    ListItems items;
    FnPtr fp = nullptr;
    std::shared_ptr<ClosFn> cl;
    std::shared_ptr<std::vector<std::pair<std::vector<std::string>, FnPtr>>> fn_ov;

    std::string  tname;
    std::string  ftype;   // P2-14: сигнатура функции-значения для typeof()
    struct Contract { std::string type; bool immutable; };
    std::shared_ptr<const Contract> contract;
    // Unlike the binding, the element type and fixed extent travel with a copy.
    std::shared_ptr<const Contract> element;
    bool fixed_extent = false;
    std::string  dtype;   // объявленный тип аргумента, принесённый в ref-параметр (typeis)
    std::string  rtype;   // реифицированное имя generic-структуры ("Number[f64]") для typeof;
                          // tname остаётся базовым ("Number") для object(...), дюндеров и static-полей

    std::shared_ptr<std::map<std::string, Box>> sm;
    std::shared_ptr<std::map<std::string, std::string>> fdecl;
    // для T_STRUCTTYPE: поля с модификатором strict (проверка при инстансе)
    std::shared_ptr<std::set<std::string>> strict_fields;

    std::shared_ptr<Box> heap;
    std::shared_ptr<Box> sp;
    std::shared_ptr<Box> host;
    std::shared_ptr<Ctx> scope;

    long long mods = 0;
    long long addr = -1;
    long long refi = 0;
    bool lit = false;   // P1-15: ptr(addr,T) — «сырой» литерал, heap не живая ячейка

    static Box null()           { Box v; v.t = T_NULL; return v; }
    static Box i8 (long long x) { Box v; v.t = T_i8;  v.i = x; return v; }
    static Box i16(long long x) { Box v; v.t = T_i16; v.i = x; return v; }
    static Box i32(long long x) { Box v; v.t = T_i32; v.i = x; return v; }
    static Box i64(long long x) { Box v; v.t = T_i64; v.i = x; return v; }
    static Box f32(double x)    { Box v; v.t = T_f32; v.f = x; return v; }
    static Box f64(double x)    { Box v; v.t = T_f64; v.f = x; return v; }
    static Box f16(double x)    { Box v; v.t = T_f16; v.f = (double)fromhalf(tohalf(x)); return v; }
    static Box boo(bool x)      { Box v; v.t = T_BOOL; v.b = x; return v; }
    static Box chr(char32_t x)  { Box v; v.t = T_CHAR; v.c = x; return v; }
    static Box str(std::string x){ Box v; v.t = T_STR; v.s = std::move(x); return v; }
    static Box arr(std::vector<Box> x){ Box v; v.t = T_ARR; v.items = std::move(x); return v; }
    static Box tup(std::vector<Box> x){ Box v; v.t = T_TUP; v.items = std::move(x); return v; }

    static Box fn(FnPtr x, const std::string& sig = "") {
        Box v; v.t = T_FN;  v.fp = x; v.ftype = sig; return v;
    }
    static Box fn_ovbox(std::vector<std::pair<std::vector<std::string>, FnPtr>> ov,
                        const std::string& sig = "") {
        Box v; v.t = T_FN_OV;
        v.fn_ov = std::make_shared<std::vector<std::pair<std::vector<std::string>, FnPtr>>>(std::move(ov));
        v.ftype = sig;
        return v;
    }

    static Box clos(ClosFn f, const std::string& sig = "") {
        Box v; v.t = T_CLOSURE; v.cl = std::make_shared<ClosFn>(std::move(f)); v.ftype = sig; return v;
    }
    static Box typ(const std::string& tn) { Box v; v.t = T_TYPE; v.s = tn; return v; }
    // Тип структуры с необязательными метаданными: объявленные типы полей
    // (typeis(field)), дефолты и strict-биты. Нужны локальным структурам,
    // объявленным внутри generic-фабрики: конкретная специализация становится
    // известна только в рантайме.
    static Box struct_type(const std::string& tn,
                           std::map<std::string, std::string> fd = {},
                           std::map<std::string, Box> defaults = {},
                           std::set<std::string> strict = {}) {
        Box v; v.t = T_STRUCTTYPE; v.s = tn;
        if (!fd.empty())
            v.fdecl = std::make_shared<std::map<std::string, std::string>>(std::move(fd));
        if (!defaults.empty())
            v.sm = std::make_shared<std::map<std::string, Box>>(std::move(defaults));
        if (!strict.empty())
            v.strict_fields = std::make_shared<std::set<std::string>>(std::move(strict));
        return v;
    }
    static void check_numeric_fields(std::map<std::string, Box>& fields,
                                     const std::map<std::string, std::string>& declared);
    static Box strct(const std::string& name, std::map<std::string, Box> f,
                     std::map<std::string, std::string> fd = {},
                     const std::string& rtype = "") {
        Box v; v.t = T_STRUCT; v.tname = name;
        v.rtype = rtype;
        if (!fd.empty()) check_numeric_fields(f, fd);
        v.sm = std::make_shared<std::map<std::string, Box>>(std::move(f));
        if (!fd.empty()) v.fdecl = std::make_shared<std::map<std::string, std::string>>(std::move(fd));
        return v;
    }
    static Box ptr(Box x) {
        Box v; v.t = T_PTR;
        v.addr = (x.t >= T_i8 && x.t <= T_i64) ? x.i : -1;
        v.heap = std::make_shared<Box>(std::move(x));   // дескриптор типа для tyname()
        v.lit = true;                                    // P1-15: ячейка не живая
        return v;
    }
    static Box rref(std::shared_ptr<Box> p) {
        Box v; v.t = T_REF; v.sp = std::move(p); return v;
    }
    static Box refcell(Box x) { return Box::rref(std::make_shared<Box>(std::move(x))); }
};

// One type descriptor per allocation. No tag, reference count or contract
// is stored beside each number. Only the boundary with dynamic expressions
// needs to construct a temporary Box.
struct NativeBuffer {
    Box::Tag tag;
    explicit NativeBuffer(Box::Tag t) : tag(t) {}
    virtual ~NativeBuffer() = default;
    virtual size_t size() const = 0;
    virtual size_t capacity() const = 0;
    virtual size_t width() const = 0;
    virtual void reserve(size_t) = 0;
    virtual Box read(size_t) const = 0;
    virtual void store(size_t, Box) = 0;
    virtual void erase(size_t) = 0;
    virtual void extend(const NativeBuffer&) = 0;
    virtual std::shared_ptr<NativeBuffer> clone() const = 0;
};

template<class T> struct Buffer final : NativeBuffer {
    std::vector<T> data;
    explicit Buffer(Box::Tag tag, std::vector<T> values = {})
        : NativeBuffer(tag), data(std::move(values)) {}
    size_t size() const override { return data.size(); }
    size_t capacity() const override { return data.capacity(); }
    size_t width() const override { return sizeof(T); }
    void reserve(size_t n) override {
        if (n > data.max_size()) rt_fatal("Invalid array capacity");
        data.reserve(n);
    }
    std::shared_ptr<NativeBuffer> clone() const override {
        return std::make_shared<Buffer>(*this);
    }
    Box read(size_t i) const override {
        Box v;
        v.t = tag;
        if constexpr (std::is_same_v<T, std::string>) v.s = data[i];
        else if constexpr (std::is_same_v<T, char32_t>) v.c = data[i];
        else if constexpr (std::is_same_v<T, uint8_t>) v.b = data[i] != 0;
        else if constexpr (std::is_same_v<T, uint16_t>) v.f = fromhalf(data[i]);
        else if constexpr (std::is_floating_point_v<T>) v.f = data[i];
        else v.i = data[i];
        return v;
    }
    void store(size_t i, Box v) override {
        if (v.t != tag || i > data.size()) rt_fatal("Invalid native array write");
        T x;
        if constexpr (std::is_same_v<T, std::string>) x = std::move(v.s);
        else if constexpr (std::is_same_v<T, char32_t>) x = v.c;
        else if constexpr (std::is_same_v<T, uint8_t>) x = v.b;
        else if constexpr (std::is_same_v<T, uint16_t>) x = tohalf(v.f);
        else if constexpr (std::is_floating_point_v<T>) x = static_cast<T>(v.f);
        else x = static_cast<T>(v.i);
        if (i == data.size()) data.push_back(std::move(x));
        else data[i] = std::move(x);
    }
    void erase(size_t i) override { data.erase(data.begin() + i); }
    void extend(const NativeBuffer& other) override {
        const auto& src = static_cast<const Buffer&>(other).data;
        data.insert(data.end(), src.begin(), src.end());
    }
};

inline std::shared_ptr<NativeBuffer> make_buffer(Box::Tag tag) {
    switch (tag) {
        case Box::T_i8: return std::make_shared<Buffer<int8_t>>(tag);
        case Box::T_i16: return std::make_shared<Buffer<int16_t>>(tag);
        case Box::T_i32: return std::make_shared<Buffer<int32_t>>(tag);
        case Box::T_i64: return std::make_shared<Buffer<int64_t>>(tag);
        case Box::T_f16: return std::make_shared<Buffer<uint16_t>>(tag);
        case Box::T_f32: return std::make_shared<Buffer<float>>(tag);
        case Box::T_f64: return std::make_shared<Buffer<double>>(tag);
        case Box::T_BOOL: return std::make_shared<Buffer<uint8_t>>(tag);
        case Box::T_CHAR: return std::make_shared<Buffer<char32_t>>(tag);
        case Box::T_STR: return std::make_shared<Buffer<std::string>>(tag);
        default: return {};
    }
}

inline size_t ListItems::size() const { return packed ? packed->size() : boxed.size(); }
inline Box ListItems::operator[](size_t i) const {
    return packed ? packed->read(i) : boxed[i];
}
inline ListItems::operator std::vector<Box>() const {
    if (!packed) return boxed;
    std::vector<Box> out;
    out.reserve(size());
    for (size_t i = 0; i < size(); ++i) out.push_back(packed->read(i));
    return out;
}
inline ListItems& ListItems::operator=(std::vector<Box>&& values) {
    boxed = std::move(values);
    packed.reset();
    reserved = 0;
    return *this;
}
inline NativeBuffer& ListItems::write() {
    if (packed.use_count() > 1) {
        packed = packed->clone();
        if (reserved > packed->capacity()) packed->reserve(reserved);
    }
    return *packed;
}
inline void ListItems::reserve(size_t n) {
    if (packed) {
        if (n > packed->capacity()) write().reserve(n);
    } else if (!boxed.empty()) {
        if (n > boxed.max_size()) rt_fatal("Invalid array capacity");
        boxed.reserve(n);
    }
    // With an untyped {} the width is known only on the first append.
    reserved = std::max(reserved, n);
}
inline void ListItems::erase(size_t i) {
    if (packed) write().erase(i);
    else boxed.erase(boxed.begin() + i);
}
inline void ListItems::compact() {
    if (packed || boxed.empty()) return;
    auto tag = boxed.front().t;
    for (const auto& x : boxed) if (x.t != tag) return;
    auto dest = make_buffer(tag);
    if (!dest) return;
    dest->reserve(std::max(reserved, boxed.size()));
    for (auto& x : boxed) dest->store(dest->size(), std::move(x));
    std::vector<Box>().swap(boxed);
    packed = std::move(dest);
}

// A live Box* is required only by the legacy address/alias ABI or on
// transition to a heterogeneous array. Keep the original element constraint.
inline std::vector<Box>& array_cells(Box& owner) {
    auto& a = owner.items;
    if (a.packed) {
        a.boxed = static_cast<std::vector<Box>>(a);
        for (auto& x : a.boxed) x.contract = owner.element;
        a.packed.reset();
    }
    return a.boxed;
}

// невладеющий shared_ptr на существующую Box-ячейку (стабильна: узлы std::map не переезжают)
static inline std::shared_ptr<Box> refcell_ptr(Box& b) {
    return std::shared_ptr<Box>(&b, [](Box*){});
}

// --- модификаторы объявления, переносимые значением (для `mod(refParam, m)`) ---
// Битовая раскладка ДОЛЖНА совпадать с компилятором (CodeGenerator).
static constexpr long long MOD_REF     = 1LL << 0;
static constexpr long long MOD_STATIC  = 1LL << 1;
static constexpr long long MOD_CONST   = 1LL << 2;
static constexpr long long MOD_FINAL   = 1LL << 3;
static constexpr long long MOD_STRICT  = 1LL << 4;
static constexpr long long MOD_PRIVATE = 1LL << 5;
static constexpr long long MOD_PUBLIC  = 1LL << 6;
// пометить Box набором модификаторов объявления аргумента (используется на вызове ref-аргумента)
static inline Box refmods(Box b, long long m) { b.mods = m; return b; }
// проверка модификатора у значения, пришедшего в ref-параметр
static inline bool mod_has(const Box& b, long long bit) { return (b.mods & bit) != 0; }
static inline long long mods_of(const Box& b) { return b.mods; }

// --- арена виртуальной памяти -------------
// new-ячейки получают последовательные адреса 0,1,2,…; ptr ± n сдвигает адрес,
// ptr - ptr даёт разницу, разыменование идёт по адресу. Это делает осмысленной
// адресную арифметику (`*(p+1)` = следующая new-ячейка).
static inline std::vector<std::shared_ptr<Box>>& heap_arena() {
    static std::vector<std::shared_ptr<Box>> a;
    return a;
}
static inline long long heap_alloc(std::shared_ptr<Box> cell) {
    auto& a = heap_arena();
    if (a.empty()) a.push_back(nullptr); // резерв: индекс 0 не используется (как VirtualHeap, адреса 1,2,3,…)
    a.push_back(std::move(cell));
    return (long long)a.size() - 1;
}
// указатель по виртуальному адресу; вне диапазона или 0 -> null (как heap.contains(0) == false)
static inline Box ptr_at(long long address) {
    auto& a = heap_arena();
    if (address <= 0 || address >= (long long)a.size()) return Box::null();
    Box v; v.t = Box::T_PTR; v.addr = address; v.heap = a[(size_t)address];
    return v;
}
// new: свежая ячейка в арене -> указатель с последовательным адресом
static inline Box make_new(Box x) {
    auto cell = std::make_shared<Box>(std::move(x));
    long long address = heap_alloc(cell);
    Box v; v.t = Box::T_PTR; v.addr = address; v.heap = cell;
    return v;
}

// Разделитель компонентов пути поля во внутреннем представлении T_REFI.s.
static constexpr char kFieldPathSep = '\x1f';

// Разбор пути: пустой хвост после последнего разделителя не добавляется.
static inline std::vector<std::string> split_field_path(const std::string& s) {
    std::vector<std::string> path;
    std::string cur;
    for (char ch : s) {
        if (ch == kFieldPathSep) { path.push_back(cur); cur.clear(); }
        else cur += ch;
    }
    if (!cur.empty()) path.push_back(cur);
    return path;
}

// Сборка пути: разделитель ставится перед не-первым компонентом.
static inline std::string join_field_path(const std::vector<std::string>& path) {
    std::string joined;
    for (const auto& p : path) {
        if (!joined.empty()) joined += kFieldPathSep;
        joined += p;
    }
    return joined;
}

// T_REFI с невладеющим host: путь/индекс резолвится заново при каждом доступе,
// поэтому переприсваивание владельца не оставляет алиас в старой копии.
static inline Box make_path_ref(Box& root, const std::vector<std::string>& path, long long index) {
    Box v; v.t = Box::T_REFI;
    v.host = std::shared_ptr<Box>(&root, [](Box*){});
    v.s = join_field_path(path);
    v.refi = index;
    return v;
}

// ячейка элемента для T_REFI (резолв через текущий контейнер-носитель).
// refi == -1: ячейка поля - host + путь в s (резолвится заново при каждом доступе).
static inline Box* fieldpath(Box& root, const std::vector<std::string>& path);
static constexpr int kMaxAliasDepth = 64;
static inline Box* refi_cell(const Box& v, int depth = 0) {
    if (v.t != Box::T_REFI || !v.host) return nullptr;
    if (depth >= kMaxAliasDepth) return nullptr;
    Box* h = v.host.get();
    if (h->t == Box::T_REFI) h = refi_cell(*h, depth + 1);
    if (!h) return nullptr;
    Box* base = h;
    if (!v.s.empty()) {
        std::vector<std::string> path = split_field_path(v.s);
        if (path.empty()) return nullptr;
        base = fieldpath(*h, path);
        if (!base) return nullptr;
        if (v.refi < 0) return base;   // ячейка поля
    } else if (v.refi < 0) return nullptr;
    if (base->t != Box::T_ARR && base->t != Box::T_TUP) return nullptr;
    if (v.refi >= (long long)base->items.size()) return nullptr;
    return &array_cells(*base)[(size_t)v.refi];
}

// Глубокая копия ЗНАЧЕНИЯ на границе value-семантики (let, value-параметр,
// возврат, запись в переменную/поле/элемент, append, литералы). Структуры
// (карта полей) и массивы/кортежи (элементы) клонируются рекурсивно, поэтому
// `let b = a; b.x = …` больше не видит `a`. Ссылки (T_REF/T_REFI), указатели,
// функции и тип-значения остаются алиасами — этого требуют `ref let`, ref-поля
// и указатели. Метаданные (tname/fdecl/scope) неизменяемы и разделяются.
static inline Box value_copy(const Box& src, int depth = 0);
static inline Box value_copy(Box&& src, int depth = 0);

static inline Box value_copy(const Box& src, int depth) {
    return value_copy(Box(src), depth);   // копия + глубокая нормализация на месте
}

static inline Box value_copy(Box&& src, int depth) {
    if (!depth) {
        src.contract.reset();
    }
    if (depth > kMaxAliasDepth) return std::move(src);
    if (src.t == Box::T_STRUCT) {
        if (src.sm) {
            // Поля читаем по константной ссылке: исходная карта может быть
            // общей с живой переменной и не должна пострадать.
            auto fields = std::make_shared<std::map<std::string, Box>>();
            for (const auto& kv : *src.sm)
                (*fields)[kv.first] = value_copy(kv.second, depth + 1);
            src.sm = std::move(fields);
        }
        return std::move(src);
    }
    if (src.t == Box::T_ARR || src.t == Box::T_TUP) {
        // items — собственный вектор этого Box: элементы можно копировать на месте.
        for (auto& e : src.items.boxed) e = value_copy(std::move(e), depth + 1);
        return std::move(src);
    }
    return std::move(src);
}

// Полное разворачивание ссылок к ячейке-цели (цепочка ref->ref->…->цель, без копий).
// Нужно для ref-возвратов и рефов на переменные-рефы: `v = Vec::New()` держит реф
// на ячейку рефа на объект, методы получают double-ref и т.п.
static inline Box* derefcell(Box& v) {
    Box* c = &v;
    for (int g = 0; g < kMaxAliasDepth; ++g) {
        if (c->t == Box::T_REF && c->sp) { c = c->sp.get(); continue; }
        if (c->t == Box::T_REFI) { Box* n = refi_cell(*c); if (!n) return nullptr; c = n; continue; }
        break;
    }
    return c;
}
// ячейка-носитель любого ref-значения: T_REF -> цель, T_REFI -> элемент (цепочкой)
static inline Box* refaddr(Box& v) { return derefcell(v); }
// чтение ссылки: даёт значение цели (цепочкой)
// Reading/writing an indexed reference does not require the address
// of a boxed cell. Re-resolve the owner each time, including after reserve.
static inline Box* packed_owner(const Box& ref) {
    if (ref.t != Box::T_REFI || !ref.host || !ref.s.empty() || ref.refi < 0) return nullptr;
    auto* a = ref.host.get();
    if (a->t == Box::T_REFI) a = refi_cell(*a);
    if (!a || !a->items.packed) return nullptr;
    if (static_cast<size_t>(ref.refi) >= a->items.size()) rt_fatal("Invalid element reference");
    return a;
}
static inline Box derefval(const Box& v) {
    if (auto* a = packed_owner(v)) return a->items[(size_t)v.refi];
    Box* c = derefcell(const_cast<Box&>(v));
    return c ? *c : Box::null();
}
// Значение на value-границе: верхняя ссылка разворачивается, затем — глубокая
// копия. Вложенные ref-поля при этом остаются алиасами (value_copy их не трогает).
static inline Box value_of(const Box& src) { return value_copy(derefval(src)); }
static inline Box value_of(Box&& src) {
    if (src.t == Box::T_REF || src.t == Box::T_REFI) return value_copy(derefval(src));
    return value_copy(std::move(src));
}
// Метаданные объявленного типа ref-аргумента приносятся вызовом (см. reftype ниже,
// сразу после tyname()).
// Ячейка-цель ref-значения: T_REF -> sp, T_REFI -> элемент; nullptr — не ref.
static inline Box* ref_target_cell(Box& b) {
    if (b.t == Box::T_REF && b.sp) return b.sp.get();
    if (b.t == Box::T_REFI) return refi_cell(b);
    return nullptr;
}
// запись через ссылку: пишет в цель (иначе — в саму ячейку)
static inline Box& setref(Box& slot, Box val) {
    val = value_of(std::move(val));
    if (Box* c = ref_target_cell(slot)) { *c = std::move(val); return *c; }
    slot = std::move(val);
    return slot;
}
// slot_get() = v: запись в живой алиас-результат вызова (T_REF или T_REFI)
static inline Box setref_call(Box alias, Box val) {
    val = value_of(std::move(val));
    if (Box* c = ref_target_cell(alias)) { *c = std::move(val); return *c; }
    return val;
}
// ref-of-ref: алиас-копия (тот же host+index для T_REFI, та же ячейка для T_REF)
static inline Box refalias(const Box& v) {
    if (v.t == Box::T_REFI) { Box r; r.t = Box::T_REFI; r.host = v.host; r.refi = v.refi; r.s = v.s; return r; }
    if (v.t == Box::T_REF) return Box::rref(v.sp);
    return v;
}

// Виртуальные адреса для указателей на живые ячейки. Низкий диапазон [1..N] занят heap_arena/new; literal ptr(addr,T)
// может указывать на произвольный адрес.
static constexpr long long VAR_PTR_BASE = 0x1000000000000000LL;
static constexpr long long FIELD_PTR_BASE = 0x2000000000000000LL;

static inline long long var_ptr_addr(Box& b) {
    static std::unordered_map<const Box*, long long> addrs;
    static long long next = VAR_PTR_BASE;
    auto it = addrs.find(&b);
    if (it != addrs.end()) return it->second;
    // Первый адрес = BASE + 1.
    long long addr = ++next;
    addrs.emplace(&b, addr);
    return addr;
}

// &s.age: указатель на ПОЛЕ структуры. Носим владельца (heap) и имя поля (s),
// а не готовую ячейку std::map: ячейка резолвится при каждом обращении, поэтому
// переприсваивание владельца (`s = p{...}`) не оставляет указатель в отброшенной
// структуре - та же схема, что у T_REFI для a[i] (host + индекс, не готовая ячейка).
static inline bool is_fieldptr(const Box& v) { return v.t == Box::T_PTR && v.heap && !v.s.empty(); }
static inline Box fieldptr(Box& owner, const std::string& name) {
    static long long seq = 0;   // каждый & - свой адрес
    Box v; v.t = Box::T_PTR;
    // Обёртка ref self живёт только до возврата из метода. Сохраняем
    // саму ссылку на владельца или путь к нему для индексного алиаса.
    if (owner.t == Box::T_REF) v.heap = owner.sp;
    else if (owner.t == Box::T_REFI) v.heap = std::make_shared<Box>(refalias(owner));
    else v.heap = refcell_ptr(owner);
    v.s = name; v.refi = ++seq;
    v.addr = FIELD_PTR_BASE + v.refi;
    return v;
}
static inline Box* ptr_cell(const Box& v);  // определена ниже, после fieldpath()
static inline Box deref(const Box& v) { Box* c = ptr_cell(v); return c ? *c : v; }
// Бескопийный аналог deref()+цикла derefval() в smap(): T_PTR -> ячейка,
// затем полный разворот T_REF/T_REFI с тем же kMaxAliasDepth. nullptr —
// сломанный указатель/REFI (в старом коде давал null Box и тоже не struct).
static inline Box* deref_view(const Box& v);
// &переменная: указатель на существующую ячейку env (невладеющий shared_ptr — ячейка стабильна)
static inline Box refptr(Box& b) {
    Box v; v.t = Box::T_PTR;
    v.addr = var_ptr_addr(b);
    v.heap = std::shared_ptr<Box>(&b, [](Box*){});
    return v;
}
// *p = v: запись через указатель в ячейку-носитель
static inline Box& setptr(Box& ptr, Box val) {
    Box* c = (ptr.t == Box::T_PTR) ? ptr_cell(ptr) : nullptr;
    if (c) { *c = std::move(val); return *c; }
    ptr = std::move(val);
    return ptr;
}
static inline std::map<std::string, Box>* smap(const Box& v) {
    const Box* u = deref_view(v);
    return (u && u->t == Box::T_STRUCT) ? u->sm.get() : nullptr;
}
// поиск в захваченной области namespace-литерала (определена ниже, после struct Ctx)
static inline const Box* scope_lookup(const Box& v, const std::string& name);

// поле структуры (авто-разыменование T_PTR)
static inline Box field(const Box& v, const std::string& name) {
    std::map<std::string, Box>* m = smap(v);
    if (!m) return Box::null();
    auto it = m->find(name);
    if (it != m->end()) {
        if (it->second.t == Box::T_REF || it->second.t == Box::T_REFI) return derefval(it->second);
        return it->second;
    }
    // namespace-литерал: промах по членам -> ищем в захваченной области
    if (const Box* r = scope_lookup(v, name)) {
        if (r->t == Box::T_REF || r->t == Box::T_REFI) return derefval(*r);
        return *r;
    }
    return Box::null();
}
// запись поля (авто-разыменование T_PTR, shared_map -> виден всем копиям)
static inline void putf(const Box& v, const std::string& name, Box val) {
    std::map<std::string, Box>* m = smap(v);
    if (!m) return;
    auto it = m->find(name);
    if (it != m->end() && (it->second.t == Box::T_REF || it->second.t == Box::T_REFI)) {
        setref(it->second, std::move(val));
        return;
    }
    (*m)[name] = value_of(std::move(val));
}

// Путь по полям структуры obj.a.b: возвращает указатель на ячейку самого вложенного поля.
// Узлы std::map стабильны (не перемещаются при вставке/удалении соседних ключей), поэтому
// Box* остаётся валидным, пока жив контейнер (невладеющие shared_ptr в refpath/refcell_ptr).
static inline Box* fieldpath(Box& root, const std::vector<std::string>& path) {
    Box* cur = &root;
    for (auto& key : path) {
        std::map<std::string, Box>* m = smap(*cur);
        if (!m) return nullptr;
        auto it = m->find(key);
        if (it == m->end()) return nullptr;
        cur = &it->second;
    }
    return cur;
}
// ref let x = obj.a.b — живой алиас на ячейку поля (невладеющий shared_ptr, как refcell_ptr).
static inline Box refpath(Box& root, const std::vector<std::string>& path) {
    if (path.empty()) return Box::null();
    // T_REFI с refi = -1: путь полей в s, разделённых kFieldPathSep. Ячейка резолвится
    // заново при каждом обращении, поэтому переприсваивание структуры не оставляет
    // алиас в отброшенной копии (та же идея, что у указателя на поле).
    return make_path_ref(root, path, -1);
}
// живая ячейка указателя: для &obj.field имя поля резолвится заново при каждом
// обращении, поэтому переприсваивание владельца не «оставляет» указатель в старой
// структуре. nullptr - разрешить нечем (указатель без носителя или поле исчезло).
static inline Box* ptr_cell(const Box& v) {
    if (v.t == Box::T_PTR) {
        if (is_fieldptr(v)) return fieldpath(*(v.heap), {v.s});
        // P1-15: литерал ptr(addr,T) не владеет ячейкой. Адрес резолвится по
        // виртуальной арене new, а не по
        // heap-дескриптору типа. Иначе ptr(0,i64) «успешно» разыменовывался в 0.
        if (v.lit) {
            auto& arena = heap_arena();
            if (v.addr <= 0 || v.addr >= (long long)arena.size()) return nullptr;
            return arena[(size_t)v.addr].get();
        }
        if (v.heap && v.heap->t == Box::T_REFI) return refi_cell(*v.heap);
        return v.heap ? v.heap.get() : nullptr;
    }
    return const_cast<Box*>(&v);
}
// *p в сгенерированном коде: null / не-указатель -> runtime error (P1-15),
// по аналогии с проверкой границ массива. deref() остаётся «мягким» для
// служебных путей (typeof, __of__).
static inline Box deref_checked(const Box& v) {
    // `*T` в позиции значения — конструктор типа-указателя, а не разыменование
    // (std/Types.lm: `final strict let Nullptr: Type = *Null;`). Сохраняем
    // прежнее «мягкое» поведение, чтобы не менять семантику типов.
    if (v.t == Box::T_TYPE || v.t == Box::T_STRUCTTYPE) return v;
    if (v.t != Box::T_PTR) rt_fatal("null pointer dereference");
    Box* c = ptr_cell(v);
    if (!c) rt_fatal("null pointer dereference");
    return *c;
}
static inline Box* deref_view(const Box& v) {
    Box* c = ptr_cell(v);
    if (!c) return nullptr;
    for (int g = 0; g < kMaxAliasDepth && (c->t == Box::T_REF || c->t == Box::T_REFI); ++g) {
        Box* n = derefcell(*c);
        if (!n) return nullptr;   // сломанный REFI: старый derefval() давал Box::null()
        c = n;
    }
    return c;
}

static inline bool is_int_t(const Box& v) { return v.t >= Box::T_i8 && v.t <= Box::T_i64; }
static inline bool is_f(const Box& v)     { return v.t == Box::T_f16 || v.t == Box::T_f32 || v.t == Box::T_f64; }
static inline bool is_num(const Box& v)   { return is_int_t(v) || is_f(v); }
static inline double  num(const Box& v)   { return is_f(v) ? v.f : (double)v.i; }
static inline long long inum(const Box& v){ return is_f(v) ? (long long)v.f : v.i; }
static inline bool is_sequence_tag(Box::Tag t) { return t == Box::T_ARR || t == Box::T_TUP; }
static inline bool is_sequence(const Box& v) { return is_sequence_tag(v.t); }
static inline bool to_index(const Box& idx, long long& out) {
    if (!is_int_t(idx)) return false;
    out = inum(idx);
    return true;
}

static inline Box make_i(Box::Tag t, long long x) {
    if (t == Box::T_i8)  return Box::i8 (x);
    if (t == Box::T_i16) return Box::i16((long long)(short)x);
    if (t == Box::T_i32) return Box::i32((long long)(int)x);
    return Box::i64(x);
}
static inline Box make_f(Box::Tag t, double x) {
    if (t == Box::T_f16) return Box::f16(x);
    if (t == Box::T_f32) return Box::f32((float)x);
    return Box::f64(x);
}

// Прямая ячейка-носитель цели для записи: ref -> цель (или сама ячейка),
// затем T_PTR -> носитель. nullptr не возвращается: есть хотя бы сама ячейка.
static inline Box* lvalue_cell(Box& v) {
    Box* c = derefcell(v);
    if (!c) c = &v;
    if (c->t == Box::T_PTR) { if (Box* p = ptr_cell(*c)) c = p; }
    return c;
}

// --- append <контейнер>, <значение>; ----------------------------------------
static inline Box& append_target(Box& target) { return *lvalue_cell(target); }
static inline void require_resizable(const Box& v) {
    if (v.t != Box::T_ARR || v.fixed_extent) rt_fatal("Expected a resizable array");
    if (v.contract && v.contract->immutable) rt_fatal("Cannot resize a const array");
}
static inline Box& append_dispatch(Ctx&, Box&, Box);
static inline Box array_literal(std::vector<Box> items);
static inline Box tuple_literal(std::vector<Box> items);
static inline Box& reserve_dispatch(Ctx&, Box& target, Box count) {
    Box& t = append_target(target);
    long long n;
    if (t.t != Box::T_ARR || !to_index(count, n) || n < 0 ||
            (size_t)n > t.items.boxed.max_size()) rt_fatal("Invalid array capacity");
    t.items.reserve((size_t)n);
    return t;
}
// ячейка элемента контейнера по индексу (Box* прямо в std::vector) — для целей
// вида `append a[i], x;` в транспиляции.
static inline Box* arr_cell(Box& v, Box idx) {
    Box& t = append_target(v);
    long long i;
    if (to_index(idx, i) && is_sequence(t)) {
        if (i >= 0 && i < (long long)t.items.size()) return &array_cells(t)[(size_t)i];
    }
    rt_fatal("Invalid array index");
}
// адрес ячейки-носителя указателя/ссылки (для `append *p, x;`).
static inline Box* box_addr(const Box& v) {
    Box* c = derefcell(const_cast<Box&>(v));
    if (!c) rt_fatal("null pointer dereference");
    if (c->t == Box::T_PTR) {
        Box* p = ptr_cell(*c);
        if (!p) rt_fatal("null pointer dereference");
        return p;
    }
    return c;
}

static constexpr double kIntegerFormatLimit = 1e15;

// Адрес указателя -> «0x» + hex (нижний регистр): ptr(0x1000,i64) печатает 0x1000.
static inline std::string hex_addr(long long a) {
    char buf[2 + 16 + 1];
    std::snprintf(buf, sizeof(buf), "0x%llx", static_cast<unsigned long long>(a));
    return std::string(buf);
}
static inline std::string fmt(const Box& v) {
    switch (v.t) {
        case Box::T_STR:  return v.s;
        case Box::T_BOOL: return v.b ? "true" : "false";
        case Box::T_CHAR: return utf8_encode(v.c);
        case Box::T_NULL: return "null";
        case Box::T_ARR:
        case Box::T_TUP: {
            std::string s;
            s.reserve(16 + v.items.size() * 8);   // оценка: ", " + элемент
            s += (v.t == Box::T_ARR ? '{' : '[');
            for (size_t k = 0; k < v.items.size(); ++k) {
                if (k) s += ", ";
                s += fmt(v.items[k]);
            }
            s += (v.t == Box::T_ARR ? '}' : ']');
            return s;
        }
        case Box::T_STRUCT: {
            if (!v.tname.empty()) return "object(" + v.tname + ")";
            return "{}";
        }
        case Box::T_PTR:
            if (v.addr >= 0) return hex_addr(v.addr);
            return v.heap ? hex_addr(v.addr) : "0x0";
        case Box::T_REF: return v.sp ? fmt(*v.sp) : "ref-null";
        case Box::T_REFI: { Box* c = refi_cell(v); return c ? fmt(*c) : "ref-null"; }
        case Box::T_TYPE: return v.s;
        case Box::T_STRUCTTYPE: return v.s.empty() ? "StructType" : v.s;
        case Box::T_CLOSURE: return "fn";
        default: {
            double d = num(v);
            if (std::floor(d) == d && std::fabs(d) < kIntegerFormatLimit)
                return std::to_string((long long)d);
            return std::to_string(d);
        }
    }
}
// Аддитивный вариант с явным потоком: форматирование чисел остаётся тем же,
// что и в fmt() (тот же вызов, никаких манипуляторов потока).
static inline void print(std::ostream& os, const Box& v) { os << fmt(v); }
static inline void print(const Box& v)     { print(std::cout, v); }
static inline void println(const Box& v)   { print(std::cout, v); std::cout << "\n"; }

static inline Box input(const Box& prompt) {
    if (prompt.t == Box::T_STR) std::cout << prompt.s;
    else if (prompt.t == Box::T_CHAR) std::cout << utf8_encode(prompt.c);
    std::string line;
    if (!std::getline(std::cin, line)) line.clear();
    return Box::str(std::move(line));
}


static inline std::string tyname(const Box& v);
static inline void require_same_numbers(const Box& l, const Box& r) {
    if (l.t != r.t && is_num(l) && is_num(r))
        rt_fatal("Numeric operands must have the same type, found " + tyname(l) +
                 " and " + tyname(r) + ". Convert explicitly with 'as'.");
}

static inline Box bin(char op, const Box& l, const Box& r) {
    if (op == '*' && (l.t == Box::T_STR || l.t == Box::T_CHAR)) {
        long long n;
        if (!to_index(r, n)) return Box::null();
        if (n < 0) return Box::null();
        std::string s = (l.t == Box::T_STR) ? l.s : utf8_encode(l.c);
        std::string out;
        out.reserve(s.size() * (size_t)n);
        for (long long k = 0; k < n; ++k) out += s;
        return Box::str(out);
    }
    // Неявная арифметика с char запрещена:
    // требуется явный перевод '((c as i64) + 1) as char'. Диагностику выдаёт
    // TypeAnalyzer при компиляции. При отключённой проверке типов
    // возвращаем null. Строковые операции с char не затронуты.
    if ((op == '+' || op == '-') && (l.t == Box::T_CHAR || r.t == Box::T_CHAR)) {
        bool lc = (l.t == Box::T_CHAR), rc = (r.t == Box::T_CHAR);
        if ((op == '-' && lc && rc) || (lc && is_int_t(r)) || (rc && is_int_t(l) && op == '+'))
            return Box::null();
    }
    if (op == '+' && (l.t == Box::T_STR || l.t == Box::T_CHAR || r.t == Box::T_STR || r.t == Box::T_CHAR)) {
        auto toS = [](const Box& v) -> std::string {
            if (v.t == Box::T_STR)  return v.s;
            if (v.t == Box::T_CHAR) return utf8_encode(v.c);
            return std::string();
        };
        if (l.t == Box::T_STR || l.t == Box::T_CHAR)
            return Box::str(toS(l) + toS(r));
        return Box::null();
    }
    // array + array / tuple + tuple → array
    if (op == '+' && is_sequence(l) && is_sequence(r)) {
        if (l.items.packed && r.items.packed && l.items.packed->tag == r.items.packed->tag) {
            Box out = l;
            out.fixed_extent = false;
            out.contract.reset();
            out.items.write().extend(*r.items.packed);
            return out;
        }
        std::vector<Box> res;
        res.reserve(l.items.size() + r.items.size());
        for (size_t i = 0; i < l.items.size(); ++i) res.push_back(l.items[i]);
        for (size_t i = 0; i < r.items.size(); ++i) res.push_back(r.items[i]);
        return array_literal(std::move(res));
    }
    // адресная арифметика указателей: ptr ± n, ptr - ptr.
    // Адреса арены последовательны, поэтому `p+1` — следующая new-ячейка.
    if ((op == '+' || op == '-') && (l.t == Box::T_PTR || r.t == Box::T_PTR)) {
        bool lp = (l.t == Box::T_PTR), rp = (r.t == Box::T_PTR);
        if (lp && rp) {
            if (op == '-') return Box::i64(l.addr - r.addr);
            return Box::null();
        }
        Box p = lp ? l : r;
        Box n = lp ? r : l;
        long long step;
        if (!to_index(n, step) || p.addr < 0) return Box::null();
        if (op == '-' && lp) step = -step;
        return ptr_at(p.addr + step);
    }
    if (!is_num(l) || !is_num(r)) return Box::null();
    require_same_numbers(l, r);
    Box::Tag rt_ = l.t;
    bool isf = (rt_ == Box::T_f16 || rt_ == Box::T_f32 || rt_ == Box::T_f64);
    if (isf) {
        double a = num(l), b = num(r), res = 0;
        switch (op) {
            case '+': res = a + b; break;
            case '-': res = a - b; break;
            case '*': res = a * b; break;
            case '/': if (b == 0.0) rt_fatal("division by zero"); res = a / b; break;
            case '%': if (b == 0.0) rt_fatal("division by zero"); res = std::fmod(a, b); break;
        }
        return make_f(rt_, res);
    }
    long long a = inum(l), b = inum(r), res = 0;
    switch (op) {
        case '+': res = a + b; break;
        case '-': res = a - b; break;
        case '*': res = a * b; break;
        case '/': if (b == 0) rt_fatal("division by zero"); res = a / b; break;
        case '%': if (b == 0) rt_fatal("division by zero"); res = a % b; break;
        case '|': res = a | b; break;
        case '&': res = a & b; break;
        case '^': res = a ^ b; break;
        case 'l': res = a << b; break;
        case 'r': res = a >> b; break;
    }
    return make_i(rt_, res);
}

static inline Box neg(const Box& v) {
    switch (v.t) {
        case Box::T_i8:  return Box::i8 (-v.i);
        case Box::T_i16: return Box::i16(-v.i);
        case Box::T_i32: return Box::i32(-v.i);
        case Box::T_i64: return Box::i64(-v.i);
        case Box::T_f16: return Box::f16(-(double)v.f);
        case Box::T_f32: return Box::f32(-(float)v.f);
        case Box::T_f64: return Box::f64(-v.f);
        default: return Box::null();
    }
}

static inline bool dunder_try(Ctx& ctx, const std::string& ty, const std::string& d, std::vector<Box> args, Box& out);

// Простая правдивость без ctx: bool или число != 0.
static inline bool truthy_plain(const Box& v, bool& out) {
    if (v.t == Box::T_BOOL) { out = v.b; return true; }
    if (is_num(v)) { out = num(v) != 0; return true; }
    return false;
}

// Правдивость для bool-контекста без ctx (bool или число != 0).
// Для struct с __bool__ используйте truthy(Ctx&, const Box&).
static inline bool truthy(const Box& v) {
    bool out = false;
    return truthy_plain(v, out) ? out : false;
}

// Единая модель bool-контекста: bool | number!=0 | struct __bool__()->bool.
// out=false => значение непригодно как bool.
static inline bool truthyBool(Ctx& ctx, const Box& v0, bool& out) {
    Box v = derefval(v0);
    if (truthy_plain(v, out)) return true;
    if (v.t == Box::T_STRUCT) {
        Box dnd;
        if (dunder_try(ctx, v.tname, "__bool__", {v}, dnd)) {
            if (dnd.t != Box::T_BOOL) return false;
            out = dnd.b;
            return true;
        }
    }
    return false;
}

// bool-результат приведения: не-bool значение -> null.
static inline Box truthy_or_null(Ctx& ctx, const Box& v) {
    bool b = false;
    if (truthyBool(ctx, v, b)) return Box::boo(b);
    return Box::null();
}

// Сравнение type-имён: юнионы ("i32 | f32") сравниваются как множества —
// структурное сравнение Type (порядок не важен).
static inline bool is_type_box(const Box& v) {
    return v.t == Box::T_TYPE || v.t == Box::T_STRUCTTYPE;
}
static inline std::string type_box_name(const Box& v) {
    if (is_type_box(v)) return v.s;
    return "";
}
// `Vec[i64]` / `Ok[?Vec[i64]]` регистрируют статические методы под базовым
// именем структуры. Часть до первого `[` совпадает с ключом регистрации.
static inline std::string base_type_name(const std::string& s) {
    size_t p = s.find('[');
    return p == std::string::npos ? s : s.substr(0, p);
}
// Разделение юниона только по верхнему уровню: `|` внутри Array[...] / Tuple[...]
// / (Function[](...) -> ...) — часть имени типа, а не разделитель юниона.
static inline std::vector<std::string> split_union_top(const std::string& s) {
    std::vector<std::string> r;
    size_t pos = 0;
    int depth = 0;
    auto trim = [](std::string p) {
        while (!p.empty() && (p.front() == ' ' || p.back() == ' ')) {
            if (p.front() == ' ') p.erase(p.begin());
            else p.pop_back();
        }
        return p;
    };
    for (size_t i = 0; i < s.size(); ++i) {
        char c = s[i];
        if (c == '[' || c == '(') { ++depth; continue; }
        if (c == ']' || c == ')') { --depth; continue; }
        if (c != '|' || depth != 0) continue;
        std::string part = trim(s.substr(pos, i - pos));
        if (!part.empty()) r.push_back(part);
        pos = i + 1;
        while (pos < s.size() && s[pos] == ' ') ++pos;
    }
    std::string last = trim(s.substr(pos));
    if (!last.empty()) r.push_back(last);
    return r;
}

// Каноническое имя: вложенные юнионы внутри [...] / (...) тоже сравниваются как
// множества, поэтому `Array[i64 | str]` и `Array[str | i64]` — один тип.
static inline std::string canonical_type_name(const std::string& s) {
    auto members = split_union_top(s);
    std::vector<std::string> canonical;
    canonical.reserve(members.size());
    for (const auto& member : members) {
        std::string out;
        size_t pos = 0;
        while (pos < member.size()) {
            char c = member[pos];
            if (c == '[' || c == '(') {
                char close = (c == '[') ? ']' : ')';
                size_t depth = 1;
                size_t i = pos + 1;
                for (; i < member.size() && depth > 0; ++i) {
                    if (member[i] == c) ++depth;
                    else if (member[i] == close) --depth;
                }
                if (depth == 0) {
                    out += c;
                    // i — индекс сразу после закрывающей скобки.
                    out += canonical_type_name(member.substr(pos + 1, i - pos - 2));
                    out += close;
                    pos = i;
                    continue;
                }
            }
            out += c;
            ++pos;
        }
        canonical.push_back(out);
    }
    std::sort(canonical.begin(), canonical.end());
    std::string result;
    result.reserve(s.size());
    for (size_t i = 0; i < canonical.size(); ++i) {
        if (i) result += " | ";
        result += canonical[i];
    }
    return result;
}

static inline bool type_name_eq(const std::string& a, const std::string& b) {
    if (a == b) return true;
    return canonical_type_name(a) == canonical_type_name(b);
}

// Сравнения — зеркало бинарных ==/!=/</>/<=/>=. op: 'e' ==, 'n' !=, '<', '>', 'L' <=, 'G' >=.
static inline Box cmp(char op, const Box& l, const Box& r) {
    require_same_numbers(l, r);
    if (op == 'e' || op == 'n') {
        bool eq = false;
        if (is_num(l) && is_num(r)) {
            eq = is_int_t(l) ? l.i == r.i : l.f == r.f;
        } else if (l.t == r.t) {
            switch (l.t) {
                case Box::T_NULL: eq = true; break;
                case Box::T_BOOL: eq = (l.b == r.b); break;
                case Box::T_CHAR: eq = (l.c == r.c); break;
                case Box::T_STR:  eq = (l.s == r.s); break;
                case Box::T_TYPE: eq = type_name_eq(l.s, r.s); break;
                case Box::T_STRUCTTYPE: eq = type_name_eq(l.s, r.s); break;
                case Box::T_PTR:
                    // Все указатели имеют виртуальный addr: literal/new — arena,
                    // refptr — стабильный addr ячейки, fieldptr — уникальный slot-addr.
                    eq = (l.addr == r.addr);
                    break;
                default: eq = is_num(l) && (num(l) == num(r));
            }
        }
        return Box::boo(op == 'e' ? eq : !eq);
    }
    // порядковые — только числа. Строки порядково НЕ сравниваются (только == / !=),
    // `"a" < "b"` — ошибка BINARY_COMPARE_INVALID_TYPE.
    if (!is_num(l) || !is_num(r)) return Box::boo(false);
    auto compare = [op](auto a, auto b) {
        switch (op) {
            case '<': return a < b;
            case '>': return a > b;
            case 'L': return a <= b;
            case 'G': return a >= b;
            default: return false;
        }
    };
    return Box::boo(is_int_t(l) ? compare(l.i, r.i) : compare(l.f, r.f));
}

// Логические && || — единый bool-контекст: bool | number!=0 | struct __bool__().
// Правый операнд ленивый (short-circuit). Неподходящий операнд -> null
// (диагностика должна быть дана анализатором; runtime остаётся безопасным).
template <class RF>
static inline Box land(Ctx& ctx, Box l, RF&& rf) {
    bool lb = false;
    if (!truthyBool(ctx, l, lb)) return Box::null();
    if (!lb) return Box::boo(false);
    Box r = rf();
    bool rb = false;
    if (!truthyBool(ctx, r, rb)) return Box::null();
    return Box::boo(rb);
}
template <class RF>
static inline Box lor(Ctx& ctx, Box l, RF&& rf) {
    bool lb = false;
    if (!truthyBool(ctx, l, lb)) return Box::null();
    if (lb) return Box::boo(true);
    Box r = rf();
    bool rb = false;
    if (!truthyBool(ctx, r, rb)) return Box::null();
    return Box::boo(rb);
}
// ?? — null-coalescing: l ?? r возвращает r, только если l == null.
// Правый операнд ленивый: вычисляется только когда l == null.
// Ссылки разыменовываются перед проверкой.
template <class RF>
static inline Box coalesce(Box l, RF&& rf) {
    l = derefval(l);
    if (l.t == Box::T_NULL) return derefval(rf());
    return l;
}
static inline Box not_(Box v) {
    v = derefval(v);
    if (v.t == Box::T_BOOL) return Box::boo(!v.b);
    if (is_num(v)) return Box::boo(num(v) == 0);
    if (v.t == Box::T_ARR)  return tuple_literal(v.items);   // !{ ... } → tuple
    return Box::null();
}

// Индексация — str→char, array/tuple→элемент. Эмиттер сворачивает несколько
// индексов последовательными вызовами rt::index.
static inline Box index(const Box& v, const Box& idx) {
    long long i;
    if (!to_index(idx, i)) rt_fatal("Expected an integer index");
    if (v.t == Box::T_STR) {
        if (i < 0) rt_fatal("string index " + std::to_string(i) + " is out of range");
        bool found = false;
        char32_t cp = utf8_nth(v.s, i, found);
        if (!found) rt_fatal("string index " + std::to_string(i) + " is out of range");
        return Box::chr(cp);
    }
    if (is_sequence(v)) {
        if (i < 0 || i >= (long long)v.items.size())
            rt_fatal("array index " + std::to_string(i) + " is out of range (size " + std::to_string(v.items.size()) + ")");
        return v.items[(size_t)i];
    }
    return Box::null();
}

static inline void delete_index(Box& target, const Box& idx) {
    Box& host = append_target(target);
    require_resizable(host);
    long long i;
    if (!to_index(idx, i) || i < 0 || (size_t)i >= host.items.size())
        rt_fatal("Invalid array index for del");
    host.items.erase((size_t)i);
}
static inline Box del(Box host, const Box& idx) {
    delete_index(host, idx);
    return host;
}

// sizeof — длина строки/массива/кортежа, 1 для char.
static inline Box szof(const Box& v) {
    if (v.t == Box::T_STR)              return Box::i64(utf8_length(v.s));
    if (v.t == Box::T_CHAR)             return Box::i64(1);
    if (is_sequence(v))
        return Box::i64((long long)v.items.size());
    return Box::null();
}

// cast(expr, "i64") — простые приведения (NodeCast → as)
static inline Box cast(const Box& v, const std::string& tn) {
    if (v.t == Box::T_CHAR) {
        if (tn == "i8" || tn == "i16" || tn == "i32" || tn == "i64")
            return Box::i64((long long)v.c);
        if (tn == "str") return Box::str(utf8_encode(v.c));
        if (tn == "char") return v;
        return Box::null();
    }
    if (tn == "i64")  return Box::i64(inum(v));
    if (tn == "i32")  return Box::i32((int)inum(v));
    if (tn == "i16")  return Box::i16((short)inum(v));
    if (tn == "i8")   return Box::i8((char)inum(v));
    if (tn == "f64")  return Box::f64(num(v));
    if (tn == "f32")  return Box::f32((float)num(v));
    if (tn == "f16")  return Box::f16(num(v));
    if (tn == "char") {
        if (v.t == Box::T_STR && !v.s.empty()) {
            size_t n = 0;
            char32_t cp = utf8_decode(v.s, 0, n);
            if (n == v.s.size()) return Box::chr(cp);
        }
        if (is_int_t(v) || is_f(v)) return Box::chr((char32_t)inum(v));
        return Box::null();
    }
    if (tn == "str")  return Box::str(fmt(v));
    if (tn == "bool") return Box::boo(truthy(v));
    return Box::null();
}

struct Ctx {
    // std::less<> позволяет гетерогенный поиск: m.find("literal") не создаёт
    // временный std::string на каждый доступ к глобалам/именам дундеров.
    std::map<std::string, Box, std::less<>> m;
    // Родительская цепочка. Заимствованный указатель (на rt::g_ctx или временный
    // контекст фрейма) хранится как shared_ptr с no-op делитером; владеющая связь
    // используется только в снапшотах namespace-литералов (scope), удерживая всю
    // цепочку копий фреймов живой после выхода из функции.
    std::shared_ptr<Ctx> parent;
    Ctx() {}
    explicit Ctx(Ctx* p) : parent(std::shared_ptr<Ctx>(p, [](Ctx*){})) {}
    explicit Ctx(std::shared_ptr<Ctx> p) : parent(std::move(p)) {}

    void define(const std::string& n, Box v) {
        m.insert_or_assign(n, std::move(v));
    }
    void define(const char* n, Box v) {
        m.insert_or_assign(n, std::move(v));
    }

    Box& get(const std::string& n) {
        auto it = m.find(n);
        if (it != m.end()) return it->second;
        return parent ? parent->get(n) : m[n];
    }
    Box& get(const char* n) {
        auto it = m.find(n);
        if (it != m.end()) return it->second;
        return parent ? parent->get(n) : m[n];
    }
    // Assign into existing binding in chain, or define in current scope.
    void set(const std::string& n, Box v) {
        for (Ctx* c = this; c; c = c->parent.get()) {
            auto it = c->m.find(n);
            if (it != c->m.end()) { it->second = std::move(v); return; }
        }
        m[n] = std::move(v);
    }
    void set(const char* n, Box v) {
        for (Ctx* c = this; c; c = c->parent.get()) {
            auto it = c->m.find(n);
            if (it != c->m.end()) { it->second = std::move(v); return; }
        }
        m[n] = std::move(v);
    }
    // поиск БЕЗ вставки: get() при промахе создаёт T_NULL-запись, а резолв типа
    // тега дундера должен быть read-only (иначе каждый промах раздувает контекст).
    const Box* find(const std::string& n) const {
        for (const Ctx* c = this; c; c = c->parent.get()) {
            auto it = c->m.find(n);
            if (it != c->m.end()) return &it->second;
        }
        return nullptr;
    }
    const Box* find(const char* n) const {
        for (const Ctx* c = this; c; c = c->parent.get()) {
            auto it = c->m.find(n);
            if (it != c->m.end()) return &it->second;
        }
        return nullptr;
    }
    // мутабельный поиск по цепочке (для записи в захваченную область namespace)
    Box* find_mut(const std::string& n) {
        for (Ctx* c = this; c; c = c->parent.get()) {
            auto it = c->m.find(n);
            if (it != c->m.end()) return &it->second;
        }
        return nullptr;
    }
};

// --- namespace-литералы: захват видимой области ---------------------------------
// Интерпретатор даёт namespace-значению live-цепочку на enclosing scope через
// ns.context.parent. В транспилированном коде все фреймы функций создаются как
// rt::Ctx(&rt::g_ctx) (см. CodeGenerator), поэтому цепочка всегда заканчивается
// стабильным глобальным контекстом: его можно ЗАИМСТВОВАТЬ (живёт весь запуск),
// а фреймы функций (умрут после return) — скопировать на хип. Параметры функции
// живут как C++-локали и в ctx.m не входят — вызывающий передаёт их через captured.
static inline std::shared_ptr<Ctx> scope_snapshot(Ctx& ctx, std::map<std::string, Box>&& captured) {
    std::vector<Ctx*> chain;
    for (Ctx* c = &ctx; c; c = c->parent.get()) chain.push_back(c);
    std::shared_ptr<Ctx> cur = std::make_shared<Ctx>();
    cur->parent = std::shared_ptr<Ctx>(chain.back(), [](Ctx*){}); // заимствуем корень (g_ctx)
    for (size_t i = chain.size() - 1; i >= 1; --i) { // копируем фреймы, кроме корня (chain[0]..chain[n-2])
        auto fr = std::make_shared<Ctx>();
        fr->m = chain[i - 1]->m;  // копия локалов фрейма (путь: от родителя к текущему)
        fr->parent = cur;         // владеет предыдущим звеном — вся цепочка живёт
        cur = fr;
    }
    if (!captured.empty() && chain.size() > 1)
        for (auto& kv : captured) cur->m[kv.first] = std::move(kv.second); // параметры поверх локалов
    return cur;
}

static inline const Box* scope_lookup(const Box& v, const std::string& name) {
    // Только один шаг deref (как раньше): разворот ref-цепочек здесь менял бы
    // поведение, поэтому используем ptr_cell напрямую, без копии Box.
    const Box* u = ptr_cell(v);
    return (u && u->scope) ? u->scope->find(name) : nullptr;
}

// namespace-литерал: элементы тела + захват видимой области.
static inline Box nslit(Ctx& ctx, const std::string& tname,
                        std::map<std::string, Box> fields,
                        std::map<std::string, Box> captured = {}) {
    Box b = Box::strct(tname, std::move(fields));
    b.scope = scope_snapshot(ctx, std::move(captured));
    return b;
}

// живой ref из переменной при выходе из фрейма: ЛОКАЛЬ функции (ячейка умрёт вместе с её
// фреймом) становится владеющей копией (Box::refcell); переменная родителя или РУТ-контекста
// (g_ctx, parent == nullptr) живёт дольше нас — остаётся невладеющим алиасом, иначе
// `slot_get() = 99` на глобал писал бы в копию, а не в слот.
static inline Box env_ref(Ctx& env, const std::string& name) {
    if (env.parent != nullptr && env.m.count(name)) return Box::refcell(env.get(name));
    return Box::rref(refcell_ptr(env.get(name)));
}

// return <не-алиас> (вызов/выражение) из `-> ref`-функции: результат обязан пережить фрейм,
// поэтому захватываем его во владеющую ячейку. Алиас-источники (переменная/поле/элемент)
// этим путём не идут — они сохраняют живую связь (refpromote не вызывается).
static inline Box retpromote(Box v) { return Box::refcell(derefval(v)); }

// вызов функции-значения (rt::Box::fn(...)): T_FN -> fp(ctx, args)
static inline bool is_callable(const Box& b) {
    return b.t == Box::T_FN || b.t == Box::T_FN_OV
        || b.t == Box::T_CLOSURE || b.t == Box::T_STRUCT;
}
static inline std::string qualified_member(const std::string& ty, const std::string& name) {
    return ty + "::" + name;
}
static inline FnPtr dunder_select_noself(Ctx& ctx, const std::vector<std::pair<std::vector<std::string>, FnPtr>>& v,
                                         const std::vector<Box>& args);
static inline Box static_call(Ctx& ctx, const Box& owner, const std::string& name,
                              std::vector<Box> args); // forward (определение ниже)
static inline Box call(Box f, Ctx& ctx, std::vector<Box> args) {
    while (f.t == Box::T_REF) { if (!f.sp) return Box::null(); f = *f.sp; }
    if (f.t == Box::T_FN && f.fp) return f.fp(ctx, std::move(args));
    if (f.t == Box::T_FN_OV && f.fn_ov) {
        FnPtr best = dunder_select_noself(ctx, *f.fn_ov, args);
        if (best) return best(ctx, std::move(args));
        return Box::null();
    }
    if (f.t == Box::T_CLOSURE && f.cl) return (*f.cl)(ctx, std::move(args));
    // Значение StructType (`let t: StructType = Test; t(name)`) вызывает
    // статический __call__.
    if (f.t == Box::T_STRUCTTYPE) return static_call(ctx, f, "__call__", std::move(args));
    // __call__: объект структуры вызывается как функция.
    if (f.t == Box::T_STRUCT && !f.tname.empty()) {
        args.insert(args.begin(), f);
        Box out;
        if (dunder_try(ctx, f.tname, "__call__", std::move(args), out))
            return out;
        args.erase(args.begin());
    }
    return Box::null();
}


// операторные дюндеры: тип-структуры -> (dunder-имя -> [перегрузки {теги параметров, fn}])
// Теги — типы параметров ПОСЛЕ self; рантайм выбирает перегрузку по фактическим типам
// аргументов, поэтому перегрузки `__assign__(self, i64)` и `__assign__(self, A)`
// сосуществуют и вызываются каждая для своего типа значения.
using DunderEntry = std::pair<std::vector<std::string>, FnPtr>;

// Оценка перегрузки: точное совпадение > union > wildcard; первая лучшая побеждает.
static constexpr int kNoScore = -1;
static constexpr int kWildcardScore = 1;
static constexpr int kUnionScore = 2;
static constexpr int kExactScore = 4;
using OverloadTable = std::map<std::string, std::map<std::string, std::vector<DunderEntry>>>;

// Общая таблица дюндеров/методов: добавление сохраняет порядок регистрации,
// а поиск возвращает весь список перегрузок (первая лучшая побеждает позже).
static inline void register_overload(OverloadTable& table, const std::string& ty,
                                     const std::string& name,
                                     const std::vector<std::string>& tags, FnPtr fp) {
    table[ty][name].push_back({tags, fp});
}
static inline const std::vector<DunderEntry>* find_overloads(const OverloadTable& table,
                                                              const std::string& ty,
                                                              const std::string& name) {
    auto it = table.find(ty);
    if (it == table.end()) return nullptr;
    auto m = it->second.find(name);
    return m == it->second.end() ? nullptr : &m->second;
}

static OverloadTable g_dunders;
static inline void reg_dunder(const std::string& ty, const std::string& name,
                              const std::vector<std::string>& tags, FnPtr fp) {
    register_overload(g_dunders, ty, name, tags, fp);
}
static inline std::string tyname(const Box& v);
static inline bool typcontains(const std::string& container, const std::string& member);

// Совместимость тега дундера с фактическим типом аргумента — по тем же правилам,
// что `Type::operator>>` (TypeSystem.cpp): значение входит в UNION, если входит
// хотя бы в один его член (случай BASE vs UNION). Состав union'а берётся из
// объявленного в программе значения типа: typunion склеивает его в "i8 | i16 | ...",
// и typcontains проверяет вхождение по этим же данным. Имён типов в рантайме
// не зашито — алиас любого пользовательского union'а работает так же, как Numeric.
// Встроенные union-псевдонимы разбираются один раз: иначе каждый кандидат
// перегрузки заново парсил бы строковый литерал union'а.
struct BuiltinUnionDef {
    std::string name;
    std::vector<std::string> canonical;
};
static const std::vector<BuiltinUnionDef>& builtin_unions() {
    static const std::vector<BuiltinUnionDef> defs = []() {
        std::vector<BuiltinUnionDef> out;
        auto add = [&](const char* name, const char* spec) {
            BuiltinUnionDef d;
            d.name = name;
            for (const auto& m : split_union_top(spec))
                d.canonical.push_back(canonical_type_name(m));
            out.push_back(std::move(d));
        };
        add("Numeric", "i8 | i16 | i32 | i64 | f16 | f32 | f64");
        add("Integer", "i8 | i16 | i32 | i64");
        add("Float", "f16 | f32 | f64");
        return out;
    }();
    return defs;
}

static inline bool tag_accepts(Ctx& ctx, const std::string& pt, const std::string& at) {
    if (pt.find('|') != std::string::npos && typcontains(pt, at)) return true;
    const Box* ty = ctx.find(pt);
    if (ty && ty->t == Box::T_TYPE) return typcontains(ty->s, at);
    // Встроенные union-псевдонимы доступны и без `std/Typing.lm`
    // (зеркало TypeSystem.cpp: Numeric / Integer / Float).
    for (const auto& d : builtin_unions()) {
        if (pt != d.name) continue;
        for (const auto& m : split_union_top(at)) {
            const std::string mc = canonical_type_name(m);
            bool found = false;
            for (const auto& c : d.canonical) {
                if (c == mc) { found = true; break; }
            }
            if (!found) return false;
        }
        return true;
    }
    return false;
}

// Выбор перегрузки по РАНТАЙМНЫМ типам аргументов. selfOffset = 1 для методов
// (args[0] = self, тип = ключ таблицы), 0 для функций-значений без self.
// Порядок обхода и строгое `>` сохраняют поведение при равных оценках.
static inline FnPtr select_overload(Ctx& ctx, const std::vector<DunderEntry>& v,
                                    const std::vector<Box>& args, size_t selfOffset) {
    FnPtr best = nullptr;
    int bestScore = kNoScore;
    // Имена фактических аргументов не зависят от кандидата: считаем их один раз
    // (при первом же подходящем по арности) вместо M×N вызовов tyname().
    std::vector<std::string> ats;
    bool ats_ready = false;
    for (auto& e : v) {
        const std::vector<std::string>& pts = e.first;
        if (pts.size() + selfOffset != args.size()) continue;
        if (!ats_ready) {
            ats.reserve(pts.size());
            for (size_t i = 0; i < pts.size(); ++i)
                ats.push_back(tyname(args[i + selfOffset]));
            ats_ready = true;
        }
        int score = 0;
        bool ok = true;
        for (size_t i = 0; i < pts.size() && ok; ++i) {
            const std::string& at = ats[i];
            const std::string& pt = pts[i];
            if (pt == "generic" || pt == "unknown" || pt == "any") score += kWildcardScore;
            else if (at == pt) score += kExactScore;
            else if (tag_accepts(ctx, pt, at)) score += kUnionScore;
            else ok = false;
        }
        if (ok && score > bestScore) { bestScore = score; best = e.second; }
    }
    return best;
}
static inline FnPtr dunder_select(Ctx& ctx, const std::vector<DunderEntry>& v,
                                  const std::vector<Box>& args) {
    return select_overload(ctx, v, args, 1);
}
static inline FnPtr dunder_select_noself(Ctx& ctx, const std::vector<DunderEntry>& v,
                                         const std::vector<Box>& args) {
    return select_overload(ctx, v, args, 0);
}
// рекурсивный guard для __assign__: пока выполняется __assign__ (внутри его тела),
// новые диспетчи __assign__ подавляются — вместо самовызова идёт почленное
// «вливание» (struct_import). Иначе `self = value` внутри __assign__ бесконечно
// вызывает сам себя (stack overflow, 0xC00000FD).
static int g_assign_guard = 0;
// Выбор дюндера из таблицы: нет записи или нет подходящей перегрузки -> nullptr.
static inline FnPtr select_dunder(Ctx& ctx, const OverloadTable& table,
                                  const std::string& ty, const std::string& d,
                                  const std::vector<Box>& args) {
    const std::vector<DunderEntry>* over = find_overloads(table, ty, d);
    return over ? dunder_select(ctx, *over, args) : nullptr;
}
// попытка вызвать дюндер (с матчингом перегрузки); false => нет подходящей (fallback-семантика)
static inline bool dunder_try(Ctx& ctx, const std::string& ty, const std::string& d, std::vector<Box> args, Box& out) {
    FnPtr f = select_dunder(ctx, g_dunders, ty, d, args);
    if (!f) return false;
    // Внутри __assign__ вложенный диспетч подавляется (cm. g_assign_guard выше).
    if (d == "__assign__") {
        if (g_assign_guard > 0) return false;
        ++g_assign_guard;
        out = f(ctx, std::move(args));
        --g_assign_guard;
        return true;
    }
    out = f(ctx, std::move(args));
    return true;
}
// --- диспетч методов и статических функций -------------------------------------


// Обычные (не-дюндерные) методы: тип-структуры -> (имя метода -> перегрузки).
// Нужны для вызова `x.method(...)`, когда x — параметр типа-генерика
// (`fn show[T](x: T) -> str { ret x.to_str(); }`): на этапе кодогенерации
// конкретная структура неизвестна, поэтому метод ищется по типу значения
// в рантайме — ровно так же, как op_dispatch ищет операторы.
static OverloadTable g_methods;
static inline void reg_method(const std::string& ty, const std::string& name,
                              const std::vector<std::string>& tags, FnPtr fp) {
    register_overload(g_methods, ty, name, tags, fp);
}
// Вызов метода по типу значения-ресивера. args[0] = self.
// nparams — объявленное число параметров метода (без self): по нему выбирается
// перегрузка, чтобы скрытые generic-аргументы метода (идущие после них) не ломали
// сопоставление по арности. null — у типа нет такого метода.
static inline Box method_dispatch(Ctx& ctx, const std::string& name,
                                  std::vector<Box> args, int nparams) {
    if (args.empty()) return Box::null();
    std::string ty = tyname(args[0]);
    const std::vector<DunderEntry>* over = find_overloads(g_methods, ty, name);
    if (!over) return Box::null();
    size_t want = (size_t)nparams + 1;
    if (want > args.size()) want = args.size();
    std::vector<Box> sel(args.begin(), args.begin() + want);
    FnPtr f = dunder_select(ctx, *over, sel);
    if (!f) return Box::null();
    return f(ctx, std::move(args));
}
static OverloadTable g_static_methods;
static inline void reg_static_method(const std::string& ty, const std::string& name,
                                     const std::vector<std::string>& tags, FnPtr fp) {
    register_overload(g_static_methods, ty, name, tags, fp);
}
static inline Box static_call(Ctx& ctx, const Box& owner, const std::string& name,
                              std::vector<Box> args) {
    std::string ty;
    if (is_type_box(owner)) ty = owner.s;
    else ty = tyname(owner);
    const std::string base = base_type_name(ty);
    // Assigned static callable (X::op = fn) overrides registered static methods.
    if (!ty.empty()) {
        for (const std::string& key : {ty, base}) {
            if (key.empty()) continue;
            if (const Box* v = ctx.find(qualified_member(key, name))) {
                if (is_callable(*v)) {
                    return call(*v, ctx, std::move(args));
                }
            }
            if (key == base) break;
        }
    }
    // Реифицированные типы (`Vec[i64]`) не имеют своих таблиц: методы
    // регистрируются один раз под базовым именем `Vec`.
    const std::vector<DunderEntry>* over = find_overloads(g_static_methods, ty, name);
    if (!over && base != ty) over = find_overloads(g_static_methods, base, name);
    if (!over) return Box::null();
    std::vector<Box> sel;
    sel.reserve(args.size() + 1);
    sel.push_back(owner);
    sel.insert(sel.end(), args.begin(), args.end());
    FnPtr f = dunder_select(ctx, *over, sel);
    if (!f) return Box::null();
    return f(ctx, std::move(args));
}
static inline Box scope_field(Ctx& ctx, const Box& owner, const std::string& name) {
    if (is_type_box(owner)) {
        if (const Box* v = ctx.find(qualified_member(owner.s, name))) return *v;
        const std::string base = base_type_name(owner.s);
        if (base != owner.s)
            if (const Box* v = ctx.find(qualified_member(base, name))) return *v;
        return Box::null();
    }
    Box f = field(owner, name);
    if (f.t != Box::T_NULL) return f;
    // Статические поля доступны и через экземпляр (`obj.Static`): они лежат
    // в контексте под "Struct::field", а не в экземпляре. Реифицированные
    // имена (`Number[f64]`) ищем также под базовым именем структуры.
    const std::string tn = tyname(owner);
    if (!tn.empty()) {
        if (const Box* v = ctx.find(qualified_member(tn, name))) return *v;
        const std::string base = base_type_name(tn);
        if (base != tn)
            if (const Box* v = ctx.find(qualified_member(base, name))) return *v;
    }
    return f;
}
// `p::op(args)` для namespace-ЗНАЧЕНИЯ (в том числе возвращённого из функции):
// сначала ищем функцию в самом значении, затем — старую схему
// g_ctx.define("<type>::<name>", ...), и только потом — зарегистрированные
// статические методы.
static inline Box scope_call(Ctx& ctx, const Box& owner, const std::string& name,
                             std::vector<Box> args) {
    if (is_type_box(owner))
        return static_call(ctx, owner, name, std::move(args));
    Box f = scope_field(ctx, owner, name);
    if (is_callable(f)) return call(f, ctx, std::move(args));
    // Совместимость со старой схемой `g_ctx.define("<type>::<name>", ...)`.
    std::string tn = tyname(owner);
    if (!tn.empty()) {
        if (const Box* v = ctx.find(qualified_member(tn, name)))
            if (is_callable(*v)) return call(*v, ctx, std::move(args));
    }
    return static_call(ctx, owner, name, std::move(args));
}
// __get__: автораспаковка значения при «чтении» (echo/out/outln). Если значение —
// объект структуры с зарегистрированным дюндером __get__, вызываем его
// (self = объект) и повторяем разворот (вложенные обёртки) с защитой от циклов.
static inline Box auto_get(Ctx& ctx, Box v) {
    int guard = 0;
    while (v.t == Box::T_STRUCT && !v.tname.empty() && guard++ < kMaxAliasDepth) {
        Box out;
        if (!dunder_try(ctx, v.tname, "__get__", {v}, out)) break;
        v = std::move(out);
    }
    return v;
}
// цели (диспетч-вызов без write-back полагается на общую карту полей), т.е.
// `self = other` внутри __assign__ = почленное копирование, а не перенацеливание.
static inline void struct_import(Box& tgt, const Box& val) {
    if (tgt.t == Box::T_STRUCT && val.t == Box::T_STRUCT && tgt.sm && val.sm) {
        for (const auto& kv : *val.sm) (*tgt.sm)[kv.first] = kv.second;
    } else {
        tgt = val;
    }
}
// Таблица «символ оператора -> имя dunder»: все операторы binOf/cmpOf.
// Пустое имя отключает dunder: раньше из-за этого не вызывались 13 операторов.
static inline std::string dname(char op) {
    switch (op) {
        case '+': return "__add__";
        case '-': return "__sub__";
        case '*': return "__mul__";
        case '/': return "__truediv__";
        case '%': return "__mod__";
        case 'e': return "__eq__";
        case 'n': return "__ne__";
        case '<': return "__lt__";
        case '>': return "__gt__";
        case 'L': return "__le__";
        case 'G': return "__ge__";
        case '&': return "__and__";
        case '^': return "__xor__";
        case '|': return "__or__";
        case 'l': return "__lshift__";
        case 'r': return "__rshift__";
        default:  return "";
    }
}
// бинарный оператор c диспетчеризацией дюндеров (l — ресивер), fallback — bin/cmp
static inline Box typunion(const Box& a, const Box& b);  // forward-decl (определение ниже)
static inline Box typnullable(const Box& t);
static inline bool typcontains(const std::string& container, const std::string& member);
static inline bool typassignable(const std::string& target, const std::string& source);
static inline Box op_dispatch(char op, Ctx& ctx, Box l, Box r) {
    // живые алиасы (T_REF/T_REFI) в выражениях читаются по значению цели —
    // `ref_arr[i] + 1`, `a_ref == 5`: операция видит значение, не ссылку.
    l = derefval(l);
    r = derefval(r);
    std::string d = dname(op);
    if (!d.empty() && l.t == Box::T_STRUCT) {
        Box out;
        if (dunder_try(ctx, l.tname, d, {l, r}, out)) return out;
    }
    if (op == '|' && is_type_box(l) && is_type_box(r))
        return typunion(l, r);
    if (op == '|' && is_type_box(l) && r.t == Box::T_NULL)
        return typunion(l, Box::typ("Null"));
    if (op == '|' && l.t == Box::T_NULL && is_type_box(r))
        return typunion(Box::typ("Null"), r);

    if (op == 'l' && is_type_box(l) && is_type_box(r))
        return Box::boo(typcontains(r.s, l.s) || (l.s == "StructType" && r.s == "TypeStruct") || (l.s == "TypeStruct" && r.s == "Type") || (l.s == "StructType" && r.s == "Type") || (r.s == "StructType" && l.s == "StructType") || (r.s == "TypeStruct" && l.s == "TypeStruct"));
    if (op == 'r' && is_type_box(l) && is_type_box(r))
        // `a >> b`: a помещается в b (каждый элемент a есть в b) — как
        // Type::operator>> в analysis; раньше аргументы были переставлены.
        return Box::boo(typcontains(r.s, l.s) || (l.s == "StructType" && r.s == "TypeStruct") || (l.s == "TypeStruct" && r.s == "Type") || (l.s == "StructType" && r.s == "Type"));
    // >> на типах: a >> b — каждый элемент a содержится в b (a ⊆ b)
    if (op == 'r' && l.t == Box::T_TYPE && r.t == Box::T_TYPE)
        return Box::boo(typcontains(r.s, l.s));
    bool isCmp = (op == 'e' || op == 'n' || op == '<' || op == '>' || op == 'L' || op == 'G');
    return isCmp ? cmp(op, l, r) : bin(op, l, r);
}

// Инициализация полей по порядку важна для cout << i++ << i++.
struct ShiftOperands { Box left, right; };

static inline Box step(char op, Ctx& ctx, Box value) {
    value = derefval(value);
    Box one = is_f(value) ? make_f(value.t, 1.0)
            : is_int_t(value) ? make_i(value.t, 1) : Box::i64(1);
    return op_dispatch(op, ctx, std::move(value), std::move(one));
}
static inline Box shift_left(Ctx& ctx, ShiftOperands operands) {
    return op_dispatch('l', ctx, std::move(operands.left), std::move(operands.right));
}
// sizeof c диспетчеризацией __sizeof__
static inline Box szof_dispatch(Ctx& ctx, Box v) {
    v = derefval(v);
    if (v.t == Box::T_STRUCT) {
        Box out;
        if (dunder_try(ctx, v.tname, "__sizeof__", {v}, out)) return out;
    }
    return szof(v);
}

// имя типа по тегу Box — зеркало Type::toString для базовых/структур
static inline std::string typename_of(const Box& t);
static inline Box typunion(const Box& a, const Box& b);
static inline std::string tyname(const Box& v) {
    switch (v.t) {
        case Box::T_NULL:   return "Null";
        case Box::T_i8:     return "i8";
        case Box::T_i16:    return "i16";
        case Box::T_i32:    return "i32";
        case Box::T_i64:    return "i64";
        case Box::T_f16:    return "f16";
        case Box::T_f32:    return "f32";
        case Box::T_f64:    return "f64";
        case Box::T_BOOL:   return "bool";
        case Box::T_CHAR:   return "char";
        case Box::T_STR:    return "str";
        case Box::T_ARR: {
            if (v.items.empty()) return "Array[" + (v.element ? v.element->type : std::string("any")) + ", 0]";
            // Элементы могут иметь разные типы (Array[any]): typeof ищёт
            // рантайм-тип ЗНАЧЕНИЯ, поэтому собираем юнион всех элементов.
            std::string elem = tyname(v.items[0]);
            if (v.items.packed) return "Array[" + elem + ", " + std::to_string(v.items.size()) + "]";
            for (size_t i = 1; i < v.items.size(); ++i) {
                std::string next = tyname(v.items[i]);
                elem = typename_of(typunion(Box::typ(elem), Box::typ(next)));
            }
            return "Array[" + elem + ", " + std::to_string(v.items.size()) + "]";
        }
        case Box::T_TUP: {
            std::string s = "Tuple[";
            for (size_t i = 0; i < v.items.size(); ++i) {
                if (i) s += ", ";
                s += tyname(v.items[i]);
            }
            return s + "]";
        }
        case Box::T_FN:     return "fn";
        case Box::T_FN_OV:  return "fn";
        case Box::T_CLOSURE: return "fn";
        case Box::T_TYPE:   return "Type";
        case Box::T_STRUCTTYPE: return "StructType";
        case Box::T_STRUCT: return v.tname.empty() ? "struct" : v.tname;
        case Box::T_PTR: {
            // P1-15: у литерала ptr(addr,T) heap — дескриптор типа, не живая ячейка.
            Box d = (v.lit && v.heap) ? *v.heap : deref(v);
            if (d.t == Box::T_PTR) return "Null";
            return "*(" + tyname(d) + std::string(1, ')');
        }
        case Box::T_REF: return tyname(derefval(v));
        // T_REFI — живой алиас на элемент контейнера (`ref let x = arr[0]`),
        // derefval() его тоже разворачивает, имя типа — как у цели.
        case Box::T_REFI: return tyname(derefval(v));
    }
    return "Null";
}
// --- объявленный тип ref-аргумента (для typeis(refParam)) --------------------
// Метаданные живут на самой ссылке: derefval потерял бы их. Как и mods, dtype
// приносится вызовом и сохраняется при передаче ref-параметра дальше.
static inline Box reftype(Box b, const std::string& t) { b.dtype = t; return b; }
static inline Box decltype_of(const Box& b) {
    if (!b.dtype.empty()) return Box::typ(b.dtype);
    Box v = derefval(b);
    if (v.t == Box::T_TYPE) return Box::typ(v.s);
    return Box::typ(tyname(v));
}

// объявленный (статический) тип поля структуры для typeis(...): если при создании
// инстанса сохранён (generic-поля), возвращаем его; иначе — рантайм-тип значения поля.
static inline Box field_decltype(const Box& box, const std::string& name) {
    Box v = derefval(box);
    if (v.t == Box::T_STRUCT && v.fdecl) {
        auto it = v.fdecl->find(name);
        if (it != v.fdecl->end()) return Box::typ(it->second);
    }
    return Box::typ(tyname(field(v, name)));
}
// Инстанс структуры по тип-значению: имя, объявленные типы полей, дефолты и
// strict-биты наследуются от типа. Нужен литералам `t{...}`, где `t` —
// специализированный тип, полученный из generic-фабрики в рантайме (`test_i`,
// `test_f`): кодогенератор не знает конкретную специализацию статически.
static inline Box strct_typed(const Box& ty, std::map<std::string, Box> f,
                              const char* file = nullptr, int line = 0, int col = 0) {
    Box d = derefval(ty);
    if (d.t != Box::T_STRUCTTYPE && d.t != Box::T_STRUCT) {
        Box v; v.t = Box::T_STRUCT;
        v.sm = std::make_shared<std::map<std::string, Box>>(std::move(f));
        return v;
    }
    const std::string nm = (d.t == Box::T_STRUCTTYPE) ? d.s : d.tname;
    if (d.sm) {
        for (const auto& kv : *d.sm)
            if (!f.count(kv.first)) f[kv.first] = value_copy(kv.second);
    }
    if (d.strict_fields && d.fdecl) {
        for (const auto& fn : *d.strict_fields) {
            auto fit = f.find(fn);
            if (fit == f.end()) continue;
            auto dit = d.fdecl->find(fn);
            if (dit == d.fdecl->end() || dit->second.empty()) continue;
            const std::string actual = tyname(fit->second);
            if (!type_name_eq(dit->second, actual)) {
                std::string msg = "Type mismatch in 'strict' declaration: expected '"
                                  + dit->second + "', found '" + actual + "'";
                if (file && *file)
                    msg += " (at " + std::string(file) + ":" + std::to_string(line)
                           + ":" + std::to_string(col) + ")";
                rt_fatal(msg);
            }
        }
    }
    if (d.fdecl) Box::check_numeric_fields(f, *d.fdecl);
    Box v; v.t = Box::T_STRUCT; v.tname = nm;
    v.sm = std::make_shared<std::map<std::string, Box>>(std::move(f));
    if (d.fdecl) v.fdecl = d.fdecl;
    return v;
}
// тип-значение (Box::typ / строка) -> имя типа
static inline std::string typename_of(const Box& t) {
    if (is_type_box(t)) return t.s;
    if (t.t == Box::T_STR)  return t.s;
    return "";
}
// Аргумент generic-типа: тип-значение даёт имя типа, value-аргумент — своё
// печатное представление (`N[8]` → "8").
static inline std::string type_arg_name(const Box& v) {
    const std::string s = typename_of(v);
    return s.empty() ? fmt(v) : s;
}
// `Number` + ["i64"] -> "Number[i64]" (для reified-имени в typeof).
static inline std::string reified_type_name(const std::string& base,
                                            std::vector<std::string> args) {
    if (args.empty()) return base;
    std::string s = base + "[";
    for (size_t i = 0; i < args.size(); ++i) {
        if (i) s += ", ";
        s += args[i];
    }
    return s + "]";
}
// a | b на типах — объединение (union) с дедупликацией: i32 | f32 | i32 -> "i32 | f32"
static inline Box typunion(const Box& a, const Box& b) {
    std::string na = typename_of(a);
    std::string nb = typename_of(b);
    // StructType <: Type для unions: явных действий не требуется.
    // Дедупликация сохраняет порядок первого вхождения.
    std::vector<std::string> parts;
    if (!na.empty())
        for (const auto& p : split_union_top(na)) parts.push_back(p);
    if (!nb.empty())
        for (const auto& p : split_union_top(nb)) parts.push_back(p);
    // дедупликация (сохраняем порядок первого вхождения)
    std::vector<std::string> unique;
    std::vector<std::string> unique_keys;
    for (auto& p : parts) {
        if (p == "any") return Box::typ("any");
        std::string key = canonical_type_name(p);
        bool dup = false;
        for (auto& u : unique_keys) if (u == key) { dup = true; break; }
        if (!dup) { unique_keys.push_back(key); unique.push_back(p); }
    }
    if (unique.empty()) return Box::typ("Null");
    // Если StructType встречается вместе с Type/другими, это остаётся union-строкой; typeof сравнивает по имени.
    if (unique.size() == 1) {
        if (unique[0] == "StructType") return Box::struct_type("StructType");
        return Box::typ(unique[0]);
    }
    std::string result = unique[0];
    for (size_t i = 1; i < unique.size(); ++i) result += " | " + unique[i];
    return Box::typ(result);
}
// ?T -> T | Null (nullable-тип): принимает тип-значение, возвращает объединённый тип
static inline Box typnullable(const Box& t) {
    return typunion(t, Box::typ("Null"));
}
// разбор юниона "i32 | f32" -> ["i32","f32"]; простой тип -> [name]
static inline std::vector<std::string> split_type(const std::string& s) {
    return split_union_top(s);
}
// << на типах: a << b — каждый элемент b содержится в a (b ⊆ a)
// super << (i32 | i64) -> true
static inline bool typcontains(const std::string& container, const std::string& member) {
    auto cv = split_type(container);
    auto mv = split_type(member);
    // Канонизация чистая: для каждой части достаточно одного прохода, а не
    // повторного разбора на каждую пару (как было при вызове type_name_eq в цикле).
    std::vector<std::string> ccanon;
    ccanon.reserve(cv.size());
    for (const auto& c : cv) ccanon.push_back(canonical_type_name(c));
    for (const auto& m : mv) {
        std::string mc = canonical_type_name(m);
        bool found = false;
        for (const auto& c : ccanon) {
            if (c == mc) { found = true; break; }
        }
        if (!found) return false;
    }
    return true;
}
// примитивное имя для cast() (зеркало веток cast)
static inline bool cast_primitive_name(const std::string& tn) {
    return tn == "i8" || tn == "i16" || tn == "i32" || tn == "i64" ||
           tn == "f16" || tn == "f32" || tn == "f64" || tn == "bool" || tn == "char" || tn == "str";
}
// cast(expr, target) с диспетчеризацией __as__: `expr as T` -> `expr.__as__(T)`,
// если у структуры есть метод. Неизвестная
// динамическая цель (generic-параметр вроде "T"/"P") сохраняет исходное значение.
static inline Box checked(Box v, const std::string& type) {
    if (type.empty() || type == "any" || type == "auto") return v;
    if (type.rfind("Array[", 0) == 0 && type.back() == ']' && split_union_top(type).size() == 1) {
        if (v.t != Box::T_ARR) rt_fatal("Type mismatch: expected " + type + ", got " + tyname(v));
        // An explicitly dynamic annotation on a copy replaces its source extent.
        v.fixed_extent = false;
        auto elem = type.substr(6, type.size() - 7);
        int depth = 0;
        for (size_t i = 0; i < elem.size(); ++i) {
            if (elem[i] == '[' || elem[i] == '(') ++depth;
            else if (elem[i] == ']' || elem[i] == ')') --depth;
            else if (!depth && elem[i] == ',') {
                const auto count = elem.substr(i + 1);
                if (std::to_string(v.items.size()) != count.substr(count.find_first_not_of(' ')))
                    rt_fatal("Array length mismatch: expected " + type);
                v.fixed_extent = true;
                elem.resize(i);
                break;
            }
        }
        auto constraint = std::make_shared<Box::Contract>(Box::Contract{elem, false});
        v.element = constraint;
        if (v.items.packed && !v.items.empty()) checked(v.items[0], elem);
        for (auto& item : v.items.boxed) {
            if (item.t == Box::T_REF || item.t == Box::T_REFI) continue;
            item = checked(std::move(item), elem);
            item.contract = constraint;
        }
        v.items.compact();
        return v;
    }
    const auto actual = tyname(v);
    if (typcontains(type, actual)) return v;
    auto arms = split_union_top(type);
    // Generic names and structural types are resolved by the frontend.
    for (const auto& arm : arms)
        if (!cast_primitive_name(arm) && arm != "Null") return v;
    rt_fatal("Type mismatch: expected " + type + ", got " + actual + ". Convert explicitly with 'as'.");
}

// Build element contracts once. Reading typeof still reports the actual length.
static inline std::string storage_name(const Box& v) {
    if (v.t != Box::T_ARR) return tyname(v);
    std::string type = "Array[" + (v.element ? v.element->type : std::string("any"));
    if (v.fixed_extent) type += ", " + std::to_string(v.items.size());
    return type + "]";
}
static inline Box checked_element(Box v, const std::string& expected) {
    if (v.t == Box::T_REF || v.t == Box::T_REFI) {
        checked(derefval(v), expected);
    } else {
        v = checked(std::move(v), expected);
        v.contract = std::make_shared<Box::Contract>(Box::Contract{expected, false});
    }
    return v;
}
static inline Box tuple_literal(std::vector<Box> items) {
    for (auto& item : items) {
        if (item.t != Box::T_REF && item.t != Box::T_REFI)
            item.contract = std::make_shared<Box::Contract>(Box::Contract{storage_name(item), false});
    }
    return Box::tup(std::move(items));
}
static inline Box array_literal(std::vector<Box> items) {
    Box v = Box::arr(std::move(items));
    if (v.items.empty()) return v;
    std::string type;
    for (const auto& item : v.items.boxed) {
        auto next = (item.t == Box::T_REF || item.t == Box::T_REFI)
            ? storage_name(derefval(item)) : storage_name(item);
        if (type.empty()) type = next;
        else if (type != next) type = typename_of(typunion(Box::typ(type), Box::typ(next)));
    }
    v.element = std::make_shared<Box::Contract>(Box::Contract{type, false});
    v.items.compact();
    for (auto& item : v.items.boxed)
        if (item.t != Box::T_REF && item.t != Box::T_REFI) item.contract = v.element;
    return v;
}
template<class T>
static inline Box native_array(std::vector<T> values) {
    constexpr auto tag = std::is_same_v<T, int64_t> ? Box::T_i64 :
                         std::is_same_v<T, double> ? Box::T_f64 :
                         std::is_same_v<T, uint8_t> ? Box::T_BOOL :
                         std::is_same_v<T, char32_t> ? Box::T_CHAR :
                         std::is_same_v<T, std::string> ? Box::T_STR : Box::T_NULL;
    static_assert(tag != Box::T_NULL, "Unsupported array literal type");
    Box v;
    v.t = Box::T_ARR;
    v.items.packed = std::make_shared<Buffer<T>>(tag, std::move(values));
    Box sample;
    sample.t = tag;
    v.element = std::make_shared<Box::Contract>(Box::Contract{tyname(sample), false});
    return v;
}

static inline Box typed_buffer(Box v, const std::string& elem, Box count) {
    long long n;
    if (!to_index(count, n) || n < -1 || (n >= 0 && (size_t)n != v.items.size()))
        rt_fatal("Array length mismatch");
    v = checked(std::move(v), "Array[" + elem + "]");
    v.fixed_extent = n >= 0;
    return v;
}
static inline Box typed_array(std::vector<Box> items, const std::string& elem, Box count) {
    return typed_buffer(Box::arr(std::move(items)), elem, std::move(count));
}
static inline Box& append_dispatch(Ctx&, Box& target, Box val) {
    Box& t = append_target(target);
    require_resizable(t);
    val = value_of(std::move(val));
    if (!t.element)
        t.element = std::make_shared<Box::Contract>(Box::Contract{storage_name(val), false});
    val = checked(std::move(val), t.element->type);
    val.contract = t.element;
    if (t.items.empty() && (!t.items.packed || t.items.packed->tag != val.t)) {
        t.items.packed = make_buffer(val.t);
        if (t.items.packed) t.items.packed->reserve(t.items.reserved);
        else t.items.boxed.reserve(t.items.reserved);
    }
    if (t.items.packed && t.items.packed->tag == val.t) {
        t.items.write().store(t.items.size(), std::move(val));
    } else {
        array_cells(t).push_back(std::move(val));
    }
    return t;
}

// A generic field contract may still contain "T" until the instance is built.
inline void Box::check_numeric_fields(std::map<std::string, Box>& fields,
                                      const std::map<std::string, std::string>& declared) {
    for (const auto& [name, type] : declared) {
        if (!lumen_rules::intWidth(type) && !lumen_rules::precision(type)) continue;
        auto it = fields.find(name);
        if (it == fields.end()) continue;
        auto& value = it->second;
        if (is_num(value) && tyname(value) != type)
            rt_fatal("Type mismatch for field '" + name + "': expected " + type +
                     ", got " + tyname(value) + ". Convert explicitly with 'as'.");
        if (value.contract && !value.contract->type.empty())
            value.contract = std::make_shared<Contract>(Contract{type, value.contract->immutable});
    }
}

static inline Box bind_value(Box v, std::string type, bool immutable) {
    if (type == "auto") type = storage_name(v);
    v = checked(std::move(v), type);
    v.contract = std::make_shared<Box::Contract>(Box::Contract{std::move(type), immutable});
    return v;
}

static inline Box cast_dispatch(Ctx& ctx, Box v, Box target) {
    v = derefval(v);
    std::string tn = typename_of(target);
    if (v.t == Box::T_STRUCT) {
        Box out;
        if (dunder_try(ctx, v.tname, "__as__", {v, Box::typ(tn)}, out)) return out;
        if (tn == "bool") return truthy_or_null(ctx, v);
        return v;
    }
    if (target.t == Box::T_STRUCTTYPE) {
        if (v.t == Box::T_STRUCTTYPE && type_name_eq(v.s, tn)) return v;
        if (v.t == Box::T_STRUCT && !v.tname.empty() && type_name_eq(v.tname, tn)) return Box::struct_type(v.tname);
        return v;
    }
    if (!tn.empty() && tyname(v) == tn) return v;
    if (tn == "bool") return truthy_or_null(ctx, v);
    if (cast_primitive_name(tn)) return cast(v, tn);
    return v;
}

static inline Box typeof_dispatch(Ctx& ctx, Box v) {
    v = derefval(v);
    if (v.t == Box::T_STRUCTTYPE) {
        return Box::struct_type("StructType");
    }
    if (v.t == Box::T_TYPE) {
        // typeof(Type-значения) возвращает САМО хранимое тип-значение (как -r).
        // Исключение: StructType печатается как "Type" (см. P2-14 repro).
        if (v.s == "StructType") return Box::typ("Type");
        return Box::typ(v.s);
    }
    if (v.t == Box::T_FN || v.t == Box::T_FN_OV || v.t == Box::T_CLOSURE) {
        return Box::typ(v.ftype.empty() ? tyname(v) : v.ftype);
    }
    if (v.t == Box::T_STRUCT) {
        Box out;
        if (dunder_try(ctx, v.tname, "__typeof__", {v}, out)) return out;
        return Box::typ(v.rtype.empty() ? tyname(v) : v.rtype);
    }
    return Box::typ(tyname(v));
}
// ~x — битовое НЕ (только целые)
static inline Box bnot(Box v) {
    if (v.t == Box::T_i8)  return Box::i8((char)~v.i);
    if (v.t == Box::T_i16) return Box::i16((short)~v.i);
    if (v.t == Box::T_i32) return Box::i32((long long)(int)~v.i);
    if (v.t == Box::T_i64) return Box::i64(~(long long)v.i);
    return Box::null();
}

// Унарные операторы: сначала дюндер, затем встроенная семантика neg/not_/bnot.
static inline std::string uname(char op) {
    switch (op) {
        case '-': return "__neg__";
        case '+': return "__pos__";
        case '!': return "__bool__";
        case '~': return "__invert__";
        default:  return "";
    }
}
static inline Box unary_dispatch(char op, Ctx& ctx, Box v) {
    // живые алиасы (T_REF/T_REFI) читаются по значению цели, как в op_dispatch
    v = derefval(v);
    std::string d = uname(op);
    if (op == '!') {
        if (v.t == Box::T_ARR) return tuple_literal(v.items); // !{...} -> tuple
        if (v.t == Box::T_STRUCT) {
            Box out;
            if (dunder_try(ctx, v.tname, "__bool__", {v}, out)) {
                if (out.t != Box::T_BOOL) return Box::null();
                return Box::boo(!out.b);
            }
        }
        if (v.t == Box::T_BOOL || is_num(v)) return not_(v);
        return Box::null();
    }
    if (!d.empty() && v.t == Box::T_STRUCT) {
        Box out;
        if (dunder_try(ctx, v.tname, d, {v}, out)) return out;
    }
    switch (op) {
        case '-': return neg(v);
        case '+': return v;
        case '~': return bnot(v);
        default:  return v;
    }
}

// Правдивость значения в УСЛОВИИ (if/while/for/assert).
// Единая модель: bool | number!=0 | struct __bool__()->bool.
// Неподходящее значение или __bool__ не-bool -> false.
static inline bool truthy(Ctx& ctx, const Box& v0) {
    bool out = false;
    return truthyBool(ctx, v0, out) ? out : false;
}

// Индексация c диспетчеризацией __get_index__ для структур; fallback — встроенный index().
static inline Box index_dispatch(Ctx& ctx, Box v, Box idx) {
    // Ровно один deref и один разворот ref, как раньше; копия Box теперь нужна
    // только если носитель — ref (в обычном пути читаем прямо из ячейки).
    Box* c = ptr_cell(v);
    const Box* u = c ? c : &v;
    if (u->t == Box::T_REF || u->t == Box::T_REFI) {
        v = derefval(*u);
        u = &v;
    }
    if (u->t == Box::T_STRUCT) {
        Box out;
        if (dunder_try(ctx, u->tname, "__get_index__", {*u, idx}, out)) return out;
    }
    return index(*u, idx);
}

// запись `a[i] = v` — диспетчеризация на элементы-алиасы требует assign_dispatch,
// определённую ниже; forward-объявление.
static inline Box assign_dispatch(Ctx& ctx, Box& v, Box val);

// Запись a[i] = v c диспетчеризацией __set_index__ (write-back). Принимает
// живую ячейку по ссылке: элементы массива/кортежа меняются в-месте, а не в копии.
static inline Box setindex_dispatch(Ctx& ctx, Box& v, Box idx, Box val) {
    // Значение на границе: ссылки разворачиваются, структуры/массивы копируются.
    val = value_of(std::move(val));
    Box* target = lvalue_cell(v);
    if (target->t == Box::T_STRUCT) {
        std::vector<Box> args{*target, idx, val};
        if (FnPtr f = select_dunder(ctx, g_dunders, target->tname, "__set_index__", args)) {
            Box out = f(ctx, args);
            Box wb = args[0];
            if (wb.t == Box::T_REF || wb.t == Box::T_REFI) wb = derefval(wb);
            *target = std::move(wb); // write-back: __set_index__ может мутировать self
            return out;
        }
    }
    long long i;
    if (is_sequence(*target)) {
        if (!to_index(idx, i) || i < 0 || (size_t)i >= target->items.size())
            rt_fatal("Invalid array index for assignment");
        {
            if (target->items.packed) {
                if (target->element) val = checked(std::move(val), target->element->type);
                if (val.t == target->items.packed->tag) {
                    target->items.write().store((size_t)i, std::move(val));
                    return *target;
                }
            }
            Box& cell = array_cells(*target)[(size_t)i];
            // элемент присваивается «по текущему значению»: если текущий элемент — struct
            // с __assign__ (как и для поля/переменной), диспатчим его, иначе — замена.
            if (cell.t == Box::T_STRUCT) {
                Box out;
                if (dunder_try(ctx, cell.tname, "__assign__", {cell, val}, out)) return *target;
                if (g_assign_guard > 0 && val.t == Box::T_STRUCT) {
                    struct_import(cell, val);   // внутри __assign__: почленное вливание
                    return *target;
                }
            }
            // элемент — живой алиас (ref-массив: `{a_ref, b_ref}`): запись идёт
            // сквозь ссылку в общую ячейку, алиас в массиве сохраняется.
            if (Box* c = ref_target_cell(cell)) return assign_dispatch(ctx, *c, std::move(val));
            if (cell.contract) return assign_dispatch(ctx, cell, std::move(val));
            cell = std::move(val);
        }
    }
    return *target;
}
// rvalue-base (a[i] = v, where base is a temporary): updates temp only, not observable.
static inline Box setindex_dispatch(Ctx& ctx, Box&& v, Box idx, Box val) {
    return setindex_dispatch(ctx, v, idx, std::move(val));
}

// Index chain write-back: a[i][j]... = v. Resolves each intermediate index as lvalue.
static inline Box setindex_chain(Ctx& ctx, Box& base, const std::vector<Box>& idxs, Box val) {
    Box* cur = lvalue_cell(base);
    for (size_t k = 0; k + 1 < idxs.size(); ++k) {
        long long i;
        if (!to_index(idxs[k], i)) rt_fatal("Expected an integer index");
        if (!is_sequence(*cur)) return *cur;
        if (i < 0 || i >= (long long)cur->items.size())
            rt_fatal("array index " + std::to_string(i) + " is out of range (size " + std::to_string(cur->items.size()) + ")");
        Box& cell = array_cells(*cur)[(size_t)i];
        if (cell.t == Box::T_REF || cell.t == Box::T_REFI) {
            Box* c = derefcell(cell);
            if (!c) return *cur;
            cur = c;
        } else {
            cur = &cell;
        }
        if (cur->t == Box::T_PTR) { if (Box* c = ptr_cell(*cur)) cur = c; }
    }
    if (idxs.empty()) return *cur;
    return setindex_dispatch(ctx, *cur, idxs.back(), std::move(val));
}
static inline Box setindex_chain(Ctx& ctx, Box&& base, const std::vector<Box>& idxs, Box val) {
    return setindex_chain(ctx, base, idxs, std::move(val));
}

// Запись `x = v` c диспетчеризацией __assign__. Если текущее значение ячейки —
// struct с методом __assign__, вызываем его (self = текущее значение, val — новый);
// мутации полей self идут в общую sm-карту и видны в ячейке. Иначе — обычная замена.
// ВАЖНО: НЕ разворачиваем T_PTR — переменная-указатель при `p = v` должна
// ПЕРЕПРИВЯЗЫВАТЬСЯ, а не писать сквозь себя (разворачивание выполняют
// setptr_dispatch / setref_dispatch ДО вызова assign_dispatch).
static inline Box assign_dispatch(Ctx& ctx, Box& v, Box val) {
    // Значение на границе: верхняя ссылка разворачивается, структуры/массивы
    // копируются, вложенные ref-поля остаются алиасами.
    val = value_of(std::move(val));
    if (v.contract) {
        if (v.contract->immutable) rt_fatal("Cannot reassign const binding");
        val = checked(std::move(val), v.contract->type);
        val.contract = v.contract;
    }
    Box* target = &v;
    bool guarded = false;
    if (target->t == Box::T_STRUCT) {
        Box out;
        if (dunder_try(ctx, target->tname, "__assign__", {*target, val}, out)) return val;
        guarded = (g_assign_guard > 0);
    }
    if (guarded && target->t == Box::T_STRUCT && val.t == Box::T_STRUCT)
        struct_import(*target, val);
    else
        *target = std::move(val);
    return *target;
}
// `a += b` / `a = a + b` in-place (эмитится CodeGenerator для канонической формы
// составного присваивания на обычной переменной). Два массива — доклеиваем элементы
// RHS в живую ячейку без копирования всей конкатенации (value-семантика Box:
// другие копии переменных не разделяют items). RHS передаётся значением — `a += a`
// безопасен. Не-массивы (числа/строки/кортежи) — прежняя семантика a = a + rhs.
static inline Box arr_plus_assign(Ctx& ctx, Box& cell, Box rhs) {
    if (cell.t == Box::T_TUP) rt_fatal("Cannot resize a tuple");
    if (cell.t == Box::T_ARR && is_sequence(rhs)) {
        if (rhs.t == Box::T_TUP) rhs = array_literal(std::move(rhs.items.boxed));
        require_resizable(cell);
        if (!cell.element) cell.element = rhs.element;
        if (cell.items.packed && rhs.items.packed && cell.items.packed->tag == rhs.items.packed->tag) {
            cell.items.write().extend(*rhs.items.packed);
            return cell;
        }
        cell.items.reserve(cell.items.size() + rhs.items.size());
        for (size_t i = 0; i < rhs.items.size(); ++i) append_dispatch(ctx, cell, rhs.items[i]);
        return cell;
    }
    return assign_dispatch(ctx, cell, op_dispatch('+', ctx, cell, std::move(rhs)));
}
// *p = v / ref-алиас = v: диспетчеризуем __assign__ на цели, а не на самой ссылке.
// ptr принимается по значению: цель — это ячейка heap (общий shared_ptr), а выражения
// вида `*field(...) = v` дают временный Box-указатель, который нельзя связать с Box&.
static inline Box setptr_dispatch(Ctx& ctx, Box ptr, Box val) {
    if (ptr.t == Box::T_PTR || ptr.t == Box::T_NULL) {
        // P1-15: запись через null/неживой указатель — runtime error, как в -r.
        Box* c = (ptr.t == Box::T_PTR) ? ptr_cell(ptr) : nullptr;
        if (!c) rt_fatal("null pointer dereference");
        return assign_dispatch(ctx, *c, std::move(val));
    }
    return assign_dispatch(ctx, ptr, std::move(val));
}
static inline Box setref_dispatch(Ctx& ctx, Box& slot, Box val) {
    if (auto* a = packed_owner(slot)) {
        const auto i = slot.refi;
        setindex_dispatch(ctx, *a, Box::i64(i), std::move(val));
        return a->items[(size_t)i];
    }
    if (Box* c = ref_target_cell(slot)) {
        // Элемент контейнера сам может быть ссылкой (`ref let p` по кортежу/
        // массиву из ссылок: `!{r1, r2}`). Для T_REFI пишем СКВОЗЬ неё,
        // используя derefcell с уже встроенным ограничением глубины.
        if (slot.t == Box::T_REFI) {
            if (Box* t = derefcell(*c)) return assign_dispatch(ctx, *t, std::move(val));
        }
        // размотать не удалось (или обычный T_REF) — пишем в цель как есть
        return assign_dispatch(ctx, *c, std::move(val));
    }
    return assign_dispatch(ctx, slot, std::move(val));
}
// obj.field = v: диспетчеризуем __assign__ на текущем значении поля (shared_map).
static inline void putf_dispatch(Ctx& ctx, const Box& v, const std::string& name, Box val) {
    std::map<std::string, Box>* m = smap(v);
    if (!m) return;
    auto it = m->find(name);
    if (it == m->end()) { (*m)[name] = value_of(std::move(val)); return; }
    if (it->second.t == Box::T_REF || it->second.t == Box::T_REFI) { setref(it->second, std::move(val)); return; }
    assign_dispatch(ctx, it->second, std::move(val));
}

// `owner::name = val` для namespace-ЗНАЧЕНИЯ (namespace-литерала, в т.ч.
// возвращённого из функции): пишем в собственное поле значения, иначе — в
// захваченную область (ref-алиас пишется сквозь). Если owner не namespace-значение
// (тип/структура/именованный namespace-var), откатываемся на плоский env-ключ
// `key` — прежнее поведение static/ns членов.
static inline void scope_put_or_set(Ctx& ctx, const Box& owner, const std::string& name,
                                    const std::string& key, Box val) {
    std::map<std::string, Box>* m = smap(owner);
    if (m) {
        auto it = m->find(name);
        if (it != m->end()) {
            if (it->second.t == Box::T_REF || it->second.t == Box::T_REFI)
                setref(it->second, std::move(val));
            else
                assign_dispatch(ctx, it->second, std::move(val));
            return;
        }
        if (const Box* ov = deref_view(owner)) {
            if (ov->scope) {
                if (Box* b = ov->scope->find_mut(name)) {
                    if (b->t == Box::T_REF || b->t == Box::T_REFI)
                        setref(*b, std::move(val));
                    else
                        assign_dispatch(ctx, *b, std::move(val));
                    return;
                }
            }
        }
    }
    ctx.set(key, value_of(std::move(val)));
}


// host_cell — ячейка-носитель контейнера (refcell_ptr(env.get(a)) / C++-локаль / sp ref).
// Элемент резолвится на каждый доступ через текущий контейнер: алиасы безопасны при
// переназначении/пересоздании контейнера (решает проблему повисающих shared_ptr-ов).
static inline Box refindex_cell(const std::shared_ptr<Box>& host_cell, Box idx) {
    long long i;
    auto* h = host_cell ? derefcell(*host_cell) : nullptr;
    if (!h || !is_sequence(*h) || !to_index(idx, i) || i < 0 || (size_t)i >= h->items.size())
        rt_fatal("Invalid element reference");
    Box v; v.t = Box::T_REFI; v.host = host_cell; v.refi = i;
    return v;
}
// Keep the owner and the index path, never a pointer into vector storage.
static inline Box index_pointer(Box alias) {
    auto* item = refi_cell(alias);
    if (!item) rt_fatal("Invalid element address");
    Box ptr = refptr(*item);
    ptr.heap = std::make_shared<Box>(std::move(alias));
    return ptr;
}
// ref на элемент поля-контейнера: obj.a[i] -> T_REFI(host, путь поля в s, индекс в refi).
// Путь и индекс резолвятся заново при каждом доступе (fieldpath + items), поэтому
// алиас живёт, пока жив хозяин, и переживает переприсваивание контейнера.
static inline Box refindex_path(Box& root, const std::vector<std::string>& path, Box idx) {
    long long i;
    if (path.empty() || !to_index(idx, i)) return Box::null();
    return make_path_ref(root, path, i);
}

// Источник итерирования для for-each: если контейнер — структура с дюндером
// __of__, вызываем его (self = контейнер) и берём ячейку-носитель результата —
// так `for (ref let x; of wrapped;)` меняет сами элементы обёртки. Для массивов/
// кортежей/строк — просто ячейка исходного контейнера (no-op). `stored` — ячейка
// значения-источника; для owned-результата __of__ она переиспользуется как носитель.
static inline std::shared_ptr<Box> foreach_host(Ctx& ctx, Box& stored) {
    if (stored.t == Box::T_STRUCT && !stored.tname.empty()) {
        Box out;
        // self передаём ЖИВОЙ ССЫЛКОЙ на ячейку-источник, чтобы `__of__(ref self)`
        // вернул алиас на настоящее поле, а не на копию аргумента.
        std::shared_ptr<Box> selfc = refcell_ptr(stored);
        if (dunder_try(ctx, stored.tname, "__of__", {Box::rref(selfc)}, out)) {
            if (out.t == Box::T_REF && out.sp) return out.sp;         // живой ref на поле
            if (out.t == Box::T_REFI) {
                Box* c = refi_cell(out);
                if (c) return std::shared_ptr<Box>(c, [](Box*) {});
            }
            // __of__ вернул контейнер ПО ЗНАЧЕНИЮ: материализуем в НОВУЮ ячейку-
            // носитель, не трогая исходную структуру (`stored` — это сам объект-
            // источник; запись в него превратила бы struct в массив). Носитель жив,
            // пока жив возвращённый shared_ptr.
            auto hold = std::make_shared<Box>(deref(out));
            return hold;
        }
    }
    return refcell_ptr(stored);
}

// Размер для for-each с учётом __of__: len(__of__(container)).
static inline Box foreach_size(Ctx& ctx, Box& stored) {
    std::shared_ptr<Box> h = foreach_host(ctx, stored);
    return szof_dispatch(ctx, *h);
}

} // namespace rt

#endif // LUMEN_NUMERIC_ONLY
