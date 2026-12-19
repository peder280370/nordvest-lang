package nv.tests

import nv.compiler.Compiler
import nv.compiler.CompileResult
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** `∀` as a statement, `arbitrary<T>()`, shrinking of counterexamples, and std.test's panicMessage. */
class ClaimTest : NvCompilerTestBase() {

    private fun run(src: String): String = runProgramOrSkip(compileOk(src))

    private fun runTests(src: String): String =
        runProgramOrSkip((Compiler.compile(src.trimIndent(), "<test>", testMode = true) as CompileResult.IrSuccess).llvmIr)

    private fun rejects(fragment: String, src: String) {
        val errors = compileErrors(src)
        assertTrue(errors.any { it.contains(fragment) }, "expected an error containing '$fragment', got: $errors")
    }

    @Test fun `the runtime has what claims need`() {
        for (name in listOf("nv_claim", "nv_arbitrary", "nv_arbitrary_seed", "nv_gen", "nv_gen_of", "nv_gen_part", "nv_panic_message"))
            assertTrue(runtimeDefines(name), "missing $name")
    }

    @Test fun `a claim that holds does nothing`() {
        assertEquals("done", run("""
            fn main()
                ∀ x ∈ [1, 2, 3]: x > 0
                ∀ i ∈ [0, 10[: i * i ≥ i
                ∀ xs ∈ arbitrary<[int]>(): xs.reversed().reversed() == xs
                ∀ (a, b) ∈ arbitrary<(int, int)>(): a + b == b + a
                print("done")
        """))
    }

    @Test fun `a false claim over a collection panics with the first counterexample`() {
        assertEquals("panic: ∀ x ∈ [3, 1, -4, -9]: x > 0 fails for x = -4\n  at main (<test>:2)", run("""
            fn main()
                ∀ x ∈ [3, 1, -4, -9]: x > 0
        """))
    }

    @Test fun `a false claim over a map names both parts`() {
        assertEquals("panic: ∀ (k, v) ∈ ages: v < 40 fails for (k, v) = (Bo, 41)\n  at main (<test>:3)", run("""
            fn main()
                let ages = ["Al": 30, "Bo": 41]
                ∀ (k, v) ∈ ages: v < 40
        """))
    }

    @Test fun `a counterexample among arbitrary values is shrunk`() {
        val out = run("""
            fn check(name: str, body: fn() → ())
                print(name, panicMessage(body) ?? "holds")

            fn ints()
                ∀ n ∈ arbitrary<int>(): n < 37
            fn negatives()
                ∀ n ∈ arbitrary<int>(): n > -12
            fn floats()
                ∀ x ∈ arbitrary<float>(): x < 2.5
            fn arrays()
                ∀ xs ∈ arbitrary<[int]>(): len(xs) < 3
            fn strings()
                ∀ s ∈ arbitrary<str>(): ¬s.contains("b")
            fn nullables()
                ∀ n ∈ arbitrary<int?>(): n == nil
            fn bools()
                ∀ (a, b) ∈ arbitrary<(bool, bool)>(): ¬(a ∧ b)
            fn nested()
                ∀ xss ∈ arbitrary<[[int]]>(): ∀ xs ∈ xss: len(xs) < 2

            fn main()
                check("ints", ints)
                check("negatives", negatives)
                check("floats", floats)
                check("arrays", arrays)
                check("strings", strings)
                check("nullables", nullables)
                check("bools", bools)
                check("nested", nested)
        """)
        assertEquals("""
            ints ∀ n ∈ arbitrary<int>(): n < 37 fails for n = 37
            negatives ∀ n ∈ arbitrary<int>(): n > -12 fails for n = -12
            floats ∀ x ∈ arbitrary<float>(): x < 2.5 fails for x = 3.0
            arrays ∀ xs ∈ arbitrary<[int]>(): len(xs) < 3 fails for xs = [0, 0, 0]
            strings ∀ s ∈ arbitrary<str>(): ¬s.contains("b") fails for s = "b"
            nullables ∀ n ∈ arbitrary<int?>(): n == nil fails for n = 0
            bools ∀ (a, b) ∈ arbitrary<(bool, bool)>(): ¬(a ∧ b) fails for (a, b) = (true, true)
            nested ∀ xss ∈ arbitrary<[[int]]>(): ∀ xs ∈ xss: len(xs) < 2 fails for xss = [[0, 0]]
        """.trimIndent(), out)
    }

