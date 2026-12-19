package nv.tests

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** Constructors and fields of structs and classes, in programs that run. */
class StructAndClassTest : NvCompilerTestBase() {

    @Test fun `struct constructor stores float fields`() {
        val ir = compileOk("""
            struct Point(pub x: float, pub y: float)

            fn main()
                let p = Point(1.0, 2.0)
                println(p.y)
        """.trimIndent())
        assertEquals("2.0", runProgramOrSkip(ir))
    }

    @Test fun `class constructor stores its fields`() {
        val ir = compileOk("""
            class Color(pub r: int, pub g: int, pub b: int)

            fn main()
                let c = Color(255, 0, 128)
                println(c.r + c.g + c.b)
        """.trimIndent())
        assertEquals("383", runProgramOrSkip(ir))
    }

    @Test fun `struct layout emits getelementptr for field access`() {
        val ir = compileOk("""
            struct Vec2(pub x: float, pub y: float)

            fn getX(v: Vec2) → float
                → v.x

            fn main()
                let v = Vec2(3.0, 4.0)
                let x = getX(v)
                println("{x}")
        """.trimIndent())
        assertTrue(ir.contains("getelementptr"), "Expected getelementptr in IR:\n${ir.take(2000)}")
    }

    @Test fun `struct fields are readable`() {
        val ir = compileOk("""
            struct Pair(pub a: int, pub b: int)

            fn main()
                let p = Pair(1, 2)
                println(p.a + p.b)
        """.trimIndent())
        assertEquals("3", runProgramOrSkip(ir))
    }
}
