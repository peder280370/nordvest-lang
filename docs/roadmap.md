# Roadmap

What is still to be built, and what is still to be decided. [Status](status.md) says what runs today and what its known limits are; the [decision records](decisions/) say why things are as they are.

The core of the language, the C runtime with its collector, generics, modules, the first tier of the library, what lies below the language (`@asm`, SIMD, `unsafe`, inline C), concurrency, `gpu` expressions, packages from git and compiled packages are implemented. Tooling and proofs are implemented in part. The second tier of the library is the next large piece of work.

## Open findings

None.

An error or deficiency that is found and not fixed at once is written here, with how it was found. This list is work that is waiting, so it is kept empty: before a step is called finished, each entry is fixed, becomes a decision record, or moves to the [known limits](status.md#known-limits) with the reason it stays.

## The library, second tier

Five modules are planned and not written. Importing one is the compile error `unknown-module`, which says the module is planned (`PLANNED_MODULES` in `Elaborator.kt`). Each is designed when its turn comes, as classes in the style of the existing library, with doc comments, contracts and a conformance program. Of the tier, `encoding`, `bytes`, `csv`, `stats`, `url` and `http` are written in Nordvest alone, `crypto` came with compiled packages, `net` (TCP) is the first over the platform layer, and `sql` is written with SQLite under it ([ADR-014](decisions/ADR-014-sql.md)).

| Needs | Module | Covers |
|---|---|---|
| Runtime C (portable, no system headers) | `bignum` | BigInt and Decimal with rounding modes |
| | `unicode` | Normalisation, graphemes, categories, case folding; needs the Unicode tables ([ADR-002](decisions/ADR-002-unicode-policy.md) sets the policy) |
| | `archive` | zip and tar, with gzip; needs an inflate and deflate |
| The platform layer (POSIX) | `signal` | Register, wait for and send signals |
| A decision first | `debug` | Most of what was meant exists elsewhere: panic traces, `nv debug`, `NV_GC_STATS`, `assert`, `std.test`. Decide what is left (timers, heap statistics from inside a program) and whether it is a module at all. |

The linker leaves out the runtime functions a program does not reach, so tables and codecs of the size `unicode` and `archive` need cost only the programs that use them.

### A web application

`std.net`, `std.url` and `std.http` are written ([Status](status.md)). The split they follow: the library holds the protocol and the types everyone shares (a handler is a function `Request → Response`, and middleware a function from a handler to a handler, so every router and every piece of middleware fits every other); what is a matter of taste (how an application is laid out, sessions, signing in) is to be a package, `web`, outside this repository. Routes are a table the program writes, since nothing reads an annotation at compile time, and a parameter is `:id` and not `{id}`, because `{` in a string starts an interpolation.

The package `web` is begun, in the repository of the test projects beside this one: an `App` that holds a `Router` and `Templates` and adds pages, error pages, the catching of panics, a log, `serve(settings)`, sessions on a cookie signed with `Hmac`, and the refusal of requests from other sites that would change something. `pdftext --serve` there is the first site written with it: a PDF is sent and its text shown.

Signing in is there: `std.jwt` checks the tokens of an identity provider, and `web` has `web.auth.basic`, `web.auth.signin` (the routes and guards) and `web.auth.oauth` (OpenID Connect, the code flow with PKCE, which knows nothing of an application so that it can move into the library when it has held against more than one provider). pdftext signs in with a Keycloak. Left of it: anything shared between several servers (what a provider's tokens were found to be, and the tokens kept for those who are signed in, are each program's own).

TLS is there ([ADR-013](decisions/ADR-013-tls.md)). Left of it: sessions taken up again, so that the second connection to a host is cheaper, and its mutexes on Windows.

And in `std.http` itself:

- A body larger than memory: a request and a response are held whole today (`maxBody` is the limit), where a `Sequence<Bytes>` on both sides would pass a file through. With it, a `Range` request on a file.
- A JSON body bound to an object: `@derive(Value)` gives a type `fromValue`, so `T.fromValue(req.json()?)` does it today; `Request` has no method that says it in one.
- The client opens a connection for each request; one kept open between requests is not there. Neither are compression (`gzip` waits for `archive`), `ETag` and `If-Modified-Since` for files, WebSocket, and HTTP/2.
- A server is stopped by `stop()` from the program; stopping on Ctrl-C waits for `signal`.

`sql` is written: `std.sql` and `std.sql.sqlite` ([ADR-014](decisions/ADR-014-sql.md), [Status](status.md)). Left of it:

- **Two more drivers.** ODBC, as a package outside the library, since it needs a driver manager and a driver on the machine that runs the program: it reaches every other database. PostgreSQL, as `std.sql.postgres`, written in Nordvest over `std.net` and its wire protocol, for a program that links statically and needs nothing installed; it needs SCRAM, and may be dropped if ODBC serves. Each implements the three interfaces of `std.sql` and says how a place is written (`$1`).
- **Declined: JDBC drivers through a binding to Java.** A JVM in the process means a JDK wherever the program runs, a dynamic `libjvm`, and two collectors that do not see each other's references. A JVM beside the program, holding the connection and spoken to over a pipe, stays possible as a package.
- `NUMERIC`, which waits for the Decimal of `bignum` and is a `str` or a float until then; SQL checked against the schema when the program is compiled; a search of text (FTS5 is compiled in, and nothing of the library names it).

A module is finished when its name moves from `PLANNED_MODULES` to `STD_MODULES`, `nv doc --check --std <module>` is clean, and [Status](status.md) has its row.

Also for the library:

- `example` clauses for the modules that touch files, the clock, processes and chance (`fs`, `io`, `process`, `rand`, `log`, `concurrent`), which need a place to work in.
- `std.csv` reading a file row by row, over the sequences of `std.io`.
- A form of `pop()` that gives `T?`; `crc32` over bytes in `std.hash`; a message on `assertTrue`.
- `@config` and `@env` are to move from the compiler into a module `std.config`. That waits for a mechanism (see [Open questions](#open-questions)).
- `std.net`: UDP, sockets of the file system (Unix domain), and a time limit on looking up a name, which today takes as long as the system's resolver does.
- Not on the list, and mentioned in the first design of the language: `uuid`, and bindings to the Win32 and POSIX interfaces as modules.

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

- **Compile-time evaluation.** `@builder`, `@lazy`, `@config`, `@env` and `@derive(Value)` are library features built into the compiler (the last writes Nordvest source from the fields, `parser/DeriveValue.kt`, which is one shape such a mechanism could take). The candidate mechanism is evaluation at compile time, as in Zig's `comptime`: reimplement `@derive` on it, then move the others out or drop them. `Settings` in `std.toml` now does what `@config` and `@env` were for (defaults, a file, the environment, the command line) with no mechanism at all, so those two may simply go.
- **Sealed classes.** Writing the library's `Value` and `Node` met three limits: a sealed class takes no methods in its body (they go in `extend`), an `extend` takes no `static fn`, and a variant is not taken for its sealed class where two values meet (`if c then A() else B()`, `x ?? A()`, `[A(), B()]`). Each is a candidate change to the language.
- **Small forms.** A character by its number in a string (`\u{E9}`); whether `a?.b().c()` should stop at the first nil as in Swift, where today each call needs its own `?.`.
- **Methods the library's writers reached for and did not find:** `map` on a `Result` (today `r.value() ?▷ f(_)`), and a number read in a radix (`"ff".toInt(16)`; `toInt` reads `0x…` and `0b…` only). A nested interval inside the brackets that follow an interval (`∃ j ∈ [0, n[: ¬(∃ m ∈ ]j, n[: …)`) does not lex.
- **Mathematical depth.** Candidates that fit the language's identity: set-builder comprehensions, a matrix type with shape checking, units of measure on `@newtype`, chained comparisons (`0 ≤ i < n`).
- **The constant `e`.** Whether to drop the bare constant for `math.e`; today a variable, field or global of that name hides it.
- **Ranges.** Whether `0..<n` would read better than `[0, n[`. `a..b` is declined ([ADR-012](decisions/ADR-012-language-choices.md)).
- **Overflow.** Whether `+ - *` should panic by default outside release builds; whether `÷` and `%` should agree in rounding.
- **Contracts.** Whether a class invariant should apply to every method and not only the `pub` ones. Whether a function that yields can take a `requires`, checked at the call.
- **Claims.** Generators for user types (classes, records, maps), values at the edges of `int` and `float`, `∃` as a claim.
- **`weak` and `unowned`.** Whether they leave the grammar, now that memory is collected.
- **`x?` in a function that returns no Result** panics with the error's message; it should probably be refused.
- **Reserved words as member names** (`a.then(b)`).
- **`f()?.name`** reads as `?.`, so the member of what a `Result` holds needs brackets: `(f()?).name`. The compiler says so; whether `?.` after a `Result` should simply mean that is open.
- **A `Result` in a string.** `"{row.text("name")}"` prints `Ok("Ada")`: it compiles, and the program says the wrong thing (found writing `examples/app_library.nv`). A `Result` that is dropped is an error already; whether one that is interpolated or printed should be one too, with `?` or `match` as what to write, is open. It would also refuse the printing of a `Result` while looking for a fault.
- **The error after `??`.** `let r = f() ?? → g()` leaves with a value that cannot say what went wrong; writing pdftext, `f() ?? e → page(e)` was reached for and does not exist, and a `match` took its place. Whether `??` on a `Result` may name the error is open.
- **A literal as a value of a library's type.** A string literal where an `Sql` is wanted is the query, with its values bound ([ADR-014](decisions/ADR-014-sql.md)): a construct for one type. Whether a type of a program may ask for the same (a shell command, a piece of HTML, a log line with its fields) is open.
- **What writing `std.sql` reached for and did not find.** A bound on a type parameter that is acted on (`Table<T: Valued>` parses, and `T` still has no methods), so a generic class is given lambdas where it would call the type; a static function as a value (`Doc.fromValue`, today `v → Doc.fromValue(v)`); a lambda whose body assigns (`(d, id) → d.id = id`); and a literal taking its type from the other side of `+` (`steps + ["create index …"]` is `[str]` where `steps` is `[Sql]`).

## What Nordvest is not aiming for

Self-hosting (the Kotlin compiler is the permanent implementation), a borrow checker, dynamic typing, a package registry, and commercial polish.
