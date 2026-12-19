package nv.tests

import nv.compiler.Compiler
import nv.compiler.CompileResult
import nv.compiler.format.Formatter
import nv.compiler.lexer.Lexer
import nv.compiler.parser.FunctionDecl
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** `requires` and `ensures` clauses: parsing, checking at run time, and what a release build does with them. */
class ContractTest : NvCompilerTestBase() {

    private fun run(src: String): String = runProgramOrSkip(compileOk(src))

    private fun rejects(fragment: String, src: String) {
        val errors = compileErrors(src)
        assertTrue(errors.any { it.contains(fragment) }, "expected an error containing '$fragment', got: $errors")
    }

    private val isqrt = """
        fn isqrt(n: int) → int
            requires n ≥ 0
            ensures result^2 ≤ n
            ensures n < (result + 1)^2
            var r = 0
            while (r + 1)^2 ≤ n
                r = r + 1
            → r
    """.trimIndent()

    @Test fun `clauses are parsed into the declaration and leave the body alone`() {
        val f = parse(isqrt).declarations.single() as FunctionDecl
        assertEquals(1, f.requires.size)
        assertEquals(2, f.ensures.size)
        assertEquals(3, f.body.size)
    }

    @Test fun `requires and ensures stay ordinary names outside that position`() {
        assertEquals("7 4", run("""
            fn main()
                var requires = 3
                requires = requires + 1
                let ensures = [requires, 7]
                print(ensures[1], requires)
        """))
    }

    @Test fun `a call that meets its contract returns normally`() {
        assertEquals("4", run("$isqrt\n\nfn main()\n    print(isqrt(17))"))
    }

    @Test fun `a broken requires panics before the body runs`() {
        val out = run("""
            fn half(n: int) → int
                requires n % 2 == 0
                print("in body")
                → n ÷ 2

            fn main()
                print(half(4))
                print(half(3))
        """)
        assertEquals("in body\n2\npanic: half requires n % 2 == 0 (line 2)\n  at half (<test>:2)\n  at main (<test>:8)", out)
    }

    @Test fun `a broken ensures panics with the value returned`() {
        val out = run("""
            fn abs(x: int) → int
                ensures result ≥ 0
                if x > 0
                    → x
                → x

            fn main()
                print(abs(2))
                print(abs(-2))
        """)
        assertEquals("2\npanic: abs ensures result ≥ 0 (line 2): result = -2\n  at abs (<test>:5)\n  at main (<test>:9)", out)
    }

    @Test fun `ensures is checked on a function that returns nothing`() {
        val out = run("""
            class Counter(var n: int)
                fn add(k: int)
                    ensures n ≥ 0
                    n = n + k

            fn main()
                let c = Counter(1)
                c.add(2)
                print(c.n)
                c.add(-5)
                print("not reached")
        """)
        assertEquals("3\npanic: Counter.add ensures n ≥ 0 (line 3)\n  at Counter.add (<test>:4)\n  at main (<test>:10)", out)
    }

    @Test fun `ensures is checked on a return made by the question mark operator`() {
        val out = run("""
            fn parse(s: str) → Result<int, str>
                → if s == "" then Err("empty") else Ok(len(s))

            fn twice(s: str) → Result<int, str>
                ensures false
                let n = parse(s)?
                → Ok(n * 2)

            fn main()
                print(twice(""))
        """)
        assertTrue(out.startsWith("panic: twice ensures false (line 5): result = Err("), out)
    }

    @Test fun `in a throws function ensures applies to the value of a successful return`() {
        val out = run("""
            fn half(n: int) throws str → int
                ensures result * 2 == n
                if n < 0
                    throw "negative"
                → n ÷ 2

            fn main()
                print(half(8))
                print(half(-8))
                print(half(7))
        """)
        assertEquals("Ok(4)\nErr(\"negative\")\npanic: half ensures result * 2 == n (line 2): result = 3\n  at half (<test>:5)\n  at main (<test>:10)", out)
    }

    @Test fun `ensures runs before deferred blocks and can use a quantifier and a closure`() {
        val out = run("""
            fn evens(n: int) → [int]
                ensures ∀ x ∈ result: x % 2 == 0
                ensures result.all(x → x < 2 * len(result))
                defer print("deferred")
                → [i * 2 for i ∈ [0, n[]

            fn main()
                print(evens(3))
        """)
        assertEquals("deferred\n[0, 2, 4]", out)
    }

    @Test fun `contracts work on generic functions and struct methods`() {
        val out = run("""
            fn first<T>(xs: [T]) → T
                requires len(xs) > 0
                → xs[0]

            struct Vec2(x: float, y: float)
                fn scaled(k: float) → Vec2
                    requires k ≥ 0.0
                    ensures result.x == x * k
                    → Vec2(x * k, y * k)

            fn main()
                print(first(["a", "b"]), Vec2(1.0, 2.0).scaled(2.0).y)
                print(first<int>([]))
        """)
        assertEquals("a 4.0\npanic: first requires len(xs) > 0 (line 2)\n  at first (<test>:2)\n  at main (<test>:13)", out)
    }

    @Test fun `a release build type-checks the clauses and runs none of them`() {
        val src = """
            fn half(n: int) → int
                requires n % 2 == 0
                ensures result * 2 == n
                → n ÷ 2

            fn main()
                print(half(3))
        """.trimIndent()
        val release = Compiler.compile(src, "<test>", release = true) as CompileResult.IrSuccess
        assertEquals("1", runProgramOrSkip(release.llvmIr))
        val bad = Compiler.compile(src.replace("n % 2 == 0", "n + 1"), "<test>", release = true)
        assertInstanceOf(CompileResult.Failure::class.java, bad)
    }

    @Test fun `if release and if debug follow the build`() {
        val src = """
            @if(release)
                fn mode() → str
                    → "release"
            @else
                fn mode() → str
                    → "debug"

            fn main()
                print(mode())
        """.trimIndent()
        assertEquals("debug", run(src))
        assertEquals("release", runProgramOrSkip((Compiler.compile(src, "<test>", release = true) as CompileResult.IrSuccess).llvmIr))
    }

    @Test fun `the formatter keeps the clauses and their comments`() {
        val src = "fn half(n: int) → int\n    requires n % 2 == 0  // even numbers only\n    ensures result * 2 == n\n    → n ÷ 2\n"
        val lexer = Lexer(src)
        val tokens = lexer.tokenize()
        val file = (nv.compiler.parser.Parser(tokens, "<test>").parse() as nv.compiler.parser.ParseResult.Success).file
        assertEquals(src, Formatter().format(file, lexer.comments))
    }

    // ── rejected ───────────────────────────────────────────────────────────

    @Test fun `a condition that is not a bool`() = rejects("bool", """
        fn f(n: int) → int
            requires n + 1
            → n

        fn main()
            print(f(1))
    """)

    @Test fun `result in a requires clause`() = rejects("result", """
        fn f(n: int) → int
            requires result > 0
            → n

        fn main()
            print(f(1))
    """)

    @Test fun `result where the function returns nothing`() = rejects("result", """
        fn f(n: int)
            ensures result > 0
            print(n)

        fn main()
            f(1)
    """)

    @Test fun `a contract on a generator`() = rejects("a generator cannot have requires or ensures clauses", """
        fn count(n: int) → Sequence<int>
            requires n > 0
            for i ∈ [0, n[
                yield i

        fn main()
            for x ∈ count(2)
                print(x)
    """)
}
