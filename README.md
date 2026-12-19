# Nordvest

A statically typed, compiled language with clean indentation-based syntax, first-class mathematical notation, and a unified toolchain.

> **Status:** an exploration in progress. The compiler runs the core language, generics, closures, a class-based standard library, threads and channels, a garbage collector, and the low-level features (`@asm`, SIMD, raw pointers, inline C): all 105 feature programs in [`tests/conformance/`](tests/conformance/) pass on macOS arm64 and on Linux arm64 and x86_64. On [19 benchmarks](performance-tests/) it runs at about the speed of C. Nothing has been linked or run on Windows.
> [`IMPL.txt`](IMPL.txt) lists what runs, feature by feature. [`PLAN.txt`](PLAN.txt) has the goals and roadmap.

---

## Highlights

- **Mathematical notation as syntax** — `∀ ∃ ∑ ∏ ∈ ∧ ∨ ¬ π e ∞ →` are part of the grammar, not library symbols
- **Null safety** — nullable types `T?`, safe navigation `?.`, null-coalescing `??`, `if let` / `guard let`
- **Result propagation** — `Result<T>` with `?` operator for recoverable errors; `throws` sugar for I/O
- **Exhaustive pattern matching** — `match` with sealed classes, ranges, guards, nested patterns
- **Value / reference / immutable types** — `struct` (stack), `class` (RC heap), `record` (immutable ref)
- **Pipeline operator** — `|>` with `_` as positional hole for left-to-right function composition
- **Indentation-sensitive** — no braces; block structure is significant whitespace
- **Unified toolchain** — one `nv` binary for compile, run, test, fmt, doc, and package management

---

## Quick look

```
// Hello World
fn main()
    print("Hello, world!")
```

```
// Null safety
fn greet(user: User?) → str
    let name = user?.name ?? "Guest"
    → "Hello, {name}!"
```

```
// Pattern matching on a sealed class
sealed class Shape
    Circle(radius: float)
    Rect(w: float, h: float)

fn area(s: Shape) → float
    match s
        Circle(r):    → π * r^2
        Rect(w, h):   → w * h
```

```
// Mathematical quantifiers
fn allPositive(values: [float]) → bool
    → ∀ x ∈ values: x > 0.0

fn sumOfSquares(values: [float]) → float
    → ∑ x ∈ values: x^2
```

```
// Result propagation — ? short-circuits on Err
fn parseAndDouble(s: str) → Result<int>
    let n = parseInt(s)?
    → Ok(n * 2)
```

```
// Pipeline operator
fn process(raw: [float]) → [float]
    → raw
        |> filter(_, x → x > 0.0)
        |> map(_, x → x.round(4))
```

```
// Mathematical interval notation in match
fn grade(score: int) → str
    match score
        [90, 100]: → "A"
        [80, 90[:  → "B"
        [70, 80[:  → "C"
        _:         → "F"
```

```
// Value types with derive and copy-with-override
@derive(All)
struct Point(x: float, y: float)

let origin = Point(0.0, 0.0)
let moved  = origin.copy(x: 3.0)          // Point(3.0, 0.0)
let dist   = (moved.x^2 + moved.y^2)^0.5  // uses ^ for exponentiation
```

```
// guard let — early exit on nil, no nesting
fn display(user: User?) → str
    guard let u = user else → "No user"
    → "{u.name} <{u.email}>"
```

```
// Lazy infinite sequence — yield produces a generator
fn fibonacci() → Sequence<int>
    var a = 0
    var b = 1
    while true
        yield a
        a, b = b, a + b

let first10 = fibonacci().take(10).toList()
```

These snippets show the language as designed, and several do not run yet; [`EXAMPLE.txt`](EXAMPLE.txt) has the full tour. The programs in [`examples/`](examples/) compile and run with the current compiler by staying inside what works.

---

## What works today

The compiler turns a program and the files it imports into one native binary, linked with a small C runtime.

