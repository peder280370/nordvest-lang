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
| `--checked` | `+ - * ^` and negation on `int` panic on overflow where they otherwise wrap |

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
| `nv pkg init \| new <name> \| add <pkg[@ver]> \| install \| list` | Package management |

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
