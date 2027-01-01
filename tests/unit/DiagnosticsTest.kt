package nv.tests

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * What the compiler says about a mistake: one error for each, in the words of the source and
 * not of the parser, and for a habit from another language the Nordvest form (ADR-006).
 */
class DiagnosticsTest : NvCompilerTestBase() {

    /** The only error is one that contains [fragment]. */
    private fun one(fragment: String, src: String) {
        val errors = compileErrors(src)
        assertEquals(1, errors.size, "expected one error, got: $errors")
        assertTrue(errors[0].contains(fragment), "expected an error containing '$fragment', got: $errors")
    }

    private fun body(vararg lines: String) = "fn main()\n" + lines.joinToString("\n") { "    $it" } + "\n"

    // ── habits from other languages ───────────────────────────────────────

    @Test fun `ternary operator`() = one("write `if c then a else b`", body("let x = 5", "let y = x > 3 ? 1 : 0", "print(y)"))

    @Test fun `dotted range`() = one("a range is an interval", body("for i in 0..10", "    print(i)"))

    @Test fun `dotted half-open range`() = one("a range is an interval", body("for i in 0..<10", "    print(i)"))

    @Test fun `a reserved word as a parameter name`() {
        val errors = compileErrors("fn copy(in: str) → str\n    → \"\"\nfn main()\n    print(copy(\"a\"))\n")
        assertTrue(errors.first().contains("`in` is a word of the language"), errors.toString())
    }

    @Test fun `if let with then on its line`() =
        one("`if let` takes its branches as indented blocks", "fn find(n: int) → int?\n    → if n > 0 then n else nil\nfn main()\n    if let x = find(3) then print(x) else print(0)\n")

    @Test fun `ensures in the body of a class`() = one("the body of a class takes `requires`", "class Ratio(n: int, d: int)\n    ensures d != 0\nfn main()\n    print(Ratio(1, 2).d)\n")

    @Test fun `a clause after the first statement`() =
        one("is a clause only at the top of a body", "fn half(n: int) → int\n    let h = n ÷ 2\n    ensures result == h\n    → h\nfn main()\n    print(half(4))\n")

    @Test fun `a field in the requires of a class`() =
        one("is checked before the object exists", "class A(n: int)\n    requires limit > n\n    var limit: int = 10\nfn main()\n    print(A(1).limit)\n")

    @Test fun `a select arm without from`() {
        val errors = compileErrors("fn main()\n    let ch = Channel<int>(1)\n    select\n        v in ch:\n            print(v)\n")
        assertTrue(errors.first().contains("`from` and a channel"), errors.toString())
    }

    @Test fun `async function`() = one("there is no `async`", "async fn fetch() → int\n    → 1\nfn main()\n    print(fetch())\n")

    @Test fun `try and catch`() = one("there is no `try` / `catch`", "fn f() throws str → int\n    → 1\nfn main()\n    try\n        print(f())\n    catch e: str\n        print(e)\n    finally\n        print(2)\n    print(3)\n")

    @Test fun `a catch on its own`() = one("there is no `try` / `catch`", body("print(1)", "catch e", "    print(e)"))

    @Test fun `throw where nothing can fail`() = one("`throw` needs a function declared `throws E`", body("throw \"no\""))

    @Test fun `a name from another language finds the library's own, through aka`() {
        one("did you mean 'readText'?", body("let p = Path(\"a\")", "print(p.slurp())"))
        one("did you mean 'env'?", body("print(getenv(\"HOME\"))"))
    }

    @Test fun await() = one("there is no `await`", "fn fetch() → int\n    → 1\nfn main()\n    let v = await fetch()\n    print(v)\n")

    @Test fun `empty braces in a string`() = one("starts an interpolation", body("print(\"value {}\")", "print(1)"))
    @Test fun `a brace meant as text, with a quote after it`() = one("for the brace itself write", body("print(\"{\\\"a\\\": 1}\")", "print(1)"))

    @Test fun `membership written with in is a condition`() =
        assertEquals(emptyList<String>(), compileErrors(body("let xs = [1, 2]", "print(3 in xs)")))

    @Test fun `integer division written as a comment`() = one("integer division is `a ÷ b`", body("let a = 7 // 2", "print(a)"))

    @Test fun `division by a name written as a comment`() =
        one("integer division is `a ÷ b`", body("let n = 2", "let a = 7 // n", "print(a)"))

    @Test fun `a note of the output after a call is a comment`() {
        assertEquals(emptyList<String>(), compileErrors(body("let a = 7", "print(a)        // 7", "print(a) // 7", "let b = a   // 7", "print(b)")))
    }