    @Test fun `a condition that panics is a counterexample, reported with the panic`() {
        assertEquals(
            "panic: ∀ xs ∈ arbitrary<[int]>(): xs[0] == xs[0] fails for xs = []: index 0 out of bounds for length 0\n  at main (<test>:2)",
            run("""
                fn main()
                    ∀ xs ∈ arbitrary<[int]>(): xs[0] == xs[0]
            """))
    }

    @Test fun `a claim finds the input that breaks a contract`() {
        val out = run("""
            fn safeDiv(a: int, b: int) → int
                requires b ≠ 0
                → a ÷ b

            fn main()
                ∀ (a, b) ∈ arbitrary<(int, int)>(): safeDiv(a, b) * b ≤ a
        """)
        assertEquals("panic: ∀ (a, b) ∈ arbitrary<(int, int)>(): safeDiv(a, b) * b ≤ a fails for (a, b) = (0, 0): safeDiv requires b ≠ 0 (line 2)\n  at main (<test>:6)", out)
    }

    @Test fun `arbitrary gives an array, 100 values unless told otherwise, the same on every run`() {
        val src = """
            enum Colour
                Red
                Green
                Blue

            fn main()
                print(len(arbitrary<int>()), len(arbitrary<str>(count: 7)), len(arbitrary<Colour>(3)))
                print(arbitrary<int>(count: 8))
                let typed: [bool] = arbitrary(4)
                print(len(typed))
                seedArbitrary(1)
                let a = arbitrary<[int]>(count: 20)
                seedArbitrary(1)
                print(a == arbitrary<[int]>(count: 20))
        """
        val out = run(src)
        assertEquals(out, run(src))
        val lines = out.lines()
        assertEquals("100 7 3", lines[0])
        assertTrue(lines[1].startsWith("[0, "), lines[1])
        assertEquals("4", lines[2])
        assertEquals("true", lines[3])
    }

    @Test fun `as the last line of a function declared to return bool a quantifier is its value`() {
        assertEquals("true false", run("""
            fn allPositive(xs: [int]) → bool
                ∀ x ∈ xs: x > 0

            fn main()
                print(allPositive([1, 2]), allPositive([1, -2]))
        """))
    }

    @Test fun `in a test a false claim fails that test and the next one still runs`() {
        val out = runTests("""
            @test fn sums()
                ∀ (a, b) ∈ arbitrary<(int, int)>(): a + b == b + a

            @test fn wrong()
                ∀ n ∈ arbitrary<int>(): n * n < 50

            @test fn panics()
                assertPanics(() → [1][3])
                assertEq(panicMessage(() → 1) ?? "none", "none")
        """)
        assertTrue(out.contains("ok 1 - sums"), out)
        assertTrue(out.contains("not ok 2 - wrong"), out)
        assertTrue(out.contains("message: \"∀ n ∈ arbitrary<int>(): n * n < 50 fails for n = 8\""), out)
        assertTrue(out.contains("ok 3 - panics"), out)
        assertTrue(out.contains("# 2 passed, 1 failed"), out)
    }

    @Test fun `every test sees the same arbitrary values`() {
        val out = runTests("""
            @test fn a()
                print(arbitrary<int>(count: 12))

            @test fn b()
                print(arbitrary<int>(count: 12))
        """)
        val arrays = out.lines().filter { it.startsWith("[") }
        assertEquals(2, arrays.size, out)
        assertEquals(arrays[0], arrays[1])
    }

    @Test fun `the formatter keeps the type arguments of a call`() {
        val src = "fn main()\n    ∀ xs ∈ arbitrary<[int]>(count: 5): len(xs) ≥ 0\n"
        assertEquals(src, nv.compiler.format.Formatter().format(parse(src)))
    }

    // ── rejected ───────────────────────────────────────────────────────────

    @Test fun `arbitrary values of a class`() = rejects("there are no arbitrary values of type 'Box'", """
        class Box(v: int)

        fn main()
            ∀ b ∈ arbitrary<Box>(): true
    """)

    @Test fun `arbitrary with nothing to say what to make`() = rejects("arbitrary needs to know what to make", """
        fn main()
            let xs = arbitrary()
            print(len(xs))
    """)

    @Test fun `a claim whose condition is not a bool`() = rejects("bool", """
        fn main()
            ∀ x ∈ [1, 2]: x + 1
    """)
}
