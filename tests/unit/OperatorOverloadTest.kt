package nv.tests

import nv.compiler.lexer.Lexer
import nv.compiler.parser.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

/** Phase 2.5: Operator overloading feature tests. */
class OperatorOverloadTest : NvCompilerTestBase() {

    // ── Helpers ────────────────────────────────────────────────────────────

    private fun parseOk(src: String): SourceFile {
        val tokens = Lexer(src).tokenize()
        return when (val result = Parser(tokens, "<test>").parse()) {
            is ParseResult.Success   -> result.file
            is ParseResult.Recovered -> result.file
            is ParseResult.Failure   -> fail("Parse failed: ${result.errors.first().message}")
        }
    }

    private fun typeErrors(src: String): List<nv.compiler.CompileError> = checkErrors(src)

    private fun noErrors(src: String) {
        val errs = typeErrors(src)
        assertTrue(errs.isEmpty(), "Expected no type errors but got: ${errs.map { it.message }}")
    }

    // ── Parser: operator overloading ───────────────────────────────────────

    @Nested inner class ParserTests {

        @Test fun `fn + inside class body parses as FunctionDecl with name plus`() {
            val file = parseOk("""
                class Vec2(pub x: float, pub y: float)
                    fn +(other: Vec2) → Vec2
                        → Vec2(x + other.x, y + other.y)
            """.trimIndent())
            val cls = file.declarations.first() as ClassDecl
            val plusFn = cls.members.filterIsInstance<FunctionDecl>().firstOrNull { it.name == "+" }
            assertNotNull(plusFn, "Expected FunctionDecl with name '+' in class members")
        }

        @Test fun `fn - inside class body parses correctly`() {
            val file = parseOk("""
                class Vec2(pub x: float, pub y: float)
                    fn -(other: Vec2) → Vec2
                        → Vec2(x - other.x, y - other.y)
            """.trimIndent())
            val cls = file.declarations.first() as ClassDecl
            val minusFn = cls.members.filterIsInstance<FunctionDecl>().firstOrNull { it.name == "-" }
            assertNotNull(minusFn, "Expected FunctionDecl with name '-' in class members")
        }

        @Test fun `fn times inside class body parses correctly`() {
            val file = parseOk("""
                class Vec2(pub x: float, pub y: float)
                    fn *(scalar: float) → Vec2
                        → Vec2(x * scalar, y * scalar)
            """.trimIndent())
            val cls = file.declarations.first() as ClassDecl
            val timesFn = cls.members.filterIsInstance<FunctionDecl>().firstOrNull { it.name == "*" }
            assertNotNull(timesFn, "Expected FunctionDecl with name '*' in class members")
        }

        @Test fun `fn == inside class body parses correctly`() {
            val file = parseOk("""
                class Point(pub x: float, pub y: float)
                    fn ==(other: Point) → bool
                        → x == other.x
            """.trimIndent())
            val cls = file.declarations.first() as ClassDecl
            val eqFn = cls.members.filterIsInstance<FunctionDecl>().firstOrNull { it.name == "==" }
            assertNotNull(eqFn, "Expected FunctionDecl with name '==' in class members")
        }

        @Test fun `fn less-than inside class body parses correctly`() {
            val file = parseOk("""
                class Ordered(pub val: int)
                    fn <(other: Ordered) → bool
                        → val < other.val
            """.trimIndent())
            val cls = file.declarations.first() as ClassDecl
            val ltFn = cls.members.filterIsInstance<FunctionDecl>().firstOrNull { it.name == "<" }
            assertNotNull(ltFn, "Expected FunctionDecl with name '<' in class members")
        }

        @Test fun `multiple operator overloads in one class parse correctly`() {
            val file = parseOk("""
                class Vec(pub x: float)
                    fn +(other: Vec) → Vec
                        → Vec(x + other.x)
                    fn -(other: Vec) → Vec
                        → Vec(x - other.x)
                    fn *(s: float) → Vec
                        → Vec(x * s)
            """.trimIndent())
            val cls = file.declarations.first() as ClassDecl
            val ops = cls.members.filterIsInstance<FunctionDecl>().map { it.name }
            assertTrue("+" in ops, "Expected '+' operator")
            assertTrue("-" in ops, "Expected '-' operator")
            assertTrue("*" in ops, "Expected '*' operator")
        }

        @Test fun `fn xor symbol inside class body parses correctly`() {
            val file = parseOk("""
                class Bits(pub v: int)
                    fn ⊕(other: Bits) → Bits
                        → Bits(v ⊕ other.v)
            """.trimIndent())
            val cls = file.declarations.first() as ClassDecl
            val xorFn = cls.members.filterIsInstance<FunctionDecl>().firstOrNull { it.name == "⊕" }
            assertNotNull(xorFn, "Expected FunctionDecl with name '⊕' in class members")
        }
    }

