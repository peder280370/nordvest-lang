# Nordvest IntelliJ Plugin

IntelliJ IDEA support for the [Nordvest](../../README.md) programming language.

The plugin contains the Nordvest compiler and calls it in process. The lexer that colours a file, the analysis behind errors and hover, the formatter and the outline are the ones `nv` runs, so the editor shows what the compiler says and there is no second front end to keep in step. No language server is started, and editing needs no `nv` on the machine; `nv` is needed only to run programs.

> **Status:** built and run locally; not published on the Marketplace. The features below are covered by `NordvestPluginTest`, which runs them in a headless IDE. They have not all been tried by hand in a window.

## Installing

1. Build the ZIP: `cd ide/nv-intellij && ./gradlew buildPlugin` (Gradle must find a JDK 21; set `JAVA_HOME` to one if it says it cannot).
2. In IntelliJ IDEA 2025.2 or later: **Settings › Plugins › ⚙ › Install Plugin from Disk…**, choose `ide/nv-intellij/build/distributions/nv-intellij-0.1.0-SNAPSHOT.zip`, and restart.
3. Open a `.nv` file. There is nothing to configure: no language server, no path to `nv`.

To update, build the ZIP again and install it over the old one.

**Coming from the version that used LSP4IJ:** that plugin is no longer needed. If a "Nordvest Language Server" entry remains under **Settings › Languages & Frameworks › Language Servers**, remove it, or every error is reported twice.

## Features

### Colouring

Colours come in two layers.

| Layer | When | What |
|---|---|---|
| By token | at once, as you type | Keywords, names, numbers, strings with their `{…}` interpolations coloured as code, comments and doc comments, symbols (`∀ → ≤` and their ASCII spellings `->` `<=`), operators, brackets, annotations, the C of an `@c` block |
| By meaning | a moment later, when the compiler has read the file | Types, functions, and contextual words where they are words: `requires`, `ensures`, `invariant`, `pure`, `model`, `forall`, `div`, … |

The second layer exists because the characters do not say whether `requires` is a clause or a variable; the parser does. Colours are set under **Settings › Editor › Color Scheme › Nordvest**.

### Typing the symbols

| Way | Example |
|---|---|
| A name after a backslash, then Space or Tab | `\forall` → `∀`, `\in` → `∈`, `\pi` → `π`, `\alpha` → `α` |
| An ASCII operator, as its last character is typed | `->` → `→`, `<=` → `≤`, `>=` → `≥`, `!=` → `≠`, `&&` → `∧`, <code>&#124;&#124;</code> → `∨`, `==>` → `⇒` |
| Completion after a backslash (Ctrl+Space) | `\fo` offers `∀` |
| The picker, **Alt+\\** | a searchable palette; click to insert |

Operators are left as typed inside strings and comments, and the replacement can be turned off in the settings. Reformat Code also turns every ASCII spelling into its symbol, the words `forall`, `exists`, `sum`, `product` and `div` included.

The names after a backslash:

| Symbol | Names | ASCII spelling |
|---|---|---|
| ∀ | `forall` `all` | `forall` |
| ∃ | `exists` `ex` | `exists` |
| ∑ | `sum` | `sum` |
| ∏ | `prod` `product` | `product` |
| ∈ | `in` | `in` |
| ∉ | `notin` `!in` | `!in` |
| ⇒ | `implies` `=>` `==>` | `==>` |
| ∧ | `and` `&&` | `&&` |
| ∨ | `or` <code>&#124;&#124;</code> | <code>&#124;&#124;</code> |
| ¬ | `not` `neg` | `!` |
| → | `to` `->` | `->` |
| ≤ | `leq` `le` `<=` | `<=` |
| ≥ | `geq` `ge` `>=` | `>=` |
| ≠ | `neq` `ne` `!=` | `!=` |
| ÷ | `div` | `div` |
| ⊕ | `xor` `oplus` | `xor` |
| π | `pi` | `math.pi` |
| ∞ | `inf` `infty` | `math.inf` |
| α … ω, Γ … Ω | `alpha` … `omega`, `Gamma` … `Omega` | (letters, usable in names) |

The table is the compiler's (`Symbols` in `compiler/…/lexer/Symbols.kt`), so only symbols the language has are offered.

### What the compiler tells the editor

| Feature | How |
|---|---|
| **Errors** | Underlined as you type, with the error code; an error in an imported file is shown above the text |
| **Quick fixes** | Alt+Enter on an error that the compiler can repair without judgement (`elif` → `else if`, …) |
| **Hover / Quick Documentation** | The declaration with its `requires` / `ensures` / `example` clauses and doc comment, for library functions too; on an expression, its type |
| **Go to Declaration** | Cmd+B / Ctrl+B, into other files and into the standard library (shown read-only) |
| **Usages in the file** | Highlight Usages (Cmd+Shift+F7 / Ctrl+Shift+F7); two variables of one name in different functions are told apart |
| **Completion** | After a dot: the members of the receiver's type. Elsewhere: keywords, clause words (`ensures`, `invariant`, …), `result` and `old`, and the names written in the file |
| **Reformat Code** | `nv fmt`. A file with syntax errors is left as it is |
| **Structure view** | Declarations with their members, invariants and laws |
| **Go to Symbol / Go to Class** | Across the project, members included |
| **Inspection** | An ASCII operator where there is a symbol, with a fix |

