# Performance tests

Twenty-three problems, each written three times: in Nordvest, in C and in Java. The three
programs of a test use the same algorithm and the same data and must print the same
text, so the times compare the languages and not the solutions.

These are not part of `./gradlew build` or CI. Run them by hand:

```bash
./gradlew :tools:fatJar            # the tests use ./nv
tests/performance/run.py           # every test
tests/performance/run.py nbody sieve --runs 5
tests/performance/run.py --markdown
tests/performance/run.py --nordvest  # the Nordvest programs only: after a compiler change, compare with the table below
```

`run.py` needs Python 3, Clang and, for the Java column, a JDK on `PATH`. Binaries go
to `tests/performance/build/`.

## The tests

| Test | What it stresses | Origin |
|---|---|---|
| `binary_trees` | Allocating many small objects, and collecting them | Benchmarks Game |
| `bytecode_vm` | A `match` on an integer in a tight loop, array reads and writes | written for this suite |
| `dot_product` | A sum of floats, which a compiler may not reorder | — |
| `fannkuch` | Small integer arrays, nested loops | Benchmarks Game |
| `generic_stack` | A generic collection of the library holding integers: `push`, and `pop() ?? 0` | written for this suite |
| `interface_calls` | A method called through an interface, on objects of two classes | written for this suite |
| `lambda_pipeline` | `map`, `filter` and `reduce` with lambdas, an array made at each step | written for this suite |
| `library_sort` | The language's own sort on 5 million integers | — |
| `mandelbrot` | Floating-point arithmetic in a loop with an early exit | Benchmarks Game |
| `matmul` | Reading and writing large float arrays | kostya/benchmarks |
| `nbody` | Floating-point fields of objects | Benchmarks Game |
| `nqueens` | Recursion and bit operations | — |
| `popcount` | 64-bit integer arithmetic | — |
| `quicksort` | A hand-written sort on 5 million integers: array indexing, recursion | — |
| `sieve` | A large set of bits (`BitSet`) | programming-language-benchmarks |
| `spectral_norm` | Function calls and float arrays | Benchmarks Game |
| `struct_vectors` | A `struct` of two floats passed to functions and returned from them | written for this suite |
| `word_frequency` | Building strings, a map from string to int | after k-nucleotide |

Five tests are concurrent in all three languages. C uses pthreads, with a queue written
for the test where Nordvest has a channel; Java uses threads and `java.util.concurrent`.

| Test | What it stresses | Nordvest / C / Java |
|---|---|---|
| `parallel_mandelbrot` | A loop over rows on every core | `par` / one thread per core / a parallel stream |
| `channel_pipeline` | Two million values through two bounded channels | `Channel` / ring buffer, mutex, conditions / `ArrayBlockingQueue` |
| `thread_ring` | 200,000 hand-offs round a ring of 503 threads | `Channel` / mutex and conditions / `ArrayBlockingQueue` |
| `task_spawn` | Starting 20,000 short tasks and collecting their values | `spawn` / `pthread_create` / virtual threads |
| `mutex_counter` | Eight threads taking one lock 20 million times in all | `Mutex` / `pthread_mutex` / `ReentrantLock` |

Variants are further Nordvest programs for the same test:

- `_simd` uses the SIMD vector types (`f64x4`).
- `_asm` uses an `@asm` block, with Nordvest code as the fallback on other processors.
- `_par` uses `par` to run on all cores, against single-threaded C and Java programs,
  so a `par` time is not a like-for-like comparison. `parallel_mandelbrot` is.

