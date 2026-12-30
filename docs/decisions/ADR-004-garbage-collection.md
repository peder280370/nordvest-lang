# ADR-004 — Memory is reclaimed by a tracing collector

**Status**: Accepted
**Date**: 2026-12-17
**Supersedes**: ADR-001

## Context

ADR-001 chose atomic reference counting and ruled out a garbage collector because of
its pauses. Reference counting was never implemented: object headers carried a count,
the compiler emitted nothing to change it, and programs never freed memory. A
benchmark that builds two million small objects used 917 MB where C used 6 MB.

Implementing ADR-001 meant emitting retain and release around every expression the
compiler handles, and fixing who owns what in each of about 250 runtime functions. An
error in either is a use-after-free, not a leak. Cycles would still leak, and atomic
counts cost time in exactly the loops that the benchmarks showed to be at C speed.

## Decision

Memory is reclaimed by a conservative, non-moving, stop-the-world mark-and-sweep
collector in the C runtime (`nv_gc.c`).

- **Conservative.** Any word in a stack, a register, a global or a block that looks
  like an address inside a block keeps that block alive. The compiler tells the
  collector nothing, and runtime C code holds objects in ordinary local variables.
- **Non-moving.** An object keeps its address, so `ptr<T>`, `@c` blocks and C
  libraries can hold on to one.
- **Stop-the-world.** A collection runs inside an allocation, with the other threads
  suspended by the platform layer (a signal on POSIX, `SuspendThread` on Windows).

A cycle is collected like anything else, so no word is needed to break one. `unowned`
has left the language, and `weak` on a field says only that the field is a way back
and no part of the object's value
([ADR-012](ADR-012-language-choices.md)); it is an ordinary reference.

## Consequences

- Programs free memory, cycles included, with no cost per pointer operation.
- There are pauses, and they grow with the amount of live data. ADR-001's goal of no
  pauses is given up.
- Destruction is not deterministic. A resource that must be released at a known
  point is released with `defer`, not by dropping the last reference.
- An integer that happens to equal a heap address keeps a block alive. This is rare
  and costs memory, never correctness.
- Memory the collector does not know (obtained with `malloc` through `@extern` or in
  a `@c` block) is not scanned: an object referenced only from there can be freed.
- The count in the object header is unused.

## Alternatives

Reference counting as in ADR-001: deterministic and without pauses, at the cost
described above. It can still replace the collector later; nothing in the language
depends on which of the two is used.
