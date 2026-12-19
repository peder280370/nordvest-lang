package nv.tests

import nv.compiler.lexer.Lexer
import nv.compiler.parser.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test

/**
 * Tests for @lazy fields and `by` interface delegation.
 *
 *  - Parser tests:     AST structure for @lazy and `by` syntax.
 *  - Type-check tests: member types are correctly propagated.
 *  - IR structure:     verify getter methods and forwarding methods are emitted.
 *  - Integration:      compile + run with clang and check stdout.
 */
class LazyAndDelegationTest : NvCompilerTestBase() {

    // ── @lazy — Parser tests ──────────────────────────────────────────────────

    @Test fun `@lazy annotation parsed on field`() {
        val file = parse("""
            module test
            class Parser(source: str)
                @lazy let tokens: int = 0
        """)
        val cls = file.declarations.filterIsInstance<ClassDecl>().first()
        val field = cls.members.filterIsInstance<FieldDecl>().first()
        assertTrue(field.annotations.any { it.name == "lazy" }, "Expected @lazy annotation on field")
        assertFalse(field.isMutable, "Expected val (immutable) lazy field")
        assertEquals("tokens", field.name)
    }

    @Test fun `@lazy var field parsed correctly`() {
        val file = parse("""
            module test
            class Cache(key: str)
                @lazy var data: str = "initial"
        """)
        val cls = file.declarations.filterIsInstance<ClassDecl>().first()
        val field = cls.members.filterIsInstance<FieldDecl>().first()
        assertTrue(field.annotations.any { it.name == "lazy" })
        assertTrue(field.isMutable, "Expected var (mutable) lazy field")
    }

    // ── `by` delegation — Parser tests ───────────────────────────────────────

    @Test fun `by delegation parsed in class declaration`() {
        val file = parse("""
            module test
            interface Greeter
                fn greet() → str
            class FrenchGreeter : Greeter
                fn greet() → str
                    → "Bonjour!"
            class Delegator(g: FrenchGreeter) : Greeter by g
        """)
        val delegator = file.declarations.filterIsInstance<ClassDecl>()
            .first { it.name == "Delegator" }
        assertEquals(1, delegator.superTypes.size, "Delegator should have 1 super type")
        assertEquals(1, delegator.delegations.size, "Delegator should have 1 delegation")
        val (_, delegateExpr) = delegator.delegations.first()
        assertTrue(delegateExpr is IdentExpr && (delegateExpr as IdentExpr).name == "g",
            "Delegate expression should be IdentExpr('g')")
    }

    @Test fun `multiple by delegations parsed`() {
        val file = parse("""
            module test
            interface Printer
                fn print() → str
            interface Logger
                fn log() → str
            class Impl : Printer, Logger
                fn print() → str
                    → "p"
                fn log() → str
                    → "l"
            class Multi(p: Impl, l: Impl) : Printer by p, Logger by l
        """)
        val multi = file.declarations.filterIsInstance<ClassDecl>()
            .first { it.name == "Multi" }
        assertEquals(2, multi.delegations.size, "Multi should have 2 delegations")
    }

    @Test fun `class with super type but no delegation`() {
        val file = parse("""
            module test
            interface Animal
                fn speak() → str
            class Dog : Animal
                fn speak() → str
                    → "Woof"
        """)
        val dog = file.declarations.filterIsInstance<ClassDecl>().first { it.name == "Dog" }
        assertEquals(1, dog.superTypes.size)
        assertEquals(0, dog.delegations.size, "No delegation when 'by' is absent")
    }

    // ── @lazy — IR structure tests ────────────────────────────────────────────

    @Test fun `@lazy field with a constant initialiser`() {
        val ir = compileOk("""
            module test
            class Parser(source: str)
                @lazy let tokens: int = 42
            fn main()
                let p = Parser("hello")
                let t = p.tokens
                println(t)
        """.trimIndent())
        assertEquals("42", runProgramOrSkip(ir))
    }

    @Test fun `@lazy field is computed from constructor parameters`() {
        val ir = compileOk("""
            module test
            class Box(value: int)
                @lazy let doubled: int = value + value
            fn main()
                let b = Box(21)
                println(b.doubled)
        """.trimIndent())
        assertEquals("42", runProgramOrSkip(ir))
    }

    @Test fun `@lazy initialiser runs once, on first access`() {
        val ir = compileOk("""
            module test
            fn compute(n: int) → int
                println("computing")
                → n * 2
            class Box(value: int)
                @lazy let doubled: int = compute(value)
            fn main()
                let b = Box(21)
                println("made")
                println(b.doubled)
                println(b.doubled)
        """.trimIndent())
        assertEquals("made\ncomputing\n42\n42", runProgramOrSkip(ir))
    }

    @Test fun `@lazy field is not a constructor parameter`() {
        val errors = compileErrors("""
            module test
            class Box(value: int)
                @lazy let doubled: int = value + value
            fn main()
                let b = Box(21, 5)
                println(b.doubled)
        """.trimIndent())
        assertTrue(errors.any { it.contains("argument") }, "expected an error mentioning 'argument', got: $errors")
    }

    // ── @lazy — integration tests ─────────────────────────────────────────────

