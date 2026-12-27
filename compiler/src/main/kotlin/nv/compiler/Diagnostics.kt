package nv.compiler

import nv.compiler.lexer.SourceSpan

/**
 * A change that repairs an error, as the compiler finds it: replace each span with its text.
 * [Fix] is the same thing with positions, as tools receive it.
 */
class Suggestion(val title: String, val edits: List<Pair<SourceSpan, String>>) {
    constructor(title: String, span: SourceSpan, text: String) : this(title, listOf(span to text))

    fun toFix(path: String) = Fix(title, edits.map { (s, text) -> TextEdit(path, s.start.line, s.start.col, s.end.line, s.end.col, text) })
}

/** Replace what lies from (line, column) up to but not including (endLine, endColumn) with [text]. Lines and columns count from 1; a column is a character. */
data class TextEdit(val file: String, val line: Int, val column: Int, val endLine: Int, val endColumn: Int, val text: String)

/** Edits that repair an error and can be applied without judgement. */
data class Fix(val title: String, val edits: List<TextEdit>)

/** What `nv explain` prints for a code: what the error means, a program that has it, and the program put right. */
class Explanation(val code: String, val text: String, val wrong: String? = null, val right: String? = null)

/**
 * The names of the compiler's errors. A code is a short name that stays the same when the
 * wording of a message changes: tools match on it, and `nv explain <code>` describes it.
 * An error that is raised with a message alone gets its code here, from the message.
 */
object ErrorCodes {
    const val SYNTAX = "syntax"
    const val OTHER = "other"

    private val byMessage: List<Pair<Regex, String>> = listOf(
        "is checked before the object exists" to "requires-names-field",
        "^type mismatch" to "type-mismatch",
        "^undefined name" to "undefined-name",
        "^undefined function" to "undefined-function",
        "^unknown type" to "unknown-type",
        "has no (member|method|field|static member|case|function|element)" to "no-member",
        "^missing argument" to "missing-argument",
        "^too many arguments|takes \\d+( to \\d+)? argument|takes no argument|needs \\d+ argument|this function takes|this lambda takes" to "wrong-argument-count",
        "has no parameter named" to "unknown-parameter",
        "is given twice" to "duplicate-argument",
        "^non-exhaustive match" to "non-exhaustive-match",
        "can end without returning" to "missing-return",
        "may be nil" to "may-be-nil",
        "is never nil|must be nullable|unwraps a nullable|needs a nullable|needs a Result or a nullable" to "not-nullable",
        "^cannot infer" to "cannot-infer",
        "declared with let" to "assign-to-let",
        "^cannot assign|cannot be assigned" to "not-assignable",
        "is private to|visible only inside" to "not-visible",
        "marked override|replaces the method" to "override",
        "^cannot find module|is not available yet|does not list '" to "unknown-module",
        "^nv\\.pkg:" to "package-file",
        "is in the library since nv" to "needs-newer-nv",
        "and this file imports them all" to "ambiguous-name",
        "a class of a compiled package is not open to subclasses" to "closed-class",
        "^this file is the module" to "module-name",
        "^operator .* is not defined|^cannot negate|does not define negation|^cannot mix" to "operator-not-defined",
        "declared twice|two parameters named|already has a field" to "duplicate-declaration",
        "^cannot iterate|cannot be iterated|cannot be summed" to "not-iterable",
        "is declared pure, but|must be declared pure|must be pure, but" to "not-pure",
        "gpu expression|gpu comprehension|gpu loop|^gpu |^`gpu`|on the gpu|^a Buffer holds|^Buffer needs|^Buffer has|^Buffer.from" to "gpu",
        "cannot be called" to "not-callable",
        "cannot be indexed|too many indices|takes one index|takes one key" to "not-indexable",
        "only allowed inside an unsafe block" to "needs-unsafe",
        "spawned block cannot capture" to "spawn-capture",
        "is a type, not a value" to "type-as-value",
        "^internal" to "internal",
        "^Unexpected character|^Unterminated|^Indentation mismatch|^Invalid|^Tab" to "lexical",
    ).map { Regex(it.first) to it.second }

    /** The code of an error that was raised with only [message]. */
    fun of(message: String): String = byMessage.firstOrNull { it.first.containsMatchIn(message) }?.second ?: OTHER

    private fun main(vararg lines: String) = "fn main()\n" + lines.joinToString("\n") { "    $it" } + "\n"

