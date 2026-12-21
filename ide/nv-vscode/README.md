# Nordvest for Visual Studio Code

Visual Studio Code support for the [Nordvest](../../README.md) programming language.

The extension is a thin client of `nv lsp`, the language server, which is the compiler: what the editor shows is what the compiler says. It holds no description of the language that somebody wrote by hand. The grammar and the language configuration are written from the compiler's tables, and a test holds the grammar to the compiler's lexer.

> **Status:** built and run locally; not published on the Marketplace. Each feature below is covered by a test, eight of which run the extension in a real Visual Studio Code, the debugger included. Little of it has been used by hand yet.

## Installing

1. Build the toolchain, in the root of the repository: `./gradlew :tools:fatJar` (Gradle must find a JDK 25).
2. Build the extension:
   ```bash
   cd ide/nv-vscode
   npm install
   npm run package        # nordvest-0.1.0.vsix, with nv.jar inside
   ```
3. In Visual Studio Code: **Extensions › … › Install from VSIX…**, and choose the file. Or `code --install-extension nordvest-0.1.0.vsix`.
4. Open a `.nv` file.

The machine needs Java 25 or later to edit, Clang (LLVM 15 or later) to run programs, and `lldb-dap` (LLVM 18 or later; on a Mac it comes with Xcode's command line tools) to debug them.

## Features

| Feature | From |
|---|---|
| Colours: reserved words (those that steer the program, `if` `for` `return`, apart from the rest), strings with their `{…}` interpolations as code, escapes, numbers, comments, symbols and operators, annotations; types, functions, properties and variables; contextual words where they are words (`requires`, `ensures`, `forall`, …) | the server's semantic tokens, which are the compiler's lexer and, for names, its parser and elaborator |
| Errors as you type, with quick fixes | the server |
| Hover, go to definition, references in the file, completion | the server |
| **Go to Symbol in Workspace** (`⌘T`): the declarations of every `.nv` file in the open folders | the server, from the outline of each file |
| Format Document, which also turns ASCII spellings into symbols (`->` → `→`, `forall` → `∀`) | the server (`nv fmt`) |
| Outline and breadcrumbs | the server |
| Typing a symbol: by name after a backslash, or as its ASCII spelling (see below) | the server, from the compiler's table of symbols |
| A faint hint under an ASCII spelling that has a symbol, with a quick fix that writes it | the server |
| **Run** and **Debug** above `fn main`, **Run tests** above a `@test` function; **Nordvest: Run File**, **Debug File** and **Test File** in the command palette and above the editor | the server says where; `nv run`, `nv test` and the debugger do the work |
| A debugger (see below) | `nv build -g` and `lldb-dap` |
| Bracket pairs, `//` and `/* */` commenting, an Enter key that indents after a line that opens a block | `language-configuration.json` |
| Colours before the server has answered, and in a Markdown preview | the grammar |
| The C of an `@c` or `@cpp` block coloured as C | the grammar, which hands the block to the editor's C grammar |

### Typing the symbols

| Type | Get |
|---|---|
| `\` and a name, then Enter, Tab or a space | The symbol: `\forall` → `∀`, `\in` → `∈`, `\le` → `≤`, `\alpha` → `α`. The list that opens holds every name. |
| An ASCII operator | Its symbol, as the last character is typed: `->` → `→`, `<=` → `≤`, `>=` → `≥`, `!=` → `≠`, `&&` → `∧`, <code>&#124;&#124;</code> → `∨`, `==>` → `⇒` |
| Anything, and then **Format Document** | Every ASCII spelling as its symbol, the words `forall`, `exists`, `sum`, `product` and `div` included |

Neither happens inside a string or a comment. The second is the editor's format-on-type, which the extension turns on for Nordvest files; `"[nordvest]": { "editor.formatOnType": false }` turns it off. The names are those the IntelliJ plugin takes: both read `lexer/Symbols.kt`.

### Debugging

Press F5 in a `.nv` file, or **Debug** above `fn main`; no `launch.json` is needed. The extension builds the program with `nv build -g` and starts `lldb-dap` with the toolchain's `nv_lldb.py` loaded, so that values are shown as the language writes them.

| | |
|---|---|
| Breakpoints | On any line of a `.nv` file, with conditions and hit counts as lldb takes them |
| Stepping | Over, into, out, continue, pause |
| Variables | Locals and parameters as Nordvest values (`[1, 2, 3]`, `"text"`, `Point(x: 1.0, y: 2.0)`), with their parts to open |
| Watch and the debug console | An expression in lldb's C syntax, evaluated in the selected frame |
| A panic | The program stops where it panicked, on its own frame, and the message is in the debug console; the runtime's frames above it are left out |
| Output | In the debug console |

A `launch.json` entry of type `nordvest` takes `program` (the `.nv` file), `args`, `cwd` and `stopAtPanic`.

What it does not do: the program cannot read the keyboard (lldb-dap 21 does not attach to a program it starts in a terminal, here; give it input as arguments or from a file), and `nv test` is not debugged.

## Settings

| Setting | Meaning |
|---|---|
| `nordvest.path` | The `nv` command to use. Empty by default, which means the first of these that exists: `tools/build/libs/nv.jar` in a workspace folder (the Nordvest repository itself, so that work on the compiler shows at once); `nv` on the `PATH`, so that the editor and the terminal are one compiler; the `nv.jar` inside the extension. The Nordvest output channel names the one that runs. |
| `nordvest.javaPath` | The `java` that runs `nv.jar`. Empty means `$JAVA_HOME/bin/java`, else `java` on the `PATH`. |
| `nordvest.lldbDapPath` | The `lldb-dap` to debug with. Empty means the one `xcrun` finds, else Homebrew's LLVM, else `lldb-dap` on the `PATH`. |
| `nordvest.hints.asciiSpellings` | Mark an ASCII spelling that has a symbol with a hint. On by default. |
| `nordvest.trace.server` | Log the conversation with the server in the output channel **Nordvest**. |

For Nordvest files the extension turns on semantic highlighting, whatever the colour theme says, and format-on-type, and sets indentation to four spaces.

## How it is put together

```
package.json                        the manifest: the language, the settings, the commands, the debugger
src/extension.ts                    starts `nv lsp`, runs files
src/toolchain.ts                    finds nv
src/debugger.ts                     builds with -g and sits between the editor and lldb-dap
syntaxes/nordvest.tmLanguage.json   generated: do not edit
language-configuration.json         generated: do not edit
scripts/server.mjs                  copies nv.jar into server/ for the package
test/grammar.test.mjs               the grammar against the compiler's lexer
test/vscode/                        the extension in a real Visual Studio Code
```

The extension decides nothing about the language. Where the run buttons go, what a backslash completes to, which `->` is an operator and which is in a string: each is a question to the server, which answers from `LanguageService` in the compiler, as it does for the IntelliJ plugin. `src/debugger.ts` is the one piece with work of its own: it passes the debug protocol between the editor and `lldb-dap`, and on the way takes the address off the front of each value and, at a panic, the runtime's frames off the top of the stack.

### Two layers of colour, one source

Visual Studio Code colours a file twice. A TextMate grammar, which is regular expressions the editor runs itself, colours at once; semantic tokens from the language server then replace those colours. Only the second can be right about Nordvest: whether `requires` is a clause or a variable is the parser's to say, and whether `[` closes an interval is the lexer's.

So the server sends a token for everything that has a colour (`LanguageService.colours` in the compiler: the lexer's pieces, and the names by their meaning), and the grammar is kept to what the editor needs from a grammar and nowhere else:

- **Where strings and comments are.** The editor asks the grammar, not the server, before it closes a bracket or a quote for you or colours a bracket pair.
- **The reserved words and the symbols**, so that a file is not plain text for the moment before the server answers, or where there is no server. For that moment it also guesses at names from their look (a capital letter is a type, a name before `(` a function); the server then puts them right.

The colours are the theme's. The server says what each stretch is, in the protocol's own words where it has them (`keyword`, `type`, `function`, `property`, `variable`, `string`, `number`, `comment`, `operator`, `decorator`), and `package.json` gives the theme a TextMate scope to fall back on for the rest: a keyword that steers the program is `keyword.control`, `true` `false` `nil` are `constant.language`, `self` is `variable.language`, an escape is `constant.character.escape`, and a contextual word such as `requires` is a keyword like any other. A quantifier (`∀`, `∑`) is a keyword and not an operator, since it opens a construct.

Both generated files come from `nv.compiler.editor.VsCode`, which reads the keyword table, `Symbols` and the word lists of `Indentation`. A new keyword or symbol reaches the extension with:

```bash
./gradlew :tools:vscodeFiles      # in the root of the repository
```

`VsCodeFilesTest` fails while the files on disk are stale, and holds the Enter key rules to `Indentation.after` for every line of every program in the repository.

### What the grammar gets wrong

The rules for strings and comments are the one place where the lexer is described a second time. `npm test` compares the two, character by character, over every conformance program, example and library module. What it cannot make agree is written down here:

- Inside an interpolation, square brackets are not paired, because in `{x ∈ [1, 5[}` they do not pair. A colon inside square brackets inside an interpolation, as in `"{["a": 1]}"`, is therefore taken for the start of a format, and the rest up to the `}` for text.
- A square bracket of an interval has no partner, so bracket matching is off around `[a, b[` and `]a, b[`. Square brackets are left out of bracket pair colouring for that reason.

## Testing

```bash
npm run check         # the types of src/
npm test              # the grammar against the lexer; needs tools/build/libs/nv.jar
npm run test:vscode   # downloads Visual Studio Code to .vscode-test/ and runs the extension in it; opens a window
```

## Not done

Each of these is left out for a reason, and none is half built.

- **Rename, and references across files.** The server answers from one file and what it imports; both need an index of who uses what across a workspace, which is a piece of work in the compiler and not in this extension. (Go to Symbol in Workspace needs only the declarations, which is why it is there.)
- **Inlay hints.** The same service would give them to both editors; nobody has asked.
- **Keyboard input while debugging, and debugging `nv test`**: see Debugging above.
- **Publishing.** The manifest has no licence, and the Marketplace wants a PNG icon and a publisher account.
