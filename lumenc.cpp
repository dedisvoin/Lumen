#ifdef _WIN32
#define NOMINMAX
#include <windows.h>
#else
#include <sys/wait.h>
#include <unistd.h>
#include <cerrno>
#endif
#include <random>
#include <chrono>
#include "compiler/core/ErrorBase.cpp"
#include "compiler/utils/Strings.cpp"
#include "compiler/utils/File.cpp"
#include "compiler/core/Tokens.cpp"
#include "compiler/utils/ArgParser.cpp"
#include "compiler/utils/Debugs.cpp"

#include "compiler/Lexer.cpp"
#include "compiler/Preprocessor.cpp"
#include "compiler/ASTGenerator.cpp"
#include "compiler/SemanticAnalizer.cpp"
#include "compiler/TypeAnalyzer.cpp"
#include "compiler/CodeGenerator.cpp"

#include <filesystem>
#include <limits>
#include <cmath>


namespace fs = std::filesystem;

// No shell expansion of filenames. The program inherits the caller's working
// directory and standard streams. Benchmarks suppress program stdout only.
static int runProcess(const std::vector<std::string>& args, bool quiet = false) {
    std::cout.flush();
    std::cerr.flush();
#ifdef _WIN32
    std::wstring cmd;
    for (const auto& arg : args) {
        auto word = fs::u8path(arg).wstring();
        if (word.find(L'"') != std::wstring::npos) return -1;
        if (!cmd.empty()) cmd += L' ';
        cmd += L'"' + word + L'"';
    }
    STARTUPINFOW si{};
    si.cb = sizeof(si);
    PROCESS_INFORMATION process{};
    HANDLE sink = INVALID_HANDLE_VALUE;
    if (quiet) {
        SECURITY_ATTRIBUTES attr{sizeof(SECURITY_ATTRIBUTES), nullptr, TRUE};
        sink = CreateFileW(L"NUL", GENERIC_WRITE, FILE_SHARE_WRITE | FILE_SHARE_READ,
                           &attr, OPEN_EXISTING, 0, nullptr);
        if (sink == INVALID_HANDLE_VALUE) return -1;
        si.dwFlags = STARTF_USESTDHANDLES;
        si.hStdOutput = sink;
        si.hStdInput = GetStdHandle(STD_INPUT_HANDLE);
        si.hStdError = GetStdHandle(STD_ERROR_HANDLE);
    }
    BOOL ok = CreateProcessW(nullptr, cmd.data(), nullptr, nullptr, TRUE, 0, nullptr,
                             nullptr, &si, &process);
    if (sink != INVALID_HANDLE_VALUE) CloseHandle(sink);
    if (!ok) return -1;
    CloseHandle(process.hThread);
    DWORD code = 1;
    if (WaitForSingleObject(process.hProcess, INFINITE) == WAIT_OBJECT_0)
        GetExitCodeProcess(process.hProcess, &code);
    CloseHandle(process.hProcess);
    return static_cast<int>(code);
#else
    std::vector<char*> argv;
    for (const auto& arg : args) argv.push_back(const_cast<char*>(arg.c_str()));
    argv.push_back(nullptr);
    auto pid = fork();
    if (pid < 0) return -1;
    if (pid == 0) {
        if (quiet && !std::freopen("/dev/null", "w", stdout)) _exit(126);
        execvp(argv.front(), argv.data());
        _exit(127);
    }
    int status;
    while (waitpid(pid, &status, 0) < 0) if (errno != EINTR) return -1;
    return WIFEXITED(status) ? WEXITSTATUS(status) : 128 + WTERMSIG(status);
#endif
}

struct TemporaryRun {
    fs::path directory;
    fs::path create() {
        std::random_device random;
        const auto temp = fs::temp_directory_path();
        for (int attempt = 0; attempt < 16; ++attempt) {
            auto path = temp / ("lumenc-" + std::to_string(random()) + "-" + std::to_string(random()));
            if (fs::create_directory(path)) {
                directory = path;
                return path / "program";
            }
        }
        throw std::runtime_error("Cannot create temporary output directory");
    }
    ~TemporaryRun() {
        if (directory.empty()) return;
        std::error_code ec;
        fs::remove(directory / "program.cpp", ec);
        fs::remove(directory / "program.exe", ec);
        fs::remove(directory, ec);
    }
};

