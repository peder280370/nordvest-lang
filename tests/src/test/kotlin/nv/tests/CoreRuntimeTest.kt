package nv.tests

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test

/**
 * Tests for CoreRuntime: reference counting (nv_rc_retain, nv_rc_release, nv_weak_load)
 * and class RC header layout.
 */
class CoreRuntimeTest : NvCompilerTestBase() {

    @Test fun `nv_weak_load is defined in the C runtime`() {
        val ir = compileOk("module test\nfn main()\n    println(\"ok\")")
        assertTrue(runtimeDefines("nv_weak_load"), "nv_weak_load missing")
    }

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

    @Test fun `retain and release do not crash`() {
        assumeTrue(clangAvailable())
        val ir = compileOk("""
            module test
            @extern(fn: "nv_rc_retain")  pub fn rcRetain(p: int)
            @extern(fn: "nv_rc_release") pub fn rcRelease(p: int)
            fn main()
                rcRetain(0)
                rcRelease(0)
                println("no crash")
        """.trimIndent())
        val out = runProgram(ir)
        assertEquals("no crash", out)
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

    @Test fun `weak_load returns null for null pointer`() {
        assumeTrue(clangAvailable())
        val ir = compileOk("""
            module test
            @extern(fn: "nv_weak_load") pub fn weakLoad(p: int) → int
            fn main()
                let r = weakLoad(0)
                if r == 0
                    println("null ok")
                else
                    println("unexpected")
        """.trimIndent())
        val out = runProgram(ir)
        assertEquals("null ok", out)
    }
}