The four `gpu_` tests are apart from the twenty-three and from the means; see
[On the graphics processor](#on-the-graphics-processor).

## How it is measured

- Each program is run once to warm up and then `--runs` times (three by default). The
  best wall-clock time of the whole process counts, so Java's time includes starting
  the JVM and compiling the hot code, about 40 ms here.
- Memory is the largest resident set size of the process.
- Nordvest is built with `nv build --release`: Clang `-O2`, no debug information, no
  contract checks. Its collector runs with default settings.
- Nothing else should be running on the machine.
- A program is built again only when its source, or for Nordvest the compiler, is newer
  than what was built from it. `--rebuild` builds everything, which is needed after
  changing `CC` or `CFLAGS`.
- C is built with `clang -O3 -ffp-contract=off`. Without the second flag Clang fuses
  `a * b + c` into one instruction on arm64, which rounds differently from Java and
  Nordvest and would change the printed results. Set `CC` and `CFLAGS` to try others.
- A program whose output differs from the test's `expected` file is reported as
  `wrong output` and not timed. `--record` rewrites `expected` from the C program.

### What this does not measure

Every program here is one small file that runs for a fraction of a second to a few
seconds. That flatters and penalises Java in ways a large program would not:

- **Start-up.** A JVM here loads one class of the program. A large application loads,
  verifies and initialises thousands before it does useful work, and runs its first
  seconds in the interpreter while the hot code is compiled: typically hundreds of
  milliseconds to several seconds, where a Nordvest or C binary starts in a few
  milliseconds whatever its size. Class-data sharing and ahead-of-time images reduce
  this. None of it is measured here.
- **Long runs.** In the other direction, a JVM that has run for minutes has compiled
  its hot paths with knowledge of how the program actually behaves, and its collector
  is far more developed than Nordvest's. Tests this short show little of either.
- **Memory.** The JVM's 40 MB floor is a fixed cost that matters less as a program
  grows; the Nordvest collector's pauses grow with the live heap, and no test here
  has a large one.

So the table compares the code the three compilers produce for small, hot loops. It
says little about how a large service or a short-lived command-line tool would compare.

## Results

Apple M2 Pro (10 cores), macOS, Apple Clang 21, OpenJDK 25, 2026-12-27. Best of three.

| Test | Implementation | Time | vs C | Memory |
|---|---|---:|---:|---:|
| binary_trees | C | 0.190 s | 1.00x | 5.7 MB |
|  | Java | 0.095 s | 0.50x | 197 MB |
|  | Nordvest | 0.200 s | 1.05x | 25 MB |
| bytecode_vm | C | 0.650 s | 1.00x | 1.7 MB |
|  | Java | 0.676 s | 1.04x | 40 MB |
|  | Nordvest | 0.693 s | 1.07x | 1.8 MB |
| channel_pipeline | C | 0.241 s | 1.00x | 1.7 MB |
|  | Java | 0.251 s | 1.04x | 93 MB |
|  | Nordvest | 0.289 s | 1.20x | 1.9 MB |
| dot_product | C | 0.261 s | 1.00x | 3.2 MB |
|  | Java | 0.300 s | 1.15x | 44 MB |
|  | Nordvest | 0.261 s | 1.00x | 3.3 MB |
|  | Nordvest (simd) | 0.138 s | 0.53x | 3.3 MB |
| fannkuch | C | 2.101 s | 1.00x | 1.7 MB |
|  | Java | 1.872 s | 0.89x | 41 MB |
|  | Nordvest | 1.999 s | 0.95x | 1.8 MB |
| generic_stack | C | 0.026 s | 1.00x | 11 MB |
|  | Java | 0.396 s | 15.28x | 673 MB |
|  | Nordvest | 0.238 s | 9.17x | 18 MB |
| interface_calls | C | 0.162 s | 1.00x | 1.7 MB |
|  | Java | 0.128 s | 0.79x | 42 MB |
|  | Nordvest | 0.091 s | 0.56x | 1.8 MB |
| lambda_pipeline | C | 0.154 s | 1.00x | 116 MB |
|  | Java | 0.160 s | 1.04x | 80 MB |
|  | Nordvest | 0.256 s | 1.66x | 208 MB |
| library_sort | C | 0.479 s | 1.00x | 40 MB |
|  | Java | 0.366 s | 0.76x | 82 MB |
|  | Nordvest | 0.131 s | 0.27x | 40 MB |
| mandelbrot | C | 1.086 s | 1.00x | 1.7 MB |
|  | Java | 1.062 s | 0.98x | 39 MB |
|  | Nordvest | 1.023 s | 0.94x | 1.8 MB |
|  | Nordvest (par) | 0.140 s | 0.13x | 2.0 MB |
|  | Nordvest (simd) | 0.319 s | 0.29x | 1.8 MB |
| matmul | C | 0.154 s | 1.00x | 25 MB |
|  | Java | 0.357 s | 2.33x | 66 MB |
|  | Nordvest | 0.158 s | 1.03x | 25 MB |
| mutex_counter | C | 0.285 s | 1.00x | 1.8 MB |
|  | Java | 0.328 s | 1.15x | 45 MB |
|  | Nordvest | 0.326 s | 1.14x | 1.9 MB |
| nbody | C | 0.715 s | 1.00x | 1.7 MB |
|  | Java | 0.988 s | 1.38x | 42 MB |
|  | Nordvest | 0.774 s | 1.08x | 1.8 MB |
| nqueens | C | 0.891 s | 1.00x | 1.7 MB |
|  | Java | 0.952 s | 1.07x | 39 MB |
|  | Nordvest | 0.904 s | 1.02x | 1.8 MB |
| parallel_mandelbrot | C | 0.541 s | 1.00x | 1.9 MB |
|  | Java | 0.607 s | 1.12x | 42 MB |
|  | Nordvest | 0.540 s | 1.00x | 2.1 MB |
| popcount | C | 0.462 s | 1.00x | 1.7 MB |
|  | Java | 1.034 s | 2.24x | 39 MB |
|  | Nordvest | 0.462 s | 1.00x | 1.8 MB |
|  | Nordvest (asm) | 0.463 s | 1.00x | 1.8 MB |
| quicksort | C | 0.335 s | 1.00x | 40 MB |
|  | Java | 0.429 s | 1.28x | 79 MB |
|  | Nordvest | 0.348 s | 1.04x | 40 MB |
| sieve | C | 0.127 s | 1.00x | 49 MB |
|  | Java | 0.198 s | 1.57x | 87 MB |
|  | Nordvest | 0.208 s | 1.64x | 16 MB |
| spectral_norm | C | 0.559 s | 1.00x | 1.8 MB |
|  | Java | 0.603 s | 1.08x | 42 MB |
|  | Nordvest | 0.553 s | 0.99x | 1.9 MB |
|  | Nordvest (par) | 0.082 s | 0.15x | 3.5 MB |
| struct_vectors | C | 0.104 s | 1.00x | 1.7 MB |
|  | Java | 0.256 s | 2.47x | 308 MB |
|  | Nordvest | 0.103 s | 1.00x | 1.8 MB |
| task_spawn | C | 0.227 s | 1.00x | 3.2 MB |
|  | Java | 0.079 s | 0.35x | 58 MB |
|  | Nordvest | 0.184 s | 0.81x | 8.4 MB |
| thread_ring | C | 0.766 s | 1.00x | 9.8 MB |
|  | Java | 2.402 s | 3.14x | 113 MB |
|  | Nordvest | 0.808 s | 1.05x | 11 MB |
| word_frequency | C | 0.228 s | 1.00x | 7.2 MB |
|  | Java | 0.200 s | 0.88x | 152 MB |
|  | Nordvest | 0.200 s | 0.88x | 30 MB |

Geometric means over the 23 tests, plain Nordvest programs only: Nordvest takes 1.07
times as long as C and 0.84 times as long as Java; Java takes 1.27 times as long as C.
Over the nineteen tests the suite had before 2026-12-27, Nordvest takes 0.97 times
as long as C (it was 1.02).

## On the graphics processor

Four tests of `gpu` expressions (ADR-007). The Nordvest program is timed twice: as it
runs on a Mac, with its kernels on the graphics processor, and with `NV_GPU=off`, which
runs the same kernels on all cores, as on a system without Metal. The C and Java programs
do the same arithmetic in single precision on all cores (`gpu_small` on one, which is
fastest for it), and all four print the same digits. Times are of the whole program,
including the 0.1 s or so that compiling the first kernel takes.

Apple M2 Pro (10 cores, 19 graphics cores), macOS, 2026-12-27. Best of three.

| Test | Implementation | Time | vs C | Memory |
|---|---|---:|---:|---:|
| gpu_heat | C | 0.531 s | 1.00x | 130 MB |
|  | Java | 1.211 s | 2.28x | 176 MB |
|  | Nordvest (gpu) | 0.353 s | 0.66x | 77 MB |
|  | Nordvest (gpu off) | 1.363 s | 2.57x | 262 MB |
| gpu_mandelbrot | C | 2.126 s | 1.00x | 66 MB |
|  | Java | 2.545 s | 1.20x | 106 MB |
|  | Nordvest (gpu) | 0.103 s | 0.05x | 13 MB |
|  | Nordvest (gpu off) | 2.243 s | 1.06x | 70 MB |
| gpu_nbody | C | 1.715 s | 1.00x | 3.3 MB |
|  | Java | 2.733 s | 1.59x | 48 MB |
|  | Nordvest (gpu) | 0.298 s | 0.17x | 14 MB |
|  | Nordvest (gpu off) | 2.547 s | 1.49x | 21 MB |
| gpu_small | C | 0.011 s | 1.00x | 1.7 MB |
|  | Java | 0.045 s | 4.14x | 39 MB |
|  | Nordvest (gpu) | 0.490 s | 45.47x | 14 MB |
|  | Nordvest (gpu off) | 0.074 s | 6.85x | 22 MB |

- **`gpu_mandelbrot`** (4096 × 4096 points, up to 2000 steps each) is what a graphics
  processor is for: much arithmetic for each element and no memory to speak of. 22 times
  faster than C on ten cores.
- **`gpu_nbody`** (32768 bodies, every pair, 10 steps: ten thousand million pulls) is
  6 times faster. Each thread reads the whole `Buffer<f32x4>` of bodies.
- **`gpu_heat`** (a 4096 × 4096 plate, 300 steps) is the middle: four reads and three
  additions a cell, so memory decides and the graphics processor is 1.4 times faster.
- **`gpu_small`** (a 64 × 64 plate, 3000 steps) is the case that loses, by a factor of
  fifty: starting a kernel costs about 0.2 ms and its work here takes four microseconds.
  Write `gpu` for hundreds of thousands of elements, not thousands.
- **With `NV_GPU=off` the kernels are 1.0 to 2.5 times slower than the C.** A read of a
  Buffer in a kernel notes a bad index rather than branching, which keeps Clang from
  vectorising `gpu_heat`, and each expression starts its threads anew (`PLAN.txt`, F30).

## What the numbers say

- **Arithmetic, calls and array loops are at or near C speed** (`nqueens`,
  `mandelbrot`, `bytecode_vm`, `fannkuch`, `spectral_norm`, `quicksort`). Array
  indexing is emitted in place with a bounds check.
- **Concurrency costs what it costs in C.** A task is a thread, so starting one is a
  `pthread_create`; Java's virtual threads are two to three times cheaper to start.
- **`matmul` runs at the speed of C.** The bounds checks of a counted loop that calls
  nothing are made once in front of it, which leaves Clang a loop it can vectorise.
- **`nbody` is within a tenth of C**, with each body a heap object. Every load and
  store says which word of an object, or which array's elements, it touches, so Clang
  keeps fields in registers across stores to other fields.
- **`popcount` uses `countOnes()`**, which is the processor's instruction, as
  `__builtin_popcountll` is in the C program. The `@asm` variant does the same by hand.
- **A `bool` in an array takes eight bytes**, as every element does, so `sieve` keeps
  its flags in a `BitSet` (`std.collections`), one bit each: 18 MB where a `[bool]`
  took 384 MB and twice the time. C and Java use a byte per flag here.
- **Allocating small objects costs about what `malloc` and `free` cost** in
  `binary_trees`, at four times the memory of C (25 MB; the same program used 917 MB
  before there was a collector). A nullable reference is the reference itself, so a
  tree node is one allocation. Java's collector is twice as fast at this, and uses
  eight times the memory.
- **A nullable number costs nothing where it is taken apart at once.** `for v in ch`,
  `if let`, `guard let` and `??` on a channel, a map or a sequence get the value
  without a box: `channel_pipeline` went from 19 MB to 2 MB. Stored in a variable or
  passed on, an `int?` is still a heap box.
- **`word_frequency` is ahead of C** (0.88 times; it was 1.5 times): the runtime writes
  an integer without `printf`, and a map keeps the hash of each key, so a probe compares
  two numbers before it compares two strings.
- **A struct costs what its fields cost** (`struct_vectors`, level with C; it was 19
  times slower). In a variable, a parameter and a result a struct is its fields, in
  registers (ADR-008). In an array it is still a box: see `PLAN.txt`, F50.
- **A call through an interface is faster than a C function pointer** where the
  program has few types it can be (`interface_calls`, 0.56 times): the type is tested
  and the method called directly, which lets Clang inline it.
- **A lambda written at the call is a loop** (`lambda_pipeline`, 1.7 times C; it was
  7 times). What is left is the array that each step of the chain makes, which C makes
  too but fills with vector instructions (F51).
- **`generic_stack` is 9 times a C loop that Clang turns into vector code**, at about
  2 ns for a push and a pop. The `pop() ?? 0` of a generic class allocates nothing;
  what it costs is that an array's length lives in memory (F52).
- **`÷` and `%` are emitted in place**, so a known divisor is a shift or a
  multiplication: `fannkuch` and `spectral_norm` went from 1.12 and 1.15 times C to
  0.95 and 0.99.
- **`par` and the vector types pay where Clang cannot do the work itself.**
  `mandelbrot` is seven times faster with `par` on ten cores. A loop with an exit
  that depends on the data (`mandelbrot`) or a sum of floats (`dot_product`) is not
  vectorised automatically; written with `f64x4` they are three times and twice as
  fast. A plain loop over arrays, as in `matmul`, needs no help.
