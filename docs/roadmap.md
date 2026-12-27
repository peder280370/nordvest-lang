# Roadmap

Nordvest is planned as thirteen milestones. Each is finished when its conformance programs pass. This page is the overview; [`PLAN.txt`](PLAN.txt) holds the roadmap in full, with the design decisions behind it, and [`IMPL.txt`](IMPL.txt) says what runs today.

```mermaid
flowchart LR
    M1["<b>M1</b><br/>Honest baseline"] --> M2["<b>M2</b><br/>Core correctness"]
    M2 --> M3["<b>M3</b><br/>Runtime in C"]
    M3 --> M4["<b>M4</b><br/>Functions and generics"]
    M4 --> M5["<b>M5</b><br/>Modules and library"]
    M5 --> M6["<b>M6</b><br/>Below the language"]
    M5 --> M7["<b>M7</b><br/>Concurrency"]
    M6 --> M8["<b>M8</b><br/>GPU"]
    M5 --> M9["<b>M9</b><br/>Tooling"]
    M5 --> M10["<b>M10</b><br/>Proofs"]
    M5 --> M11["<b>M11</b><br/>Library, second tier"]
    M9 --> M12["<b>M12</b><br/>Projects and packages"]
    M12 --> M13["<b>M13</b><br/>Compiled packages"]

    classDef done fill:#d9f2e3,stroke:#2f855a,color:#1c4532
    classDef part fill:#fdf1cf,stroke:#b7791f,color:#5f370e
    classDef open fill:#eeeeee,stroke:#888888,color:#333333
    class M1,M2,M3,M4,M5,M6,M7,M8 done
    class M9,M10,M11,M12 part
    class M13 open
```

Green is implemented, yellow is implemented in part, grey is not started. The arrows show the order the milestones were planned in, not strict dependencies.

## Implemented

| Milestone | What it delivered | Still open |
|---|---|---|
| **M1 Honest baseline** | The conformance suite in CI, with the pass count as the measure of progress. The compiler rejects what it cannot compile. | |
| **M2 Core correctness** | NIR, a typed tree between the front end and LLVM. The core language runs correctly. | |
| **M3 Runtime in C** | A portable C runtime behind one platform header, its own regular expression engine, and a garbage collector. | Weak references. A less simple collector. (Windows is deferred: `PLAN.txt` D30.) |
| **M4 Functions and generics** | Lambdas, closures, generic functions and classes, iterators, collections, `yield`. | Monomorphisation (generics are erased). `yield` as a state machine (it uses a thread). |
| **M5 Modules and library** | Imports across files, visibility, `static fn`, and the library as Nordvest classes: `File`, `Path`, `Instant`, `Duration`, `Regex`, `Json` and others. | Per-module caching and linking. The second tier of the library is M11. |
| **M6 Below the language** | `@asm` with named operands, SIMD vector types, `unsafe` and `ptr<T>`, inline C and C++, debug information and `nv debug`. | Bindings generated from a C header. |
| **M7 Concurrency** | `par`, `spawn` and `Task<T>`, `parallel` scopes, channels, `select`. `async` and `await` are gone. | A thread pool for tasks. |
| **M8 GPU** | `gpu` after the collection of a comprehension or a quantifier makes the expression a kernel, and `Buffer<T>` is memory shared with the device ([ADR-007](decisions/ADR-007-gpu-expressions.md)). On macOS through Metal: 22 times faster than C on ten cores on a Mandelbrot picture. | A back end for Linux and Windows, where the kernels run on the CPU. |

## In progress

**M9 Tooling.** Done: the language server on the elaborator, with diagnostics that carry codes and quick fixes, hover, definition, references and completion; a formatter that keeps comments; and the commands that answer questions (`nv check`, `explain`, `guide`, `outline`, `api`, `example`, and the doc-comment lint).

Open:
- `example` clauses for the library modules that touch files, the clock, processes and chance. (The others have them: `nv test --std` runs 148.)
- Language server: rename and references across files, inlay hints.
- IntelliJ: rename, usages across files, inlay hints.
- The IntelliJ debugger (breakpoints, stepping, variables through `lldb-dap`) does not yet debug `nv test`, takes watches in lldb's C syntax, and gives the program no keyboard input.
- The Visual Studio Code extension (a client of the language server: colours, errors, navigation, formatting, symbol input, run buttons and a debugger through `lldb-dap`) is not published, and its debugger has the same three limits as IntelliJ's.