    val explanations: List<Explanation> = listOf(
        // ── habits from other languages ───────────────────────────────────
        Explanation("no-ternary", "There is no `c ? a : b`. `?` after an expression means only \"pass an error or nil on to my caller\". A choice between two values is `if c then a else b`.",
            main("let x = 5", "let y = x > 3 ? 1 : 0", "print(y)"), main("let x = 5", "let y = if x > 3 then 1 else 0", "print(y)")),
        Explanation("arrow-without-value", "`→ value` returns a value. A function that returns nothing is left early with the word `return`, which needs no value.",
            "fn show(n: int)\n    if n < 0\n        →\n    print(n)\n" + main("show(1)"), "fn show(n: int)\n    if n < 0\n        return\n    print(n)\n" + main("show(1)")),
        Explanation("match-arm-comma", "One arm of a `match` can stand for several values, and they are joined by `|`. A comma there is not a list of values.",
            "fn kind(op: str) → str\n    match op\n        \"Td\", \"TD\": → \"move\"\n        _: → \"other\"\n" + main("print(kind(\"Td\"))"),
            "fn kind(op: str) → str\n    match op\n        \"Td\" | \"TD\": → \"move\"\n        _: → \"other\"\n" + main("print(kind(\"Td\"))")),
        Explanation("no-dot-range", "There is no `a..b`. A range is written as the interval it is: `[a, b]` includes both ends, `[a, b[` leaves b out, `]a, b[` leaves both out. Where something is iterated (`for`, `∈`, a comprehension) `[a, b]` is the range; anywhere else it is an array of two elements.",
            main("for i in 0..3", "    print(i)"), main("for i in [0, 3[", "    print(i)")),
        Explanation("no-async", "Functions are not split into synchronous and asynchronous kinds, so there is no `async`. Every function is ordinary and a call that waits blocks its task. To run something at the same time, `spawn f()` gives a `Task<T>`, and `.wait()` gives its result.",
            "async fn fetch() → int\n    → 1\n" + main("print(fetch())"), "fn fetch() → int\n    → 1\n" + main("let t = spawn fetch()", "print(t.wait())")),
        Explanation("no-await", "There is no `await`: a call returns when it is done. The result of a task started with `spawn` is `task.wait()`.",
            "fn fetch() → int\n    → 1\n" + main("let v = await fetch()", "print(v)"), "fn fetch() → int\n    → 1\n" + main("let v = fetch()", "print(v)")),
        Explanation("no-go", "There is no `go`. A task is started with `spawn f()`, which gives a `Task<T>`.",
            "fn work()\n    print(1)\n" + main("go work()"), "fn work()\n    print(1)\n" + main("let t = spawn work()", "t.wait()")),
        Explanation("word-operator", "`and`, `or` and `not` are not words of the language. The logical operators are `∧`, `∨` and `¬`, or in ASCII `&&`, `||` and `!`.",
            main("let a = true", "if a and a", "    print(1)"), main("let a = true", "if a && a", "    print(1)")),
        Explanation("fn-keyword", "A function is declared with `fn`, its parameters with types, and its result after `→` (or `->`).",
            "def twice(a: int) → int\n    → a * 2\n" + main("print(twice(2))"), "fn twice(a: int) → int\n    → a * 2\n" + main("print(twice(2))")),
        Explanation("reserved-word", "A word the language uses in its grammar cannot name a variable, a parameter or a field: `in`, `is`, `as`, `match`, `type`, `xor` and the other words of declarations and statements. Many words are not reserved and are ordinary names outside their one place: those of contracts (`requires`, `ensures`, `example`, `invariant`, `model`, `old`, `result`), of `select` (`from`, `after`, `default`), and `static`, `override`, `get`, `set`.",
            "fn copy(in: str) → str\n    → in\n" + main("print(copy(\"a\"))"), "fn copy(source: str) → str\n    → source\n" + main("print(copy(\"a\"))")),
        Explanation("requires-names-field", "`requires` in the body of a class is the precondition of its constructor. It is checked before the object exists, so it can name the constructor's parameters and nothing of the object: not a field of the body, a property or a method. What must hold of the fields is an `invariant`, checked once they are set and after each `pub` method.",
            "class Tank(size: int)\n    requires level ≤ size\n    var level: int = 0\n" + main("print(Tank(3).level)"), "class Tank(size: int)\n    requires size ≥ 0\n    var level: int = 0\n    invariant level ≤ size\n" + main("print(Tank(3).level)")),
        Explanation("contract-misplaced", "`requires`, `ensures` and `example` open a body, before its first statement: of a function, a method, a computed property, a setter or a subscript. In the body of a class, `requires` is the precondition of the constructor and `invariant` what holds of the fields; `ensures` and `example` belong to a member. For a condition that holds in the middle of a body, write `assert`.",
            "fn half(n: int) → int\n    let h = n ÷ 2\n    ensures result == h\n    → h\n" + main("print(half(4))"), "fn half(n: int) → int\n    ensures result == n ÷ 2\n    → n ÷ 2\n" + main("print(half(4))")),
        Explanation("no-elif", "There is no `elif`; write `else if`.",
            main("let a = 1", "if a > 1", "    print(1)", "elif a > 0", "    print(2)"), main("let a = 1", "if a > 1", "    print(1)", "else if a > 0", "    print(2)")),
        Explanation("no-try-catch", "There is no `try`, `catch` or `finally`. A function that can fail returns a `Result` (or is declared `throws E`, which is the same thing), and the caller looks at what it got: `match f()` with the arms `Ok(v):` and `Err(e):` handles both cases, and `f()?` passes a failure to the caller. One handler for several calls is a function that holds the calls, each with `?`, and one `match` where it is called. What must run on the way out of a function goes in `defer`.",
            "fn half(n: int) throws str → int\n    if n % 2 != 0\n        throw \"odd\"\n    → n ÷ 2\n" + main("try", "    print(half(3))", "catch e: str", "    print(e)"),
            "fn half(n: int) throws str → int\n    if n % 2 != 0\n        throw \"odd\"\n    → n ÷ 2\n" + main("match half(3)", "    Ok(v): print(v)", "    Err(e): print(e)")),
        Explanation("throw-outside-throws", "`throw e` returns `Err(e)` from a function that can fail, so the function must be declared `throws E` or return a `Result`. To stop the program because something that cannot be handled has happened, call `panic(\"…\")`.",
            main("throw \"no\""), "fn check() throws str\n    throw \"no\"\n" + main("_ = check()")),
        Explanation("no-let-mut", "`let` declares a value that does not change. A variable that is assigned again is declared with `var`.",
            main("let mut k = 2", "k = 3", "print(k)"), main("var k = 2", "k = 3", "print(k)")),
        Explanation("no-const", "There is no `const`, `val`, `final` or `auto` in front of a declaration: `let x = …` declares a value and `var x = …` a variable.",
            main("const k = 2", "print(k)"), main("let k = 2", "print(k)")),
        Explanation("no-double-star", "Exponentiation is `^`, on integers and floats alike. (Exclusive or is `⊕` or `xor`.)",
            main("let k = 2 ** 3", "print(k)"), main("let k = 2 ^ 3", "print(k)")),
        Explanation("no-increment", "There is no `++` or `--`; write `x += 1` or `x -= 1`.",
            main("var i = 0", "i++", "print(i)"), main("var i = 0", "i += 1", "print(i)")),
        Explanation("colon-after-header", "The line that opens a block does not end in `:`. The block is the lines indented under it. (A `:` does follow the pattern of a match arm and the collection of a quantifier.)",
            main("let a = 1", "if a > 0:", "    print(1)"), main("let a = 1", "if a > 0", "    print(1)")),
        Explanation("braces-for-block", "Blocks are not written with `{` and `}`. A block is the lines indented under the line that opens it, and it ends where the indentation does.",
            "fn main() {\n    print(1)\n}\n", main("print(1)")),
        Explanation("body-on-fn-line", "The body of a function starts on the line after its declaration, indented. `→ expr` as a statement returns the value.",
            "fn one() → int → 1\n" + main("print(one())"), "fn one() → int\n    → 1\n" + main("print(one())")),
        Explanation("empty-interpolation", "Inside a string `{` always starts an interpolation, as in `\"x = {x}\"`. For the brace itself write `\\{`, or use a raw string `r\"…\"`, in which nothing is special (always for regular expressions).",
            main("print(\"value {}\")"), main("print(\"value \\{}\")")),
        Explanation("comment-as-division", "`//` always starts a comment, so in `a // 2` the `2` is not part of the expression and the value is `a`. Integer division is `a ÷ b`; `a / b` on integers is not rounded down for you. The error is raised only where the comment holds nothing but a number or a name and the line uses the value; a real comment belongs on a line of its own.",
            main("let a = 7 // 2", "print(a)"), main("let a = 7 ÷ 2", "print(a)")),
        // ── syntax ────────────────────────────────────────────────────────
        Explanation(SYNTAX, "The source does not follow the grammar at this point. The message names what was found and what could have stood there. Only the first error on a line is reported, and a statement that does not parse gives up its line and the block under it."),
        Explanation("expected-block", "A line that opens a block (`fn`, `if`, `for`, `while`, `match`, a class) must be followed by lines indented further than it.",
            main("let a = 1", "if a > 0", "print(1)"), main("let a = 1", "if a > 0", "    print(1)")),
        Explanation("unexpected-end", "The file ends in the middle of something: a bracket or a string is still open, or a block has no body."),
        Explanation("lexical", "The text cannot be split into words and symbols here: a character that belongs to no token, a string or comment that does not end, or indentation that matches no enclosing block."),
        // ── names ─────────────────────────────────────────────────────────
        Explanation("undefined-name", "No variable, parameter, function or constant of this name is in scope. A name is visible from its declaration to the end of its block. From another file it needs `pub` there and an `import` here. The absent value is `nil`, the booleans are `true` and `false`, and the object of a method is `self`.",
            main("let total = 3", "print(totl)"), main("let total = 3", "print(total)")),
        Explanation("undefined-function", "No function of this name is in scope. Printing is `print(x)`; a method is called on its value, as in `xs.length` or `s.trim()`.",
            main("show(3)"), main("print(3)")),
        Explanation("unknown-type", "No type of this name exists. The built-in types are `int`, `float`, `bool`, `str`, `char`; an array is `[T]`, a map `[K: V]`, a nullable `T?`, a function `(A, B) → R`.",
            main("let n: integer = 3", "print(n)"), main("let n: int = 3", "print(n)")),
        Explanation("no-member", "The type has no field, property or method of this name. `nv api` is to list what a type has; until it exists, the library's declarations are in stdlib/std.",
            main("let xs = [1, 2]", "print(xs.lenght)"), main("let xs = [1, 2]", "print(xs.length)")),
        Explanation("type-as-value", "The name of a type stands where a value is needed. A value of a class is made by calling it: `Point(1, 2)`.",
            "class Point(x: int)\n" + main("let p = Point", "print(1)"), "class Point(x: int)\n" + main("let p = Point(1)", "print(1)")),
        Explanation("unknown-module", "The module of an `import` was not found. A library module is `std.name`. In a package (a directory with an `nv.pkg`) `import a.b` is the module `b` of the dependency `a` that nv.pkg lists, or else `a/b.nv` under the package's own root. Outside a package it is a file beside the program: `a/b.nv`, then `b.nv`. Some library modules are planned and not written yet (`std.toml`, `std.net`, `std.sql` and others); the error names them.",
            "import nosuch.thing\n" + main("print(1)"), main("print(1)")),
        Explanation("closed-class", "A class of a compiled package cannot be extended by a program that uses the package. The package's code was compiled with no subclass in sight and calls the methods of its class directly, so an override would not be called. Implement an interface that the package exports, or keep an object of the class in a field and forward to it: `class Mine(inner: Theirs) : TheirInterface by inner`. A package that means a type to be extended exports an interface for it."),
        Explanation("ambiguous-name", "A name is looked up in the file's own declarations first, then in the files it imports, then in the library. When two imported files both declare the name and the file itself does not, the use does not say which is meant. Write the module in front: `shapes.area(x)` for the `area` of the module `shapes`. A declaration in the file itself always wins, so a private helper never collides with one of the same name in another file."),
        Explanation("package-file", "The `nv.pkg` of the package, or of one it depends on, cannot be used as it stands. The file holds `name`, `version`, `description` and, for an executable, `entry` (the file with `main`), each a string in double quotes, and `license`; then `[dependencies]`, one line for each: `pdf = { path = \"../pdf\" }`, or from git `pdf = { git = \"<url>\", version = \"1.0.0\" }`, which is the tag `v1.0.0` (with `dir = \"pdf\"` the package is in that directory of the repository and the tag is `pdf/v1.0.0`). The name of a dependency is the name its own nv.pkg gives. `nv pkg install` fetches the dependencies from git and writes nv.lock, the list of every package of the build; an error that says to run it means that nv.lock or the cache does not have what nv.pkg now asks for."),
        Explanation("needs-newer-nv", "The `nv = \"…\"` line of an nv.pkg is the oldest compiler the package promises to build with, and the library is part of the compiler. A declaration of the library marked `@since(\"0.3.0\")` arrived with that version, so a package that states an older one cannot use it: someone with the older nv would get an unknown name. Raise the line to the version named, or do without the declaration. `nv api <name>` shows the `@since` of a declaration."),
        Explanation("module-name", "In a package the place of a file gives its module a name: `<package>.<path from src/>`, so `src/render/glyphs.nv` of the package `pdf` is `pdf.render.glyphs`, whatever the package's directory is called. A `module` line is not needed there. One that is written must say that name."),
        Explanation("not-visible", "The declaration exists in another file and is not exported. Without `pub` a declaration belongs to its file; `pub(pkg)` shares it with its package (the files under one `nv.pkg`, or of one directory where there is none); `pub` exports it."),
        Explanation("duplicate-declaration", "Two declarations in one scope have the same name: two functions, two types, two parameters, or a field and a parameter.",
            "fn f() → int\n    → 1\nfn f() → int\n    → 2\n" + main("print(f())"), "fn f() → int\n    → 1\nfn g() → int\n    → 2\n" + main("print(f() + g())")),
        // ── types ─────────────────────────────────────────────────────────
        Explanation("type-mismatch", "A value of one type stands where another is needed. `expected` is what the place requires, `found` what the expression has. There are no implicit conversions between `int`, `float` and `str`: write `n.toFloat()`, `x.toInt()`, `\"{n}\"`.",
            main("let s: int = \"hi\"", "print(s)"), main("let s: str = \"hi\"", "print(s)")),
        Explanation("operator-not-defined", "The operator has no meaning for these operand types. Arithmetic needs both sides of one numeric type; a nullable must be unwrapped first (`??`, `if let`).",
            main("let n: int? = nil", "print(n + 1)"), main("let n: int? = nil", "print((n ?? 0) + 1)")),
        Explanation("cannot-infer", "The type of an expression cannot be worked out from what is written, most often a `nil` or an empty literal with nothing to say what it holds. Add a type annotation.",
            main("let n = nil", "print(1)"), main("let n: int? = nil", "print(1)")),
        Explanation("method-not-called", "A method is named without its brackets where its text is wanted, in an interpolation or a `print`. That is the method itself, as a value, and it has no text. Write the brackets to call it.",
            "class Tank(pub litres: int)\n    pub fn half() → int\n        → litres ÷ 2\n" + main("print(\"{Tank(8).half}\")"),
            "class Tank(pub litres: int)\n    pub fn half() → int\n        → litres ÷ 2\n" + main("print(\"{Tank(8).half()}\")")),
        Explanation("may-be-nil", "A member is used on a value that may be nil. Use `?.` to get nil when it is, `??` to give a default, or `if let` to work with the value when there is one.",
            main("let s: str? = nil", "print(s.length)"), main("let s: str? = nil", "print(s?.length ?? 0)")),
        Explanation("not-nullable", "`??`, `!`, `?`, `if let` and `guard let` take a value that may be absent: a nullable or a Result. This value never is.",
            main("let n = 3", "print(n ?? 0)"), main("let n: int? = 3", "print(n ?? 0)")),
        Explanation("missing-return", "A function with a return type must return a value on every path through its body. `→ expr` returns; an `if` without `else` or a `match` that does not cover every case leaves a path that ends without one.",
            "fn sign(n: int) → int\n    if n > 0\n        → 1\n" + main("print(sign(2))"), "fn sign(n: int) → int\n    if n > 0\n        → 1\n    → 0\n" + main("print(sign(2))")),
        Explanation("non-exhaustive-match", "A `match` must have an arm for every value: each variant of a sealed class, each case of an enum, both booleans, nil for a nullable. `_:` covers what is left.",
            "enum Color\n    Red\n    Green\nfn name(c: Color) → str\n    match c\n        Red: → \"red\"\n" + main("print(name(Color.Red))"),
            "enum Color\n    Red\n    Green\nfn name(c: Color) → str\n    match c\n        Red: → \"red\"\n        Green: → \"green\"\n" + main("print(name(Color.Red))")),
        // ── calls ─────────────────────────────────────────────────────────
        Explanation("missing-argument", "A call leaves out a parameter that has no default. The message shows the signature.",
            "fn f(a: int, b: int) → int\n    → a + b\n" + main("print(f(1))"), "fn f(a: int, b: int) → int\n    → a + b\n" + main("print(f(1, 2))")),
        Explanation("wrong-argument-count", "A call gives more or fewer arguments than the function, method or lambda takes.",
            "fn f(a: int) → int\n    → a\n" + main("print(f(1, 2))"), "fn f(a: int) → int\n    → a\n" + main("print(f(1))")),
        Explanation("unknown-parameter", "A named argument uses a name that is not one of the parameters. The message shows the signature.",
            "fn f(a: int) → int\n    → a\n" + main("print(f(b: 1))"), "fn f(a: int) → int\n    → a\n" + main("print(f(a: 1))")),
        Explanation("duplicate-argument", "A parameter is given twice in one call: by position and by name, or twice by name.",
            "fn f(a: int) → int\n    → a\n" + main("print(f(1, a: 2))"), "fn f(a: int) → int\n    → a\n" + main("print(f(a: 2))")),
        Explanation("not-pure", "A `pure fn` has no effect outside what it is given: it does not print or read, use a global that can change, start tasks, or call a function that is not declared `pure`. It may change objects it made or was passed.",
            "pure fn f(x: int) → int\n    print(x)\n    → x\n" + main("print(f(1))"), "pure fn f(x: int) → int\n    → x\n" + main("print(f(1))")),
        Explanation("gpu", "`gpu` after the collection of a comprehension or of ∑, ∏, ∀ and ∃ computes the elements or terms on the graphics processor, and on every core of a machine without one. It ranges over one interval of whole numbers, or two in a comprehension, and gives a `Buffer<f32>`, `Buffer<i32>` or `Buffer<f32x4>`. The body is a kernel: it computes with int, float, bool, f64x2 and f64x4, uses `if` and loops, calls functions that do the same, and reads Buffers and plain values from outside. It cannot use strings, arrays, objects, lambdas or recursion, and it changes nothing outside itself. Inside it a `float` has 32 bits. An array becomes a Buffer with `Buffer.from(xs)`.",
            main("let xs = [1.0, 2.0, 3.0]", "let ys = [xs[i] * 2.0 for i in [0, 3[ gpu]", "print(ys)"), main("let xs = Buffer.from([1.0, 2.0, 3.0])", "let ys = [xs[i] * 2.0 for i in [0, 3[ gpu]", "print(ys)")),
        Explanation("hole", "From `nv check`: a note, not an error. `todo()` stands where code is still to be written. It takes whatever type its place needs, so everything around it is checked, and the note says which type that is. Reaching it when the program runs is a panic, `not implemented`; `todo(\"why\")` adds the text."),
        Explanation("unproved", "From `nv prove`: Lean did not prove the `ensures` clauses of a `pure fn`, or a law, from the function's body and its `requires` clauses. It does not say the clause is false: `nv test` looks for a counterexample, and a clause that survives it may need a loop `invariant`, a `decreases`, or a `requires` the proof can use. The field `lean` of the diagnostic (and the lines under `unproved` in the text report) hold the goal that was left."),
        Explanation("not-provable", "From `nv prove`: a note, not an error. The function was left out because it, or something it calls, uses a construct with no model in Lean yet, or is not declared `pure`. The message names the construct. Its contracts are still checked when the program runs."),
        Explanation("unused-result", "A call that gives a `Result` stands as a statement, so whether it failed is never looked at. Pass the failure to the caller with `?`, handle both cases with `match`, keep it in a variable, or write `_ = f()` to say that the outcome does not matter.",
            "fn save(n: int) → Result<int, str>\n    → if n < 0 then Err(\"negative\") else Ok(n)\n" + main("save(1)", "print(1)"),
            "fn save(n: int) → Result<int, str>\n    → if n < 0 then Err(\"negative\") else Ok(n)\n" + main("_ = save(1)", "print(1)")),
        Explanation("not-callable", "The value in front of `(…)` is not a function, a lambda or a type."),
        Explanation("not-indexable", "`x[i]` needs an array, a map, a string, a pointer or a type with `fn [](…)`, and the number of indices that type takes.",
            main("let n = 3", "print(n[0])"), main("let n = [3]", "print(n[0])")),
        Explanation("pair-is-interval", "Where something is iterated (`for`, `∈`, a comprehension), `[a, b]` is the closed interval from a to b, so `for i in [1, 3]` runs three times. Its ends must be int. A literal whose elements are written as strings, floats, tuples or arrays is taken as the array of two elements; with two names the compiler cannot tell, and reads an interval. For the array, give it a name first.",
            main("let a = \"x\"", "let b = \"y\"", "for s in [a, b]", "    print(s)"), main("let a = \"x\"", "let b = \"y\"", "let pair = [a, b]", "for s in pair", "    print(s)")),
        Explanation("not-iterable", "`for`, `∑`, `∀` and the others range over an array, a map, a string, an interval, a `Sequence<T>` or a type with `next() → T?`.",
            main("let n = 3", "for i in n", "    print(i)"), main("let n = 3", "for i in [0, n[", "    print(i)")),
        // ── assignment and declarations ───────────────────────────────────
        Explanation("assign-to-let", "A name declared with `let` keeps its value. Declare it with `var` to assign to it again.",
            main("let k = 2", "k = 3", "print(k)"), main("var k = 2", "k = 3", "print(k)")),
        Explanation("not-assignable", "The left side of an assignment is not a variable, a `var` field, or an element of an array or map."),
        Explanation("override", "`override fn` is required on a method that replaces one of a superclass, and is an error on a method that replaces nothing.",
            "class A\n    fn name() → str\n        → \"a\"\nclass B : A\n    fn name() → str\n        → \"b\"\n" + main("print(B().name())"),
            "class A\n    fn name() → str\n        → \"a\"\nclass B : A\n    override fn name() → str\n        → \"b\"\n" + main("print(B().name())")),
        Explanation("needs-unsafe", "Reading, writing or offsetting a `ptr<T>` is allowed only inside an `unsafe` block."),
        Explanation("no-cxx-extern", "There is no `@extern(cxx: …)`. `@extern` declares a C function by its symbol; a C++ name alone does not say which overload or template is meant, nor what `this` is. C++ is called from a `@cpp` block in the body of a function: the block sees the variables it names, and the C++ compiler finds the function. `@include(\"x.h\")` compiles a header in.",
            "@extern(cxx: \"std::abs\")\nfn magnitude(x: float) → float\n\n" + main("print(magnitude(-2.0))"),
            "fn magnitude(x: float) → float\n    var y = x\n    @cpp\n        y = std::abs(y);\n    → y\n\n" + main("print(magnitude(-2.0))")),
        Explanation("no-c-layout", "There is no `@CLayout`. A struct, class or record of a program is an object with a header, and its fields are words: it is never the bytes of a C struct. An `@c` block takes numbers, bools, chars, strings, `ptr<T>`, `[int]` and `[float]`, so pass the fields as separate variables and build the C struct inside the block. (A variable the block names is that variable wherever its name stands in the block, also as the name of a C field: give the variables names the C code does not use.) A C struct that only C code reads stays behind a `ptr<T>`.",
            "@CLayout\nstruct Vec3(x: float, y: float, z: float)\n\n" + main("print(Vec3(1.0, 2.0, 2.0).x)"),
            "struct Vec3(x: float, y: float, z: float)\n\nfn length(v: Vec3) → float\n    let vx = v.x\n    let vy = v.y\n    let vz = v.z\n    var d = 0.0\n    @c\n        struct { double x, y, z; } c = { vx, vy, vz };\n        d = sqrt(c.x * c.x + c.y * c.y + c.z * c.z);\n    → d\n\n" + main("print(length(Vec3(1.0, 2.0, 2.0)))")),
        Explanation("spawn-capture", "A spawned block runs at the same time as the code after it, so it may not share a `var` with it. Copy the value in with `spawn [copy name]`, or pass it to a function: `spawn f(name)`."),
        Explanation("internal", "The compiler reached a state it was not written for. This is a fault in the compiler, not in the program."),
        Explanation(OTHER, "An error that has no code of its own yet. The message is all there is."),
    )

    val all: Set<String> get() = explanations.map { it.code }.toSet()
    fun explain(code: String): Explanation? = explanations.firstOrNull { it.code == code }
}
