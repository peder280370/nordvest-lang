# The toolchain

One program, `nv`, does everything: it compiles, runs, tests, formats, proves, documents and debugs, serves editors, and answers questions about the language and its library.

```mermaid
flowchart LR
    nv(("nv"))
    nv --> b["<b>Build</b><br/>run · build · debug · clean"]
    nv --> c["<b>Check</b><br/>check · test · prove · explain"]
    nv --> a["<b>Ask</b><br/>guide · api · example · outline"]
    nv --> w["<b>Write</b><br/>fmt · doc · pkg"]
    nv --> e["<b>Edit</b><br/>lsp · IntelliJ plugin · VS Code extension"]
```

## Build

| Command | Does |
|---|---|
| `nv run file.nv` | Compile and run |
| `nv build file.nv [-o out]` | Compile to a native binary |
| `nv debug file.nv [args]` | Build with debug information and open lldb, with a script loaded that shows values as the language writes them. `nv debug --script` prints the script's path. |
| `nv clean` | Delete `.nv-cache/` in the current directory |

Options of `nv build` (the last two also apply to `run` and `test`):

| Option | Effect |
|---|---|
| `--release` | Leaves out contract checks and panic traces |
| `-g` | Adds debug information for lines, variables and types |
| `--emit-llvm` | Writes the `.ll` file and stops |
| `--contracts own\|all\|none` | Which contract clauses run. `own`, the default: all of them in your files, only `requires` in the library and packages |
| `--checked` | With `--release`: keep the check that `+ - * ^` and negation on `int` fit, which a release build otherwise leaves out (it wraps) |

## Check

| Command | Does |
|---|---|
| `nv check path… [--json]` | Reports errors without building. A directory means every `.nv` file in it. Also lists each `todo()` with the type its place needs. |
| `nv explain [code]` | Describes an error code such as `type-mismatch`, with a wrong program and the right one. Without a code, lists them all. |
| `nv test [path]` | Runs `@test` functions, `example` clauses and laws, and compile-checks other files. Output is TAP. `nv test --std [module…]` runs the `example` clauses of the library. |
| `nv prove file.nv [--emit] [--assumptions] [--json]` | Proves the contracts of the pure functions with Lean 4. `--emit` prints the Lean; `--assumptions` lists what each proof relied on. Needs `elan`. See [Contracts and proofs](proofs.md). |

With `--json`, each error from `nv check` has a code, a span, the types expected and found, and fixes as text edits.

## Ask

These commands exist so that a writer, human or a coding agent, can find things out instead of guessing ([ADR-006](decisions/ADR-006-coding-agents.md)). Each answers in well under a second.

| Command | Gives |
|---|---|
| `nv guide` | A short reference to the language as it runs, starting with what differs from the languages you know. Every program in it is run when the compiler is tested. |
| `nv api` | The library's modules. `nv api fs` lists a module, `nv api Path.readText` gives one declaration with its doc comment and contracts, and `nv api --search upper` looks through all of them. |
| `nv example [program \| words]` | A small program that is known to run, for a feature: `nv example loop invariant`. Each comes with what it prints. |
| `nv outline path… [--pub] [--json]` | The declarations of a file or directory without their bodies: signatures, contracts, and the first sentence of each doc comment. |

## Write

| Command | Does |
|---|---|
| `nv fmt file.nv [--check] [--stdout]` | Rewrites a file in the standard form. ASCII spellings become symbols (`forall` → `∀`, `->` → `→`); `--ascii` goes the other way. Comments are kept. |
| `nv doc [path] [--html]` | Generates documentation from doc comments |
| `nv doc --check path…` \| `--std [module…]` | Says what the doc comments of public declarations lack |
| `nv pkg init [--lib] \| new <name> [--lib] \| add <name> --path <dir> \| list` | Writes `nv.pkg`, makes a new package, adds a dependency, lists the packages this one can import |

## Packages

A directory with an `nv.pkg` in it is a package. Its sources are in `src/` and its tests in `tests/`:

```
pdftext/                           # any name: the package's name is the one in nv.pkg
    nv.pkg
    src/
        main.nv                    # the entry
        options.nv                 # the module pdftext.options
    tests/
        options_test.nv
```

The file holds keys and values:

```
name = "pdftext"
version = "0.1.0"
description = "the text of a PDF"
entry = "main.nv"                  # a program; a package without this line is a library

[dependencies]
pdf = { path = "../pdf" }
```