**M10 Proofs.** Done: `nv prove` writes pure functions as Lean 4 and Lean proves their contracts; library classes are reasoned about through their models; and the body of a class is proved against its model, which covers every method of `Stack`, `Queue` and `Set`.

Open:
- Models on interfaces.
- Freeze on share, the aliasing rule that decides how much code that changes objects is provable.
- A second tier: prove that a function never panics and never overflows.
- More of the language: maps, strings, `return` inside a `while`, `break`.
- Packages that ship their own Lean.

[Contracts and proofs](proofs.md) explains what exists; [ADR-005](decisions/ADR-005-proofs-in-lean.md) designs what does not.

## Not started

**M11 Library, second tier.** Sixteen more modules, grouped by what each needs. Four are written, in Nordvest alone: `encoding`, `bytes`, `stats` and `csv`; `crypto` (checking an Ed25519 signature) came with M13. Importing one of the others is a compile error that says the module is planned.

| Needs | Modules |
|---|---|
| Nothing new: written in Nordvest | `mime`, `toml`, `template`, `html`, `xml` |
| Runtime C | `bignum`, `unicode`, `archive` |
| The platform layer (POSIX; Windows is deferred) | `net`, `signal` |
| A decision first | `sql` (which database, linked how), `debug` (most of it now exists elsewhere) |

Each is designed afresh as classes in the style of the existing library, with doc comments, contracts and a conformance program. `PLAN.txt` says what each covers.

**M12 Projects and packages.** What it takes to write a program outside this repository. The first four steps are done: `./gradlew :tools:release` builds an archive that is unpacked anywhere and runs from there, a directory with an `nv.pkg` is a package, and a package depends on another by its path. Dependencies by version are next.

| Step | What it adds |
|---|---|
| An installable toolchain | A release archive with the JAR and launchers that work from any directory. |
| A project | `nv.pkg` marks the package root and names the package; the sources are in `src/` and imports resolve from there; `nv build`, `run` and `test` need no argument. |
| Dependencies by path | Another package on disk, named in `nv.pkg` and imported by name. |
| Dependencies from git | Packages from git tags, minimum versions, `nv.lock` with the commit and hash of each. No registry. |
| The toolchain version | `nv.pkg` states the oldest compiler, and so the oldest library, the package builds with. |

`nv` is the build tool and `nv.pkg` a declarative file; versions are stated there and never in an import. `PLAN.txt` decision D21 gives the reasons. A package from git is still its source.

**M13 Compiled packages.** A library handed over without its source, for those whose source is what they sell. It runs on macOS: `nv pkg dist` writes the package and a signed zip of it and of those it depends on, and a program that names the zip by its address builds, runs, is checked and is proved against it (`IMPL.txt`, TOOLS). Left: Linux and Windows. It follows dependencies from git, which give it naming, fetching and `nv.lock`. The code of such a package is the compiler's LLVM text, one file for every platform (one for each where the package holds assembly or `@if`), beside an interface without bodies.

| Step | What it adds |
|---|---|
| Separate compilation | A package is emitted as a module of its own and linked. |
| The interface file | The public declarations with contracts and doc comments and no bodies; a client is compiled, edited and proved against it. |
| The compiled package | A directory of `nv.pkg`, the licence, the interface and the code, with a number for the layouts it assumes, so that `nv` refuses one it does not fit. |
| `nv pkg dist` | Writes that directory and a zip of it, of one package or several; a signature. |

`PLAN.txt` decisions D24, D25 and D27 say what was decided and what was tried.

## Where the implementation departs from the plan

Three decisions on record were not followed, each for a reason given in `PLAN.txt` section 3 or a decision record.

| Planned | Built | Why |
|---|---|---|
| Reference counting ([ADR-001](decisions/ADR-001-memory-management.md)) | A tracing garbage collector ([ADR-004](decisions/ADR-004-garbage-collection.md)) | Counting meant retain and release around every expression and in about 250 runtime functions, where a mistake is a use-after-free. Cycles would still leak. |
| Monomorphised generics | Erased generics with type descriptors | Simpler. Monomorphisation remains the way to make generic code fast. |
| Structs on the stack | Heap objects with copy-on-assignment | One representation per type. |

## What Nordvest is not aiming for

Self-hosting (the Kotlin compiler is the permanent implementation), a borrow checker, dynamic typing, a package registry, and commercial polish.