**Runs correctly** (each with a program in [`tests/conformance/`](tests/conformance/)): arithmetic, strings with interpolation and format specifiers, control flow with labels and `defer`, functions with named and default arguments, tuples, lambdas and closures, classes with inheritance, `static fn`, delegation, structs with copy semantics, records, interfaces, enums, extension methods, exhaustive `match`, null safety (`??`, `?.`, `if let`, `guard let`), `Result` with `?`, `match` and `throws` (there is no `try`/`catch`), arrays, slices, comprehensions, maps, quantifiers, contracts (`requires`, `ensures`), claims and property tests (`∀ xs ∈ arbitrary<[int]>(): …`), generic functions and classes, `@derive`, `@newtype`, `yield`, imports across files.

**Concurrency:** `spawn` and `Task<T>`, `parallel` scopes, `par` on loops, comprehensions and quantifiers, channels, `select`, `Mutex` and `WaitGroup`.

**Below the language:** `@extern` into C, `@c` and `@cpp` blocks of inline C, `@include` of a C header, `@asm` with named operands and results, `unsafe` with `ptr<T>`, SIMD vector types, and debug information for lines, variables and types with `nv build -g`; `nv debug` opens the program in lldb.

**Library:** `File`, `Path`, `Duration`, `Instant`, `Regex`, `Match`, `Json`, `Logger`, `Env`, `Stack`, `Queue`, `Set`, and the modules string, math, collections, iter, fmt, io, fs, process, time, rand, hash, json, regex, log, test and concurrent. The other files in [`stdlib/std/`](stdlib/std/) are declarations without an implementation, and importing one is a compile error.

**Tools:** `nv fmt` keeps comments; `nv lsp` gives diagnostics, hover, go-to-definition, references and completion from the same front end the compiler uses.

**Not there yet:** bindings generated from C headers, GPU kernels, linking and running on Windows.

---

## `nv` toolchain

```
nv run   <file.nv>                              compile and run
nv build <file.nv> [-o <output>] [--release]    compile to native binary
         [-g]                                   include debug information
         [--emit-llvm]                          emit .ll file instead of binary
         [--contracts own|all|none]             which requires/ensures/invariant clauses run
         [--checked]                            int overflow panics instead of wrapping
nv debug <file.nv> [args]                       build with -g and open in lldb, showing
                                                values as the language writes them
nv debug --script                               print the path of the lldb script
nv check <path>… [--json]                       report errors without building
nv prove <file.nv> [--emit] [--assumptions]     prove the contracts of the pure functions with
                                                Lean 4 (needs elan); --emit prints the Lean
nv explain [code]                               describe an error code, or list them
nv guide                                        a short reference to the language as it runs
nv outline <path>… [--pub] [--json]             declarations without bodies: signatures, contracts,
                                                the first sentence of each doc comment
nv api [module | symbol] [--search word]        the library: a module's declarations, or one in full
nv example [program | words]                    a small program that is known to run, for a feature
nv fmt   <file.nv> [--check] [--stdout]         format source (canonical style)
         [--ascii]                              use ASCII-only output
nv test  [path]                                 run @test functions and compile-check
                                                other .nv files; TAP output
nv doc   [path] [--html]                        generate documentation
nv doc --check <path>… | --std [module…]        what the doc comments of public declarations lack
nv pkg   init | new <name> | add <pkg[@ver]>    package management
         install | list
nv lsp                                          start LSP server (stdio)
nv clean                                        remove .nv-cache/
nv version | help
```

---

## Repository layout

```
compiler/       The compiler, in Kotlin, and the C runtime it ships (Gradle subproject)
tools/          nv CLI entry point        (Gradle subproject)
tests/          JUnit tests, conformance programs, golden-output and parse golden files
stdlib/         Standard library in Nordvest (.nv), over the C runtime
spec/           PEG grammar (nv.peg), language spec, decision records
docs/           Reference documentation (empty for now)
examples/       Example programs, from hello.nv to small applications
performance-tests/  Nineteen problems in Nordvest, C and Java, timed by run.py
ide/nv-intellij IntelliJ IDEA plugin (separate Gradle build)
```

