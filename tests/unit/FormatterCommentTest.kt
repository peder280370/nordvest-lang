package nv.tests

import nv.compiler.format.Formatter
import nv.compiler.lexer.Lexer
import nv.compiler.parser.ParseResult
import nv.compiler.parser.Parser
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Test
import java.io.File

/** The formatter keeps comments, and what it writes can be read back. */
class FormatterCommentTest {

    private fun format(src: String): String {
        val lexer = Lexer(src)
        val file = when (val r = Parser(lexer.tokenize(), "<test>").parse()) {
            is ParseResult.Success -> r.file
            is ParseResult.Recovered -> fail("parse errors: ${r.errors.map { it.message }}")
            is ParseResult.Failure -> fail("parse errors: ${r.errors.map { it.message }}")
        }
        return Formatter().format(file, lexer.comments)
    }

    @Test fun `a comment above a declaration stays above it`() {
        val out = format("// adds\nfn add(a: int, b: int) → int\n    → a + b\n")
        assertEquals("// adds\nfn add(a: int, b: int) → int\n    → a + b\n", out)
    }

    @Test fun `a doc comment that opens a file stays first and as written, with the first declaration's own under it`() {
        val src = "/**\n * What the file is.\n *\n *     an example    f()\n */\n\n/** One. */\npub let ONE = 1\n\n/** Gives one. */\nfn f() → int\n    → ONE\n"
        assertEquals(src, format(src))
        val imported = "/**\n * What the file is.\n */\n\nimport std.math\n\n/** A point. */\nstruct P(x: float)\n"
        assertEquals(imported, format(imported))
    }

    @Test fun `a match that is a value keeps its arms, and an arm on one line stays on one`() {
        val src = "fn f(n: int) → int\n    let a = match n\n        0: 10\n        _: 20\n    match n\n        0: println(a)\n        _: println(0)\n    → a\n"
        assertEquals(src, format(src))
    }

    @Test fun `a file header stays above module and imports`() {
        val out = format("// header\nmodule a.b\n\n// maths\nimport std.math\n\nfn f() → int\n    → 1\n")
        assertTrue(out.startsWith("// header\nmodule a.b\n\n// maths\nimport std.math\n"), out)
    }

    @Test fun `a comment after code stays on that line`() {
        val out = format("fn f() → int\n    let x = 1     // one\n    → x  // result\n")
        assertEquals("fn f() → int\n    let x = 1  // one\n    → x  // result\n", out)
    }

    @Test fun `a comment inside a body keeps the body's indentation`() {
        val out = format("fn f() → int\n    // first\n    let x = 1\n    if x > 0\n        // inner\n        → x\n    → 0\n")
        assertTrue("    // first\n    let x = 1\n" in out, out)
        assertTrue("        // inner\n        → x\n" in out, out)
    }

    @Test fun `a comment closing a block stays in the block`() {
        val out = format("class A(x: int)\n    fn get() → int\n        → x\n        // end of get\n    // end of A\n\nfn main()\n    println(1)\n")
        assertTrue("        → x\n        // end of get\n    // end of A\n" in out, out)
        assertTrue(out.indexOf("// end of A") < out.indexOf("fn main"), out)
    }

    @Test fun `comments on match arms and enum cases stay with them`() {
        val out = format("enum Colour\n    // warm\n    Red\n    Blue  // cold\n\nfn f(n: int) → str\n    match n\n        // the unit\n        1: → \"one\"\n        _: → \"many\"  // the rest\n")
        assertTrue("    // warm\n    Red\n    Blue  // cold\n" in out, out)
        assertTrue("        // the unit\n        1: → \"one\"\n" in out, out)
        assertTrue("\"many\"  // the rest\n" in out, out)
    }

    @Test fun `a block comment and a trailing comment at the end of the file are kept`() {
        val out = format("/* about\n   f */\nfn f() → int\n    → 1\n// the end\n")
        assertEquals("/* about\n   f */\nfn f() → int\n    → 1\n// the end\n", out)
    }

    @Test fun `a trailing comment does not attach to a doc comment or an annotation`() {
        val out = format("/** Doc. */\n@derive(Eq)\nstruct P(x: int)  // pair\n")
        assertEquals("/** Doc. */\n@derive(Eq)\nstruct P(x: int)  // pair\n", out)
    }

    @Test fun `a doc comment in front of module describes the file and is kept`() {
        val src = "// licence\n/** What this file is for. */\nmodule a.b\n\nfn f() → int\n    → 1\n"
        assertEquals(src, format(src))
    }

    @Test fun `a second module line is an error, not a hang`() {
        val r = Parser(Lexer("module a\nmodule b\nfn f() → int\n    → 1\n").tokenize(), "<test>").parse()
        assertTrue(r is ParseResult.Recovered || r is ParseResult.Failure)
    }

