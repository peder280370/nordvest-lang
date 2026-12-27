# Architecture

The Nordvest compiler is a Kotlin program. It reads a program and the files it imports, and writes one LLVM module as text. Clang turns that module into a native binary and links it with a small runtime written in C. The compiler has no native dependencies and does no instruction selection of its own ([ADR-003](decisions/ADR-003-backend.md)).

## The pipeline

```mermaid
flowchart TD
    src["Source (.nv)"] --> lexer
    lexer["<b>Lexer</b><br/>tokens, INDENT and DEDENT"] --> parser
    parser["<b>Parser</b><br/>syntax tree (Ast.kt)"] --> elab
    lib["Library modules<br/>stdlib/std/*.nv"] -.->|"loaded on first use"| elab
    imports["Imported files"] -.-> elab
    elab["<b>Elaborator</b><br/>names, types, exhaustiveness, desugaring"] --> nir
    nir["<b>NIR</b><br/>a small typed tree"] --> purity["Purity check"]
    purity --> emitter
    emitter["<b>LlvmEmitter</b><br/>textual LLVM IR"] --> ll["program.ll"]
    ll --> clang
    rt["C runtime<br/>compiled once per compiler build"] --> clang
    clang["<b>Clang</b><br/>optimise, assemble, link"] --> bin["Native binary"]
```

`Compiler.compile` in [`Compiler.kt`](../compiler/src/main/kotlin/nv/compiler/Compiler.kt) runs these stages and returns either the IR or a list of errors.

| Stage | Package | What it does |
|---|---|---|
| Lexer | `lexer/` | Reads Unicode source. It synthesises `INDENT` and `DEDENT` tokens from indentation, and decides whether a `[` closes an interval such as `[a, b[` or opens an index. Comments are kept beside the token stream, for the formatter and the documentation tools. |
| Parser | `parser/` | Hand-written recursive descent. It keeps the first error on each line and goes on, so one mistake does not hide the next. When the tokens around an error are another language's idiom (`x ? a : b`, `elif`, `try`), the message says what to write instead. |
| Elaborator | `nir/` | Name resolution, type inference and checking, exhaustiveness of `match`, null safety and desugaring, in one pass over the syntax tree. A file with syntax errors is still elaborated: statements on damaged lines are left out, and a name whose declaration failed is poisoned so that using it adds no second error. |
| Emitter | `backend/LlvmEmitter.kt` | A mechanical translation of NIR into one `.ll` module. A construct it cannot compile is a compile error, never a placeholder that runs. |
| Toolchain | `backend/Toolchain.kt` | Compiles the C runtime once per compiler build into a per-user cache, then runs Clang to link each program. |

## NIR

NIR is the tree between the front end and LLVM. Every value in it has an explicit type, and the conveniences of the language are gone:

- a lambda is a lifted function and a closure object,
- a `match` is a sequence of tests and jumps,
- `defer` is explicit at each exit,
- a contract is a list of checks at the top of the function and at each `return`,
- a quantifier is a loop.

Because NIR is this plain, the emitter is short, and checks that need to know what each call resolved to, such as the purity of a `pure fn`, run over NIR after elaboration.

## One front end, many tools

There is no second parser or type checker anywhere in the project. The compiler, the language server, the prover and the documentation tools all ask the same elaborator.

```mermaid
flowchart LR
    front["Lexer → Parser → Elaborator"]
    front -->|"Compiler.compile"| build["nv run · build · test"]
    front -->|"Compiler.analyze"| lsp["nv lsp · IntelliJ plugin · nv check<br/>errors, types, definitions, members"]
    front -->|"Compiler.lean"| prove["nv prove<br/>Lean 4 from the typed syntax tree"]
    front -->|"Outline"| docs["nv outline · api · doc<br/>declarations and doc comments"]
    front -->|"Formatter"| fmt["nv fmt"]
```

`Compiler.analyze` returns the errors of a file, the type of each expression, where each name is declared and the members of each type. `LanguageService` (`compiler/…/editor/`) turns that into what an editor asks for: hover, definition, references, completion, formatting, the outline, and the names to colour by meaning. The language server is that service behind a protocol (the Visual Studio Code extension is a client of it), and the IntelliJ plugin links the compiler and calls it directly, so what an editor shows is what the compiler would say. The plugin's syntax colouring is the compiler's lexer too, in a tolerant mode that never fails on half-typed text.

## How values are represented

Each type has one representation, whatever context it appears in, except a `struct`, which has two.

| Type | Representation |
|---|---|
| `int`, `char`, an enum, a type parameter | A 64-bit word (`i64`) |
| `float` | `double` |
| `bool` | `i1` |
| A `struct` in a variable, a parameter or a result | Its fields, which the optimiser keeps in registers |
| A `struct` in an array, a field, a map, a captured variable, or as a generic value | A pointer to a heap object: a box that is never changed once made |
| Everything else: `str`, arrays, maps, classes, records, closures | A pointer to a heap object whose header names its type |
| `T?` where `T` is a reference | That reference, or null |
| `T?` of anything else (a number, a bool, an enum, another nullable) | Null, or a pointer to a box |

Strings are UTF-8 with a length. Arrays are a pointer, a length and a capacity. Maps are hash tables that keep each key's hash. An array of numbers is memory the collector does not scan.

**A struct is a value** ([ADR-008](decisions/ADR-008-structs-as-values.md)). `Vec2(a.x + b.x, a.y + b.y)` allocates nothing, and a function that takes and returns structs costs what one that takes and returns their fields would. Where a struct must be one word it is put in a box, and taking it out copies the fields; `xs[0].x = 1.0` takes the struct out, changes it and puts a new box back. A method of a struct is given the address of the struct it is called on.

