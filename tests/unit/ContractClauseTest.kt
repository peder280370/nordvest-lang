package nv.tests

import nv.compiler.Compiler
import nv.compiler.CompileResult
import nv.compiler.format.Formatter
import nv.compiler.lexer.Lexer
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/**
 * The clauses beside `requires` and `ensures`: `example`, `old`, `assert`, loop and class
 * invariants, `decreases`, laws, and the operators `∈`, `∉` and `⇒` that they are written with.
 * What each does when it holds is in `tests/conformance/`; here are the edges.
 */
class ContractClauseTest : NvCompilerTestBase() {

    private fun run(src: String): String = runProgramOrSkip(compileOk(src))

    private fun rejects(fragment: String, src: String) {
        val errors = compileErrors(src)
        assertTrue(errors.any { it.contains(fragment) }, "expected an error containing '$fragment', got: $errors")
    }

    private fun tests(src: String): String =
        runProgramOrSkip((Compiler.compile(src, "<test>", testMode = true) as CompileResult.IrSuccess).llvmIr)

    private fun release(src: String): String =
        runProgramOrSkip((Compiler.compile(src, "<test>", release = true) as CompileResult.IrSuccess).llvmIr)

    @Test fun `the clause words stay ordinary names`() {
        assertEquals("15", run("""
            fn main()
                let example = 1
                let invariant = 2
                let decreases = 3
                let old = 4
                let seen = 5
                var assert = 0
                assert = example + invariant + decreases + old + seen
                print(assert)
        """.trimIndent()))
    }

    @Test fun `assert with parentheses and a message is the library call`() {
        assertEquals("ok", run("""
            import std.test
            fn main()
                assert(1 + 1 == 2, "arithmetic")
                assert (1 + 1) * 2 == 4
                print("ok")
        """.trimIndent()))
    }

    @Test fun `a failing example says what the left side was`() {
        val out = tests("""
            fn double(n: int) → int
                example double(2) == 4
                example double(3) == 7
                → n * 2
        """.trimIndent())
        assertTrue(out.contains("ok 1 - example of double (line 2)"), out)
        assertTrue(out.contains("not ok 2 - example of double (line 3)"), out)
        assertTrue(out.contains("double(3) == 7 (line 3): the left side is 6"), out)
    }

    @Test fun `an example is checked for types in an ordinary build and not run`() {
        assertEquals("2", run("fn one() → int\n    example one() == 2\n    → 1\nfn main()\n    print(one() + 1)\n"))
        rejects("expected int, found str", "fn one() → int\n    example one() == \"1\"\n    → 1\nfn main()\n    print(one())\n")
    }

    @Test fun `an example block must end in its condition`() =
        rejects("the last line of an `example` block is the condition", "fn one() → int\n    example\n        let a = one()\n    → 1\nfn main()\n    print(one())\n")

    @Test fun `a law that fails names its counterexample`() {
        val out = tests("fn half(n: int) → int\n    → n ÷ 2\n\n∀ n ∈ [0, 9]: half(n) * 2 == n\n")
        assertTrue(out.contains("not ok 1 - law (line 4)"), out)
        assertTrue(out.contains("n = 1"), out)
    }

    @Test fun `a law is checked for types in an ordinary build`() =
        rejects("undefined", "∀ n ∈ [0, 9]: nothing(n) == n\nfn main()\n    print(1)\n")

    @Test fun `old of an object that can change is refused`() {
        rejects("would be the same object", """
            class Box(var n: int)
            fn fill(b: Box)
                ensures b == old(b)
                b.n = 1
            fn main()
                fill(Box(0))
        """.trimIndent())
    }

    @Test fun `old has no result to read`() =
        rejects("no result yet", "fn f(n: int) → int\n    ensures result == old(result)\n    → n\nfn main()\n    print(f(1))\n")

    @Test fun `old outside ensures is not a function`() =
        rejects("undefined function 'old'", "fn main()\n    let n = 1\n    print(old(n))\n")

    @Test fun `a for loop takes no decreases`() =
        rejects("takes no `decreases`", "fn main()\n    for i ∈ [0, 3]\n        decreases 3 - i\n        print(i)\n")

    @Test fun `a measure is an int`() =
        rejects("expected int", "fn main()\n    var x = 1.0\n    while x > 0.0\n        decreases x\n        x = x - 1.0\n")