    @Test fun `@lazy field computed on first access`() {
        assumeTrue(clangAvailable(), "clang not available")
        val ir = compileOk("""
            module test
            class Box(value: int)
                @lazy let doubled: int = value + value
            fn main()
                let b = Box(21)
                println(b.doubled)
        """)
        assertEquals("42", runProgram(ir))
    }

    @Test fun `@lazy field cached - computed only once`() {
        assumeTrue(clangAvailable(), "clang not available")
        val ir = compileOk("""
            module test
            class Expensive(base: int)
                @lazy let result: int = base * 100
            fn main()
                let obj = Expensive(5)
                let a = obj.result
                let b = obj.result
                println(a)
                println(b)
        """)
        val out = runProgram(ir)
        assertEquals("500\n500", out)
    }

    @Test fun `@lazy field in struct works`() {
        assumeTrue(clangAvailable(), "clang not available")
        val ir = compileOk("""
            module test
            struct Point(x: int, y: int)
                @lazy let sum: int = x + y
            fn main()
                let p = Point(3, 4)
                println(p.sum)
        """)
        assertEquals("7", runProgram(ir))
    }

    @Test fun `multiple @lazy fields in same class`() {
        assumeTrue(clangAvailable(), "clang not available")
        val ir = compileOk("""
            module test
            class Stats(n: int)
                @lazy let doubled: int = n + n
                @lazy let tripled: int = n + n + n
            fn main()
                let s = Stats(10)
                println(s.doubled)
                println(s.tripled)
        """)
        val out = runProgram(ir)
        assertEquals("20\n30", out)
    }

    // ── `by` delegation — IR structure tests ─────────────────────────────────

    @Test fun `by delegation forwards to the delegate`() {
        val ir = compileOk("""
            module test
            interface Greeter
                fn greet() → str
            class FrenchGreeter : Greeter
                fn greet() → str
                    → "Bonjour!"
            class Delegator(g: FrenchGreeter) : Greeter by g
            fn main()
                let d = Delegator(FrenchGreeter())
                println(d.greet())
        """.trimIndent())
        assertEquals("Bonjour!", runProgramOrSkip(ir))
    }

    @Test fun `by delegation works through the interface type`() {
        val ir = compileOk("""
            module test
            interface Counter
                fn count() → int
            class SimpleCounter : Counter
                fn count() → int
                    → 42
            class WrappedCounter(c: SimpleCounter) : Counter by c
            fn total(c: Counter) → int
                → c.count() + 1
            fn main()
                let w = WrappedCounter(SimpleCounter())
                println(w.count())
                println(total(w))
        """.trimIndent())
        assertEquals("42\n43", runProgramOrSkip(ir))
    }

    @Test fun `by delegation override takes precedence`() {
        val ir = compileOk("""
            module test
            interface Greeter
                fn greet() → str
            class Base : Greeter
                fn greet() → str
                    → "Hello from Base"
            class Overriding(b: Base) : Greeter by b
                fn greet() → str
                    → "Hello from Override"
            fn main()
                let o = Overriding(Base())
                println(o.greet())
                let g: Greeter = o
                println(g.greet())
        """.trimIndent())
        assertEquals("Hello from Override\nHello from Override", runProgramOrSkip(ir))
    }

    // ── `by` delegation — integration tests ──────────────────────────────────

    @Test fun `by delegation forwards method call correctly`() {
        assumeTrue(clangAvailable(), "clang not available")
        val ir = compileOk("""
            module test
            interface Greeter
                fn greet() → str
            class FrenchGreeter : Greeter
                fn greet() → str
                    → "Bonjour!"
            class Delegator(g: FrenchGreeter) : Greeter by g
            fn main()
                let d = Delegator(FrenchGreeter())
                println(d.greet())
        """)
        assertEquals("Bonjour!", runProgram(ir))
    }

    @Test fun `by delegation override returns overriding result`() {
        assumeTrue(clangAvailable(), "clang not available")
        val ir = compileOk("""
            module test
            interface Greeter
                fn greet() → str
            class Base : Greeter
                fn greet() → str
                    → "Hello from Base"
            class Overriding(b: Base) : Greeter by b
                fn greet() → str
                    → "Hello from Override"
            fn main()
                let o = Overriding(Base())
                println(o.greet())
        """)
        assertEquals("Hello from Override", runProgram(ir))
    }

    @Test fun `by delegation forwards multiple methods`() {
        assumeTrue(clangAvailable(), "clang not available")
        val ir = compileOk("""
            module test
            interface Shape
                fn area() → int
                fn perimeter() → int
            class Square(side: int) : Shape
                fn area() → int
                    → side * side
                fn perimeter() → int
                    → side * 4
            class ShapeWrapper(s: Square) : Shape by s
            fn main()
                let w = ShapeWrapper(Square(5))
                println(w.area())
                println(w.perimeter())
        """)
        val out = runProgram(ir)
        assertEquals("25\n20", out)
    }

    @Test fun `by delegation with @lazy field combined`() {
        assumeTrue(clangAvailable(), "clang not available")
        val ir = compileOk("""
            module test
            interface Valueable
                fn getValue() → int
            class Source(x: int) : Valueable
                fn getValue() → int
                    → x
            class Cached(src: Source) : Valueable by src
                @lazy let cached: int = src.getValue()
            fn main()
                let c = Cached(Source(99))
                println(c.cached)
                println(c.getValue())
        """)
        val out = runProgram(ir)
        assertEquals("99\n99", out)
    }
}
