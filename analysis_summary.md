# Lumen Project Analysis

## Project Overview

**Lumen** is a programming language that is both interpreted and transpiled to C++. It comes with **SolarIDE**, a PyQt6-based integrated development environment.

The project structure includes:
- Compiler/interpreter (`lumenc.cpp` and related files)
- LSP server (`lumen-lsp.cpp`) for editor integration
- SolarIDE (`Solar/` directory) - the main IDE application
- Standard library (`std/`)
- Language keyword definitions (`keywords/`)
- Test suites and semantic tests

## Key Files and Their Purposes

### Compiler/Interpreter

| File | Purpose |
|------|---------|
| `lumenc.cpp` | Main entry point for the Lumen compiler. Implements the full pipeline: Lexer → Preprocessor → AST Generator → Semantic Analysis → Type Analysis → Deep Analysis → Code Generation. Can compile to C++ (`-c`/`-build`) or run in interpreter mode (`-r`). |
| `lumen-lsp.cpp` | LSP (Language Server Protocol) implementation. Provides diagnostics, completion, hover, inlay hints, and semantic token support for editors. |
| `compiler/` | Contains the pipeline components: `Lexer.cpp`, `Preprocessor.cpp`, `ASTGenerator.cpp`, `SemanticAnalizer.cpp`, `TypeAnalyzer.cpp`, `DeepAnalizer.cpp`, `CodeGenerator.cpp` |
| `runtime/` | Runtime support code for the interpreter and compiled programs |

### IDE (SolarIDE)

| File | Purpose |
|------|---------|
| `Solar/main.py` | Main entry point - creates the MainWindow with all UI components |
| `Solar/lexer_manager.py` | Manages language lexers and LSP configuration based on file extensions |
| `Solar/lexers/registry.py` | Aggregator that collects language definitions and provides LSP configs |
| `Solar/theme_manager.py` | Theme management system with customizable color schemes |
| `Solar/settings_store.py` | Persists application settings (geometry, themes, recent folders) |

### Language Definition

| File | Purpose |
|------|---------|
| `keywords/*.md` | Documentation for each language keyword with syntax and examples |
| `Solar/lexers/lumen/lumen_lang.py` | Custom QsciLexer for .lm file syntax highlighting and folding |
| `Solar/lexers/lumen/lumen_def.py` | Language registration for the IDE (extensions `.lm`, LSP config) |
| `main.lm` | Test/example file demonstrating the `Number` struct and basic operations |

### Build System

| File | Purpose |
|------|---------|
| `build.py` | Nuitka-based build script that compiles SolarIDE into a standalone Windows exe (`Solar.exe`) |
| `_build.log` | Build log output |

## Language Features

### Type System

- **Primitive types**: `i8`, `i16`, `i32`, `i64` (integers), `f16`, `f32`, `f64` (floats), `bool`, `char`, `str`
- **Special types**: `auto` (type inference), `any` (accepts everything), `Type` (type-as-value), `Null`/`null`
- **Composite types**: `Array:[T, N]` (fixed-size arrays), `Tuple:[...]` (heterogeneous tuples), `Struct` (user-defined), `Enum` (tagged unions)
- **Union types**: `A | B` syntax, `Numeric = Integer | Float`
- **Nullable**: `?T` prefix for optional types

### Syntax Highlights

- **Function declarations**: `fn name(params) -> return_type : { body }`
- **Generics**: `fn f[T: Type](x: T) -> T`, `struct[FirstT, SecondT] Duo`
- **Statements**: `let`, `if`, `while`, `for`, `break`, `continue`, `ret`, `assert`
- **Preprocessor**: `#define`, `#macro`, `#include`, `#ifdef`, `#if`, `#else`, `#elif`, `#endif`, `#while`, `#counter`, `#inc`, `#get_counter`
- **Memory**: `new`, `del`, pointers `*T`, references `ref let`, writeback
- **IO**: `echo` (interpreted + compiled), `out`/`outln` (compiled only), `input`, `exit`

### Structs and Enums

```lumen
struct Point {
    strict let x: f64;
    strict let y: f64;
    fn origin() -> Point : { ret Point { x: 0.0, y: 0.0 } };
    fn translate(self, dx: f64, dy: f64) : { ... };
}

enum Color { Red, Green, Blue };
```

### Generic Functions and Types

```lumen
fn add[T: Type](a: T, b: T) -> T : { ret a + b; }
let result = add:[i64](10, 20);  // Explicit generic instantiation

struct Duo[T, U] {
    first: T;
    second: U;
};
```

### Preprocessor Directives

| Directive | Syntax |
|-----------|--------|
| `#define` | `#define NAME = value;` |
| `#macro` | `#macro name(params) { body }` |
| `#include` | `#include "path.lm";` |
| `#cppinclude` | `#cppinclude "std/_Math.cpp";` |
| `#ifdef` | `#ifdef NAME { ... } #else { ... }` |
| `#if` | `#if (cond) { ... } [#else { ... }]` |
| `#while` | `#while (cond) { ... }` |
| `#counter` | `#counter NAME = <expr>;` |
| `#inc` | `#inc NAME;` |
| `#get_counter` | `#get_counter(NAME)` |

## IDE Features

- **Syntax highlighting** with custom lexer for `.lm` files
- **LSP integration** with `lumen-lsp.exe` providing:
  - Diagnostics (compile-time errors)
  - Completion with parameter hints
  - Hover tooltips with type information
  - Inlay hints for types
  - Semantic tokens
- **File tree sidebar** for navigation
- **Tabbed editor interface**
- **Themes** (customizable color schemes)
- **Bookmark system**
- **Task management**
- **Integrated terminal**
- **Code folding** by brace matching
- **Status bar** with line/col position, LSP status, error/warning counters
- **Auto-save** functionality
- **Recent folders** tracking

## Build System

The `build.py` script uses **Nuitka** to compile the SolarIDE Python application into a standalone Windows executable:

```
py -3.13 build.py
```

Output: `build/SolarIDE.exe` (one file with all DLLs and resources)

Key build parameters:
- `--onefile`: single executable
- `--enable-plugin=pyqt6`: PyQt6 support
- `--zig`: uses Zig instead of MinGW (needed for Python 3.13)
- Includes Qt themes, icons, and LSP binaries

## Project Status

- **Active development**: Recent commits show frequent additions (macros, fixes, test cases)
- **20+ recent commits** in the git history
- **Regular test additions** in `semantic_tests/cases/`
- **Preprocessor macro system** actively being expanded
- **LSP features** well-integrated with completion, hints, and diagnostics

## How to Run

### Compiler Mode

```
lumenc.exe -f main.lm    # Compile to C++
lumenc.exe -f main.lm -build  # Build executable
lumenc.exe -f main.lm -r  # Run in interpreter mode
lumenc.exe -f main.lm -bench  # Benchmark interpreter vs native
```

### LSP Server

The `lumen-lsp.exe` server runs via stdio and provides language features to editors integrated with SolarIDE.

### IDE

Run `Solar.exe` (built with build.py) or execute `python -m Solar.main` from the project root.