    @Test fun `and, or, not as words`() = one("write `∧` or `&&`", body("let a = true", "if a and a", "    print(1)"))

    @Test fun `python colon after a condition`() = one("no `:` at the end of this line", body("let a = 1", "if a > 0:", "    print(1)"))

    @Test fun `braces around a body`() = one("blocks are not written with `{` and `}`", "fn main() {\n    let a = 1\n    print(a)\n}\n")

    @Test fun `def for fn`() = one("declared with `fn`", "def helper(a: int) → int\n    → a\nfn main()\n    print(1)\n")

    @Test fun `let mut`() = one("there is no `let mut`", body("let mut k = 2", "print(1)"))

    @Test fun `increment operator`() = one("write `x += 1`", body("var i = 0", "i++", "print(i)"))

    @Test fun `power written with two stars`() = one("exponentiation is `^`", body("let k = 2 ** 3", "print(1)"))

    @Test fun `function body on the declaration line`() = one("body goes on the next line", "fn one() → int → 1\nfn main()\n    print(1)\n")

    @Test fun `null for nil`() = one("the absent value is `nil`", body("let n: int? = null", "print(1)"))

    // ── one mistake, one error ────────────────────────────────────────────

    @Test fun `no token kind is named`() {
        val programs = listOf(
            body("let y = (1 + ", "print(y)"), body("print(\"a {1 +}\")"), body("let = 3"), body("for in xs", "    print(1)"),
            "class\nfn main()\n    print(1)\n", body("match 3", "    1 → 2"), body("x = = 3"),
        )
        for (p in programs) for (e in compileErrors(p)) {
            assertTrue(Regex("\\b[A-Z]{3,}(_[A-Z]+)*\\b").find(e) == null, "a token kind in: $e")
            assertTrue(!e.contains(" at ") || !Regex("at \\d+:\\d+").containsMatchIn(e), "a position inside the message: $e")
        }
    }

    @Test fun `type errors are reported beside a syntax error`() {
        val errors = compileErrors(body("let x: int = \"a\"", "for i in 0..10", "    print(i)", "let y: str = 3"))
        assertEquals(3, errors.size, "$errors")
        assertTrue(errors[0].contains("expected int, found str"), "$errors")
        assertTrue(errors[1].contains("a range is an interval"), "$errors")
        assertTrue(errors[2].contains("expected str, found int"), "$errors")
    }

    @Test fun `a block whose first line failed does not take the statements after it`() {
        val errors = compileErrors(body("let xs = [1]", "if 3 in in xs", "    print(1)", "let y: str = 3"))
        assertEquals(2, errors.size, "$errors")
        assertTrue(errors[1].contains("expected str, found int"), "$errors")
    }

    @Test fun `a use of a variable whose declaration failed is not an error`() =
        one("undefined function 'nothing'", body("let r = nothing(1)", "print(r)", "let s = r + 1", "print(s)"))

    @Test fun `a use of a variable declared on a line with a syntax error is not an error`() =
        one("write `if c then a else b`", body("let y = 1 > 0 ? 1 : 0", "print(y + 1)"))

    @Test fun `a return that fails to type-check is still a return`() =
        one("expected str, found int", "fn f(x: int) → str\n    → x + 1\nfn main()\n    print(f(1))\n")

    @Test fun `errors come in the order of the lines`() {
        val errors = compileErrors(body("print(a1)", "let y = 1 > 0 ? 1 : 0", "print(a2)"))
        assertEquals(listOf("a1", "if c then", "a2"), errors.map { e -> listOf("a1", "if c then", "a2").first { e.contains(it) } })
    }

    // ── content ────────────────────────────────────────────────────────────

    @Test fun `misspelt member of an array`() = one("did you mean 'length'?", body("let xs = [1]", "print(xs.lenght)"))

    @Test fun `a static member under another name`() = one("did you mean 'Bytes.of'?", body("let b = Bytes.from([1, 2])", "print(b.length)"))

    @Test fun `misspelt static member`() = one("did you mean 'zeros'?", body("let b = Bytes.zeroes(3)", "print(b.length)"))

    @Test fun `misspelt method of an int`() = one("did you mean 'toFloat'?", body("let n = 3", "print(n.toFlot())"))

    @Test fun `misspelt method of a float`() = one("did you mean 'floor'?", body("let x = 3.5", "print(x.flor())"))

    @Test fun `misspelt method of a char`() = one("did you mean 'isDigit'?", body("let c = 'a'", "print(c.isDigt())"))

    @Test fun `misspelt method of a result`() =
        one("did you mean 'unwrapOr'?", "fn f() → Result<int, str>\n    → Ok(1)\nfn main()\n    print(f().unwrapOrr(0))\n")

