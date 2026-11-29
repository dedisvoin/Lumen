
template <int a, int b>
inline int sum() {
    return a + b;
}

int main() {
    
    double res = sum<10, 20>();
}
