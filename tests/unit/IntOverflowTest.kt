package nv.tests

import nv.compiler.Compiler
import nv.compiler.CompileResult
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/**
 * What happens at the edge of `int`. A build panics, as it does where a contract fails; a release
 * build wraps unless it is `--checked`; the `wrapping…` and `checked…` methods do the same in
 * every build (`tests/conformance/int_overflow_methods.nv`).
 */
class IntOverflowTest : NvCompilerTestBase() {

    private fun checked(src: String): String =
        runProgramOrSkip((Compiler.compile(src, "<test>", release = true, checked = true) as CompileResult.IrSuccess).llvmIr)

    private fun release(src: String): String = (Compiler.compile(src, "<test>", release = true) as CompileResult.IrSuccess).llvmIr

    private fun caught(expr: String) = """
fn f(a: int, b: int) → int
    → $expr
fn main()
    let big = 9223372036854775807
    print(panicMessage(() → f(big, 2)) ?? "no panic")
"""

    @Test fun `an ordinary build panics`() {
        assertEquals("integer overflow", runProgramOrSkip(compileOk(caught("a + b"))))
        assertEquals("integer overflow", runProgramOrSkip(compileOk(caught("a * b"))))
    }

    @Test fun `a release build wraps`() {
        assertEquals("no panic", runProgramOrSkip(release(caught("a + b"))))
    }

    @Test fun `a checked build panics on addition`() = assertEquals("integer overflow", checked(caught("a + b")))
    @Test fun `a checked build panics on subtraction`() = assertEquals("integer overflow", checked(caught("-a - b")))
    @Test fun `a checked build panics on multiplication`() = assertEquals("integer overflow", checked(caught("a * b")))
    @Test fun `a checked build panics on a power`() = assertEquals("integer overflow", checked(caught("b ^ 64 + a - a")))
    @Test fun `a checked build panics on negating the least int`() = assertEquals("integer overflow", checked(caught("-(-a - 1) + b - b")))

    @Test fun `a checked build leaves results that fit alone`() {
        assertEquals("9223372036854775807 -9223372036854775808 4611686018427387904 1024", checked("""
fn main()
    let big = 9223372036854775807
    print(big - 1 + 1, -big - 1, 2 ^ 62, 2 ^ 10)
"""))
    }

    @Test fun `the wrapping methods wrap in a checked build`() {
        assertEquals("true nil 3", checked("""
fn main()
    let big = 9223372036854775807
    let c: int? = big.checkedMul(2)
    print(big.wrappingAdd(1) == -big - 1, c, 1.checkedAdd(2) ?? 0)
"""))
    }

    @Test fun `chars and enums are not checked`() {
        assertEquals("b", checked("fn main()\n    let c = 'a'\n    print((c.codePoint() + 1).toChar())\n"))
    }

    // That a release build pays nothing can only be seen in what is compiled.
    @Test fun `a release build has no overflow tests`() {
        val src = "fn main()\n    var s = 0\n    for i ∈ [0, 10[\n        s = s + i * 2\n    print(s)\n"
        assertFalse(release(src).contains("with.overflow"))
        assertTrue(compileOk(src).contains("with.overflow"))
        assertTrue((Compiler.compile(src, "<test>", release = true, checked = true) as CompileResult.IrSuccess).llvmIr.contains("with.overflow"))
    }
}
