# Runtime

Every Nordvest program is linked with a runtime written in C11. It holds the heap and its collector, strings, arrays and maps, tasks and channels, and the functions that the standard library is built on. The runtime source travels inside the compiler; the first build compiles it into a per-user cache directory, and each program after that links against the cached objects.

## Layers

```mermaid
flowchart TD
    prog["Your program"] --> stdlib
    stdlib["<b>Standard library</b>, in Nordvest<br/>File · Path · Regex · Json · Stack · Queue · Set · …"] -->|"@extern"| core
    prog --> core
    subgraph rt["C runtime (C11, standard library only)"]
        core["nv_core.c · nv_std.c<br/>strings, arrays, maps, printing, dispatch"]
        conc["nv_conc.c<br/>tasks, channels, select, par, generators"]
        libc["nv_lib.c · nv_regex.c<br/>files, time, processes, JSON, hashes, regular expressions"]
        gc["nv_gc.c<br/>the heap and its collector"]
    end
    core --> gc
    conc --> gc
    libc --> gc
    rt --> plat["<b>nv_platform.h</b>"]
    plat --> posix["nv_platform_posix.c<br/>macOS, Linux"]
    plat --> win["nv_platform_win32.c<br/>Windows"]
```

| File | Holds |
|---|---|
| `nv_gc.c` | Allocation and the collector |
| `nv_core.c` | Strings, arrays, maps, boxes, results, printing, dynamic dispatch |
| `nv_std.c` | String and array methods, the test runner, generation and shrinking for claims |
| `nv_conc.c` | Tasks, channels, `select`, `par`, generators |
| `nv_lib.c` | Files, paths, processes, clocks, random numbers, hashes, JSON, logging, formatting |
| `nv_regex.c` | A backtracking regular expression engine |
| `nv_bignum.c` | Whole numbers of any size (`std.bignum`) |
| `nv_deflate.c` | DEFLATE, both ways, whole or a piece at a time (`std.archive`) |
| `nv_unicode.c` | Normal forms, case folding, categories and grapheme clusters over the tables of `nv_unicode_tables.h`, which are generated (`std.unicode`) |

**The library is Nordvest source.** The modules in `stdlib/std/` are classes and functions written in the language, over `@extern` declarations of runtime functions. A module is loaded on `import std.x`, or when a program first uses a name the module defines, and a library function's body is compiled only if it is called.

## Memory

Memory is reclaimed by a garbage collector in the runtime ([ADR-004](decisions/ADR-004-garbage-collection.md)). Three words describe it.

**Conservative.** Any word in a stack, a register, a global or a heap block that looks like an address inside a block keeps that block alive. The compiler tells the collector nothing except where the program's globals are, and runtime C code holds objects in ordinary local variables.

**Non-moving.** An object keeps its address for life, so a `ptr<T>`, an `@c` block or a C library can hold on to one.

**Stop-the-world.** A collection runs inside an allocation, with every other task suspended.

```mermaid
sequenceDiagram
    participant A as Task A
    participant GC as Collector
    participant B as Task B
    A->>GC: allocate (the heap has grown enough)
    GC->>B: suspend (a signal on POSIX, SuspendThread on Windows)
    Note over GC: Mark: from stacks, registers and globals,<br/>follow every word that looks like an address
    Note over GC: Sweep: free the blocks that were not reached,<br/>run finalisers of tasks and channels
    GC->>B: resume
    GC-->>A: the new block
```

Small blocks live in 64 KiB spans, grouped by size, and each thread allocates from spans of its own without taking a lock.

What follows for a program:

- Cycles are collected like anything else. A `weak` field is an ordinary reference: the word says that it is no part of the object's value (the descriptor names it `$weak.<name>`, and printing, equality, comparison and hashing pass it by).
- There are pauses, and they grow with the amount of live data.
- Nothing runs when an object is reclaimed. A resource that must be released at a known point is released with `defer`.
- Memory from `malloc`, through `@extern` or in an `@c` block, is not scanned. Keep a Nordvest variable pointing at any object that C code still uses.