    @Test fun `a negative measure is reported`() {
        assertEquals("f decreases n - 5 (line 4): it is negative: -2", run("""
            fn f()
                var n = 3
                while n > 0
                    decreases n - 5
                    n = n - 1
            fn main()
                print(panicMessage(() → f()) ?? "no panic")
        """.trimIndent()))
    }

    @Test fun `continue passes through the invariant`() {
        assertEquals("f invariant n ≠ 2 (line 4)", run("""
            fn f()
                var n = 0
                while n < 5
                    invariant n ≠ 2
                    n = n + 1
                    if n < 9
                        continue
            fn main()
                print(panicMessage(() → f()) ?? "no panic")
        """.trimIndent()))
    }

    @Test fun `an invariant has no place in an interface`() =
        rejects("belongs in the body of a class", "interface Sized\n    invariant true\n    fn size() → int\nfn main()\n    print(1)\n")

    @Test fun `an implementation keeps the parameter names of the contract it takes over`() {
        rejects("must have the same names", """
            interface Sink
                fn put(x: int)
                    requires x ≥ 0
            class Drain : Sink
                fn put(value: int)
                    print(value)
            fn main()
                Drain().put(1)
        """.trimIndent())
    }

    @Test fun `a release build runs none of the clauses`() {
        assertEquals("3 6 1", release("""
            class Tank(var level: int)
                invariant level ≥ 0
                pub fn drain(n: int)
                    ensures level == old(level) - n - 1
                    level = level - n
            fn total(xs: [int]) → int
                var s = 0
                for x in xs
                    invariant s == 1 + ∑ y ∈ seen: y
                    s = s + x
                → s
            fn main()
                let t = Tank(-1)
                t.drain(-4)
                assert t.level == 0
                var k = 0
                while k < 1
                    invariant k > 5
                    decreases k
                    k = k + 1
                print("{t.level} {total([1, 2, 3])} {k}")
        """.trimIndent()))
    }

    @Test fun `a release build still checks the types of loop clauses`() {
        val bad = Compiler.compile("fn main()\n    for x in [1, 2, 3]\n        invariant len(seen) + \"a\"\n        print(x)\n", "<test>", release = true)
        assertTrue(bad is CompileResult.Failure)
    }

    @Test fun `membership in two numbers is the interval and in two strings the array`() {
        assertEquals("true false", run("fn main()\n    print(\"{3 ∈ [1, 5]} {\"b\" ∈ [\"a\", \"c\"]}\")\n"))
    }

    @Test fun `implication binds looser than or and to the right`() {
        assertEquals("true true", run("fn main()\n    print(\"{false ∨ false ⇒ false} {false ⇒ true ⇒ false}\")\n"))
    }

    @Test fun `the clauses survive formatting`() {
        val src = """
            interface Stack
                fn pop() → int
                    requires size() > 0
                fn size() → int


            class Tank(level: int)
                invariant level ≥ 0

            @extern(fn: "labs")
            fn magnitude(n: int) → int
                ensures result ≥ 0
                example magnitude(-4) == 4

            fn total(xs: [int]) → int
                example total([1, 2]) == 3
                example
                    let xs = [4]
                    total(xs) == 4
                var s = 0
                for x in xs
                    invariant s == ∑ y ∈ seen: y
                    s = s + x
                var k = s
                while k > 0
                    invariant k ≥ 0
                    decreases k
                    k = k - 1
                assert k == 0 ⇒ s ∉ [-9, -1]
                → s

            ∀ n ∈ [0, 9]: total([n]) == n
        """.trimIndent() + "\n"
        val lexer = Lexer(src)
        val file = (nv.compiler.parser.Parser(lexer.tokenize(), "<test>").parse() as nv.compiler.parser.ParseResult.Success).file
        assertEquals(src, Formatter().format(file, lexer.comments))
        val ascii = Formatter(asciiMode = true).format(file, lexer.comments)
        assertTrue(ascii.contains("assert k == 0 ==> s !in [-9, -1]"), ascii)
        assertTrue(ascii.contains("invariant s == sum y in seen: y") && ascii.contains("\nforall n in [0, 9]: total([n]) == n"), ascii)
    }
}