    @Test fun `misspelt method of a task`() = one("did you mean 'wait'?", "fn f() → int\n    → 1\nfn main()\n    let t = spawn f()\n    print(t.wiat())\n")

    @Test fun `a pair of names after in is an interval, and the error says so`() =
        one("is the interval from a to b", body("let a = \"x\"", "let b = \"y\"", "for s in [a, b]", "    print(s)"))

    @Test fun `a lexical error has its place in the span, not in the message`() {
        val e = (nv.compiler.Compiler.compile("fn main()\n    let s = \"abc\n", "<test>") as nv.compiler.CompileResult.Failure).errors
        assertEquals(1, e.size, e.toString())
        assertTrue(!Regex("\\d+:\\d+").containsMatchIn(e[0].message), e[0].message)
        assertEquals(2, e[0].line)
    }

    private val save = "fn save(n: int) → Result<int, str>\n    → if n < 0 then Err(\"negative\") else Ok(n)\n"

    @Test fun `a Result that is dropped is an error`() = one("that nothing uses", save + body("save(1)", "print(1)"))

    @Test fun `also as the last line of a function that returns nothing`() = one("that nothing uses", save + body("print(1)", "save(1)"))

    @Test fun `also from a throws function outside try`() =
        one("that nothing uses", "fn store(n: int) throws str → int\n    → n\n" + body("store(1)", "print(1)"))

    @Test fun `a Result may be discarded with an underscore, passed on, or returned`() {
        assertEquals(emptyList<String>(), compileErrors(save + body("_ = save(1)", "let r = save(2)", "print(r.isOk())")))
        assertEquals(emptyList<String>(), compileErrors(save + "fn twice(n: int) → Result<int, str>\n    save(n)?\n    save(n)\n" + body("print(twice(1).isOk())")))
    }

    @Test fun `the underscore takes only plain assignment`() = one("takes only `=`", body("_ += 1"))

    @Test fun `misspelt method of a string`() = one("did you mean 'trim'?", body("let s = \"a\"", "print(s.trin())"))

    @Test fun `misspelt method of a class`() =
        one("did you mean 'double'?", "class P(x: int)\n    fn double() → int\n        → x * 2\nfn main()\n    print(P(1).duble())\n")

    @Test fun `a missing argument shows the signature`() =
        one("in call to `f(a: int, b: str) → int`", "fn f(a: int, b: str) → int\n    → a\nfn main()\n    print(f(1))\n")

    @Test fun `a constructor is named as it is written`() =
        one("in call to `P(x: int, y: int)`", "class P(x: int, y: int)\nfn main()\n    let p = P(1)\n    print(1)\n")

    @Test fun `a mismatched argument names its parameter`() =
        one("for parameter 'a' of `f(a: int) → int`", "fn f(a: int) → int\n    → a\nfn main()\n    print(f(2.5))\n")

    // ── Names that are not found, and cases that are missing ─────────────────

    @Test fun `an undefined function is reported with its name and position`() {
        val errors = checkErrors("fn f()\n    let result = calcualte(42)\n")
        val err = errors.single()
        assertTrue("calcualte" in err.message, err.message)
        assertEquals(2, err.line)
    }

    @Test fun `a misspelt name gets a did-you-mean suggestion`() {
        val errors = checkErrors("""
            fn calculate(x: int) → int
                → x * 2

            fn main()
                let total = 5
                let r = calcualte(totl)
        """.trimIndent())
        assertTrue(errors.any { "did you mean 'calculate'" in it.message } || errors.any { "did you mean 'total'" in it.message },
            errors.map { it.message }.toString())
    }

    @Test fun `a name with nothing close gets no suggestion`() {
        val errors = checkErrors("fn main()\n    println(zzzzqqq)\n")
        assertTrue(errors.isNotEmpty() && errors.none { "did you mean" in it.message }, errors.map { it.message }.toString())
    }

    @Test fun `a misspelt type gets a did-you-mean suggestion`() {
        val errors = checkErrors("class Account(id: int)\nfn f(a: Acount) → int\n    → 1\n")
        assertTrue(errors.any { "did you mean 'Account'" in it.message }, errors.map { it.message }.toString())
    }

