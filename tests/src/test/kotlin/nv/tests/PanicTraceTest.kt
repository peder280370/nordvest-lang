package nv.tests

import nv.compiler.Compiler
import nv.compiler.CompileResult
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * A panic says where it happened: the function, file and line of each call in progress,
 * innermost first (ADR-006). A release build keeps no such record.
 */
class PanicTraceTest : NvCompilerTestBase() {

    private fun run(src: String): String = runProgramOrSkip(compileOk(src))

    @Test fun `an index out of bounds names the line and the callers`() {
        assertEquals("""
            panic: index 7 out of bounds for length 3
              at pick (<test>:3)
              at middle (<test>:6)
              at main (<test>:10)
        """.trimIndent(), run("""
            fn pick(xs: [int], i: int) → int
                let k = i + 1
                → xs[k]

            fn middle(xs: [int]) → int
                → pick(xs, 6)

            fn main()
                let xs = [1, 2, 3]
                print(middle(xs))
        """))
    }

    @Test fun `a method is named with its class`() {
        assertEquals("""
            panic: index 1 out of bounds for length 1
              at Stack.top (<test>:3)
              at main (<test>:6)
        """.trimIndent(), run("""
            class Stack(items: [int])
                fn top() → int
                    → items[items.length]

            fn main()
                print(Stack([1]).top())
        """))
    }

    @Test fun `a run of the same call is one line with a count`() {
        assertEquals("""
            panic: unwrapped nil
              at down (<test>:4)
              at down (<test>:5), 30 times
              at main (<test>:8)
        """.trimIndent(), run("""
            fn down(n: int) → int
                let none: int? = nil
                if n == 0
                    → none!
                → down(n - 1)

            fn main()
                print(down(30))
        """).replace(Regex("panic: [^\n]*"), "panic: unwrapped nil"))
    }

    @Test fun `a panic that was caught leaves no frames behind`() {
        assertEquals("""
            index 5 out of bounds for length 1
            panic: index 9 out of bounds for length 1
              at main (<test>:10)
        """.trimIndent(), run("""
            fn inner(xs: [int]) → int
                → xs[5]

            fn outer(xs: [int]) → int
                → inner(xs)

            fn main()
                let xs = [1]
                print(panicMessage(() → outer(xs)) ?? "none")
                print(xs[9])
        """))
    }

    @Test fun `a lambda is a frame at the line it is written on`() {
        assertEquals("""
            panic: index 4 out of bounds for length 2
              at lambda (<test>:3)
              at main (<test>:4)
        """.trimIndent(), run("""
            fn main()
                let xs = [1, 2]
                let at = (i: int) → xs[i]
                print(at(4))
        """))
    }

    @Test fun `a broken requires is reported at its clause`() {
        assertEquals("""
            panic: half requires n % 2 == 0 (line 2)
              at half (<test>:2)
              at main (<test>:6)
        """.trimIndent(), run("""
            fn half(n: int) → int
                requires n % 2 == 0
                → n ÷ 2

            fn main()
                print(half(3))
        """))
    }

    @Test fun `a release build prints the message alone`() {
        val src = """
            fn pick(xs: [int], i: int) → int
                → xs[i]

            fn main()
                print(pick([1, 2, 3], 7))
        """.trimIndent()
        val ir = (Compiler.compile(src, "<test>", release = true) as CompileResult.IrSuccess).llvmIr
        assertEquals("panic: index 7 out of bounds for length 3", runProgramOrSkip(ir))
    }
}
