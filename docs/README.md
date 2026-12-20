# Nordvest documentation

How the language is implemented, and why it is the way it is. For an introduction to the language itself, start with the [README](../README.md).

| Document | Read it for |
|---|---|
| [Architecture](architecture.md) | The path from source text to a native binary: lexer, parser, elaborator, NIR, LLVM IR. How values are represented and what the emitter does for speed. |
| [Runtime](runtime.md) | The C runtime that every program links: the garbage collector, tasks and channels, the platform layer, and what portability rests on. |
| [Contracts and proofs](proofs.md) | `requires`, `ensures`, claims, models, and how `nv prove` turns them into Lean 4 theorems. |
| [The toolchain](toolchain.md) | Every `nv` command, the language server, the IntelliJ plugin and the Visual Studio Code extension. |
| [Building and testing](building.md) | Building from source, and the kinds of test and what each is for. |
| [Roadmap](roadmap.md) | The twelve milestones and where each stands. |
| [Influences](influences.md) | Where the ideas come from, and where Nordvest goes its own way. |

## The sources these are written from

These pages explain. The files below are the record, and win where the two disagree.

| File | Holds |
|---|---|
| [`IMPL.txt`](IMPL.txt) | What runs today, feature by feature. Each row is backed by a program that was run. |
| [`PLAN.txt`](PLAN.txt) | Goals, principles, portability rules, the roadmap in full, and the design decisions (D1 to D20). |
| [`EXAMPLE.txt`](EXAMPLE.txt) | The language as designed, by example. |
| [`language.md`](language.md), [`nv.peg`](nv.peg) | The prose specification and the grammar. |
| [`decisions/`](decisions/) | Decision records: memory, Unicode, the backend, proofs, coding agents. |