Not there: rename, Find Usages across files (uses are known within one file and what it imports), inlay hints. Files that a file imports are read from disk, so save an imported file to see its changes elsewhere.

### Running

Two configuration types under **Run › Edit Configurations › Nordvest**: **nv run** and **nv test**. A ▶ appears in the gutter beside `fn main` and beside each `@test` function.

These start the `nv` command: the one set in the settings, else `./nv` at the top of the project, else `nv` in `/opt/homebrew/bin`, `/usr/local/bin`, `/usr/bin`, `~/.local/bin` or `~/bin`.

### Editing

Bracket matching, **Cmd+/** for `//` comments, and an Enter key that keeps the indentation, adds a level after a line that opens a block (`fn …`, `for …`, `if …` without `then`, a match arm ending in `:`) and takes one off after `→ value`, `break` or `continue`.

## Building

| Tool | Version |
|---|---|
| IntelliJ IDEA | 2025.2 or later (Community or Ultimate) |
| JDK | 21 |
| Gradle | 9.4.1, by this directory's wrapper (the same version as the root build) |

```bash
cd ide/nv-intellij
./gradlew runIde         # a sandboxed IntelliJ with the plugin loaded
./gradlew test           # the tests, in a headless IDE
./gradlew buildPlugin    # build/distributions/nv-intellij-0.1.0-SNAPSHOT.zip
```

This is a Gradle build of its own, so run `./gradlew` from this directory. It includes the root build (`settings.gradle.kts`) and takes the `compiler` project from it, so a change to the compiler is in the plugin at the next build, and the ZIP carries `compiler.jar` with the standard library inside. The first run downloads IntelliJ IDEA Community.

## Settings

**Settings › Tools › Nordvest**

| Setting | Default | |
|---|---|---|
| nv command for Run and Test | *(looked for, see Running)* | Not needed for editing |
| Turn ASCII operators into symbols as they are typed | On | |

## How it is put together

```
src/main/kotlin/nv/intellij/
├── lang/          Language, file type, and a parser definition that keeps a file as its tokens
├── lexer/         The adapter over the compiler's scanner, token types, colours
├── analysis/      What asks the compiler: annotator, documentation, navigation, completion, formatting
├── structure/     Structure view, from the compiler's outline
├── index/         Symbol index from the same outline; Go to Symbol / Class
├── editor/        Symbol input, Enter handler, bracket matcher, commenter
├── inspections/   ASCII operator → symbol
├── run/           Run configurations, gutter icons
└── settings/
```

What the plugin takes from the compiler, and through what:

| Plugin | Compiler |
|---|---|
| `NordvestLexer` | `editor.PieceScanner`: the compiler's `Lexer` in its tolerant mode, with white space and comments added so that every character is covered |
| Everything in `analysis/` | `editor.LanguageService`: errors, hover, definition, references, completion, formatting, outline, meanings. `nv lsp` is the same service behind the Language Server Protocol |
| Symbol input, the inspection | `lexer.Symbols` |
| Structure view, index | `doc.Outline`, which `nv outline` and `nv doc` also read |

IntelliJ's own syntax tree of a Nordvest file is flat: the tokens in a row. The structure of a program is asked of the compiler by position, not read from a tree built here.

Two things follow from having the compiler inside. The plugin analyses with the compiler and library it was built with, which may be older or newer than the `nv` that runs your program: rebuild the plugin after pulling. And the compiler is not written for several threads, so `LanguageService` answers one question at a time.

### The lexer and restarting

The editor re-lexes from a little before each edit, not from the top, and may start only where that gives the same tokens. `PieceScanner` marks those places (the start of a line outside any string, bracket or `@c` block) and `NordvestLexer` reports them as state 0. `EditorSupportTest` in the compiler's tests checks, on every conformance program, example and library module, that scanning afresh from such a place gives the pieces a full scan gives.

### Debugging

The plugin has no debugger of its own. A program built with `nv build -g` carries DWARF for lines, variables and types, so any lldb front end can debug it, and `lldb-dap` (shipped with LLVM and with Xcode's command line tools: `xcrun -f lldb-dap`) speaks the Debug Adapter Protocol. A DAP client in the IDE, such as the one in the LSP4IJ plugin, can therefore set breakpoints in `.nv` files. Give it:

- the adapter command: the path of `lldb-dap`;
- `*.nv` as a file type in which breakpoints may be set;
- a launch configuration with `"program"` set to the binary built with `-g`, and `"initCommands": ["command script import \"<path>\""]`, where `<path>` is what `nv debug --script` prints. That script makes values appear as Nordvest writes them.

What has been checked is the protocol: a test client driving `lldb-dap` this way stops at a breakpoint in a `.nv` file and receives the variables, with array elements as children. The setup inside the IDE has not been tried yet. Expect the variables view to show an address before each reference value, watches to take C syntax, and one breakpoint per line.

## Not done

| Item | Needs |
|---|---|
| Rename, Find Usages across files | A workspace index in the compiler's analysis |
| Inlay hints for inferred types | The types are in the analysis; only the plugin side is missing |
| Completion by scope, and of library names not yet used in the file | The analysis to report scopes; today every name written in the file is offered |
| Unsaved changes in imported files | The compiler to be given open documents, not only paths |
| Breakpoints and a Debug action in the IDE | Planned in the plugin itself (`docs/PLAN.txt`, M9): a breakpoint type for `.nv` and a debug process over `lldb-dap`. Until then see Debugging |
| Marketplace publication | |
