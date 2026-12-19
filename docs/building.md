# Building and testing

## Prerequisites

| Tool | Version | Needed for |
|---|---|---|
| JDK | 21 | Building with Gradle. `./nv` itself runs on any Java 21 or newer. |
| Clang | LLVM 15 or newer | Linking programs. It must be on `PATH`. |
| Git | | |
| Lean, through `elan` | Pinned in `tests/proofs/lean-toolchain` | Only `nv prove` and its tests |

The Gradle wrapper fetches everything else.

## Build

```bash
git clone https://github.com/peder280370/nordvest-lang.git
cd nordvest-lang

./gradlew build            # compile everything and run the unit tests
./gradlew :tools:fatJar    # build tools/build/libs/nv.jar, which ./nv runs

./nv run examples/hello.nv
```

Three things to know:

- **Gradle needs to find a JDK 21.** The wrapper is Gradle 9.4.1, which starts on newer JDKs, but the build pins a Java 21 toolchain and downloads none. If Gradle says that no Java 21 installation matches, set `JAVA_HOME` to a JDK 21 when running `./gradlew`.
- **Rebuild the JAR after changing the compiler, the C runtime or `stdlib/std/`.** `./nv` runs the fat JAR, and the runtime and the library travel inside it. `./gradlew build` does not build it.
- **Caches key on the compiler build.** Generated IR is cached in `./.nv-cache/`, and the compiled runtime in a per-user cache directory (`~/Library/Caches/nordvest`, `$XDG_CACHE_HOME/nordvest` or `%LOCALAPPDATA%\nordvest`). Both are rebuilt when the JAR changes. If a result looks stale anyway, delete `.nv-cache`.

```mermaid
flowchart LR
    src["compiler/ · tools/<br/>C runtime · stdlib/std/"] -->|"./gradlew :tools:fatJar"| jar["nv.jar"]
    jar --> nv["./nv"]
    nv -->|"first run with this JAR"| rt["runtime objects<br/>per-user cache"]
    nv -->|"each program"| ir[".nv-cache/ IR"]
    rt --> clang["clang"]
    ir --> clang
    clang --> bin["binary"]
```

## Tests

The measure of progress is the conformance suite: a feature is done when its program prints the right output. Parsing and type-checking alone is not done.

| Kind | Where | Run with | What it shows |
|---|---|---|---|
| Conformance programs | `tests/conformance/` | `tests/conformance/run.sh` | One small program per feature, each compared with its `.expected` output. 133 of 133 pass. |
| Unit tests | `tests/unit/` | `./gradlew build` | JUnit tests of the lexer, parser, elaborator, emitter, runtime, formatter, language server, editor support and CLI. 1173 pass. |
| Examples | `examples/` | `examples/run.sh` | Every example runs; where an `.expected` file exists the output is compared. 27 of 27 pass. |
| Proofs | `tests/proofs/` | `LeanProofTest` in the build; `tests/proofs/run.sh` | `nv prove` proves every contract in `cases/` and fails on those in `unproved/`. Skipped without Lean. |
| Benchmarks | `tests/performance/` | `tests/performance/run.py` | Nineteen problems timed in Nordvest, C and Java. Not part of the build or CI. |

```bash
./gradlew :tests:test --tests 'nv.tests.ParserTest'             # one test class
./gradlew :tests:test --tests 'nv.tests.ParserTest.some name'   # one test
NV_GC=stress tests/conformance/run.sh                           # collect at every allocation
```

The conformance and example runners need the JAR. Tests that link and run binaries skip themselves when Clang is missing.

**Conformance programs are also the documentation of what works.** Each row of [`IMPL.txt`](IMPL.txt) names the program that backs it, and `nv example` finds programs through those rows. Add the conformance program before implementing or fixing a feature, and update the row and the counts in `IMPL.txt` afterwards.

## Continuous integration

CI builds on Ubuntu (x86_64) and macOS (arm64): `./gradlew build`, the fat JAR, a smoke test of the CLI, the conformance programs and the examples.

## The IntelliJ plugin

The plugin is a Gradle build of its own. It includes the root build and links the `compiler` project, so the plugin contains the compiler it was built beside:

```bash
cd ide/nv-intellij
./gradlew runIde         # a sandboxed IntelliJ with the plugin
./gradlew test           # in a headless IDE; 22 pass
./gradlew buildPlugin    # a distributable ZIP
```