    @Test fun `NonExhaustiveMatch error lists missing cases`() {
        val src = """
            sealed class Shape
                Circle(radius: float)
                Rect(w: float, h: float)

            fn area(s: Shape) → float
                match s
                    Circle(r): → 3.14 * r * r
        """.trimIndent()
        val result = nv.compiler.Compiler.compile(src, "<test>")
        assertTrue(result is nv.compiler.CompileResult.Failure)
        val errors = (result as nv.compiler.CompileResult.Failure).errors
        val missing = errors.find { it.message.contains("Rect") || it.message.contains("non-exhaustive") || it.message.contains("missing") }
        assertTrue(missing != null, "Should report missing Rect arm; errors: ${errors.map { it.message }}")
    }

    // ── found while writing the pdf packages ──────────────────────────────

    @Test fun `an arrow with no value says to write return, and the fix does`() {
        val e = (nv.compiler.Compiler.compile("fn show(n: int)\n    if n < 0\n        →\n    print(n)\nfn main()\n    show(1)\n", "t.nv") as nv.compiler.CompileResult.Failure).errors.single()
        assertEquals("arrow-without-value", e.code)
        assertTrue("write `return`" in e.message, e.message)
        assertEquals("return", e.fixes.single().edits.single().text)
    }

    @Test fun `an argument that a method of a number does not take is an error`() {
        fun message(body: String) = (nv.compiler.Compiler.compile("fn main()\n    $body\n", "t.nv") as nv.compiler.CompileResult.Failure).errors.single().let { it.code to it.message }
        assertEquals("wrong-argument-count" to "'round' takes no argument, but 1 was given; it gives a whole number as a float. For a number of decimals, `x.toFixed(2)` or `\"{x:.2f}\"` gives the text",
            message("print((12.566).round(2))"))
        assertEquals("wrong-argument-count" to "'pow' takes 1 argument, but 2 were given", message("print((2.0).pow(3.0, 4.0))"))
        assertEquals("wrong-argument-count" to "'countOnes' takes no argument, but 1 was given", message("print((7).countOnes(1))"))
    }

    @Test fun `a method without its brackets where a value is shown`() {
        val tank = "class Tank(pub litres: int)\n    pub fn half() → int\n        → litres ÷ 2\n"
        one("is a method: write `half()` to call it", tank + body("print(\"{Tank(8).half}\")"))
        one("is a method: write `half()` to call it", tank + body("print(Tank(8).half)"))
        assertTrue(compileErrors(tank + body("let f = Tank(8).half", "print(f())")).isEmpty())
    }

    @Test fun `a comma between the values of a match arm says to write a bar, and the fix does`() {
        val src = "fn kind(op: str) → str\n    match op\n        \"Td\", \"TD\": → \"move\"\n        _: → \"other\"\nfn main()\n    print(kind(\"Td\"))\n"
        val e = (nv.compiler.Compiler.compile(src, "t.nv") as nv.compiler.CompileResult.Failure).errors.single()
        assertEquals("match-arm-comma", e.code)
        assertEquals(" |", e.fixes.single().edits.single().text)
    }

    @Test fun `the parked C annotations say what to write`() {
        one("there is no @extern(cxx: …)", "@extern(cxx: \"Lib::dot\", lib: \"lib\")\nfn dot(a: float, b: float) → float\n" + body("print(dot(1.0, 2.0))"))
        one("there is no @CLayout", "@CLayout\nstruct Vec3(x: float, y: float, z: float)\n" + body("print(Vec3(1.0, 2.0, 3.0).x)"))
        one("there is no @CLayout", "@CLayout\nclass Vec3(x: float, y: float, z: float)\n" + body("print(Vec3(1.0, 2.0, 3.0).x)"))
    }

    @Test fun `an annotation nothing knows is an error that names the nearest`() {
        one("there is no @tset; did you mean @test?", "@tset\nfn adds()\n    assert 1 + 1 == 2\n" + body("print(1)"))
        one("there is no @Wibble.", "@Wibble\nstruct P(x: float)\n" + body("print(P(1.0).x)"))
        one("@extern has no argument 'fm'; it takes `fn:` and `lib:`", "@extern(fm: \"cos\")\nfn cosine(x: float) → float\n" + body("print(cosine(0.0))"))
        val e = (nv.compiler.Compiler.compile("@Test\nfn adds()\n    assert 1 + 1 == 2\n" + body("print(1)"), "t.nv") as nv.compiler.CompileResult.Failure).errors.single()
        assertEquals("unknown-annotation", e.code)
        assertEquals("@test", e.fixes.single().edits.single().text)
    }

    @Test fun `arguments for a superclass`() = one("a superclass is named without arguments",
        "class Rect(w: float, h: float)\nclass Square(side: float) : Rect(side, side)\n" + body("print(Square(2.0).w)"))
    @Test fun `a field of a struct that a map gave`() = one("this struct is a copy",
        "struct P(x: float, y: float)\n" + body("let places = [\"home\": P(1.0, 2.0)]", "places[\"home\"]!.x = 5.0"))
    @Test fun `a chained comparison`() = one("a chain of comparisons runs one way", body("let i = 3", "print(0 ≤ i > 5)"))