---

## How the compiler works

The compiler is written in **Kotlin** and built into a fat JAR by Gradle. The `nv` shell script runs that JAR. It needs no LLVM bindings: the compiler emits LLVM IR as text and hands it to **Clang**, which must be on `PATH`.

### Compilation pipeline

```
Source (.nv)
    │
    ▼
┌─────────┐   Unicode-aware. Synthesises INDENT/DEDENT, tells the
│  Lexer  │   closing `[` of an interval `[a, b[` from an index.
└────┬────┘
     ▼
┌────────┐    Hand-written recursive descent, producing the syntax
│ Parser │    tree in Ast.kt.
└────┬───┘
     ▼
┌────────────┐  Resolves names, infers and checks types, checks match
│ Elaborator │  exhaustiveness and null safety, and desugars. Loads
└─────┬──────┘  imported files and library modules as they are needed.
      │         Output: NIR, a small typed tree.
      ▼
┌─────────────┐  A mechanical translation of NIR to textual LLVM IR
│ LlvmEmitter │  (opaque pointers; LLVM 15 or newer).
└──────┬──────┘
       ▼
  LLVM IR (.ll) ──┐
                  ├──▶ clang ──▶ native binary
  C runtime ──────┘
```

### Runtime

The runtime is C11, in `compiler/src/main/resources/nv/runtime/`, and travels inside the JAR. The first build with a given compiler compiles it into a per-user cache directory; after that each program is linked against the cached objects. Everything specific to an operating system is behind one header, `nv_platform.h`, with a POSIX and a Win32 implementation.

The standard library is Nordvest source in `stdlib/std/`, also inside the JAR. A module is loaded on `import std.x`, or when a program first uses one of its names.

### Caching

`nv run` and `nv build` cache the generated IR in `.nv-cache/` in the current directory. The key covers the source text and the compiler build, so a rebuilt compiler does not reuse old IR. Programs that import other files are not cached.

### Key source files

| File | Role |
|---|---|
| `compiler/…/lexer/Lexer.kt` | Tokenises source; synthesises INDENT/DEDENT |
| `compiler/…/parser/Parser.kt` | Builds the syntax tree |
| `compiler/…/nir/Elaborator.kt`, `Elab*.kt` | Names, types, desugaring; produces NIR |
| `compiler/…/nir/Tree.kt`, `Types.kt` | NIR and its types |
| `compiler/…/backend/LlvmEmitter.kt` | NIR → LLVM IR text |
| `compiler/…/backend/Toolchain.kt` | Builds the runtime once, runs Clang |
| `compiler/src/main/resources/nv/runtime/` | The C runtime |
| `compiler/…/format/Formatter.kt` | Canonical formatter |
| `compiler/…/Compiler.kt` | Pipeline entry point: source text in, LLVM IR or errors out |
| `tools/…/Main.kt` | `nv` CLI — run, build, fmt, test, doc, pkg, clean |
| `tools/…/LspServer.kt` | Language server, on `Compiler.analyze` |

---

## Building from source

**Prerequisites:** JDK 21, Clang, Git. The Gradle wrapper fetches everything else.

```bash
git clone https://github.com/peder280370/nordvest-lang.git
cd nordvest-lang

# Build all subprojects and run the tests
./gradlew build

# Build the nv fat JAR (tools/build/libs/nv.jar)
./gradlew :tools:fatJar

# Try it
./nv run examples/hello.nv
```

> The build uses Gradle 8.12 and a Java 21 toolchain. Gradle 8.12 does not start on JDK 24 or newer, so if your default `java` is newer, point `JAVA_HOME` at a JDK 21 when running `./gradlew`. The `nv` script works with any Java 21+.
>
> Tests that link and run binaries are skipped when Clang is missing. The golden-output tests in `tests/golden/` are skipped until `nv.jar` exists, so run `./gradlew build` once more after building the JAR to include them.
>
> CI runs the build on Ubuntu and macOS (arm64).

---

## Language reference

| Document | Contents |
|---|---|
| [`EXAMPLE.txt`](EXAMPLE.txt) | Annotated examples covering all language features |
| [`PLAN.txt`](PLAN.txt) | Goals, architecture, portability rules, roadmap, open design decisions |
| [`spec/language.md`](spec/language.md) | Prose language specification |
| [`spec/nv.peg`](spec/nv.peg) | PEG grammar |
| [`spec/decisions/`](spec/decisions/) | Decision records: memory management, Unicode policy, backend |
| [`IMPL.txt`](IMPL.txt) | What runs today, feature by feature, measured by `tests/conformance/` |

---

## IDE support

### IntelliJ IDEA

The IntelliJ plugin lives in [`ide/nv-intellij/`](ide/nv-intellij/) and covers:

- **Syntax highlighting** — keywords, annotations, built-in types, Unicode math operators, strings, numbers, comments
- **Mathematical symbol input** — type `\forall`+Space → `∀` in-place; **Ctrl+Space** for a completion popup; **Alt+\** for a searchable symbol picker with 60+ glyphs
- **LSP integration** via `nv lsp` — diagnostics, completion, hover, go-to-definition, find usages, formatting
- **Run/test configurations** — `nv run` and `nv test` with ▶ gutter icons
- **Structure View**, **Go to Symbol** and **Go to Class** for top-level functions and types
- **Inspection** with quick-fix: ASCII operator → Unicode (`>=` → `≥`, `->` → `→`, …)
- **Bracket matching**, `//` commenter, indentation-aware Enter

```bash
# Launch a sandboxed IntelliJ with the plugin loaded:
cd ide/nv-intellij && ./gradlew runIde
```

See [`ide/nv-intellij/README.md`](ide/nv-intellij/README.md) for full setup and usage instructions.

> A VS Code extension is planned for later (milestone M9).

---

## Roadmap

From [`PLAN.txt`](PLAN.txt). M1 to M7 are implemented; the right-hand column is what each left open.

| Milestone | Goal | Still open |
|---|---|---|
| **M1 — Honest baseline** | Conformance suite in CI; the compiler rejects what it cannot compile | Expected output for the examples |
| **M2 — Core correctness** | A typed intermediate representation; the core language runs correctly | |
| **M3 — Runtime in C** | Portable C runtime behind one platform header; a garbage collector | A Windows build |
| **M4 — Functions and generics** | Lambdas, closures, generics, iterators, collections | Monomorphisation |
| **M5 — Modules and library** | Imports across files; the library as Nordvest classes | Separate compilation; the parked modules |
| **M6 — Below the language** | `@asm` with operands, SIMD types, `unsafe`, inline C, debug info | Bindings generated from C headers |
| **M7 — Concurrency** | `par`, `spawn`, `parallel` scopes and channels, on platform threads | A thread pool |
| **M8 — GPU** | Array kernels compiled to SPIR-V | Not started |
| **M9 — Tooling** | Language server on the new front end, LSP rename and hints, fuller IntelliJ plugin, VS Code | Not started |
| **M10 — Proofs** | `nv prove`: contracts of pure functions proved by Lean 4; library classes through their models, and a class body against its model | Models on interfaces; aliasing; "never panics" |

The compiler is written in **Kotlin** and targets **LLVM IR**. It is the permanent implementation; self-hosting is not a goal. The design aims to stay portable across macOS, Linux and Windows on x86_64 and arm64.

---

## Language design influences

Nordvest draws from several languages:

- **Python** — indentation, readability, expressiveness
- **Kotlin** — null safety, conciseness, primary constructors
- **Go** — simplicity, tuples, unified tooling
- **Swift** — value types (`struct`/`record`), `guard let`, `is` smart casts
- **Haskell / ML** — exhaustive pattern matching, `Result<T>`, type inference
- **Mathematics** — first-class `∀ ∃ ∑ ∏` quantifier syntax, interval notation, `^` for exponentiation
