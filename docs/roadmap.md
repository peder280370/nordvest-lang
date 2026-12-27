# Roadmap

What is still to be built, and what is still to be decided. [Status](status.md) says what runs today and what its known limits are; the [decision records](decisions/) say why things are as they are.

The core of the language, the C runtime with its collector, generics, modules, the first tier of the library, what lies below the language (`@asm`, SIMD, `unsafe`, inline C), concurrency, `gpu` expressions, packages from git and compiled packages are implemented. Tooling and proofs are implemented in part. The second tier of the library is the next large piece of work.

## Open findings

None.

An error or deficiency that is found and not fixed at once is written here, with how it was found. This list is work that is waiting, so it is kept empty: before a step is called finished, each entry is fixed, becomes a decision record, or moves to the [known limits](status.md#known-limits) with the reason it stays.

## The library, second tier

Twelve modules are planned and not written. Importing one is the compile error `unknown-module`, which says the module is planned (`PLANNED_MODULES` in `Elaborator.kt`). Each is designed when its turn comes, as classes in the style of the existing library, with doc comments, contracts and a conformance program. Four of the tier are written already, in Nordvest alone (`encoding`, `bytes`, `csv`, `stats`), and `crypto` came with compiled packages.

| Needs | Module | Covers |
|---|---|---|
| Nothing new: written in Nordvest | `mime` | Types from an extension or from magic bytes; Content-Type |
| | `toml` | Parse and serialise; typed lookup by path |
| | `template` | Text templates with partials and helpers; HTML escaping |
| | `html` | Parse to a tree, query by selector, serialise |
| | `xml` | A document tree, and a reader and writer of events |
| Runtime C (portable, no system headers) | `bignum` | BigInt and Decimal with rounding modes |
| | `unicode` | Normalisation, graphemes, categories, case folding; needs the Unicode tables ([ADR-002](decisions/ADR-002-unicode-policy.md) sets the policy) |
| | `archive` | zip and tar, with gzip; needs an inflate and deflate |
| The platform layer (POSIX) | `net` | TCP connect, listen, read, write; URLs. HTTP over it is Nordvest code. TLS is an open question. |
| | `signal` | Register, wait for and send signals |
| A decision first | `sql` | Which database, and linked how (`@extern(lib:)` to SQLite is the small answer). Connections, statements, transactions, rows. |
| | `debug` | Most of what was meant exists elsewhere: panic traces, `nv debug`, `NV_GC_STATS`, `assert`, `std.test`. Decide what is left (timers, heap statistics from inside a program) and whether it is a module at all. |

The linker leaves out the runtime functions a program does not reach, so tables and codecs of the size `unicode` and `archive` need cost only the programs that use them.

A module is finished when its name moves from `PLANNED_MODULES` to `STD_MODULES`, `nv doc --check --std <module>` is clean, and [Status](status.md) has its row.

Also for the library:

- `example` clauses for the modules that touch files, the clock, processes and chance (`fs`, `io`, `process`, `rand`, `log`, `concurrent`), which need a place to work in.
- `std.csv` reading a file row by row, over the sequences of `std.io`.
- A form of `pop()` that gives `T?`; `crc32` over bytes in `std.hash`; a message on `assertTrue`.
- `@config` and `@env` are to move from the compiler into a module `std.config`. That waits for a mechanism (see [Open questions](#open-questions)).
- Not on the list, and mentioned in the first design of the language: `uuid`, TLS, and bindings to the Win32 and POSIX interfaces as modules.

## Tooling

- Language server: rename, references across files (an index of uses; the declarations of a workspace are found already), inlay hints. The IntelliJ plugin needs the same three.
- Debuggers (IntelliJ and Visual Studio Code): debugging `nv test`, which needs a way to build the test runner with `-g`; watches and conditions in Nordvest syntax, where today they are lldb's C; keyboard input to the debugged program.
- Debug information for lambdas and spawned blocks, and lexical scopes.
- The Visual Studio Code extension is not published.
- `nv api` showing whether an example was run, and whether `nv prove` proved a contract or trusts it.
- What `nv fmt` keeps of the writer's layout: empty lines inside a body, a line break inside brackets, aligned comments.
- Bindings generated from a C header: each C function is still declared by hand with `@extern`.

## Proofs

Each of these is designed in [ADR-005](decisions/ADR-005-proofs-in-lean.md), under "Not built". [Contracts and proofs](proofs.md) explains what exists.

- Models on interfaces, as type classes.
- Freeze on share: the aliasing rule that decides how much code that changes objects is provable. Measure it over `stdlib/std` and the examples first. `tests/proofs/rejected/alias_queue.nv` must be refused.
- `return` inside a `while` and in nested loops; `break`.
- A second tier: prove that a function never panics and never overflows.
- `@lean` for a package that ships its own Lean, one Lean library per package, and the weakest accepted level (trusted, tested, proved) in `nv.pkg`.
- More of the language in the fragment: maps, strings, functions that change a parameter, a method that calls another method of its class, one that throws, a class that inherits fields, bit operations, comprehensions and sequences. `float` stays out.
- An unproved contract reported at the one clause that failed: today all `ensures` clauses of a function are one theorem and the report spans them.
- Callers proved against the contract of a function whose body is `todo()`, so that a design is proved before it is implemented.

## Compiler and runtime

- Monomorphisation. Generics are erased: one copy of each generic function, with type descriptors as hidden arguments. Monomorphisation remains the way to make generic code fast.
- Per-module caching and linking. A program and the packages it has the source of are compiled as one LLVM module; only a compiled package is a module of its own.
- A thread pool for tasks: a task is an operating-system thread.
- The collector is simple: it marks on one thread and sweeps eagerly. Weak references that become nil are not implemented.
- A `gpu` back end for Linux, where the kernels run on the CPU.
- Linux arm64: a run of the conformance programs added since the last one there ([Status](status.md#platforms)).
- Windows is deferred, and nothing here waits for it. [ADR-011](decisions/ADR-011-windows-deferred.md) lists what it takes.

## Packages

[ADR-009](decisions/ADR-009-packages-and-versions.md) and [ADR-010](decisions/ADR-010-compiled-packages.md) list what was left out of packages and compiled packages, each with its reason. The parts most likely to be wanted:

- `@deprecated`, which needs the compiler to have warnings.
- A bundled Java runtime or a native image, so that an installed `nv` does not need Java.
- `nv pkg dist` naming the public pure functions that state no `ensures result == …`.
- A kernel in a compiled package.

## Designed and not built

Forms from the first design of the language that the compiler does not accept. Each is to be built, or struck from [`language.md`](language.md) and [`nv.peg`](nv.peg) where it stands there:

- Row and column slices of a matrix, `M[1, *]` and `M[*, 2]` (the error `not-supported`).
- Patterns: a comparison inside a tuple pattern (`(> 0.0, > 0.0):`), a variant taken apart by field name (`Circle(radius: r):`), and `let` or `nil` nested in a variant or a tuple (`Ok(let n):`, `(200, let b):`). Guards, or-patterns and nested patterns are not measured.
- A constructor with parameters in a class body, `init(rows: int, cols: int)`, and `super.init(…)` from an `init` block.
- Associated types in interfaces (`type Item`, `where C.Item: Printable`): the declaration parses, and a signature that names the type is the error `unknown-type`.
- Variadic parameters, `fn sum(values: int...)`.
- Chained `if let a = e1, let b = e2`.
- The block form of a quantifier, `∀ v ∈ values →` with an indented body.
- Extensions with a constraint (`extend [T] where T: Comparable<T>`), and a type made to satisfy an interface afterwards (`extend int : Printable`) where a value of the interface is wanted.
- `r"""…"""` with the indentation of its lines stripped: today every character is kept.
- The chained builder of `@builder`: `T.builder(…)`, a call for each field, `.build()`.
- Configuration beyond environment variables: files, profiles, overrides on the command line, a `validate()` hook, reloading.
- `[features]` in `nv.pkg`, for the `feature("name")` predicate of `@if`.

## Open questions

Decisions not yet made. A new construct or built-in is proposed and agreed before it is written.

- **Compile-time evaluation.** `@builder`, `@lazy`, `@config` and `@env` are library features built into the compiler. The candidate mechanism is evaluation at compile time, as in Zig's `comptime`: reimplement `@derive` on it, then move the others out or drop them.
- **Mathematical depth.** Candidates that fit the language's identity: set-builder comprehensions, a matrix type with shape checking, units of measure on `@newtype`, chained comparisons (`0 ≤ i < n`).
- **The constant `e`.** Whether to drop the bare constant for `math.e`; today a variable, field or global of that name hides it.
- **Ranges.** Whether `0..<n` would read better than `[0, n[`. `a..b` is declined ([ADR-012](decisions/ADR-012-language-choices.md)).
- **Overflow.** Whether `+ - *` should panic by default outside release builds; whether `÷` and `%` should agree in rounding.
- **Contracts.** Whether a class invariant should apply to every method and not only the `pub` ones. Whether a function that yields can take a `requires`, checked at the call.
- **Claims.** Generators for user types (classes, records, maps), values at the edges of `int` and `float`, `∃` as a claim.
- **`weak` and `unowned`.** Whether they leave the grammar, now that memory is collected.
- **`x?` in a function that returns no Result** panics with the error's message; it should probably be refused.
- **Reserved words as member names** (`a.then(b)`).

## What Nordvest is not aiming for

Self-hosting (the Kotlin compiler is the permanent implementation), a borrow checker, dynamic typing, a package registry, and commercial polish.
