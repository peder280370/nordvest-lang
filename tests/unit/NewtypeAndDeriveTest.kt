package nv.tests

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test

/**
 * Tests for @newtype and @derive annotations.
 *
 *  - IR structure tests: compile → check LLVM IR string content (no clang needed).
 *  - Integration tests:  compile + run with clang, compare stdout.
 */
class NewtypeAndDeriveTest : NvCompilerTestBase() {

    // ── @newtype IR structure ─────────────────────────────────────────────

    @Test fun `@newtype struct has an implicit 'value' field`() {
        val ir = compileOk("""
            module test
            @newtype struct UserId(int)
            fn main()
                let id = UserId(42)
                println(id.value)
        """.trimIndent())
        assertEquals("42", runProgramOrSkip(ir))
    }

    @Test fun `@newtype prints its value`() {
        val ir = compileOk("""
            module test
            @newtype struct Seconds(float)
            fn main()
                println(Seconds(1.5))
        """.trimIndent())
        assertEquals("Seconds(value: 1.5)", runProgramOrSkip(ir))
    }

    @Test fun `@newtype compares with == and !=`() {
        val ir = compileOk("""
            module test
            @newtype struct UserId(int)
            fn main()
                println(UserId(42) == UserId(42))
                println(UserId(42) != UserId(42))
                println(UserId(42) == UserId(7))
        """.trimIndent())
        assertEquals("true\nfalse\nfalse", runProgramOrSkip(ir))
    }

    @Test fun `@newtype hashes equal values alike`() {
        val ir = compileOk("""
            module test
            @newtype struct UserId(int)
            fn main()
                println(UserId(42).hash() == UserId(42).hash())
                println(UserId(42).hash() == UserId(43).hash())
        """.trimIndent())
        assertEquals("true\nfalse", runProgramOrSkip(ir))
    }

    @Test fun `@newtype compares its values`() {
        val ir = compileOk("""
            module test
            @newtype struct UserId(int)
            fn main()
                println(UserId(42).compare(UserId(50)))
                println(UserId(42).compare(UserId(42)))
        """.trimIndent())
        assertEquals("-1\n0", runProgramOrSkip(ir))
    }

    // ── @derive IR structure ──────────────────────────────────────────────

    @Test fun `@derive(Show) prints a struct`() {
        val ir = compileOk("""
            module test
            @derive(Show)
            struct Point(x: float, y: float)
            fn main()
                println(Point(1.0, 2.0))
                println(Point(1.5, -2.0).toString())
        """.trimIndent())
        assertEquals("Point(x: 1.0, y: 2.0)\nPoint(x: 1.5, y: -2.0)", runProgramOrSkip(ir))
    }

    @Test fun `@derive(Eq) compares structs with == and !=`() {
        val ir = compileOk("""
            module test
            @derive(Eq)
            struct Color(r: int, g: int, b: int)
            fn main()
                println(Color(1, 2, 3) == Color(1, 2, 3))
                println(Color(1, 2, 3) == Color(1, 2, 4))
                println(Color(1, 2, 3) != Color(1, 2, 4))
        """.trimIndent())
        assertEquals("true\nfalse\ntrue", runProgramOrSkip(ir))
    }

    @Test fun `@derive(Hash) hashes equal structs alike`() {
        val ir = compileOk("""
            module test
            @derive(Hash)
            struct Point(x: float, y: float)
            fn main()
                println(Point(1.0, 2.0).hash() == Point(1.0, 2.0).hash())
                println(Point(1.0, 2.0).hash() == Point(2.0, 1.0).hash())
        """.trimIndent())
        assertEquals("true\nfalse", runProgramOrSkip(ir))
    }

    @Test fun `@derive(Compare) orders structs field by field`() {
        val ir = compileOk("""
            module test
            @derive(Compare)
            struct Point(x: float, y: float)
            fn main()
                let p = Point(1.0, 2.0)
                println(p.compare(Point(1.0, 3.0)))
                println(p.compare(p))
                println(Point(2.0, 0.0).compare(p))
                println(p < Point(1.0, 3.0))
        """.trimIndent())
        assertEquals("-1\n0\n1\ntrue", runProgramOrSkip(ir))
    }

    @Test fun `@derive(Copy) copies with replaced fields`() {
        val ir = compileOk("""
            module test
            @derive(Copy, Show)
            struct Point(x: float, y: float)
            fn main()
                let p = Point(1.0, 2.0)
                println(p.copy(y: 9.0))
                println(p.copy())
                println(p)
        """.trimIndent())
        assertEquals("Point(x: 1.0, y: 9.0)\nPoint(x: 1.0, y: 2.0)\nPoint(x: 1.0, y: 2.0)", runProgramOrSkip(ir))
    }

