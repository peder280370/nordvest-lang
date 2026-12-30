# Nordvest documentation

How the language is implemented, and why it is the way it is. For an introduction to the language itself, start with the [README](../README.md).

| Document | Read it for |
|---|---|
| [Architecture](architecture.md) | The path from source text to a native binary: lexer, parser, elaborator, NIR, LLVM IR. How values are represented and what the emitter does for speed. |
| [Runtime](runtime.md) | The C runtime that every program links: the garbage collector, tasks and channels, the platform layer, and what portability rests on. |
| [Contracts and proofs](proofs.md) | `requires`, `ensures`, claims, models, and how `nv prove` turns them into Lean 4 theorems. |
| [The toolchain](toolchain.md) | Every `nv` command, the language server, the IntelliJ plugin and the Visual Studio Code extension. |
| [Building and testing](building.md) | Building from source, and the kinds of test and what each is for. |
| [Status](status.md) | What runs today, feature by feature, each row backed by a program that was run; the platforms; the known limits. |
| [Roadmap](roadmap.md) | What is still to be built: the planned library modules, tooling, proofs. Its open findings and open questions are kept empty. |
| [Influences](influences.md) | Where the ideas come from, and where Nordvest goes its own way. |

## Goals

Nordvest is an exploration of language design and implementation, not a product. It should be:

| | |
|---|---|
| Mathematical | `∀ ∃ ∑ ∏ ∈` and interval notation are grammar, not library. Code that implements mathematics should look like the mathematics. |
| Compact | Indentation-based, expression-oriented, little ceremony. |
| Safe | No null dereferences, exhaustive matching, errors as values, contracts that are checked, tested and proved. |
| Fast | Native code and value types; on the benchmarks of [`tests/performance/`](../tests/performance/) level with C. |
| Open below | Inline assembly, SIMD, `gpu` expressions and C are part of the language, used only where needed. |
| Portable | One compiler and one runtime source for macOS and Linux on x86_64 and arm64, written so that Windows can follow ([Runtime](runtime.md#portability)). |
| One tool | `nv` compiles, runs, tests, formats, documents, proves and manages packages. |

The principles that the choices follow from are in [Influences](influences.md#the-principles-behind-the-choices), and what Nordvest is not aiming for in the [Roadmap](roadmap.md#what-nordvest-is-not-aiming-for).

## The record

These pages explain. The files below are the record, and win where the two disagree.

| File | Holds |
|---|---|
| [`status.md`](status.md) | What runs today. Its tables are read by `nv example`, and its counts are the only copy. |
| [`language.md`](language.md), [`nv.peg`](nv.peg) | The prose specification and the grammar: the language as designed, of which [Status](status.md) says what runs. |
| [`decisions/`](decisions/) | Decision records: memory, Unicode, the backend, proofs, coding agents, `gpu`, structs, packages, compiled packages, Windows, and the smaller choices of the language with what was declined. |
