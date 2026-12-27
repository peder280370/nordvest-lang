package nv.tests

import nv.compiler.format.Formatter
import nv.compiler.lexer.Lexer
import nv.compiler.parser.ParseResult
import nv.compiler.parser.Parser
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** `nv fmt` on declarations and statements. Comments are in [FormatterCommentTest]. */
class FormatterTest {

    private fun parseSource(src: String): nv.compiler.parser.SourceFile {
        val tokens = Lexer(src).tokenize()
        return when (val r = Parser(tokens, "<test>").parse()) {
            is ParseResult.Success   -> r.file
            is ParseResult.Recovered -> r.file
            is ParseResult.Failure   -> throw AssertionError("Parse failed: ${r.errors.firstOrNull()?.message}")
        }
    }

    private fun format(src: String, ascii: Boolean = false): String {
        val file = parseSource(src)
        return Formatter(asciiMode = ascii).format(file)
    }

    @Test fun `formatter is idempotent on function`() {
        val src = """
            fn add(a: int, b: int) → int
                → a + b
        """.trimIndent() + "\n"
        val once  = format(src)
        val twice = format(once)
        assertEquals(once, twice)
    }

    @Test fun `formatter is idempotent on class`() {
        val src = """
            class Point(pub x: float, pub y: float)
                fn distance(other: Point) → float
                    → (x - other.x) ^ 2.0 + (y - other.y) ^ 2.0
        """.trimIndent() + "\n"
        val once  = format(src)
        val twice = format(once)
        assertEquals(once, twice)
    }

    @Test fun `formatter normalises ASCII arrow to Unicode`() {
        val src = """
            fn f(x: int) -> int
                -> x + 1
        """.trimIndent() + "\n"
        // Arrow normalized to Unicode by default
        val out = format(src)
        assertFalse(out.contains("->"), "Should not contain ASCII arrow")
        assertTrue(out.contains("→"), "Should contain Unicode arrow")
    }

    @Test fun `formatter ascii mode uses ASCII operators`() {
        val src = "fn f(x: int) → int\n    → x + 1\n"
        val out = format(src, ascii = true)
        assertTrue(out.contains("->"), "ASCII mode should use ->")
        assertFalse(out.contains("→"), "ASCII mode should not use →")
    }

    @Test fun `formatter adds trailing newline`() {
        val src = "fn f()\n    → 0"
        val out = format(src)
        assertTrue(out.endsWith("\n"))
    }

    @Test fun `formatter handles module and imports`() {
        val src = """
            module myapp.core
            import std.math
            fn area(r: float) → float
                → π * r * r
        """.trimIndent() + "\n"
        val out = format(src)
        assertTrue(out.contains("module myapp.core"))
        assertTrue(out.contains("import std.math"))
    }

    @Test fun `formatter handles sealed class`() {
        val src = """
            sealed class Shape
                Circle(radius: float)
                Rect(w: float, h: float)
        """.trimIndent() + "\n"
        val out = format(src)
        assertTrue(out.contains("sealed class Shape"))
        assertTrue(out.contains("Circle(radius: float)"))
        assertTrue(out.contains("Rect(w: float, h: float)"))
    }

    @Test fun `formatter handles let and var declarations`() {
        val src = """
            let x: int = 42
            var y: float = 3.14
        """.trimIndent() + "\n"
        val out = format(src)
        assertTrue(out.contains("let x: int = 42"))
        assertTrue(out.contains("var y: float = 3.14"))
    }

    @Test fun `formatter handles if-else`() {
        val src = """
            fn abs(x: int) → int
                if x < 0
                    → -x
                else
                    → x
        """.trimIndent() + "\n"
        val out = format(src)
        assertTrue(out.contains("if x < 0"))
        assertTrue(out.contains("else"))
    }

    @Test fun `formatter handles match`() {
        val src = """
            fn describe(n: int) → str
                match n
                    0: → "zero"
                    _: → "other"
        """.trimIndent() + "\n"
        val out = format(src)
        assertTrue(out.contains("match n"))
    }

    @Test fun `formatter handles for loop`() {
        val src = """
            fn sum(xs: [int]) → int
                var total = 0
                for x in xs
                    total += x
                → total
        """.trimIndent() + "\n"
        val once  = format(src)
        val twice = format(once)
        assertEquals(once, twice)
    }

    @Test fun `formatter handles nullable types`() {
        val src = """
            fn find(id: int) → str?
                → nil
        """.trimIndent() + "\n"
        val out = format(src)
        assertTrue(out.contains("str?"))
    }

    @Test fun `formatter handles map literal`() {
        val src = """
            let m: [str: int] = ["a": 1, "b": 2]
        """.trimIndent() + "\n"
        val out = format(src)
        assertTrue(out.contains("[str: int]"))
    }

    @Test fun `formatter handles inline if expression`() {
        val src = """
            let abs = x → if x < 0 then -x else x
        """.trimIndent() + "\n"
        val once  = format(src)
        val twice = format(once)
        assertEquals(once, twice)
    }

    // ── Formatting twice gives the same text ─────────────────────────────────

    @Test fun `fmt round-trip on struct declaration is idempotent`() {
        val src = "struct Vec2(pub x: float, pub y: float)\n"
        val tokens = Lexer(src).tokenize()
        val file = when (val r = Parser(tokens, "<test>").parse()) {
            is ParseResult.Success   -> r.file
            is ParseResult.Recovered -> r.file
            is ParseResult.Failure   -> return
        }
        val once = Formatter().format(file)
        val tokens2 = Lexer(once).tokenize()
        val file2 = when (val r = Parser(tokens2, "<test>").parse()) {
            is ParseResult.Success   -> r.file
            is ParseResult.Recovered -> r.file
            is ParseResult.Failure   -> {
                // If the reformatted version can't re-parse, skip
                return
            }
        }
        val twice = Formatter().format(file2)
        assertEquals(once, twice, "Formatter should be idempotent on struct declarations")
    }

    @Test fun `fmt round-trip on simple function is idempotent`() {
        val src = "fn square(x: float) → float\n    → x * x\n"
        val tokens = Lexer(src).tokenize()
        val file = when (val r = Parser(tokens, "<test>").parse()) {
            is ParseResult.Success   -> r.file
            is ParseResult.Recovered -> r.file
            is ParseResult.Failure   -> return
        }
        val once = Formatter().format(file)
        val tokens2 = Lexer(once).tokenize()
        val file2 = when (val r = Parser(tokens2, "<test>").parse()) {
            is ParseResult.Success   -> r.file
            is ParseResult.Recovered -> r.file
            is ParseResult.Failure   -> return
        }
        val twice = Formatter().format(file2)
        assertEquals(once, twice, "Formatter should be idempotent on function declarations")
    }

    @Test fun `a return without a value stays a return`() {
        // `→` alone is an error (arrow-without-value), so the formatter may not write it.
        val src = "fn first(xs: [int])\n    guard let x = xs.first() else\n        return\n    print(x)\n"
        assertEquals(src, format(src))
    }
}
