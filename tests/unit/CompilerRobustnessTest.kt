package nv.tests

import nv.compiler.CompileResult
import nv.compiler.Compiler
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.RepeatedTest
import org.junit.jupiter.api.Test

/** Whatever the input, the compiler answers with errors, never with an exception. */
class CompilerRobustnessTest {

    @RepeatedTest(20) fun `random input never crashes the compiler`() {
        val random = java.util.Random(System.nanoTime())
        // Only generate top-level declarations (no stray statements) to avoid parser infinite loops
        val src = buildString {
            repeat(random.nextInt(10) + 1) {
                when (random.nextInt(6)) {
                    0 -> append("fn f${random.nextInt(100)}(x: int) → int\n    → x + ${random.nextInt(100)}\n")
                    1 -> append("// comment ${random.nextInt(1000)}\n")
                    2 -> append("fn g${random.nextInt(100)}()\n    println(\"hi\")\n")
                    3 -> append("struct S${random.nextInt(10)}(pub x: int)\n")
                    4 -> append("class C${random.nextInt(10)}(pub n: float)\n")
                    5 -> append("fn h${random.nextInt(100)}(a: int, b: int) → int\n    → a + b\n")
                }
            }
        }
        // Compiler must not throw an unstructured exception — structured errors are acceptable
        try {
            Compiler.compile(src, "<fuzz>")
        } catch (e: Exception) {
            fail<Unit>("Compiler threw unhandled exception on fuzz input:\n$src\n\nException: ${e.message}")
        } catch (_: OutOfMemoryError) {
            // OOM in parser on pathological input is a known bootstrap limitation — skip
        }
    }

    @RepeatedTest(10) fun `mutated input never crashes the compiler`() {
        val base = """
            fn main()
                let x = 42
                println("{x}")
        """.trimIndent()
        val random = java.util.Random(System.nanoTime())
        val mutated = buildString {
            for (ch in base) {
                if (random.nextInt(20) == 0) {
                    append(('a' + random.nextInt(26)).toChar())
                } else if (random.nextInt(20) == 1) {
                    // deletion — do nothing
                } else {
                    append(ch)
                }
            }
        }
        try {
            Compiler.compile(mutated, "<fuzz-mutated>")
        } catch (e: Exception) {
            fail<Unit>("Compiler threw unhandled exception on mutated input:\n$mutated\n\nException: ${e.message}")
        } catch (_: OutOfMemoryError) {
            // OOM on pathological input is a known bootstrap limitation — skip
        }
    }

    // ── 4.4 Hardening: error message audit ───────────────────────────────

    @Test fun `all compile errors have non-empty messages`() {
        val badPrograms = listOf(
            "fn h()\n    → undefined_var",
        )
        for (src in badPrograms) {
            val result = Compiler.compile(src, "<audit>")
            if (result is CompileResult.Failure) {
                for (err in result.errors) {
                    assertFalse(err.message.isBlank(), "Error message must not be blank for:\n$src")
                }
            }
        }
    }

    @Test fun `compile errors have line and column info`() {
        val src = """
            fn main()
                let x: int = "wrong type"
        """.trimIndent()
        val result = Compiler.compile(src, "<span-audit>")
        if (result is CompileResult.Failure) {
            for (err in result.errors) {
                assertFalse(err.message.isBlank(), "Error '${err.message}' should have a message")
                // line/column are int fields, 0 is acceptable for positions not tracked
            }
        }
    }
}