    @Test fun `a reserved word as a field name is one error, and constructing the type is not a second`() =
        one("`by` is a word of the language", "struct Scale(by: float, k: float)\n" + body("print(Scale(1.0, 2.0).k)"))

    @Test fun `a match with arms on lines of their own inside brackets`() {
        val errors = compileErrors("fn f(n: int) → int\n    → n\nfn main()\n    let k = 2\n    print(f(match k\n        0: → 1\n        _: → 2\n    ))\n")
        assertTrue(errors.first().contains("cannot stand inside brackets"), errors.toString())
    }

    @Test fun `a static function in an extension of a built-in type`() =
        one("`static fn` is added to a class, struct or record", "extend int\n    static fn zero() → int\n        → 0\nfn main()\n    print(1)\n")

    @Test fun `a Result in a string`() =
        one("its text is `Ok(…)` or `Err(…)`, never the value", "fn g() → Result<int, str>\n    → Ok(1)\n" + body("print(\"got {g()}\")"))

    @Test fun `a question mark with nowhere to pass the error`() {
        val errors = compileErrors("fn g() → Result<int, str>\n    → Ok(1)\nfn h() → int\n    → g()? + 1\n" + body("print(h())"))
        assertEquals(1, errors.size, errors.toString())
        assertTrue(errors[0].contains("Result"), errors.toString())
    }

    @Test fun `an error named where there is none`() =
        one("names the error of a Result, and the left side here has none", body("let xs = [1]", "let n = xs.first() ?? e → 0", "print(n)"))

    @Test fun `a type that does not meet a bound`() =
        one("'int' is not a 'Named'", "interface Named\n    fn name() → str\nfn label<T: Named>(x: T) → str\n    → x.name()\n" + body("print(label(3))"))

    @Test fun `a claim that something exists among arbitrary values`() {
        val errors = compileErrors(body("∃ n ∈ arbitrary<int>(): n > 3", "print(1)"))
        assertEquals(1, errors.size, errors.toString())
    }

    @Test fun `the constant e written as a name`() {
        val errors = compileErrors(body("print(e ^ 2.0)"))
        assertEquals(1, errors.size, errors.toString())
        assertTrue(errors[0].contains("ℯ") && errors[0].contains("math.e"), errors.toString())
    }

    @Test fun `a variable marked weak`() = one("`weak` marks a field", body("weak var n = 1", "print(n)"))

    @Test fun `the config annotation that left the language`() {
        val errors = compileErrors("@config(\"db\")\nstruct C(url: str)\n" + body("print(1)"))
        assertTrue(errors.any { it.contains("Settings") }, errors.toString())
    }

    @Test fun `a method named str that is not the display method`() =
        one("str", "class Bag(items: [str: str])\n    fn str(key: str) → str\n        → items[key] ?? \"\"\nfn main()\n    print(Bag([:]).str(\"a\"))\n")

    @Test fun `if let as a value`() = one("`if let` is a statement and gives no value", "fn g() → int?\n    → 3\n" + body("let v = if let x = g() then x else 0", "print(v)"))

    @Test fun `guard on a condition`() {
        val errors = compileErrors("fn half(n: int) → int\n    guard n > 0 else\n        → 0\n    → n\n" + body("print(half(2))"))
        assertTrue(errors.first().contains("`guard` takes a value that may be missing"), errors.toString())
    }

    @Test fun `an element of a tuple by its number`() =
        one("take it apart by name", body("let pairs = [(1, 2)]", "print(pairs.map(p → p.0))"))

    @Test fun `a value of nothing with a method called on it`() =
        one("`push` returns nothing", body("let xs = [1]", "print(xs.push(2).length)"))

    @Test fun `an arrow before a way out of a loop`() =
        one("write `?? break`, without the arrow", "fn g() → int?\n    → nil\n" + body("while true", "    let x = g() ?? → break", "    print(x)"))

    @Test fun `a field without its type`() =
        one("write `var count: T = …`", "class Counter\n    var count = 0\n" + body("print(Counter().count)"))

    @Test fun `a time with its unit where a number is taken`() =
        one("is written only after `after` in a `select`", "import std.time\n" + body("sleepMs(1500ms)"))

    @Test fun `asking with is whether a Result is Ok`() =
        one("`r.isOk()` and `r.isErr()` say which it is", "fn f() → Result<int>\n    → Ok(1)\n" + body("print(f() is Ok)"))
}
