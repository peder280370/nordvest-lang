# ADR-009 — `nv` is the build tool: packages, versions from git, a lock, and checkouts

**Status**: Accepted; implemented on macOS and Linux.
**Date**: 2026-12-19 to 2026-12-27

## Context

A program outside this repository needs a way to be split into packages, to depend on packages
that others wrote, and to build the same on every machine. The compiler already knows the
dependency graph from the imports, caches what it compiled, and builds C through `@c`,
`@include` and `@extern(lib:)`.

## Decision

**`nv.pkg` is the only input, and it is declarative.** Keys and values, with no rules, scripts,
phases or plugins. A Makefile would have nothing to describe, and a file without logic can be
rewritten by `nv pkg add`, the language server and a coding agent. Given up: a way to generate
code or run a step of one's own during a build, to be added when a real program needs it.

**The layout is fixed.** Sources are in `src/`, as in Cargo, Zig and Gleam, and a module is named
`<package>.<path from src/>`, so a file is imported by the same name from inside the package and
from outside. The package's name is the `name` of `nv.pkg`, never the directory's. `tests/` is
outside the module tree: a test imports the package by name and a helper beside it as a file.
Sources beside `nv.pkg` were tried first; they mixed with the README, the tests and the built
binary, and `tests/build.nv` became a module that a dependent could import. There is no key to
change the layout. A package with `entry` is a program, one without is a library.

**Versions are stated in `nv.pkg` and never in an import.** A version belongs to the program;
written in each file, two files would come to disagree. Numbers follow Semantic Versioning
2.0.0, and a new major version is a new package name. The library has no version of its own: it
travels in the compiler and is versioned with it (`nv = "…"` in `nv.pkg` is the oldest compiler a
package builds with, and `@since` on a library declaration is checked against it).

**A requirement is a minimum, and the build takes the highest minimum** that any package in the
graph asks for (minimal version selection, as Go does). The result is the same on every machine
and needs no solver.

**Packages come from git by tag; there is no registry.** A dependency is a directory, however it
arrives, and its line is the same for source and for a compiled package:
`name = { path = "…" }` or `name = { git = "<url>", version = "1.2.0", dir = "<path>" }`. The tag
of version 1.2.0 is `v1.2.0`, or `<dir>/v1.2.0` for a package in a directory of a repository
that holds several. Fetching is the `git` command's, so any host works and the credentials are
the user's own; none is ever in `nv.pkg`. A dependency by path that stays inside a fetched
repository is read at the same commit; one that leaves it is an error. One name is one package
in a build: the same name from two sources is an error unless the two trees have the same hash.

**`nv.lock` records what was chosen and verifies it**: a row for each package of the graph with
its version, source, commit, the SHA-256 of its file tree (the sorted paths and their bytes, so
a checkout and an archive agree) and licence. A tag can be moved, and the whole list is nowhere
else. A build that does not agree with the lock fails until `nv pkg install` has written it
again. Reading a package never touches the network; only `nv pkg install` does.

**Licences are visible.** Packages are linked statically ([ADR-010](ADR-010-compiled-packages.md)),
so the licence of every package reaches the program: `license` in `nv.pkg` is an SPDX
identifier, `nv pkg licenses` lists the graph's, and the rows of `nv.lock` are carried in the
built program (`nv pkg list --of <binary>`).

**`nv.local` names checkouts to build from in place of releases.** A package names its
dependencies once, as they are released; the file `nv.local` beside its `nv.pkg` holds lines
such as `flate = { path = "../flate" }`. A line stands for its package wherever the build asks
for it, also in the `nv.pkg` of a dependency. A line whose directory holds no package is passed
over, so the file can be kept with the sources and a machine without the checkout builds the
release. Only the `nv.local` of the package being built is read. `nv.lock` knows nothing of the
file; `--released` builds without it, and `nv pkg install` and `nv pkg dist` never read it. A
build that uses a checkout says so on standard error, each time. A checkout must be the package
of that name and no older than the least version asked for, and a line for a name the build
does not have is an error. One thing install takes from the file: a checkout may depend on a
package that its release did not, and that one is fetched and locked.

## Considered and declined

- **A version in the import** (`import std.concurrent:1.0.2+`): the library cannot be chosen
  apart from the compiler, and `+` already means build metadata in Semantic Versioning.
- **Version ranges with a solver**, as Cargo and npm have: more machinery, and a lock file to
  get back the reproducibility that minimums give for nothing.
- **`name = "1.2.0"` alone**: without a registry it names no place.
- **Profiles** (develop and release sections in `nv.pkg`, as Maven has) instead of `nv.local`:
  two graphs to resolve and lock, of which the one that ships is the one least built; and where
  a checkout is, is a fact about a machine and not about the package.
- **A `path` beside the `git` on the line of `nv.pkg`** (Cargo): it reaches only the packages a
  package names itself, and a program that works on a library two steps away must replace it
  too. The precedents for `nv.local` are `go.work`, Dart's `pubspec_overrides.yaml`, Cargo's
  `[patch]` and Gradle's composite builds.

## Not built

- How a package states the C libraries it links.
- Whether a single file without `nv.pkg` may name its dependencies in a comment at its top.
- A check that a checkout's public declarations are still those of the release: a program can
  come to need what is not released yet and learn it only from `--released`.
- `@deprecated`. It is only useful as a warning, and the compiler has errors and nothing else
  ([ADR-006](ADR-006-coding-agents.md) has one error model); whether it gets warnings is a
  decision of its own.
- A bundled Java runtime or a native image, so that Java is not a prerequisite of an installed
  `nv`. OCI registries as a source of packages.