**Generics are erased.** There is one compiled copy of each generic function, and it receives a type descriptor for each type parameter as a hidden argument. The descriptor decides at run time what a `T?` looks like. Monomorphisation was the original plan and remains the way to make generic code faster.

**Nullable numbers without a box.** When a `T?` of a number comes straight from a runtime call and is taken apart at once (`??`, `if let`, `guard let`, `for`), the compiler calls a twin of the function that writes the value to a local and returns whether there was one. A map lookup in a loop allocates nothing.

**Dynamic calls** go through per-type method tables. Where the program has four types or fewer that the receiver can be, the call first tests for each and calls its method directly, which Clang can inline; anything else is looked up.

## What the emitter does for speed

Clang does the optimising. The emitter's job is to hand it IR that it can optimise, and four things matter most.

**Array indexing is emitted in place.** An index is a bounds check and a load, with the layout of the array written into the emitter, not a call into the runtime. So are `push`, `pop`, and `÷` and `%` on integers, which call the runtime only to grow an array or to panic.

**A lambda written at the call is a loop.** `xs.map(x → x * 2)`, and likewise `filter`, `reduce`, `forEach`, `any`, `all` and `count`, are built as loops with the body in place. A function passed by name, or a lambda with a block for a body, is a closure that the runtime calls for each element.

**A hot loop is emitted twice.** For an innermost counted loop that calls nothing, one test before the loop establishes that every index it will use is in bounds. If so, a copy of the loop without bounds checks runs, which Clang can vectorise. If not, the original runs and panics at the right iteration.

```mermaid
flowchart TD
    entry["Loop entry"] --> test{"Every index the loop<br/>will use is in bounds?"}
    test -->|yes| fast["Copy without bounds checks<br/>Clang can vectorise it"]
    test -->|no| checked["Original loop<br/>checks each index"]
    fast --> after["After the loop"]
    checked --> after
```

**Loads and stores carry type-based alias tags.** Word *k* of any object is one kind of memory and array elements are another, so Clang knows that storing to an array element cannot change an object's field.

Together these are why array loops run at about the speed of C ([`tests/performance/`](../tests/performance/)).

A release build (`nv build --release`) leaves out contract checks and panic traces entirely, so those loops reach the emitter unchanged.

## C inside a program

An `@c` or `@cpp` block is handed over raw by the lexer and becomes a C function in a companion file. The companion travels as comment lines at the top of the `.ll` module, and the toolchain extracts and compiles it at link time. `@include("x.h")` adds a header line to the same file. `@extern` declares a function from any C library.

## Diagnostics

Every error has a short code, such as `type-mismatch` or `no-ternary`, and `nv explain <code>` describes it with a wrong program and the right one. An error can carry the types expected and found, and a fix: spans of text and their replacement, offered only when applying it needs no judgement. The tests apply every fix and compile the result. [ADR-006](decisions/ADR-006-coding-agents.md) sets out why diagnostics are built this way.

## Debugging and panics

Unless a program is built with `--release`, each function links a small frame into a per-thread list on entry, so a panic prints a trace of Nordvest function names and lines.

With `-g` the emitter adds debug information: a subprogram for each function, a line for each statement, and a declaration for each named variable. `nv debug` opens lldb with a script that shows strings, arrays and objects as the language writes them.

## Caching

`nv run` and `nv build` cache the generated IR in `.nv-cache/` in the current directory. The key covers the source text and the compiler build, so a rebuilt compiler never reuses old IR. Programs that import other files are not cached. The compiled runtime lives in a per-user cache directory and is rebuilt when the compiler changes.

## Where things are

```mermaid
flowchart LR
    tools["<b>tools</b><br/>nv CLI, language server, prover driver"] --> compiler
    tests["<b>tests</b><br/>all compiler and CLI tests"] --> compiler
    tests --> tools
    compiler["<b>compiler</b><br/>front end, emitter, formatter<br/>+ C runtime and library as resources"]
```

| Path | Role |
|---|---|
| `compiler/…/Compiler.kt` | Entry point: source text in, LLVM IR or errors out |
| `compiler/…/lexer/`, `parser/` | Tokens and the syntax tree (`Ast.kt`) |
| `compiler/…/nir/Elaborator.kt`, `Elab*.kt` | Names, types, desugaring; produces NIR |
| `compiler/…/nir/Tree.kt`, `Types.kt` | NIR and its types |
| `compiler/…/nir/Purity.kt`, `ElabContract.kt` | `pure fn`, contracts and claims |
| `compiler/…/backend/LlvmEmitter.kt` | NIR to LLVM IR |
| `compiler/…/backend/Toolchain.kt` | Builds the runtime once, runs Clang |
| `compiler/…/lean/LeanEmitter.kt` | The syntax tree as Lean 4, for `nv prove` |
| `compiler/…/doc/`, `format/` | Outlines and doc comments; the formatter |
| `compiler/src/main/resources/nv/runtime/` | The C runtime ([Runtime](runtime.md)) |
| `stdlib/std/` | The library, in Nordvest |
| `compiler/…/editor/` | `LanguageService` and `PieceScanner`: what the language server and the IntelliJ plugin ask |
| `tools/…/Main.kt` and a file for each command, `LspServer.kt`, `Prove.kt` | The `nv` commands, the language server, the Lean driver |

`compiler/…` stands for `compiler/src/main/kotlin/nv/compiler/`, and `tools/…` for `tools/src/main/kotlin/nv/tools/`.
