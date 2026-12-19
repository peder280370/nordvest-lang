package nv.tests

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test

/**
 * Objects, arrays and the core runtime functions, in programs that run.
 */
class CoreRuntimeTest : NvCompilerTestBase() {

    @Test fun `class field access reads the field`() {
        val ir = compileOk("""
            module test
            class Box(pub n: int)
            fn getN(b: Box) → int
                → b.n
            fn main()
                println(getN(Box(7)))
        """.trimIndent())
        assertEquals("7", runProgramOrSkip(ir))
    }

    @Test fun `class instantiation and field access works`() {
        assumeTrue(clangAvailable())
        val ir = compileOk("""
            module test
            class Counter(pub value: int)
            fn main()
                let c = Counter(42)
                println(c.value.str)
        """.trimIndent())
        val out = runProgram(ir)
        assertEquals("42", out)
    }

    @Test fun `class with nested class field and destructor chain`() {
        assumeTrue(clangAvailable())
        val ir = compileOk("""
            module test
            class Inner(pub x: int)
            class Outer(pub inner: Inner)
            fn main()
                let i = Inner(7)
                let o = Outer(i)
                println(o.inner.x.str)
        """.trimIndent())
        val out = runProgram(ir)
        assertEquals("7", out)
    }

    @Test fun `array literal has its element count`() {
        val ir = compileOk("""
            fn main()
                let arr = [1, 2, 3]
                println(arr.len)
        """.trimIndent())
        assertEquals("3", runProgramOrSkip(ir))
    }

    @Test fun `empty array literal has length zero`() {
        val ir = compileOk("""
            fn main()
                let arr: [int] = []
                println(arr.len)
        """.trimIndent())
        assertEquals("0", runProgramOrSkip(ir))
    }

    @Test fun `eprintln call emits nv_eprintln in IR`() {
        val ir = compileOk("""
            fn main()
                eprintln("this is an error")
        """.trimIndent())
        assertTrue(ir.contains("@nv_eprintln"), "Expected @nv_eprintln call in IR:\n${ir.take(2000)}")
    }

    @Test fun `math functions are callable`() {
        val ir = compileOk("""
            fn main()
                println(sqrt(16.0))
                println(sin(0.0))
        """.trimIndent())
        assertEquals("4.0\n0.0", runProgramOrSkip(ir))
    }
}