    // ── Type checker: operator overloading ────────────────────────────────

    @Nested inner class TypeCheckerTests {

        @Test fun `binary + on type with fn + overload resolves to return type`() {
            noErrors("""
                class Vec2(pub x: float, pub y: float)
                    fn +(other: Vec2) → Vec2
                        → Vec2(x + other.x, y + other.y)

                fn test(a: Vec2, b: Vec2) → Vec2
                    → a + b
            """.trimIndent())
        }

        @Test fun `binary - on type with fn - overload resolves correctly`() {
            noErrors("""
                class Vec2(pub x: float, pub y: float)
                    fn -(other: Vec2) → Vec2
                        → Vec2(x - other.x, y - other.y)

                fn test(a: Vec2, b: Vec2) → Vec2
                    → a - b
            """.trimIndent())
        }

        @Test fun `binary != on type with fn != overload resolves correctly`() {
            noErrors("""
                class Point(pub x: float, pub y: float)
                    fn !=(other: Point) → bool
                        → x != other.x
                fn test(a: Point, b: Point) → bool
                    → a != b
            """.trimIndent())
        }

        @Test fun `binary lte on type with fn lte overload resolves correctly`() {
            noErrors("""
                class Weight(pub kg: float)
                    fn <=(other: Weight) → bool
                        → kg <= other.kg
                fn test(a: Weight, b: Weight) → bool
                    → a <= b
            """.trimIndent())
        }

        @Test fun `binary gte on type with fn gte overload resolves correctly`() {
            noErrors("""
                class Weight(pub kg: float)
                    fn >=(other: Weight) → bool
                        → kg >= other.kg
                fn test(a: Weight, b: Weight) → bool
                    → a >= b
            """.trimIndent())
        }

        @Test fun `binary + on type without overload still emits operator error`() {
            val errs = typeErrors("""
                class Blob(pub size: int)

                fn test(a: Blob, b: Blob) → Blob
                    → a + b
            """.trimIndent())
            assertTrue(errs.any { "+" in it.message && "Blob" in it.message },
                "Expected an error naming + and Blob when no overload is defined, but got: ${errs.map { it.message }}")
        }

        @Test fun `int + int still works with no overload lookup`() {
            noErrors("""
                fn add(a: int, b: int) → int
                    → a + b
            """.trimIndent())
        }
    }

    // ── Codegen: IR structure ─────────────────────────────────────────────

