package nv.tests

import nv.compiler.CompileResult
import nv.compiler.Compiler
import nv.compiler.nir.Elaborator
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import java.io.File

/**
 * The `example` clauses of the library. Each module is compiled as `nv test --std` compiles it,
 * as a program's own file, so that every clause in it runs, and each example must hold.
 */
class LibraryExampleTest : NvCompilerTestBase() {

    private fun source(module: String): String = File(projectDir(), "stdlib/std/${module.replace('.', '/')}.nv").readText()

    private fun hasExamples(src: String) = Regex("(?m)^[ \\t]+example\\b").containsMatchIn(src)

    @TestFactory fun `the examples of every library module hold`(): List<DynamicTest> =
        Elaborator.STD_MODULES.filter { hasExamples(source(it)) }.map { m ->
            DynamicTest.dynamicTest("std.$m") {
                val result = Compiler.compile(source(m), "stdlib/std/${m.replace('.', '/')}.nv", testMode = true)
                assertTrue(result is CompileResult.IrSuccess, "std.$m: " + (result as? CompileResult.Failure)?.errors?.map { it.message })
                assumeTrue(clangAvailable(), "clang not available")
                val out = runProgram((result as CompileResult.IrSuccess).llvmIr)
                assertFalse(out.lines().any { it.startsWith("not ok") }, out)
                assertTrue(Regex("# \\d+ passed, 0 failed").containsMatchIn(out), out)
            }
        }

    @Test fun `the modules written in Nordvest alone state examples`() {
        for (m in listOf("encoding", "bytes", "stats", "csv", "string", "math", "fmt", "iter", "collections"))
            assertTrue(hasExamples(source(m)), "std.$m has no example clause")
    }

    @Test fun `an example in a library module is not part of a program that uses the module`() {
        // Hex.encode has examples; a program that calls it runs none of them and still compiles them out.
        val ir = compileOk("""
            import std.encoding
            fn main()
                print(Hex.encode([255]))
        """)
        assertFalse(ir.contains("example of"), "library examples reached the program")
        assumeTrue(clangAvailable(), "clang not available")
        assertEquals("ff", runProgram(ir))
    }

    @Test fun `old in a loop invariant is the value on entry`() {
        val ir = compileOk("""
            fn grow(xs: [int], n: int)
                for i in [0, n[
                    invariant len(xs) == old(len(xs)) + i
                    xs.push(i)
                    if i == 2
                        xs.push(i)
            fn main()
                let a = [1]
                grow(a, 2)
                print(len(a))
                print(panicMessage(() → grow(a, 4)) ?? "no panic")
        """)
        assumeTrue(clangAvailable(), "clang not available")
        assertEquals("3\ngrow invariant len(xs) == old(len(xs)) + i (line 3)", runProgram(ir))
    }

    @Test fun `old outside a clause is still not a function`() {
        val errors = compileErrors("""
            fn f(x: int) → int
                → old(x)
            fn main()
                print(f(1))
        """)
        assertTrue(errors.any { "old" in it }, errors.toString())
    }

    @Test fun `an array of maps is a type`() {
        val ir = compileOk("""
            fn main()
                var rows: [[str: int]] = []
                rows.push(["a": 1])
                let byKey: [[int]: str] = [:]
                print(rows[0]["a"] ?? 0)
                print(byKey.length)
        """)
        assumeTrue(clangAvailable(), "clang not available")
        assertEquals("1\n0", runProgram(ir))
    }
}
