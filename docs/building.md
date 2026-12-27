# Building and testing

## Prerequisites

| Tool | Version | Needed for |
|---|---|---|
| JDK | 25 | Building with Gradle, and running `./nv`: the compiler is compiled for Java 25. |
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

To install it, build the release archive, unpack it anywhere, and put its folder on the `PATH`:

```bash
./gradlew :tools:release   # tools/build/distributions/nv-<version>.tar.gz and .zip
tar xzf tools/build/distributions/nv-*.tar.gz -C /path/to/tools
export PATH="$PATH:/path/to/tools/nv-<version>"    # in your shell's start-up file
nv version
```

A symbolic link to `nv` from a directory that is already on the `PATH` does as well, and so does a link to the `nv` of a checkout, which then follows each `./gradlew :tools:fatJar`. `tests/install/run.sh` unpacks the archive in a temporary folder and runs a program there.

The archive holds `nv.jar` and the launchers `nv` and `nv.cmd`, which look for the JAR beside themselves. The version is the one line of `compiler/src/main/resources/nv/version.txt`, and pushing the tag `v<version>` makes CI publish the archives as a release.

Three things to know:

- **Gradle needs to find a JDK 25.** The build pins a Java 25 toolchain and downloads none. With a JDK 25 installed in the usual place Gradle finds it by itself; if it says that no Java 25 installation matches, set `JAVA_HOME` to one when running `./gradlew`. The compiler is compiled for Java 25, so `./nv` needs Java 25 or later, and the IntelliJ plugin, which contains the compiler, an IDE that runs on it (2026.2 does).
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
| Conformance programs | `tests/conformance/` | `tests/conformance/run.sh` | One small program per feature, each compared with its `.expected` output. |
| Unit tests | `tests/unit/` | `./gradlew build` | JUnit tests of the lexer, parser, elaborator, emitter, runtime, formatter, language server, editor support and CLI. |
| Examples | `examples/` | `examples/run.sh` | Every example runs; where an `.expected` file exists the output is compared. |
| Proofs | `tests/proofs/` | `LeanProofTest` in the build; `tests/proofs/run.sh` | `nv prove` proves every contract in `cases/` and fails on those in `unproved/`. Skipped without Lean. |
| Benchmarks | `tests/performance/` | `tests/performance/run.py` | Twenty-three problems timed in Nordvest, C and Java, and four on the graphics processor. Not part of the build or CI. |

```bash
./gradlew :tests:test --tests 'nv.tests.ParserTest'             # one test class
./gradlew :tests:test --tests 'nv.tests.ParserTest.some name'   # one test
NV_GC=stress tests/conformance/run.sh                           # collect at every allocation
```

The conformance and example runners need the JAR. Tests that link and run binaries skip themselves when Clang is missing.

**Conformance programs are also the documentation of what works.** Each row of [Status](status.md) names the program that backs it, and `nv example` finds programs through those rows. Add the conformance program before implementing or fixing a feature, and update the row and the counts in `status.md` afterwards. The counts of passing tests are kept there and nowhere else.

## Continuous integration

CI builds on Ubuntu (x86_64) and macOS (arm64): `./gradlew build`, the fat JAR, a smoke test of the CLI, the conformance programs, the examples, and the Visual Studio Code extension's grammar test.

## Releasing

The version is the one line of `compiler/src/main/resources/nv/version.txt`; `nv version`, the archives' names, `nv = "…"` in a new `nv.pkg` and `@since` all read it. Between releases it is the version of the *next* release, so that what is added to the library is marked with the release it will be in.

1. `version.txt` (and `version` in `ide/nv-vscode/package.json`) say the version to release, and CI is green on `main`.
2. `git tag v<version> && git push origin v<version>`. The release job of CI checks that the tag is the version, builds `nv-<version>.tar.gz` and `.zip`, runs `tests/install/run.sh` on the archive, packages the Visual Studio Code extension with that `nv` inside it, writes `SHA256SUMS` and publishes all of it as a GitHub release.
3. `tools/sign-release.sh v<version>` on the machine that holds the key (`~/.config/nordvest/release.key`, or the file named as its second argument): it downloads what CI published, checks it against `SHA256SUMS`, signs each file and adds the `.sig` files to the release. The key is never in CI. The public key is in `README.md`; a new key means a new line there.
4. Raise `version.txt` and the extension's `version` to the next version, in the next commit.

The IntelliJ plugin is not part of a release: building it downloads the IDE, and it is installed from `./gradlew buildPlugin` in `ide/nv-intellij`.

## The IntelliJ plugin

The plugin is a Gradle build of its own. It includes the root build and links the `compiler` project, so the plugin contains the compiler it was built beside:

```bash
cd ide/nv-intellij
./gradlew runIde         # a sandboxed IntelliJ with the plugin
./gradlew test           # in a headless IDE
./gradlew buildPlugin    # a distributable ZIP
```

## The Visual Studio Code extension

The extension is an npm package (Node.js 20 or later). Its two syntax files are generated by the root build, and checked in, so the package itself builds without Gradle; only the JAR it carries comes from there.

```bash
./gradlew :tools:vscodeFiles   # in the root: write the grammar and the language configuration again
cd ide/nv-vscode
npm install
npm run check            # the types
npm test                 # the grammar against the compiler's lexer; needs the fat JAR
npm run test:vscode      # the extension in a real Visual Studio Code, which it downloads; opens a window
npm run package          # nordvest-0.1.0.vsix, with tools/build/libs/nv.jar inside
```

Run `./gradlew :tools:vscodeFiles` after changing the keyword table, `Symbols` or `Indentation`: `VsCodeFilesTest` fails until the files are written again. Run `npm test` after changing how the lexer reads strings or comments.