- **Modules.** A module is one file, and its place gives it its name: `<package>.<path from src/>`. `import pdf.objects` is `src/objects.nv` (or `src/objects/mod.nv`) of the package `pdf`, `import pdf.render.glyphs` is `src/render/glyphs.nv`, and `import pdf` is `src/pdf.nv` or `src/mod.nv`. The first part is the `name` in `nv.pkg`, never the name of the directory. The package is this one or one it depends on. Inside a package its own name may be left out. Library modules are `std.…` as always.
- **The `module` line.** A file of a package needs none. One that is written must say the name the file's place gives it, or it is the error `module-name`.
- **The entry.** `entry = "main.nv"` is a file in `src/`. The binary that `nv build` writes is named after the package and lands where the command was run.
- **Commands.** In a package, or in a directory below it, `nv run` and `nv build` take the entry file and `nv test` and `nv check` the whole package. `nv run -- args` passes arguments on. A library has no entry: `nv test` is how it is run.
- **Tests.** A test is a file under `tests/` with `@test` functions. It imports the package by name, as another package would, and also sees what is `pub(pkg)`. Code that several tests share is a file beside them, imported as a file: `import build` is `tests/build.nv`. What is under `tests/` is no module of the package, so nothing outside can import it.
- **Visibility and contracts.** `pub(pkg)` reaches the whole package and no further. In another package's files only `requires` is checked, unless `--contracts all`.
- **From git.** `pdf = { git = "<url>", version = "0.1.0" }` is the tag `v0.1.0` of that repository; with `dir = "pdf"` the package is in that directory and the tag is `pdf/v0.1.0`. The version is the least that will do, and the build takes the highest that any package asks for. `nv pkg install` fetches with the `git` command, so the hosts and credentials are the user's own, and writes `nv.lock`: every package of the build with its version, source, commit, the SHA-256 of its files and its licence. Keep it with the sources. A build reads the lock and the cache, never the network, and says to install when they do not have what `nv.pkg` asks for. `nv pkg add pdf --git <url>` writes the line and installs.
- **Working on a dependency.** `nv.pkg` names a dependency as it is released; `nv.local` beside it names a checkout to build from instead: `flate = { path = "../flate" }`, which `nv pkg local flate ../flate` writes. The line holds wherever the build asks for `flate`, also in the `nv.pkg` of another dependency. A build that uses a checkout says so on standard error. Where the directory is missing the line is passed over, so the file can be kept with the sources and a machine without the checkout builds the release. `--released` on `run`, `build`, `test`, `debug` and `check` does that on demand, and `nv pkg install` and `nv pkg dist` always do: the lock and a compiled package are of what `nv.pkg` names. Only the `nv.local` of the package being built is read.
- **What a build holds.** `nv pkg list` prints the packages, `nv pkg licenses` the licence each states (`license = "MIT"` in `nv.pkg`) and after them what the compiler itself puts into a program that is not ours (the TLS library, in a program that encrypts, and SQLite, in one that opens a database; `--notices` prints the notice its licence asks to go along), and `nv pkg list --of <program>` the list that `nv build` put into a program. A package imports only what its own `nv.pkg` lists.
- **Compiled packages.** `nv pkg dist -o <dir>` writes the package without its source as `<name>-<version>/`, and each package it depends on by path beside it: `nv.pkg`, the licence, `interface/` (a `.nvi` file for each module: the public declarations with doc comments and contracts, `todo()` for each body) and `code/any.ll` (LLVM IR, which the program's own Clang compiles, so one file serves every machine unless the package holds C or assembly). A program depends on that directory by path as on any package; the editors show the interface where they would show the source. `--contracts none` leaves the package's checks out, and the program then checks what it asks of the package. With `--contracts both` the code is there with and without checks, and the program's `--release` takes the one without. A class of a compiled package cannot be extended. The command also writes all of it as one zip, and `--sign <key file>` a signature beside it (Ed25519; `nv pkg key <file>` makes the pair). A program depends on the zip as `name = { url = "…", version = "1.0.0", key = "<public key>" }`: `nv pkg install` fetches it (a GitHub release will do; a private host is sent the login that `~/.netrc` has for it), checks the signature, and records its hash in `nv.lock`. A compiled package also records the version and interface of each package it was built against, and a build with any other is refused. Windows is deferred.

[`tests/packages/`](../tests/packages/) has a program and two libraries that depend on each other, and the script that runs them.

A doc comment has a fixed shape: a summary, paragraphs, then the fields `nil:`, `Err:`, `panics:`, `aka:` and `see:`. The `aka:` names feed "did you mean" when a name is not found.

## Edit

`nv lsp` is a Language Server Protocol server on standard input and output. It gives diagnostics with codes and quick fixes, hover with doc comments, go to definition, find references, completion (after a backslash, the symbols by name), formatting, an ASCII operator turned into its symbol as it is typed, hints at ASCII spellings, document symbols, workspace symbols and semantic tokens. To an editor that says it has commands to run a file (`initializationOptions.runCommands`), it also gives the places for Run and Debug buttons. The answers come from one service in the compiler (`LanguageService`), which asks the same elaborator the compiler uses, so an editor shows what the compiler would say. Rename is not implemented.

To use it from an editor that speaks the protocol, give the editor:

| Setting | Value |
|---|---|
| Command | `nv lsp` (the full path of `nv` if the editor does not have your shell's `PATH`) |
| Transport | standard input and output; there is no socket mode |
| Environment | nothing, beyond a `java` (25 or newer) that `nv` can find |
| Files | `*.nv`, language id `nordvest` |

IntelliJ IDEA needs none of this: its plugin does not use the server. Visual Studio Code needs none of it either: its extension starts the server itself.

The server's semantic tokens cover everything that has a colour, not only the names: keywords, strings and their escapes, numbers, comments, operators and annotations come from the compiler's lexer, and types, functions and contextual words from its parser and elaborator. An editor that shows semantic tokens needs no grammar of the language to colour a file.

### IntelliJ IDEA

The plugin in [`ide/nv-intellij/`](../ide/nv-intellij/) contains the compiler and calls that same service in process: it starts no language server, and editing needs no `nv` installed.

- **Mathematical symbol input.** Type `\forall` and a space to get `∀` in place, or type `->` and get `→`; Ctrl+Space after a backslash gives a completion popup, and Alt+\ a searchable picker.
- **Colouring** by the compiler's own lexer, and by meaning once the file is analysed: types, functions, and contextual words such as `requires`.
- **Errors with quick fixes, hover, go to declaration, usages in the file, completion and formatting**, all from the compiler.
- **Run and test configurations** with gutter icons.
- **A debugger**: breakpoints in `.nv` files, stepping, frames, variables and evaluation. Debug builds with `nv build -g` and drives `lldb-dap`, which must be installed (Xcode's command line tools or LLVM).
- **Structure View**, **Go to Symbol** and **Go to Class**, from the compiler's outline, members included.
- **An inspection with a quick fix** that turns an ASCII operator into its symbol.
- Bracket matching, a `//` commenter, and an Enter key that knows about indentation.

```bash
cd ide/nv-intellij
./gradlew buildPlugin    # build/distributions/nv-intellij-0.1.0-SNAPSHOT.zip
./gradlew runIde         # or: a sandboxed IntelliJ with the plugin loaded
```

Install the ZIP with **Settings › Plugins › ⚙ › Install Plugin from Disk…** and restart. Nothing else is set up.

[`ide/nv-intellij/README.md`](../ide/nv-intellij/README.md) has setup and usage in full.

### Visual Studio Code

The extension in [`ide/nv-vscode/`](../ide/nv-vscode/) is a client of `nv lsp`, with `nv.jar` inside its package.

- **Colours, errors with quick fixes, hover, go to definition, references in the file, completion, formatting, the outline and Go to Symbol in Workspace**, all from the server.
- **Symbol input**: `\forall` and the other names after a backslash, `->` becoming `→` as it is typed, and a hint with a fix under an ASCII spelling.
- **Run, Debug and Run tests** above `fn main` and `@test` functions, and as commands.
- **A debugger**: F5 builds with `nv build -g` and drives `lldb-dap` with `nv_lldb.py` loaded. Breakpoints, stepping, variables as Nordvest values, and a stop at a panic on the program's own frame.
- **Bracket pairs, commenting, and an Enter key that knows about indentation.**
- **The C of an `@c` block** coloured as C.

The extension contains no hand-written description of the language. Its TextMate grammar (where strings and comments are, the reserved words, the symbols) and its language configuration are written from the compiler's tables by `./gradlew :tools:vscodeFiles`, and a test compares the grammar with the compiler's lexer over every program in the repository.

```bash
./gradlew :tools:fatJar  # the toolchain, which goes into the package
cd ide/nv-vscode
npm install
npm run package          # nordvest-0.1.0.vsix
```

Install the file with **Extensions › … › Install from VSIX…**. Editing needs Java 25 or later on the machine, and debugging `lldb-dap`. [`ide/nv-vscode/README.md`](../ide/nv-vscode/README.md) has the rest.
