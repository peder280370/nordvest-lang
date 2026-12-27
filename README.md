# Nordvest

**A compiled language in which code that implements mathematics looks like the mathematics.**

```
fn norm(v: [float]) → float
    → (∑ x ∈ v: x^2)^0.5

fn isPrime(n: int) → bool
    → n ≥ 2 ∧ ∀ d ∈ [2, n[: d * d > n ∨ n % d ≠ 0

fn main()
    print(norm([3.0, 4.0, 12.0]))                 // 13.0
    print([p for p ∈ [1, 30] if isPrime(p)])      // [2, 3, 5, 7, 11, 13, 17, 19, 23, 29]
```

Nordvest is statically typed, indentation-based and compiled to native code through LLVM. `∀ ∃ ∑ ∏ ∈` and interval notation are grammar, contracts are part of a function's signature, and the same contracts can be checked at run time, tested on arbitrary values, or proved by Lean 4.

> **Status.** An exploration of language design, not a product. Every feature program in [`tests/conformance/`](tests/conformance/) passes on macOS arm64, and nearly all of them have run on Linux x86_64 and arm64. Windows is deferred: nothing has been linked or run there. On [23 benchmarks](tests/performance/) Nordvest takes 1.07 times as long as C and 0.84 times as long as Java (geometric means). [Status](docs/status.md) lists what runs, feature by feature, with the counts.

![166 spheres of glass, metal and chalk on a chequered floor](docs/images/spheres.png)