Three environment variables control a running program: `NV_GC=off` disables collection, `NV_GC=stress` collects at every allocation (the runtime's tests run this way), and `NV_GC_STATS=1` prints what the collector did.

This replaced the reference counting that [ADR-001](decisions/ADR-001-memory-management.md) chose and that was never implemented. Nothing in the language depends on which of the two is used.

## Concurrency

A task is an operating-system thread. `spawn f()` starts one and returns a `Task<T>`; `.wait()` joins it and gives its result. A `parallel` block returns when every task spawned inside it has finished. `par` after the collection of a `for`, a comprehension or a quantifier runs its iterations across cores and keeps the order of the results.

```mermaid
flowchart LR
    main["main task"] -->|"spawn produce(ch)"| p["producer"]
    main -->|"spawn consume(ch)"| c["consumer"]
    p -->|"ch.send(v)"| ch[("Channel&lt;T&gt;<br/>bounded buffer")]
    ch -->|"ch.receive() → T?"| c
    c -->|"task.wait()"| main
```

Channels are typed and have a buffer of a given size. `receive()` gives `T?`: `nil` once the channel is closed and empty. `select` takes from whichever channel has a value, with `after 50ms:` and `default:` arms. `Mutex` and `WaitGroup` are in `std.concurrent`.

Because a waiting call blocks its task and nothing else, functions are not split into synchronous and asynchronous kinds.

One part is simpler than it could be: there is no thread pool, so starting a task costs what starting a thread costs. A function that uses `yield` starts no thread. It is compiled as a state machine (an LLVM coroutine) whose frame is a block of the collected heap, and the runtime resumes it for each element; `map`, `filter`, `take` and the other methods of a sequence are small objects that pull from one another.

## Portability

The targets are macOS and Linux on x86_64 and arm64; Windows is deferred, a later addition whose steps are listed in [ADR-011](decisions/ADR-011-windows-deferred.md). These rules keep it and other systems possible:

1. The compiler is a JVM program with no native dependencies.
2. Code generation is LLVM IR and a target triple.
3. The only external tool is Clang, which exists on all three systems.
4. The runtime is C11 and uses the C standard library. Files, clocks, threads, processes and sockets go through one header, `nv_platform.h`, with one implementation file per system. Nothing outside those two files includes a system header.
5. The runtime core depends on nothing that only POSIX has. The regular expression engine is the runtime's own for that reason: Windows has no `<regex.h>`.
6. The compiler never assumes a path separator, an executable suffix or a line ending.
7. A function with an `@asm` block also has a plain Nordvest body, for other architectures.
8. GPU code is an expression that also runs on the CPU. A `gpu` expression is compiled for the one graphics API a system has (Metal on macOS) and as plain C, and the runtime picks; no program depends on a graphics processor ([ADR-007](decisions/ADR-007-gpu-expressions.md)).

What a program prints is held by the C library, which writes a line to a terminal as it ends and waits for some kilobytes where the output is a pipe or a file. So that the lines of a long run under `tee`, or of a server whose output is a log file, can be read while it runs, the platform layer writes out what is held within a tenth of a second (`nv_plat_out_written`: a thread of its own, woken by the first write after a flush). A flush for each line was measured and declined: two million lines took 0.95 s into a pipe and 3.8 s into a file, against 0.21 s and 0.24 s, which is what they take now. `flush()` of std.log writes out at once, and a program that ends or panics loses nothing.

`nv_platform_win32.c` is written and compiles with the MinGW headers; none of it has run. It is kept in step: a new `nv_plat_…` function is written in both platform files.

| Platform | Status |
|---|---|
| macOS arm64 | Developed and measured here |
| Linux arm64 and x86_64 | The conformance programs pass; x86_64 is in CI |
| Windows | Deferred ([ADR-011](decisions/ADR-011-windows-deferred.md)). The runtime compiles for x86_64 with the MinGW headers. No program has been linked or run. |

[Status](status.md#platforms) has the dates and counts of each measurement.
