# Nordvest IntelliJ Plugin

IntelliJ IDEA support for the [Nordvest](../../README.md) programming language — syntax highlighting, LSP-backed diagnostics and completion, structure view and symbol navigation, run configurations, and mathematical symbol input.

> **Status:** Tier 1 (LSP4IJ) and the first Tier 2 pieces (PSI for top-level declarations) are done. The plugin is built and run locally; it is not published on the Marketplace.

---

## Features

### Syntax highlighting
Every Nordvest token category is coloured independently:

| Category | Examples |
|---|---|
| **Keywords** | `fn` `let` `var` `match` `sealed` `async` `await` |
| **Annotations** | `@derive` `@builder` `@config` `@test` |
| **Built-in types** | `int` `float` `str` `bool` `Result` `Sequence` |
| **Math operators** | `∀ ∃ ∑ ∏ ∈ ∧ ∨ ¬ → ≤ ≥ ≠ ÷ ⊕ π ∞` |
| **Strings** | `"hello {name}!"` `r"raw\nstring"` |
| **Numbers** | `42` `3.14` `0xFF` `0b1010` |
| **Comments** | `// line comment` |

Colours are fully configurable under **Preferences › Editor › Color Scheme › Nordvest**.

---

### Mathematical symbol input

Nordvest uses Unicode math operators as first-class syntax.  The plugin provides three complementary input mechanisms so you never have to copy-paste from a character map.

#### Mechanism 1 — Live backslash substitution *(primary)*

Type a LaTeX-style escape name followed by **Space** or **Tab**:

```
\forall<Space>   →   ∀ 
\->    <Space>   →   → 
\leq   <Space>   →   ≤ 
\sigma <Space>   →   σ 
\sum   <Tab>     →   ∑⇥
```

The `\name` text is replaced in-place.  If the name is not recognised, the text is left unchanged.

#### Mechanism 2 — Completion popup

