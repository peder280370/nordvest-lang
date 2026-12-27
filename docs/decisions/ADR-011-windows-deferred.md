# ADR-011 — Windows is deferred

**Status**: Accepted.
**Date**: 2026-12-27

## Context

Nordvest is meant to be portable: one compiler and one runtime source for macOS and Linux on
x86_64 and arm64, written so that Windows can follow. Nothing has been linked or run on Windows.
There is no Windows machine here; the ways to stand one in on a Mac (MinGW with Wine, a virtual
machine) are installations not wanted on it; and the one honest measure, a `windows-latest` job
in CI, would need many runs to get through its first failures, on a free tier.

## Decision

Windows is a later addition, not pending work. No part of the roadmap waits for it, and "not run
on Windows" is not listed as a gap of each feature.

What stays, none of it claimed to work:

- The portability rules ([Runtime](../runtime.md#portability)), which keep it and any other
  system possible.
- `nv_platform_win32.c`, kept in step with the POSIX file: a new `nv_plat_…` function is written
  in both. It compiles for x86_64 with the MinGW headers.
- `nv.cmd` in the release archive, the `windows` value of `@if(platform == …)`, and the Windows
  code files that `nv pkg dist` writes.

## What it takes

In the order it would be done:

1. **Somewhere to run it.** A Windows machine or virtual machine for the first weeks, since each
   failure is a round trip, and then a `windows-latest` job started by hand
   (`workflow_dispatch`), not by every push. The measure is Clang's default target there (MSVC's
   linker and C library), not MinGW.
2. **`Toolchain.kt`**: the triple, the `.exe` suffix, finding Clang, the system libraries to
   link, the per-user cache under `%LOCALAPPDATA%`, and compiling the C companion of `@c`
   blocks.
3. **`nv_platform_win32.c` run for the first time**: files, clocks, processes, threads,
   thread-local storage. The collector there suspends threads and reads their registers and
   stacks, and that has never executed: run everything under `NV_GC=stress` with several tasks
   before believing it.
4. **What the IR assumes**: coroutines (`yield`), the thread-local `nv_trace_top`, `-flto` for
   compiled packages, CodeView debug information for `-g`, and `@asm` under the Windows calling
   convention.
5. **Text**: `\r\n` in what programs print and read, the console in UTF-8, arguments and file
   names that arrive as UTF-16, path separators in every test that compares a path.
6. **The scripts**: `tests/conformance/run.sh`, `examples/run.sh`, `tests/install/run.sh` and
   `tests/packages/run.sh` are shell. Either they run under the Git Bash of the runner, or they
   become tasks of the build. Then `nv.cmd`, which has never been run.
7. **Packages**: `git` and the zip fetch (`~/.netrc` has another place there), and linking the
   Windows code files of a compiled package, which today are compiled and no more.
8. **The debugger** (`lldb-dap` and `nv_lldb.py`) and the two editor extensions on Windows.
9. Only then does [Status](../status.md) get its Windows row, and the README its line.

`gpu` needs nothing: the kernels run on the cores there.

## Open

Nothing. `std.net` came after this record, and its Winsock half (`nv_plat_net_…` in
`nv_platform_win32.c`, linked with `ws2_32`) is written unrun like the rest of that file. TLS
([ADR-013](ADR-013-tls.md)) came later still: Mbed TLS is written for Windows, but the mutexes it needs
there (`MBEDTLS_THREADING_ALT` over `nv_plat_mutex_…`) are not supplied, and `nv_plat_random` and
`nv_plat_exe_path` are written unrun.
