# The toolchain

One program, `nv`, does everything: it compiles, runs, tests, formats, proves, documents and debugs, serves editors, and answers questions about the language and its library.

```mermaid
flowchart LR
    nv(("nv"))
    nv --> b["<b>Build</b><br/>run · build · debug · clean"]
    nv --> c["<b>Check</b><br/>check · test · prove · explain"]
    nv --> a["<b>Ask</b><br/>guide · api · example · outline"]
    nv --> w["<b>Write</b><br/>fmt · doc · pkg"]
    nv --> e["<b>Edit</b><br/>lsp · IntelliJ plugin"]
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

`nv lsp` is a Language Server Protocol server on standard input and output. It gives diagnostics with codes and quick fixes, hover with doc comments, go to definition, find references, completion, formatting, document symbols and semantic tokens. The answers come from one service in the compiler (`LanguageService`), which asks the same elaborator the compiler uses, so an editor shows what the compiler would say. Rename is not implemented.

To use it from an editor that speaks the protocol, give the editor:

| Setting | Value |
|---|---|
| Command | `nv lsp` (the full path of `nv` if the editor does not have your shell's `PATH`) |
| Transport | standard input and output; there is no socket mode |
| Environment | nothing, beyond a `java` (21 or newer) that `nv` can find |
| Files | `*.nv`, language id `nordvest` |

IntelliJ IDEA needs none of this: its plugin does not use the server.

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

[`ide/nv-intellij/README.md`](../ide/nv-intellij/README.md) has setup and usage in full. A VS Code extension is planned ([Roadmap](roadmap.md), M9).