    @Nested inner class CodegenTests {

        @Test fun `fn + is called for a + b`() {
            val ir = compileOk("""
                module test
                struct Vec2(pub x: float, pub y: float)
                    fn +(other: Vec2) → Vec2
                        → Vec2(x + other.x, y + other.y)
                fn main()
                    let a = Vec2(1.0, 2.0)
                    let b = Vec2(3.0, 4.0)
                    let c = a + b
                    println(c.x)
                    println(c.y)
            """.trimIndent())
            assertEquals("4.0\n6.0", runProgramOrSkip(ir))
        }

        @Test fun `fn == is called for a == b`() {
            val ir = compileOk("""
                module test
                struct Point(pub x: float, pub y: float)
                    fn ==(other: Point) → bool
                        → x == other.x
                fn main()
                    let a = Point(1.0, 2.0)
                    let b = Point(1.0, 3.0)
                    if a == b
                        println("equal")
            """.trimIndent())
            assertEquals("equal", runProgramOrSkip(ir))
        }

        @Test fun `fn != is called for a != b`() {
            val ir = compileOk("""
                module test
                struct Pair(pub a: int, pub b: int)
                    fn !=(other: Pair) → bool
                        → a != other.a
                fn main()
                    let p = Pair(1, 2)
                    let q = Pair(3, 4)
                    if p != q
                        println("different")
                    if p != Pair(1, 9)
                        println("unexpected")
            """.trimIndent())
            assertEquals("different", runProgramOrSkip(ir))
        }

        @Test fun `fn & is called for a & b`() {
            val ir = compileOk("""
                module test
                struct Flags(pub bits: int)
                    fn &(other: Flags) → Flags
                        → Flags(bits & other.bits)
                fn main()
                    let a = Flags(0b1100)
                    let b = Flags(0b1010)
                    let c = a & b
                    println(c.bits)
            """.trimIndent())
            assertEquals("8", runProgramOrSkip(ir))
        }

        @Test fun `fn bar is called for a bar b`() {
            val ir = compileOk("""
                module test
                struct Flags(pub bits: int)
                    fn |(other: Flags) → Flags
                        → Flags(bits | other.bits)
                fn main()
                    let a = Flags(0b0100)
                    let b = Flags(0b0010)
                    let c = a | b
                    println(c.bits)
            """.trimIndent())
            assertEquals("6", runProgramOrSkip(ir))
        }

        @Test fun `fn less-than is called for a less-than b`() {
            val ir = compileOk("""
                module test
                struct Weight(pub kg: float)
                    fn <(other: Weight) → bool
                        → kg < other.kg
                fn main()
                    let a = Weight(10.0)
                    let b = Weight(20.0)
                    if a < b
                        println("lighter")
                    if b < a
                        println("heavier")
            """.trimIndent())
            assertEquals("lighter", runProgramOrSkip(ir))
        }
    }

    // ── Integration: end-to-end (clang required) ──────────────────────────

    @Nested inner class IntegrationTests {

        @Test fun `struct with fn + produces correct output`() {
            val ir = compileOk("""
                module test
                struct Vec2(pub x: float, pub y: float)
                    fn +(other: Vec2) → Vec2
                        → Vec2(x + other.x, y + other.y)
                fn main()
                    let a = Vec2(1.0, 2.0)
                    let b = Vec2(3.0, 4.0)
                    let c = a + b
                    println(c.x)
            """)
            val out = runProgramOrSkip(ir)
            // A float always prints with a decimal point.
            assertEquals("4.0", out)
        }

        @Test fun `struct with fn == prints equal when operands match`() {
            val ir = compileOk("""
                module test
                struct Point(pub x: float, pub y: float)
                    fn ==(other: Point) → bool
                        → x == other.x
                fn main()
                    let a = Point(1.0, 2.0)
                    let b = Point(1.0, 3.0)
                    if a == b
                        println("equal")
                    else
                        println("not equal")
            """)
            val out = runProgramOrSkip(ir)
            assertEquals("equal", out)
        }

        @Test fun `struct with fn lt is used in conditional`() {
            val ir = compileOk("""
                module test
                struct Weight(pub kg: float)
                    fn <(other: Weight) → bool
                        → kg < other.kg
                fn main()
                    let light = Weight(5.0)
                    let heavy = Weight(20.0)
                    if light < heavy
                        println("lighter")
                    else
                        println("heavier")
            """)
            val out = runProgramOrSkip(ir)
            assertEquals("lighter", out)
        }
    }

    @Test fun `operator overload method is called`() {
        val ir = compileOk("""
            class Vec(pub x: float)
                fn +(other: Vec) → Vec
                    → Vec(x + other.x)

            fn main()
                let a = Vec(1.0)
                let b = Vec(2.0)
                println((a + b).x)
        """.trimIndent())
        assertEquals("3.0", runProgramOrSkip(ir))
    }
}
