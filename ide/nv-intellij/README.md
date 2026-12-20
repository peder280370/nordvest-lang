# Nordvest IntelliJ Plugin

IntelliJ IDEA support for the [Nordvest](../../README.md) programming language.

The plugin contains the Nordvest compiler and calls it in process. The lexer that colours a file, the analysis behind errors and hover, the formatter and the outline are the ones `nv` runs, so the editor shows what the compiler says and there is no second front end to keep in step. No language server is started, and editing needs no `nv` on the machine; `nv` is needed only to run programs.

> **Status:** built and run locally; not published on the Marketplace. The features below are covered by `NordvestPluginTest`, which runs them in a headless IDE. They have not all been tried by hand in a window.

## Installing

1. Build the ZIP: `cd ide/nv-intellij && ./gradlew buildPlugin` (Gradle must find a JDK 25; set `JAVA_HOME` to one if it says it cannot).
2. In IntelliJ IDEA 2026.2 or later: **Settings › Plugins › ⚙ › Install Plugin from Disk…**, choose `ide/nv-intellij/build/distributions/nv-intellij-0.1.0-SNAPSHOT.zip`, and restart.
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
| **Debugger** | Breakpoints, stepping, variables, evaluate: see Debugging |
| **Inspection** | An ASCII spelling where there is a symbol (`->`, `<=`, and `forall` or `div` where they are the symbol and not a name), with a fix. The compiler says which; the language server gives other editors the same list |

Not there: rename, Find Usages across files (uses are known within one file and what it imports), inlay hints. Files that a file imports are read from disk, so save an imported file to see its changes elsewhere.

### Running

Two configuration types under **Run › Edit Configurations › Nordvest**: **nv run** and **nv test**. A ▶ appears in the gutter beside `fn main` and beside each `@test` function.

These start the `nv` command: the one set in the settings, else `./nv` at the top of the project, else `nv` in `/opt/homebrew/bin`, `/usr/local/bin`, `/usr/bin`, `~/.local/bin` or `~/bin`.

### Debugging

Click in the gutter of a `.nv` file to set a breakpoint, then start Debug: from the ▶ beside `fn main` (**Debug 'main'**), or with the Debug button on an **nv run** configuration.

| | |
|---|---|
| Breakpoints | On lines, one a line, with an optional condition |
| Stepping | Step over, into and out; resume; pause; run to cursor |
| Frames | Every thread's stack; frames of the runtime, which have no source here, are grey, and at a panic the ones above the program's own frame are left out |
| Variables | Values as Nordvest writes them (`[1, 2, 3]`, `"abc"`), with elements and fields as children |
| Evaluate and watches | Rest the mouse on a name, or type an expression |
| Panics | The program stops where it panicked, with the message in the console and the variables still there. A panic that the program catches (`panicMessage`, a claim being shrunk) stops too: resume |
| Console | What the program prints |

Limits: expressions (watches, conditions, Evaluate) are in lldb's C syntax, not Nordvest's, so `sum + x` works and `xs.len()` does not. The program cannot read from the keyboard while debugged. Lambdas have no debug information. **nv test** configurations cannot be debugged yet.

Debug needs `lldb-dap`: it comes with Xcode's command line tools and with LLVM, and is looked for there; its path can be set in the settings.

### Editing

Bracket matching, **Cmd+/** for `//` comments, and an Enter key that keeps the indentation, adds a level after a line that opens a block (`fn …`, `for …`, `if …` without `then`, a match arm ending in `:`) and takes one off after `→ value`, `break` or `continue`.

## Building

| Tool | Version |
|---|---|
| IntelliJ IDEA | 2026.2 or later: the plugin contains the compiler, which is compiled for Java 25, and needs an IDE that runs on it |
| JDK | 25 |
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
| nv command for Run, Test and Debug | *(looked for, see Running)* | Not needed for editing |
| lldb-dap for Debug | *(looked for)* | |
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
├── inspections/   ASCII spelling → symbol
├── run/           Run configurations, gutter icons
├── debug/         Breakpoints and the debug process over lldb-dap
└── settings/
```

What the plugin takes from the compiler, and through what:

| Plugin | Compiler |
|---|---|
| `NordvestLexer` | `editor.PieceScanner`: the compiler's `Lexer` in its tolerant mode, with white space and comments added so that every character is covered |
| Everything in `analysis/` | `editor.LanguageService`: errors, hover, definition, references, completion, formatting, outline, meanings. `nv lsp` is the same service behind the Language Server Protocol |
| Symbol input | `lexer.Symbols` |
| The inspection | `LanguageService.spellings` |
| Structure view, index | `doc.Outline`, which `nv outline` and `nv doc` also read |

IntelliJ's own syntax tree of a Nordvest file is flat: the tokens in a row. The structure of a program is asked of the compiler by position, not read from a tree built here.

Two things follow from having the compiler inside. The plugin analyses with the compiler and library it was built with, which may be older or newer than the `nv` that runs your program: rebuild the plugin after pulling. And the compiler is not written for several threads, so `LanguageService` answers one question at a time.

### The lexer and restarting

The editor re-lexes from a little before each edit, not from the top, and may start only where that gives the same tokens. `PieceScanner` marks those places (the start of a line outside any string, bracket or `@c` block) and `NordvestLexer` reports them as state 0. `EditorSupportTest` in the compiler's tests checks, on every conformance program, example and library module, that scanning afresh from such a place gives the pieces a full scan gives.

### The debugger

Debug builds the program with `nv build -g` into a temporary directory and starts `lldb-dap` (lldb's adapter for the Debug Adapter Protocol), which the plugin talks to over its standard input and output; no other plugin is involved. `debug/DapClient.kt` is the protocol, `NordvestDebugProcess.kt` turns the IDE's questions into requests and the adapter's events into what the session shows, and `NordvestDebugRunner.kt` builds and finds the tools. lldb loads `nv_lldb.py` (the path `nv debug --script` prints), which is what makes a string read as a string and an array as its elements.

`NordvestDebuggerTest` runs a whole session in a headless IDE with the real `nv` and `lldb-dap`: stop at a breakpoint, read the variables, evaluate, step, resume, run to the end; and stop at a panic. It skips itself where `nv.jar` or `lldb-dap` is missing.

## Not done

| Item | Needs |
|---|---|
| Rename, Find Usages across files | A workspace index in the compiler's analysis |
| Inlay hints for inferred types | The types are in the analysis; only the plugin side is missing |
| Completion by scope, and of library names not yet used in the file | The analysis to report scopes; today every name written in the file is offered |
| Unsaved changes in imported files | The compiler to be given open documents, not only paths |
| Debugging `@test` functions; Nordvest syntax in watches; keyboard input to a debugged program | See Debugging |
| Marketplace publication | |