static int runBenchmark(const CompilerArgs& args, const fs::path& exe) {
    double best = (std::numeric_limits<double>::max)();
    for (int i = 0; i < args.BENCH_RUNS; ++i) {
        auto start = std::chrono::steady_clock::now();
        int rc = runProcess({exe.u8string()}, true);
        if (rc != 0) {
            std::cerr << "Benchmark failed on run " << i + 1 << " (exit " << rc << ")\n";
            return rc;
        }
        best = std::min(best, elapsedMs(start));
    }
    std::cout << "Benchmark " << args.FILE_PATH << " (native " << args.OPT_LEVEL
              << ", best of " << args.BENCH_RUNS << "): " << rustTime(best) << std::endl;
    return 0;
}

int main(int argc, char** argv) try {
    auto args = convertArgs(argc, argv);
    auto compiler_args = parseToArgs(args);

    if (compiler_args.SHOW_HELP) { printHelp(); return 0; }
    if (compiler_args.FILE_PATH.empty()) return 0;

    if (compiler_args.RUN_NATIVE || compiler_args.BENCHMARK) compiler_args.BUILD_EXE = true;
    if (compiler_args.CPP_PREVIEW && compiler_args.BUILD_EXE)
        outError("-cpp-preview cannot be combined with a build or run");

    const bool dbg = compiler_args.DEBUG_MODE;
    ErrorContainer error_container;

    auto lexer = Lexer(dbg);
    String file_data = openFile(compiler_args.FILE_PATH);
    if (dbg) DEBUG_PIPELINE_HEADER(compiler_args.FILE_PATH, file_data.size());

    auto t0 = std::chrono::steady_clock::now();
    auto tokens = lexer(file_data, compiler_args.FILE_PATH);
    double t_lex = elapsedMs(t0);
    if (dbg) DEBUG_PIPELINE_STAGE("Lexer", String(std::to_string(tokens.size())) + " tokens", t_lex, true);

    if (compiler_args.SAVE_TOKENS_FROM_FILE) saveTokensVector(tokens, "tokens.txt");

    size_t err_before = error_container.errors.size();
    t0 = std::chrono::steady_clock::now();
    auto preproccesor = Preprocessor(dbg, error_container);
    auto result = preproccesor(tokens);
    double t_pp = elapsedMs(t0);
    size_t pp_errors = error_container.errors.size() - err_before;
    if (dbg) {
        TRACE_DETAIL("Preprocessor",
            Style("pulled ", TerminalStyle::DIM_WHITE)
            + Style(String(std::to_string(preproccesor.includes_pulled)), TerminalStyle::BRIGHT_GREEN)
            + Style(" includes, defined ", TerminalStyle::DIM_WHITE)
            + Style(String(std::to_string(preproccesor.defines_seen)), TerminalStyle::BRIGHT_GREEN)
            + Style(" defines, ", TerminalStyle::DIM_WHITE)
            + Style(String(std::to_string(preproccesor.macros_seen)), TerminalStyle::BRIGHT_GREEN)
            + Style(" macros", TerminalStyle::DIM_WHITE));
    }
    if (dbg) DEBUG_PIPELINE_STAGE("Preprocessor", String(std::to_string(result.size())) + " tokens", t_pp, pp_errors == 0);
    if (compiler_args.SAVE_TOKENS_FROM_FILE) saveTokensVector(result, "tokens_p.txt");
    if (compiler_args.SAVE_PREPROCESSED_FILE) {
        saveFile("pp.lm", stringFromTokens(result));
        // -p: только препроцессинг + читаемый дамп. Дальнейший анализ не нужен.
        if (dbg) {
            int errors = 0, warnings = 0;
            for (auto& e : error_container.errors) e.is_warning ? warnings++ : errors++;
            DEBUG_PIPELINE_SUMMARY(compiler_args.FILE_PATH, t_lex + t_pp, errors, warnings);
            DEBUG_PIPELINE_FLUSH();
        }
        error_container.viewError();
        return 0;
    }


    err_before = error_container.errors.size();
    t0 = std::chrono::steady_clock::now();
    auto ast_generator = ASTGenerator(result, preproccesor.source_tokens, dbg, error_container);
    auto nodes = ast_generator();
    double t_ast = elapsedMs(t0);
    size_t ast_errors = error_container.errors.size() - err_before;
    if (dbg) DEBUG_PIPELINE_STAGE("AST generation", String(std::to_string(nodes.size())) + " nodes", t_ast, ast_errors == 0);


    err_before = error_container.errors.size();
    t0 = std::chrono::steady_clock::now();
    auto semantic_analizer = ASTAnalizer(nodes, error_container);
    semantic_analizer();
    double t_sem = elapsedMs(t0);
    size_t sem_errors = error_container.errors.size() - err_before;
    size_t sem_hard = 0;
    for (size_t i = err_before; i < error_container.errors.size(); i++) if (!error_container.errors[i].is_warning) sem_hard++;
    if (dbg) DEBUG_PIPELINE_STAGE("Semantic analysis", String(std::to_string(sem_errors)) + " diagnostics", t_sem, sem_hard == 0);

    err_before = error_container.errors.size();
    t0 = std::chrono::steady_clock::now();
    TypeAnalyzer type_analyzer(nodes, error_container);
    if (!compiler_args.SKIP_TYPE_CHECK) type_analyzer();
    double t_types = elapsedMs(t0);
    if (dbg) {
        size_t count = error_container.errors.size() - err_before;
        DEBUG_PIPELINE_STAGE("Static type analysis", String(std::to_string(count)) + " diagnostics", t_types, count == 0);
    }

    if (dbg) {
        int errors = 0, warnings = 0;
        for (auto& e : error_container.errors) { e.is_warning ? warnings++ : errors++; }
        DEBUG_PIPELINE_DEFER_FINISHED(compiler_args.BUILD_EXE);
        DEBUG_PIPELINE_SUMMARY(compiler_args.FILE_PATH, t_lex + t_pp + t_ast + t_sem + t_types, errors, warnings);
        DEBUG_PIPELINE_FLUSH();
    }

    // stdout belongs to the native program in run mode.
    auto report = [&](const BaseError& e) {
        if (compiler_args.RUN_NATIVE) std::cerr << e.toString() << std::endl;
        else ::viewError(e);
    };
    for (const auto& e : error_container.errors) report(e);

    if (compiler_args.PRINT_AST_TREE) printNodes(ast_generator.nodes);
    for (const auto& e : error_container.errors) if (!e.is_warning) return 1;
    if (!compiler_args.EMIT_CPP && !compiler_args.BUILD_EXE) return 0;

    TemporaryRun temporary;
    fs::path base = compiler_args.OUT_FILE_NAME.empty()
        ? (compiler_args.RUN_NATIVE ? temporary.create() : fs::path("out"))
        : fs::u8path(compiler_args.OUT_FILE_NAME.to_utf8()).replace_extension();
    const auto cpp = fs::absolute(base.parent_path() / (base.filename().u8string() + ".cpp"));
    const auto exe = fs::absolute(base.parent_path() / (base.filename().u8string() + ".exe"));
    if (dbg) std::cout << "Emitting C++ " << cpp.u8string() << std::endl;
    auto* resolved = compiler_args.SKIP_TYPE_CHECK ? nullptr : &type_analyzer.resolved_calls;
    CodeGenUnit generator(ast_generator.nodes, dbg, preproccesor.cpp_includes, resolved, &error_container);
    if (compiler_args.CPP_PREVIEW) generator.previewSource = compiler_args.FILE_PATH;
    size_t before = error_container.errors.size();
    generator.generate(String(cpp.u8string()));
    bool failed = false;
    for (size_t i = before; i < error_container.errors.size(); ++i) {
        report(error_container.errors[i]);
        failed |= !error_container.errors[i].is_warning;
    }
    if (failed) return 1;
    if (!compiler_args.BUILD_EXE) return 0;

    auto runtime = fs::current_path() / "compiler" / "runtime";
    if (!fs::exists(runtime / "lumen_rt.h"))
        runtime = fs::absolute(fs::u8path(argv[0])).parent_path() / "compiler" / "runtime";
    if (compiler_args.OPT_LEVEL.empty()) compiler_args.OPT_LEVEL = "-O2";
    auto start = std::chrono::steady_clock::now();
#ifdef _WIN32
    const char* clang = "clang";
#else
    const char* clang = "clang++";
#endif
    int rc = runProcess({clang, compiler_args.OPT_LEVEL.to_utf8(), "-std=c++17",
                         "-I", runtime.u8string(), "-I", fs::current_path().u8string(),
                         "-o", exe.u8string(), cpp.u8string()});
    if (rc != 0) {
        std::cerr << "error: " << (rc == -1 ? "could not start Clang" : "native build failed") << '\n';
        return 1;
    }
    if (!compiler_args.RUN_NATIVE || dbg)
        std::cout << "Finished native build in " << rustTime(elapsedMs(start)) << std::endl;
    if (compiler_args.BENCHMARK) return runBenchmark(compiler_args, exe);
    if (!compiler_args.RUN_NATIVE) return 0;
    rc = runProcess({exe.u8string()});
    if (rc == -1) std::cerr << "error: could not start " << exe.u8string() << '\n';
    return rc;
} catch (const std::exception& e) {
    std::cerr << "error: " << e.what() << '\n';
    return 1;
}
