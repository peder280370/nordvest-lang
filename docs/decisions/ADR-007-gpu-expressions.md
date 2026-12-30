# ADR-007 — `gpu` is a word after a collection, and `Buffer<T>` is the memory it works on

**Status**: Accepted; implemented on macOS (Metal). Elsewhere the same programs run on the CPU.
**Date**: 2026-12-26
**Replaces**: the `@gpu` annotations of the first design, and the portability rule "GPU code targets SPIR-V"

## Context

The design on record marked functions with `@gpu`, blocks with `@gpu(block)` and variables with
`@gpu.local`, moved data with `.toGPU()` and `.toCPU()`, and was to be compiled to SPIR-V. None of
it was built. Three things were wrong with it:

- **A marked function says nothing about what is parallel.** A kernel is a loop body run for every
  index at once. The language already writes that loop: a comprehension, `∑`, `∀`. And it already
  has a word for "all at once" in exactly that place, `par`.
- **SPIR-V is portable on paper.** A program still needs a Vulkan loader, a driver, a device and a
  queue on each system, and macOS has none of them. It would have been the largest dependency of
  the runtime for a feature that few programs use.
- **Transfers were the programmer's job.** On a machine where the processor and the graphics
  processor share memory there is nothing to transfer.

The use is narrow: arithmetic on millions of numbers, where a graphics processor is ten to a
hundred times faster. A program that uses it must still run everywhere.

## Decision

1. **`gpu` stands where `par` stands**: after the last interval of a comprehension, and after the
   interval of `∑`, `∏`, `∀` or `∃`.

   ```
   let picture = [escape(x, y) for y ∈ [0, h[ for x ∈ [0, w[ gpu]     // a Buffer<i32>
   let inside  = ∑ i ∈ [0, w * h[ gpu: if picture[i] == LIMIT then 1 else 0
   ```

   The expression is the kernel. The functions it calls go with it; nothing is annotated. `gpu` is
   a contextual word, and `@gpu` is an error whose fix removes it.

2. **Inside a `gpu` expression a `float` has 32 bits.** That is what graphics processors compute
   with (Metal has no 64-bit float). `int` stays 64 bits and wraps as it does everywhere.

3. **`Buffer<T>`** (`f32`, `i32`, `f32x4`) is what a `gpu` comprehension gives and what a kernel
   may read. It is memory in whole pages that the device uses where it lies: nothing is copied in
   or out. `Buffer<f32>(n)`, `Buffer.from(array)`, `b[i]`, `b[i] = v`, `b.length`, `b.toArray()`.
   An ordinary array cannot be read in a kernel, and the error says `Buffer.from(xs)`.

4. **Metal on macOS, the CPU everywhere else.** Each kernel is written twice from one translation:
   as Metal source, compiled when it first runs, and as a C function (its *twin*) that the runtime
   runs on all cores. Where there is no Metal, where it refuses a kernel, or with `NV_GPU=off`, the
   twin runs. A program never asks which.

5. **The two give the same answer.** Both are compiled without fused multiply-add, so arithmetic
   is IEEE single precision on both, and the conformance programs compare them. The functions of
   the maths library (`sin`, `exp`, …) may differ in the last digit.

6. **A kernel cannot panic where it runs.** An index out of range, a division of whole numbers by
   zero, a value that does not fit an `i32` and a failed `assert` or contract set a flag, the
   thread carries on with a zero, and the panic is raised when the kernel has finished.

## What a kernel may contain

Numbers, bools and vectors of four floats, and structs whose fields are numbers, bools or such
structs (made, passed, returned and changed as values, which is how a function gives two answers);
`if`, `while`, `for` over an interval, `∑ ∏ ∀ ∃` over
an interval; calls of functions of the program that keep to the same rules; reads of `Buffer`s,
of `let` and `var` of the enclosing function and of globals that are numbers. Not: strings,
arrays, objects of classes, a struct from outside the kernel, closures, recursion, generic functions, I/O, assignment to anything outside.
Each refusal is the error `gpu`, which names the construct and the line.

## Measured

Apple M2 Pro (10 cores, 19 graphics cores), `tests/performance/gpu_*`, best of three, whole
program including compiling the kernel. C and Java use single precision on all cores.

| Test | C, all cores | `gpu` | `NV_GPU=off` |
|---|---:|---:|---:|
| `gpu_mandelbrot` 4096², 2000 steps | 2.39 s | 0.11 s | 2.47 s |
| `gpu_nbody` 32768 bodies, 10 steps | 1.80 s | 0.31 s | 2.64 s |
| `gpu_heat` 4096², 300 steps | 0.61 s | 0.45 s | 1.53 s |
| `gpu_small` 64², 3000 steps | 0.011 s | 0.57 s | 0.051 s |

The last row is the rule for when not to write `gpu`: starting a kernel costs about 0.2 ms, so
an expression over a few thousand cheap elements loses by a factor of fifty.

## Consequences

- No Xcode is needed: Metal compiles source at run time, about 100 ms for the first kernel of a
  program and a few milliseconds after the system has cached it.
- A program with a `gpu` expression links Metal on macOS; one without links nothing more.
- Linux and Windows get no speed from `gpu` beyond what `par` gives (the conformance programs
  pass on Linux x86_64 with their kernels on the CPU). A second back end (Vulkan,
  WebGPU) would be a new function behind `NvKernel.backend` and a second printer of the same
  translation, with no change to the language.
- The overflow check does not reach into kernels: `+ - *` on `int` wrap there in every build.

## Not built

- A kernel in a compiled package (`nv pkg dist`) has not been tried.
- Buffers of other element types (`f32x2`, `i64`, structs).
- `min` and `max` as reductions; a reduction that gives a vector.
- What was found and left is under [known limits](../status.md#known-limits).