    @Test fun `select is written in the syntax the parser reads`() {
        val src = "fn f(ch: Channel<int>) → int\n    select\n        v from ch:\n            → v\n        after 10ms:\n            → 0\n"
        assertEquals(src, format(src))
    }

    @Test fun `subscripts are written the way they are read`() {
        val src = "class G\n    fn [](r: int, c: int) → int\n        → r + c\n    pub fn []=(r: int, c: int, value: int)\n        println(value)\n"
        assertEquals(src, format(src))
    }

    @Test fun `without the comment list the output has no comments`() {
        val lexer = Lexer("// c\nfn f() → int\n    → 1\n")
        val file = (Parser(lexer.tokenize(), "<test>").parse() as ParseResult.Success).file
        assertEquals("fn f() → int\n    → 1\n", Formatter().format(file))
    }

    /** Every conformance program and example: formatted once it parses, formatted twice it is unchanged, and no comment is lost. */
    @Test fun `formatting the repository's programs is stable and loses no comment`() {
        val root = NvCompilerTestBase().projectDir()
        val files = (File(root, "tests/conformance").listFiles()!!.toList() + File(root, "examples").walkTopDown().toList())
            .filter { it.isFile && it.extension == "nv" }.sortedBy { it.path }
        assertTrue(files.size > 100, "found ${files.size} programs")
        val problems = mutableListOf<String>()
        for (f in files) {
            val src = f.readText()
            val lexer = Lexer(src)
            val parsed = (try { Parser(lexer.tokenize(), f.path).parse() } catch (_: Exception) { null }) as? ParseResult.Success ?: continue
            val once = Formatter().format(parsed.file, lexer.comments)
            val lexer2 = Lexer(once)
            val again = (try { Parser(lexer2.tokenize(), f.path).parse() } catch (_: Exception) { null }) as? ParseResult.Success
            if (again == null) { problems += "${f.name}: formatted text does not parse"; continue }
            if (Formatter().format(again.file, lexer2.comments) != once) problems += "${f.name}: second formatting differs"
            if (lexer2.comments.map { it.text } != lexer.comments.map { it.text }) problems += "${f.name}: comments changed"
        }
        assertEquals(emptyList<String>(), problems)
    }

    /**
     * `nv fmt --ascii` writes only ASCII outside strings and comments, and what it writes is the same program:
     * formatted back, it is the text the program had. (`π`, `∞` and `∑ xs` have no ASCII token of their own and
     * come back as `math.pi`, `math.inf` and `∑ x ∈ xs: x`, so programs with those are only parsed.)
     */
    @Test fun `the ASCII form of the repository's programs is ASCII and reads back as the same program`() {
        val root = NvCompilerTestBase().projectDir()
        val files = (File(root, "tests/conformance").listFiles()!!.toList() + File(root, "examples").walkTopDown().toList())
            .filter { it.isFile && it.extension == "nv" }.sortedBy { it.path }
        val problems = mutableListOf<String>()
        val text = setOf(nv.compiler.lexer.TokenKind.STR_TEXT, nv.compiler.lexer.TokenKind.RAW_STRING_LIT,
            nv.compiler.lexer.TokenKind.CHAR_LIT, nv.compiler.lexer.TokenKind.DOC_COMMENT, nv.compiler.lexer.TokenKind.C_SOURCE,
            nv.compiler.lexer.TokenKind.IDENT)
        for (f in files) {
            val lexer = Lexer(f.readText())
            val parsed = (try { Parser(lexer.tokenize(), f.path).parse() } catch (_: Exception) { null }) as? ParseResult.Success ?: continue
            val unicode = Formatter().format(parsed.file, lexer.comments)
            val ascii = Formatter(asciiMode = true).format(parsed.file, lexer.comments)
            val lexer2 = Lexer(ascii)
            val tokens = lexer2.tokenize()
            tokens.filter { it.kind !in text && it.text.any { c -> c.code > 127 } }
                .forEach { problems += "${f.name}: `${it.text}` at line ${it.span.start.line} of the ASCII form" }
            val again = (try { Parser(tokens, f.path).parse() } catch (_: Exception) { null }) as? ParseResult.Success
            if (again == null) { problems += "${f.name}: the ASCII form does not parse"; continue }
            val back = Formatter().format(again.file, lexer2.comments)
            if (back != unicode && !Regex("[π∞]|[∑∏] *[^ (\\p{L}_]|[∑∏] *[\\p{L}_][\\p{L}\\p{N}_.()]*\\s*[)\\n,]").containsMatchIn(unicode))
                problems += "${f.name}: the ASCII form formats back to something else"
        }
        assertEquals(emptyList<String>(), problems)
    }
}
