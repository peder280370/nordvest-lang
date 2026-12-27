# ADR-010 — A package can be handed over compiled: LLVM text beside an interface in Nordvest

**Status**: Accepted; implemented on macOS and Linux.
**Date**: 2026-12-21

## Context

A company that has written a library must be able to sell its use without handing over the
source, so distribution as source from git ([ADR-009](ADR-009-packages-and-versions.md)) cannot
be the only way. Wanted: a package in compiled form, with an interface that says what it
exports. Generics are erased, so a generic function can be shipped compiled; that is what makes
this feasible here and not in Rust. The nearest model is Swift: a binary framework with a
textual interface file.

## Decision

**The code of a compiled package is the emitter's LLVM text**, not object code for each
platform: one file, `code/any.ll`, that the client's Clang compiles as it compiles the program.
The text names no target, the client keeps its own optimisation level and processor, and a
vendor builds on one machine. A package that uses `@asm` or `@if` gets a file for each target
instead. The text is not run through LLVM's optimiser before it ships. The risk is that LLVM
text carries no promise between versions; every build already rests on it, and a vendor can emit
again. It is easier to read back than machine code: enough for "no source handed over", not
against reverse engineering.

**What is fixed in that text has a number, the ABI** (`Package.ABI`): object headers, arrays,
how a `T?` is represented, the naming of symbols, the runtime's functions. It is written into
the package, and `nv` refuses one it does not fit. There is no promise that it stays.

**The interface is Nordvest source in a file type of its own, `.nvi`**, one for each module, as
Swift has `.swiftinterface`, OCaml `.mli`, TypeScript `.d.ts` and Python `.pyi`. No syntax was
added: a body is `todo()`, and the extension is what tells the compiler that the body is in the
package's code. So the formatter, the outline, hover, completion and both editor plugins read
an interface as they read a source file, and the doc comments and contracts are the source's
own.

- A function, method, property, subscript or constructor declared in a `.nvi` file is never
  elaborated: it is called by its symbol, with the calling convention of the language.
- A type lists every slot of its objects, in order, because the program lays an object out as
  the package did. A field that is not public is `let _p<slot>: int|float|bool|any`, which says
  how wide it is and nothing else (as in a .NET reference assembly). Every field is one word and
  the collector needs no map, so a client needs no more.
- A type that is not public is in the interface as `pub(pkg)`, without constructor or members,
  since a public declaration may name it.
- What the source leaves to inference is written out: the type of a public global, of a field,
  of a result.
- `nv pkg dist` compiles a program against each interface it wrote before it reports success.

**Which checks run.** The `requires` of an exported declaration are in the interface. The checks
inside the library are the vendor's: `nv pkg dist` keeps `requires` (the default), leaves all
out (`--contracts none`), or ships both and the client's `--release` chooses. Where the package
was built with none, the program checks the `requires` of each function and constructor it
calls, in a function of its own, so the vendor's inner loop checks nothing and a caller's
mistake is still caught. `nv prove` reads contracts and never checks, so it is untouched: it
reasons from `ensures result == …` in the interface and lists the function as trusted.

**A compiled package records the exact version and interface hash of each dependency it was
built against**, and a build with any other is refused, since the layouts of the other package
are in its code. Minimal version selection is free only among source packages.

**Several packages travel in one zip**, a directory for each and an index, deterministic (the
same source gives the same bytes). `--sign` writes an Ed25519 signature beside it, and a
dependency names the zip by `url` with the public `key`; `nv.lock` keeps its SHA-256.

**Nordvest packages are linked statically, always.** One runtime and one heap in a process,
which two shared libraries with a runtime each would break; no binary interface to keep for
ever; one file to ship. A shared library stays what it is, foreign C through `@extern(lib:)`.
The price is that the licence of every package reaches the program, which is why `nv.lock` and
`nv pkg licenses` name them all.

**Selling a library is outside the compiler and `nv pkg`.** Who may fetch a package is for the
git host or the URL to say, by the user's credentials; whether it is the vendor's is the hash
and the signature; a licence checked when the program runs is the library's own code (a signed
token, JWT with Ed25519, is the form to recommend). `Ed25519.verify` in `std.crypto` exists for
that: verification only, since the private key is never in a program.

## Considered and declined

- **Object code for each platform**: a vendor would need every target's toolchain, and the
  client's flags would no longer apply.
- **Declarations without bodies** as the interface syntax: a second grammar for properties,
  setters and subscripts, in the parser, the formatter and two editors.
- **A binary interface file**: nothing to read, hover or prove from.
- **C in a package as objects for each target**: it would need a C toolchain for every target
  on the vendor's machine. The C travels as source, so a vendor who must hide it keeps it out
  of `@c` blocks.
- **A zip that a key decrypts**: once open it is open, and one leaked key opens it for all.
- **A licence server asked during a build**: the compiler is open and can be changed, and the
  build would need the network.

## What was measured

The module of a program of three packages, split into four and linked, printed what the one
module prints. Without inlining across packages a call for each pixel was 10% slower and
nothing else measurably so; `-flto` took it back, and an optimised build links with it. The
object of each code file is kept in the per-user cache, so only the first build pays for it.

## Not built

- A class of a compiled package cannot be extended (error `closed-class`), as a class is in
  Swift unless it is `open`: the package calls its methods directly. It stays so unless it
  proves too narrow; then a word on the class that makes its calls dynamic, which is a language
  decision.
- `nv pkg dist` does not yet say which public pure functions lack `ensures result == …` and so
  cannot be reasoned about.
- `todo()` in an interface reads as "not written yet"; a word of its own would read better.
- A registry, version ranges for a zip, revoking of keys: the key on the line is the trust, as
  a pinned key is anywhere else.