Press **Ctrl+Space** (macOS: **Ctrl+Space**) while typing a `\`-prefixed name to see matching suggestions:

```
\fo<Ctrl+Space>  →  popup: ∀ \forall, …
```

Each suggestion shows the glyph, escape name, description, and Unicode code point.  Selecting an entry replaces `\<prefix>` with the symbol.

#### Mechanism 3 — Symbol picker *(Alt+\)*

Press **Alt+Backslash** (or search "Insert Math Symbol" in Find Action) to open a searchable symbol palette:

- Type in the search box to filter by name or description
- Click any symbol to insert it at the caret
- The dialog is modeless — you can keep it open while editing

#### Full escape table

| Escape | Symbol | Description |
|---|---|---|
| `\forall` | ∀ | For all (universal quantifier) |
| `\exists` | ∃ | There exists |
| `\sum` | ∑ | Summation |
| `\prod` | ∏ | Product |
| `\in` | ∈ | Element of |
| `\and` | ∧ | Logical and |
| `\or` | ∨ | Logical or |
| `\not` | ¬ | Logical not |
| `\->` | → | Return / lambda arrow |
| `\leq` | ≤ | Less than or equal |
| `\geq` | ≥ | Greater than or equal |
| `\neq` | ≠ | Not equal |
| `\div` | ÷ | Integer division |
| `\xor` | ⊕ | Bitwise XOR |
| `\pi` | π | Pi constant |
| `\inf` | ∞ | Infinity |
| `\lambda` | λ | Lambda |
| `\alpha … \omega` | α … ω | Greek lowercase letters |
| `\Gamma … \Omega` | Γ … Ω | Greek uppercase letters |
| `\approx` | ≈ | Approximately equal |
| `\equiv` | ≡ | Identical / equivalent |
| `\sqrt` | √ | Square root |
| `\empty` | ∅ | Empty set |
| `\subset` | ⊂ | Subset |
| … | … | *74 symbols in total; browse with Alt+\* |

---

### LSP integration

The plugin launches the `nv lsp` language server as a child process and connects via LSP4IJ.  Once connected, the following features are available without any extra configuration:

| Feature | How to trigger |
|---|---|
| **Diagnostics** | Errors shown inline and in the Problems panel |
| **Completion** | Ctrl+Space — keywords, members, module symbols |
| **Hover** | Mouse-over any identifier — shows inferred type |
| **Go to definition** | Ctrl+B / Cmd+B |
| **Find usages** | Alt+F7 |
| **Format file** | Ctrl+Alt+L / Cmd+Alt+L (same formatter as `nv fmt`) |

Rename is not available yet: `nv lsp` does not implement it. The server analyses one file at a time, so definition and usages are limited to the current file.

The LSP server path and arguments are configured under **Preferences › Tools › Nordvest**.

---

### Structure and navigation

These work without the language server, from the plugin's own parser and index:

| Feature | How to trigger |
|---|---|
| **Structure View** | Cmd+7 / Alt+7 — top-level functions and `class`, `struct`, `record`, `interface`, `sealed`, `enum` declarations |
| **Go to Symbol** | Cmd+Alt+O / Ctrl+Alt+Shift+N — across the project |
| **Go to Class** | Cmd+O / Ctrl+N — across the project |

Only top-level declarations are indexed; members are not.

---

### Inspection: ASCII operators

`>=`, `<=`, `!=` and `->` are flagged as weak warnings with a quick-fix that replaces them with `≥`, `≤`, `≠` and `→`. Both spellings compile; the inspection can be turned off under **Preferences › Editor › Inspections › Nordvest**.

---

### Run configurations

Two configuration types are available under **Run › Edit Configurations › Nordvest**:

- **nv run** — compile and run a `.nv` file; output in the Run tool window
- **nv test** — run `nv test [filter]` on a file or directory

A ▶ gutter icon appears next to `fn main(` and `@test fn` declarations.  Clicking it creates and runs a configuration for that function.

---

### Editing

- `()`, `[]`, `{}`, and `[[]]` pairs are matched and highlighted
- **Ctrl+/** (macOS: **Cmd+/**) toggles `//` line comments on the selected lines
- **Enter** keeps the current indentation and indents one level after a line that opens a block

---

## Getting started (local development)

### Prerequisites

| Tool | Version |
|---|---|
| IntelliJ IDEA | 2025.2 or later (Community or Ultimate) |
| JDK | 21 |
| Gradle | 9.4.1 (via this directory's wrapper) |
| `nv` toolchain | On `PATH`, or set its path in the plugin settings. Build it from the repository root with `./gradlew :tools:fatJar`; the `nv` script there runs the JAR. |

### Build and run

```bash
# Launch a sandboxed IntelliJ with the plugin loaded:
cd ide/nv-intellij
./gradlew runIde
```

> This is a standalone Gradle build with its own wrapper. It is not a subproject of the root build, and the two use different Gradle versions, so always run `./gradlew` from this directory. The first run downloads IntelliJ IDEA Community 2025.2 and LSP4IJ.

A new IntelliJ window opens with the plugin active.  Open any `.nv` file to see highlighting.  With `nv` on `PATH` (or configured in settings), LSP diagnostics appear as well.

### Build a distributable ZIP

```bash
./gradlew buildPlugin
# Output: build/distributions/nv-intellij-0.1.0-SNAPSHOT.zip
```

Install manually: **Preferences › Plugins › ⚙ › Install Plugin from Disk…**

### Run tests

```bash
./gradlew test
```

The tests are plain unit tests of the lexer, the math symbol table, the Enter-handler helpers and the symbol index. They do not start an IDE.

---

## Configuration

**Preferences › Tools › Nordvest**

| Setting | Default | Description |
|---|---|---|
| nv binary path | *(auto from PATH)* | Full path to the `nv` binary |
| LSP arguments | `lsp` | Arguments passed after the binary |
| Format on save | Off | Stored, but not acted on yet; use Reformat Code |

---

## Project layout

```
ide/nv-intellij/
├── build.gradle.kts            Gradle build (IntelliJ Platform Plugin v2)
├── settings.gradle.kts
├── src/main/
│   ├── kotlin/nv/intellij/
│   │   ├── lang/               Language, FileType, PSI file, parser definition, PSI parser
│   │   ├── lexer/              Token types, lexer, highlighter, colour settings
│   │   ├── psi/                Element types and named PSI elements (functions, class-likes)
│   │   ├── structure/          Structure View
│   │   ├── index/              File-based symbol index, Go to Symbol / Class
│   │   ├── inspections/        ASCII → Unicode operator inspection
│   │   ├── editor/             Math symbol input, Enter handler, bracket matcher, commenter
│   │   ├── lsp/                LSP4IJ server definition
│   │   ├── run/                Run configurations, gutter icons
│   │   └── settings/           Persistent settings and settings page
│   └── resources/
│       ├── META-INF/plugin.xml
│       └── icons/nordvest.svg
└── src/test/kotlin/nv/intellij/  Unit tests
```

---

## Architecture notes

### Tier 1 vs Tier 2

**Tier 1** is everything delegated to `nv lsp` through the LSP4IJ bridge: diagnostics, completion, hover, definition, usages and formatting. Type information comes only from the server.

**Tier 2** is what the plugin understands by itself. So far that is a shallow PSI:

- `NordvestPsiParser` recognises top-level declarations by their column-0 position, so it needs no INDENT/DEDENT tokens. It produces `NordvestFunctionDef` and `NordvestClassLikeDef` nodes and leaves bodies unparsed.
- `NordvestSymbolIndex` (a `FileBasedIndex`) maps declaration names to kinds and backs Go to Symbol and Go to Class.
- The Structure View and the ASCII-operator inspection are built on the same PSI and lexer.

A full PSI parser for bodies, inspections such as "missing match case" and "redundant nullable", and a debugger integration are future work.

### Debugging

The plugin has no debugger of its own. A program built with `nv build -g` carries DWARF for lines, variables and types, so any lldb front end can debug it, and `lldb-dap` (shipped with LLVM and with Xcode's command line tools: `xcrun -f lldb-dap`) speaks the Debug Adapter Protocol. A DAP client in the IDE, such as the one in the LSP4IJ plugin, can therefore set breakpoints in `.nv` files. Give it:

- the adapter command: the path of `lldb-dap`;
- `*.nv` as a file type in which breakpoints may be set;
- a launch configuration with `"program"` set to the binary built with `-g`, and `"initCommands": ["command script import \"<path>\""]`, where `<path>` is what `nv debug --script` prints. That script makes values appear as Nordvest writes them.

What has been checked is the protocol: a test client driving `lldb-dap` this way stops at a breakpoint in a `.nv` file and receives the variables, with array elements as children. The setup inside the IDE has not been tried yet. Expect the variables view to show an address before each reference value, watches to take C syntax, and one breakpoint per line.

### Why the lexer is standalone

`NordvestLexer` does not depend on the compiler's `Lexer.kt`.  The compiler's lexer emits `INDENT`/`DEDENT` tokens that IntelliJ does not understand, and it is designed for full compilation rather than incremental keypress-level scanning.  The plugin's lexer is intentionally simpler: it skips `INDENT`/`DEDENT`, treats string interpolation as one token, and is tuned for the latency requirements of syntax highlighting.

### Math symbol substitution

`MathSymbolTypedHandler` implements `TypedHandlerDelegate` and is registered with `order="first"` to fire before IntelliJ's built-in handlers.  It is gated on `file.fileType == NordvestFileType`, so it has no effect outside `.nv` files.

---

## Roadmap

| Item | Status |
|---|---|
| Syntax highlighting | Done |
| Math symbol input (3 mechanisms) | Done |
| LSP4IJ wiring | Done |
| Run / test configurations | Done |
| Bracket matching, commenter | Done |
| Settings page | Done |
| `./gradlew runIde` workflow | Done |
| Indentation-aware Enter | Done |
| PSI for top-level declarations, Structure View | Done |
| Symbol index, Go to Symbol / Class | Done |
| ASCII → Unicode operator inspection | Done |
| Rename | Pending `nv lsp` work |
| Inlay hints (type annotations) | Pending `nv lsp` work |
| Semantic token highlighting | Pending `nv lsp` work |
| Full PSI parser, "missing match case" and "redundant nullable" inspections | Future |
| Debugger | Through `lldb-dap` and a DAP client (see Debugging); an XDebugger integration is future |
| Marketplace publication | Future |