*Rendered by a [path tracer](https://github.com/peder280370/nordvest-projects/tree/main/tracer) written in Nordvest, whose renderer is one expression that ends in the word `gpu`. This picture, 1024 paths of light through each point, took 4 seconds on the graphics processor of an Apple M2 Pro; a quarter of the paths take 1.5 seconds there and 6.6 seconds on its ten cores. [How](#on-the-graphics-processor).*

## Highlights

- **Mathematical notation is syntax.** Quantifiers, sums and products, `∈`, `∧ ∨ ¬ ⇒`, intervals such as `[a, b[`, `^` for powers, `π` and `∞`. Every symbol has an ASCII spelling (`forall`, `sum`, `in`, `->`), and `nv fmt` turns it into the symbol.
- **Mistakes ruled out by the types.** No null dereference (`T?`, `?.`, `??`, `if let`, `guard let`), exhaustive `match` over sealed classes, and errors as values: a `Result` that is dropped is a compile error.
- **Contracts, claims and proofs.** `requires`, `ensures` and `invariant` are checked while the program runs. A `∀` over `arbitrary<T>()` is a property test with shrinking. `nv prove` hands the contracts of pure functions to Lean 4.
- **The graphics processor is one word.** `[escape(x, y) for y ∈ [0, h[ for x ∈ [0, w[ gpu]` runs the expression as a kernel: through Metal on macOS, 22 times faster than C on ten cores for a Mandelbrot picture, and on all cores of any other system, with the same answer.
- **Concurrency without coloured functions.** There is no `async` or `await`. `spawn` starts a task, `par` puts a loop or a quantifier on every core, and channels with `select` connect tasks.
- **Open below.** SIMD vector types, inline C and C++, `@asm`, raw pointers under `unsafe`, and `@extern` into any C library, for the few places that need them.
- **One tool.** `nv` compiles, runs, tests, formats, proves, documents, debugs and serves editors, and answers questions about the language and its library from the command line.

## A tour

Every program in this section compiles and runs with the compiler in this repository, and the output shown is what it printed.

### Mathematics

Intervals follow the notation of mathematics: `[a, b]` includes both ends, `[a, b[` leaves `b` out. They work in loops, comprehensions, quantifiers, membership tests and `match`.

```
fn grade(score: int) → str
    match score
        [90, 100]: → "A"
        [80, 90[:  → "B"
        [70, 80[:  → "C"
        _:         → "F"

fn main()
    print(∏ k ∈ [1, 10]: k)                       // 3628800
    print(grade(84), 7 ÷ 2, 2^10)                 // B 3 1024
```

### Types that rule out mistakes

```
sealed class Shape
    Circle(radius: float)
    Rect(w: float, h: float)

fn area(s: Shape) → float
    match s                                       // a missing case is a compile error
        Circle(r):  → π * r^2
        Rect(w, h): → w * h

record User(name: str, email: str?)

fn contact(user: User?) → str
    guard let u = user else
        → "nobody"
    → "{u.name} <{u.email ?? "no address"}>"

fn port(text: str) → Result<int>
    guard let n = text.toInt() else
        → Err("not a number: {text}")
    if n ∉ [1, 65535]
        → Err("out of range: {n}")
    → Ok(n)

fn address(host: str, text: str) → Result<str>
    let p = port(text)?                           // an Err returns from here
    → Ok("{host}:{p}")

@derive(All)
struct Point(x: float, y: float)

fn main()
    print(contact(User("Ada", nil)), contact(nil))
    match address("localhost", "80800")
        Ok(a):  print("listening on {a}")
        Err(e): print("refused: {e}")
    print(Point(1.0, 2.0).copy(y: 9.0))
    print([1, 2, 3, 4] ▷ _.filter(x → x % 2 == 0) ▷ _.map(x → x * 10))
```

```
Ada <no address> nobody
refused: out of range: 80800
Point(x: 1.0, y: 9.0)
[20, 40]
```

A `struct` is a value copied on assignment, a `class` is a reference, and a `record` is an immutable reference with generated equality. There is no `try` or `catch`: a function returns a `Result`, `?` passes an error up, and `match` handles both outcomes.

### Contracts, claims and proofs

A function says what it needs and what it promises, in the notation of the rest of the language.

```
/** The largest r with r² ≤ n. */
pure fn isqrt(n: int) → int
    requires n ≥ 0
    ensures result^2 ≤ n ∧ n < (result + 1)^2
    example isqrt(99) == 9
    var r = 0
    while (r + 1)^2 ≤ n
        invariant r ≥ 0 ∧ r^2 ≤ n
        decreases n - r^2
        r = r + 1
    → r

fn main()
    print(isqrt(99))
    ∀ n ∈ arbitrary<int>(): n < 0 ∨ isqrt(n * n) == n
    print(panicMessage(() → isqrt(-1)) ?? "no panic")
```

Those lines are used three ways:

| | What happens |
|---|---|
| `nv run` | Each clause is checked as the program runs. `isqrt(-1)` panics with `isqrt requires n ≥ 0 (line 3)`. A release build leaves the checks out. |
| `nv test` | The `example` clause runs as a test. A `∀` over `arbitrary<int>()` is tried on generated values, and a counterexample is shrunk to the simplest one. |
| `nv prove` | The function is written out as Lean 4, and Lean proves that the contract holds for every input. |

```
$ nv prove isqrt.nv
proved    isqrt     requires n ≥ 0; ensures result^2 ≤ n ∧ n < (result + 1)^2
nv prove: 1 proved, 0 unproved, 0 skipped
```

Library classes are reasoned about through a `model`: a queue is a list, whatever its fields are. [Contracts and proofs](docs/proofs.md) explains how, and what a proof does and does not promise.

### Concurrency

Functions are not split into synchronous and asynchronous kinds. A call returns when it is done, and `spawn` runs one alongside.

```
fn collatz(n: int) → int
    var steps = 0
    var x = n
    while x ≠ 1
        x = if x % 2 == 0 then x ÷ 2 else 3 * x + 1
        steps += 1
    → steps

fn produce(ch: Channel<int>, upTo: int)
    for i ∈ [1, upTo]
        ch.send(i)
    ch.close()

fn main()
    print(∑ n ∈ [1, 100000] par: collatz(n))      // the same sum, on every core

    let longest = spawn collatz(837799)           // Task<int>
    let ch = Channel<int>(8)
    spawn produce(ch, 5)
    var total = 0
    for v ∈ ch
        total += v
    print(total, longest.wait())
```

```
10753840
15 524
```

### On the graphics processor

`gpu` after a collection, where `par` may stand, runs the expression as a kernel: one thread of the graphics processor for each element. Nothing is annotated and nothing is copied: the functions the expression calls go with it, and a `Buffer` is memory the two processors share.

The picture at the top of this page is from [`tracer`](https://github.com/peder280370/nordvest-projects/tree/main/tracer), a path tracer of under 2000 lines of Nordvest. Its whole renderer is one expression, which follows `count` more paths of light through every point of the picture:

```
[sum[y * width + x] + (∑ s ∈ [0, count[: radiance(shapes, materials, tree, lamps, texels, view, x, y, width, height, first + s))
 for y ∈ [0, height[ for x ∈ [0, width[ gpu]
```

`radiance` is an ordinary function: rays against spheres, boxes and triangles, found through a tree of boxes, and what glass, metal, chalk and lamps do with them. Its helpers return structs (`Hit(index, distance)`), which a kernel passes by value. At 960 by 540 with 256 paths a point (132 million paths) the picture takes 1.5 seconds on the graphics processor of an Apple M2 Pro and 6.6 seconds on its ten cores. The same program runs where there is no graphics processor, or with `NV_GPU=off`: the kernels then run on every core. It is Metal on macOS today, and the CPU on Linux.

A graphics processor pays where there is much arithmetic for each element: a Mandelbrot picture is 22 times faster than C on ten cores, and a 64 by 64 grid 50 times slower, since starting a kernel costs a fifth of a millisecond ([measurements](tests/performance/README.md#on-the-graphics-processor), [design](docs/decisions/ADR-007-gpu-expressions.md)).

### Below the language

```
fn dot(a: [float], b: [float]) → float
    var acc = f64x4.zero()                        // four doubles in one register
    var i = 0
    while i + 4 ≤ a.length
        acc = acc + f64x4.load(a, i) * f64x4.load(b, i)
        i += 4
    var sum = acc.sum()
    while i < a.length
        sum += a[i] * b[i]
        i += 1
    → sum

fn sorted(xs: [int]) → [int]
    @cpp                                          // C++ in place, seeing the variables it names
        std::sort(xs.ptr, xs.ptr + xs.length);
    → xs
```

More: [`examples/`](examples/) holds programs from `hello.nv` to small applications, and [`language.md`](docs/language.md) is the specification of the language as designed. `nv guide` prints a short reference to the language as it runs.

## The `nv` tool

| | |
|---|---|
| `nv run file.nv` | Compile and run |
| `nv build file.nv` | A native binary. `--release` drops contract checks, `-g` adds debug information, `--checked` makes integer overflow panic |
| `nv test [path]` | Run `@test` functions, `example` clauses and laws; `nv test --std` runs the library's examples |
| `nv prove file.nv` | Prove the contracts of the pure functions with Lean 4 |
| `nv check path…` | Report errors without building, each with a code that `nv explain` describes |
| `nv fmt file.nv` | The standard form, ASCII spellings turned into symbols |
| `nv debug file.nv` | Open the program in lldb, with values shown as the language writes them |
| `nv guide` · `nv api` · `nv example` · `nv outline` | Look things up: the language in brief, the library, a program known to run for a feature, a file's declarations |
| `nv doc` · `nv pkg` · `nv lsp` | Documentation, packages, and the language server (the Visual Studio Code extension starts it; the IntelliJ plugin has the compiler inside and needs none) |

[The toolchain](docs/toolchain.md) describes every command and its options.

## Getting started

**Installed.** A [release](https://github.com/peder280370/nordvest-lang/releases) has `nv-<version>.tar.gz` (macOS, Linux) and `.zip`: unpack it anywhere and add its folder to the `PATH`. It needs Java 25 or later and Clang (LLVM 15 or newer). `SHA256SUMS` in the release is what a download is checked against, and each file has a signature beside it, which an `nv` you already trust checks:

```bash
nv pkg verify nv-0.1.0.tar.gz --key "/GCdvjAcIFRKYBruABTIg6iSmXksDchvcy8Mzl3pAi4="
```

The release also has the Visual Studio Code extension as a `.vsix` (`code --install-extension nordvest-<version>.vsix`); it runs the `nv` on the `PATH`, or the one inside it when there is none.

**From source.** You need JDK 25, Clang (LLVM 15 or newer) and Git.

```bash
git clone https://github.com/peder280370/nordvest-lang.git
cd nordvest-lang
./gradlew :tools:fatJar        # builds tools/build/libs/nv.jar, which ./nv runs
./nv run examples/hello.nv
```

`./gradlew :tools:release` writes the archives of a release into `tools/build/distributions/`.

[Building and testing](docs/building.md) has the details.

## Repository layout

```
compiler/            The compiler (Kotlin) and the C runtime it ships
tools/               The nv command line and the language server
stdlib/std/          The standard library, written in Nordvest
tests/               unit/ · conformance/ · proofs/ · packages/ · install/ · performance/ (23 problems in Nordvest, C and Java)
examples/            Programs, from hello.nv to small applications
ide/nv-intellij/     The IntelliJ IDEA plugin
ide/nv-vscode/       The Visual Studio Code extension
docs/                How it works and why; the specification, status, roadmap and decision records
```

Programs and libraries written in Nordvest outside this repository are in [nordvest-projects](https://github.com/peder280370/nordvest-projects): `flate` (deflate and inflate), `pdf` and `pdftext` (the text of PDF files) and `tracer` (the path tracer above).

## Documentation

| | |
|---|---|
| [Architecture](docs/architecture.md) | The compilation pipeline, the intermediate representation, how values are laid out |
| [Runtime](docs/runtime.md) | The C runtime, the garbage collector, tasks, and the platform layer |
| [Contracts and proofs](docs/proofs.md) | Contracts, claims, models, and what `nv prove` does |
| [The toolchain](docs/toolchain.md) | Every `nv` command, the language server, the IntelliJ plugin, the Visual Studio Code extension |
| [Building and testing](docs/building.md) | Building from source and the kinds of test |
| [Status](docs/status.md) | What runs today, feature by feature; the platforms; the known limits |
| [Roadmap](docs/roadmap.md) | What is still to be built and decided |
| [Influences](docs/influences.md) | Where the ideas come from, and where Nordvest differs |
| [`language.md`](docs/language.md) · [`nv.peg`](docs/nv.peg) · [`decisions/`](docs/decisions/) | The specification, the grammar, the decision records |