    @Test fun `@derive(All) gives show, eq, hash, compare and copy`() {
        val ir = compileOk("""
            module test
            @derive(All)
            struct Vec2(x: float, y: float)
            fn main()
                let v = Vec2(1.0, 2.0)
                println(v)
                println(v == Vec2(1.0, 2.0))
                println(v.hash() == Vec2(1.0, 2.0).hash())
                println(v.compare(Vec2(0.0, 0.0)))
                println(v.copy(x: 5.0))
        """.trimIndent())
        assertEquals("Vec2(x: 1.0, y: 2.0)\ntrue\ntrue\n1\nVec2(x: 5.0, y: 2.0)", runProgramOrSkip(ir))
    }

    @Test fun `@derive works on class type`() {
        val ir = compileOk("""
            module test
            @derive(Show, Eq)
            class Node(pub value: int)
            fn main()
                println(Node(3))
                println(Node(3) == Node(3))
                println(Node(3) == Node(4))
        """.trimIndent())
        assertEquals("Node(value: 3)\ntrue\nfalse", runProgramOrSkip(ir))
    }

    // ── Integration tests (require clang) ─────────────────────────────────

    @Test fun `@newtype toString returns correct string`() {
        assumeTrue(clangAvailable())
        val ir = compileOk("""
            module test
            @newtype struct Seconds(float)
            fn main()
                let s = Seconds(3.5)
                println(s.toString())
        """)
        val out = runProgram(ir)
        assertTrue(out.contains("Seconds("), "toString prefix missing: $out")
        assertTrue(out.contains("3.5"), "inner value missing: $out")
    }

    @Test fun `@newtype eq compares inner values`() {
        assumeTrue(clangAvailable())
        val ir = compileOk("""
            module test
            @newtype struct UserId(int)
            fn main()
                let a = UserId(1)
                let b = UserId(1)
                let c = UserId(2)
                if a == b
                    println("equal")
                if a == c
                    println("wrong")
                else
                    println("not equal")
        """)
        val out = runProgram(ir)
        assertEquals("equal\nnot equal", out)
    }

    @Test fun `@derive(Show) toString formats struct correctly`() {
        assumeTrue(clangAvailable())
        val ir = compileOk("""
            module test
            @derive(Show)
            struct Point(x: float, y: float)
            fn main()
                let p = Point(1.0, 2.0)
                println(p.toString())
        """)
        val out = runProgram(ir)
        assertTrue(out.contains("Point("), "prefix missing: $out")
        assertTrue(out.contains("x:"),     "field x missing: $out")
        assertTrue(out.contains("y:"),     "field y missing: $out")
    }

    @Test fun `@derive(Eq) compares structs field-by-field`() {
        assumeTrue(clangAvailable())
        val ir = compileOk("""
            module test
            @derive(Eq)
            struct Color(r: int, g: int, b: int)
            fn main()
                let red1 = Color(255, 0, 0)
                let red2 = Color(255, 0, 0)
                let blue = Color(0, 0, 255)
                if red1 == red2
                    println("same")
                if red1 == blue
                    println("wrong")
                else
                    println("different")
        """)
        val out = runProgram(ir)
        assertEquals("same\ndifferent", out)
    }

    @Test fun `@derive(Hash) returns same hash for equal structs`() {
        assumeTrue(clangAvailable())
        val ir = compileOk("""
            module test
            @derive(Hash)
            struct Point(x: float, y: float)
            fn main()
                let p1 = Point(1.0, 2.0)
                let p2 = Point(1.0, 2.0)
                let h1 = p1.hash()
                let h2 = p2.hash()
                if h1 == h2
                    println("same hash")
                else
                    println("different hash")
        """)
        val out = runProgram(ir)
        assertEquals("same hash", out)
    }

    @Test fun `@derive(Compare) orders structs by first field`() {
        assumeTrue(clangAvailable())
        val ir = compileOk("""
            module test
            @derive(Compare)
            struct Score(value: int)
            fn main()
                let low  = Score(10)
                let high = Score(99)
                let cmp  = low.compare(high)
                if cmp < 0
                    println("less")
                else
                    println("not less")
        """)
        val out = runProgram(ir)
        assertEquals("less", out)
    }

    @Test fun `@derive(Copy) produces an independent copy`() {
        assumeTrue(clangAvailable())
        val ir = compileOk("""
            module test
            @derive(Copy, Show)
            struct Point(x: float, y: float)
            fn main()
                let p = Point(1.0, 2.0)
                let q = p.copy()
                println(q.toString())
        """)
        val out = runProgram(ir)
        assertTrue(out.contains("1"), "copy should contain original values: $out")
    }

    @Test fun `@derive(All) on struct with int fields`() {
        assumeTrue(clangAvailable())
        val ir = compileOk("""
            module test
            @derive(All)
            struct Pair(a: int, b: int)
            fn main()
                let p = Pair(3, 7)
                println(p.toString())
                let q = Pair(3, 7)
                if p == q
                    println("eq")
                println(p.hash())
        """)
        val out = runProgram(ir)
        assertTrue(out.contains("Pair("), "Show failed: $out")
        assertTrue(out.contains("eq"),    "Eq failed: $out")
    }
}
