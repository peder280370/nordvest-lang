package nv.tests

import nv.compiler.editor.CompletionKind
import nv.compiler.editor.LanguageService
import nv.compiler.editor.Meaning
import nv.compiler.editor.Colour
import nv.compiler.editor.Found
import nv.compiler.editor.RunKind
import nv.compiler.editor.Runnable
import nv.compiler.editor.Piece
import nv.compiler.editor.PieceKind
import nv.compiler.editor.PieceScanner
import nv.compiler.format.Formatter
import nv.compiler.lexer.Lexer
import nv.compiler.lexer.Symbols
import nv.compiler.lexer.TokenKind
import nv.compiler.parser.CONTEXTUAL_WORDS
import nv.compiler.parser.MarkKind
import nv.compiler.parser.ParseResult
import nv.compiler.parser.Parser
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * What the compiler gives an editor: the pieces of a text for colouring at once, the names whose
 * colour depends on what they mean, the symbol table, and the answers of [LanguageService].
 */
class EditorSupportTest {

    private fun programs(): List<File> {
        val root = NvCompilerTestBase().projectDir()
        return (File(root, "tests/conformance").listFiles()!! + File(root, "examples").listFiles()!! + File(root, "stdlib/std").listFiles()!!)
            .filter { it.extension == "nv" }.sortedBy { it.path }
    }

    private fun kinds(text: String): List<Pair<PieceKind, String>> =
        PieceScanner.all(text).filter { it.kind != PieceKind.WHITESPACE }.map { it.kind to text.substring(it.start, it.end) }

    // ── Pieces ────────────────────────────────────────────────────────────

    private fun assertCovers(text: String, pieces: List<Piece>, what: String) {
        var at = 0
        for (p in pieces) {
            assertEquals(at, p.start, "$what: a gap or an overlap at $at")
            assertTrue(p.end > p.start, "$what: an empty piece at $at")
            at = p.end
        }
        assertEquals(text.length, at, "$what: the pieces stop short")
    }

    /** As assertEquals, but says where two long lists first differ. */
    private fun <T> assertSame(expected: List<T>, actual: List<T>, what: String) {
        val i = expected.indices.firstOrNull { it >= actual.size || expected[it] != actual[it] } ?: if (actual.size > expected.size) expected.size else return
        assertEquals(expected.drop(i).take(4), actual.drop(i).take(4), "$what, at element $i")
    }

    @Test fun `the pieces of every program cover it and agree with the compiler's tokens`() {
        val files = programs()
        assertTrue(files.size > 150)
        for (f in files) {
            val text = f.readText()
            val pieces = PieceScanner.all(text)
            assertCovers(text, pieces, f.name)
            assertTrue(pieces.none { it.kind == PieceKind.BAD }, "${f.name}: ${pieces.firstOrNull { it.kind == PieceKind.BAD }}")
            // Where the text is already normalised the strict lexer sees the same tokens at the same places.
            if (java.text.Normalizer.isNormalized(text, java.text.Normalizer.Form.NFC)) {
                val strict = Lexer(text).tokenize().filter { it.span.end.offset > it.span.start.offset && it.kind != TokenKind.NEWLINE }
                    .map { Triple(it.kind, it.span.start.offset, it.span.end.offset) }
                val mine = pieces.filter { it.token != null }.map { Triple(it.token!!, it.start, it.end) }
                assertSame(strict, mine, f.name)
            }
        }
    }

    @Test fun `scanning afresh at a restartable piece gives the same pieces`() {
        for (f in programs()) {
            val text = f.readText()
            val pieces = PieceScanner.all(text)
            val starts = pieces.filter { it.restartable }
            assertTrue(starts.isNotEmpty(), f.name)
            // Every seventh, so that the test stays quick.
            for (s in starts.filterIndexed { i, _ -> i % 7 == 0 }) {
                val rest = PieceScanner.all(text.substring(s.start)).map { Triple(it.kind, it.start + s.start, it.end + s.start) }
                val same = pieces.filter { it.start >= s.start }.map { Triple(it.kind, it.start, it.end) }
                assertSame(same, rest, "${f.name} from ${s.start}")
            }
        }
    }

    @Test fun `a piece inside a string, a bracket or a C block is not restartable`() {
        val text = "let xs = [\n    1,\n    2,\n]\nlet y = 1\n"
        val pieces = PieceScanner.all(text)
        fun at(s: String) = pieces.first { text.startsWith(s, it.start) && it.kind != PieceKind.WHITESPACE }
        assertTrue(!at("2,").restartable)
        assertTrue(at("let y").restartable)
    }

    @Test fun `text that is half typed still gives pieces for all of it`() {
        val broken = listOf(
            "let s = \"abc",
            "let s = \"abc\nlet t = 1\n",
            "let s = \"a {x + \nlet t = 1\n",
            "let s = \"a \\q b\"\n",
            "let c = '",
            "let c = 'ab\nlet d = 2\n",
            "/* never closed\nfn f()\n",
            "let r = r\"abc\nlet t = 1\n",
            "let r = r\"\"\"abc\nmore",
            "fn f()\n\t  x\n  \ty\n",
            "fn f()\n        a\n    b\n  c\n",
            "let x = 1 § 2 \\forall $ `\n",
            "let x = ]]]) }}\n",
            "\\",
            "",
        )
        for (text in broken) {
            val pieces = PieceScanner.all(text)
            assertCovers(text, pieces, text)
        }
        // What follows an unfinished string is code again.
        assertTrue(kinds("let s = \"abc\nlet t = 1\n").contains(PieceKind.KEYWORD to "let"))
        assertEquals(2, kinds("let s = \"abc\nlet t = 1\n").count { it == PieceKind.KEYWORD to "let" })
        assertEquals(2, kinds("let s = \"a {x + \nlet t = 1\n").count { it == PieceKind.KEYWORD to "let" })
        assertTrue(kinds("let x = 1 § 2\n").contains(PieceKind.BAD to "§"))
        assertEquals(listOf(PieceKind.COMMENT to "/* never closed\nfn f()\n"), kinds("/* never closed\nfn f()\n"))
    }

    @Test fun `each kind of piece`() {
        assertEquals(
            listOf(PieceKind.KEYWORD to "fn", PieceKind.NAME to "f", PieceKind.LPAREN to "(", PieceKind.NAME to "x", PieceKind.PUNCTUATION to ":",
                PieceKind.NAME to "int", PieceKind.RPAREN to ")", PieceKind.SYMBOL to "→", PieceKind.NAME to "int"),
            kinds("fn f(x: int) → int"))
        assertEquals(
            listOf(PieceKind.STRING to "\"", PieceKind.STRING to "a ", PieceKind.INTERPOLATION to "{", PieceKind.NAME to "x", PieceKind.OPERATOR to "+",
                PieceKind.NUMBER to "1", PieceKind.INTERPOLATION to "}", PieceKind.STRING to "\""),
            kinds("\"a {x + 1}\""))
        assertEquals(listOf(PieceKind.ANNOTATION to "@", PieceKind.ANNOTATION to "derive", PieceKind.LPAREN to "(", PieceKind.NAME to "All", PieceKind.RPAREN to ")"),
            kinds("@derive(All)"))
        assertEquals(listOf(PieceKind.NAME to "a", PieceKind.SYMBOL to "<=", PieceKind.NAME to "b", PieceKind.SYMBOL to "∧", PieceKind.NAME to "c", PieceKind.SYMBOL to "->", PieceKind.NAME to "d"),
            kinds("a <= b ∧ c -> d"))
        assertEquals(listOf(PieceKind.COMMENT to "// one", PieceKind.DOC_COMMENT to "/** two */", PieceKind.COMMENT to "/* three */", PieceKind.CHAR to "'c'", PieceKind.STRING to "r\"raw\""),
            kinds("// one\n/** two */ /* three */ 'c' r\"raw\""))
    }

    // ── Symbols ───────────────────────────────────────────────────────────

    @Test fun `every symbol is one token in both spellings`() {
        for (s in Symbols.all) {
            assertEquals(s.kind, Lexer(s.text).tokenize().first().kind, s.text)
            assertTrue(s.names.isNotEmpty() && s.names.all { n -> n.isNotEmpty() && n.none { it.isWhitespace() || it == '\\' } }, s.text)
        }
        for ((ascii, symbol) in Symbols.operators)
            assertEquals(Lexer(symbol).tokenize().first().kind, Lexer(ascii).tokenize().first().kind, ascii)
        val names = Symbols.all.flatMap { it.names } + Symbols.letters.map { it.name }
        assertEquals(names.size, names.toSet().size, "a name stands for one symbol")
        for (l in Symbols.letters) assertEquals(TokenKind.IDENT, Lexer(l.text).tokenize().first().kind, l.name)
    }

    @Test fun `the formatter writes the ASCII spellings of the table`() {
        val lexer = Lexer("fn f(xs: [int]) → bool\n    → ∀ x ∈ xs: x ≥ 0 ∧ x ≠ 3 ⇒ ¬(x ÷ 2 ≤ 1 ∨ x ⊕ 1 ∉ xs)\n")
        val file = (Parser(lexer.tokenize(), "<test>").parse() as ParseResult.Success).file
        val ascii = Formatter(asciiMode = true).format(file, lexer.comments)
        assertEquals("fn f(xs: [int]) -> bool\n    -> forall x in xs: x >= 0 && x != 3 ==> !(x div 2 <= 1 || x xor 1 !in xs)\n", ascii)
    }

    // ── Marks ─────────────────────────────────────────────────────────────

    @Test fun `the parser marks contextual words, types and declared functions`() {
        val text = """
            class Stack<T>(limit: int)
                var items: [T] = []
                invariant items.count ≤ limit
                pure fn size() → int
                    ensures result ≥ 0
                    → items.count

            fn total(requires: [int]) → int
                requires requires.count > 0
                let ensures = sum x in requires: x
                → ensures div 2
        """.trimIndent() + "\n"
        val parser = Parser(Lexer(text).tokenize(), "<test>")
        assertTrue(parser.parse() is ParseResult.Success)
        fun texts(kind: MarkKind) = parser.marks.filter { it.kind == kind }.map { text.substring(it.span.start.offset, it.span.end.offset) }
        assertEquals(listOf("invariant", "pure", "ensures", "requires", "sum", "div"), texts(MarkKind.WORD))
        assertEquals(listOf("Stack", "T", "int", "T", "int", "int", "int"), texts(MarkKind.TYPE))
        assertEquals(listOf("size", "total"), texts(MarkKind.FUNCTION))
    }

    @Test fun `every word the parser marks is in the table of contextual words`() {
        for (f in programs()) {
            val text = f.readText()
            if (!java.text.Normalizer.isNormalized(text, java.text.Normalizer.Form.NFC)) continue
            val parser = Parser(Lexer(text).tokenize(), f.path)
            parser.parse()
            for (m in parser.marks.filter { it.kind == MarkKind.WORD })
                assertTrue(text.substring(m.span.start.offset, m.span.end.offset) in CONTEXTUAL_WORDS, "${f.name}: ${text.substring(m.span.start.offset, m.span.end.offset)}")
        }
    }

    // ── The service ───────────────────────────────────────────────────────

    private val path = "/tmp/nv-editor-support/prog.nv"
    private val program = """
        /** Twice the number. */
        fn double(n: int) → int
            ensures result == n * 2
            → n * 2

        class Counter(start: int)
            var count: int = 0
            fn bump() → int
                count = count + 1
                → count

        fn main()
            let total = double(21)
            let c = Counter(0)
            print(total + c.bump())
    """.trimIndent() + "\n"

    private fun place(needle: String, occurrence: Int = 1): Pair<Int, Int> {
        var at = -1
        repeat(occurrence) { at = program.indexOf(needle, at + 1) }
        val line = program.substring(0, at).count { it == '\n' } + 1
        return line to at - program.lastIndexOf('\n', at - 1)
    }

    @Test fun `hover gives the declaration with its clauses and doc comment`() {
        val (l, c) = place("double(21)")
        val h = LanguageService().hover(program, path, l, c)
        assertNotNull(h)
        assertEquals("fn double(n: int) → int", h!!.signature)
        assertEquals(listOf("ensures result == n * 2"), h.clauses)
        assertEquals(listOf("Twice the number."), h.doc)
        val (l2, c2) = place("total + c")
        assertEquals("int", LanguageService().hover(program, path, l2, c2)!!.signature)
    }

    @Test fun `definition and references`() {
        val s = LanguageService()
        val (l, c) = place("double(21)")
        val def = s.definition(program, path, l, c)!!
        assertEquals(place("double(n"), def.line to def.column)
        assertEquals(path, def.file)
        val (tl, tc) = place("total + c")
        val refs = s.references(program, path, tl, tc)
        assertEquals(listOf(place("total = double"), place("total + c")), refs.map { it.line to it.column })
    }

    @Test fun `a type named in a field goes to its class, and a derive annotation is no name`() {
        val text = """
            import std.value

            /** One page. */
            @derive(Value)
            pub class Page(pub number: int, pub text: str)

            @derive(Value)
            pub class Document(pub name: str)
                pub var pages: [Page] = []
                pub var first: Page? = nil

            fn count(d: Document) → int
                → d.pages.length

            fn main()
                print(count(Document("a")))
        """.trimIndent() + "\n"
        fun at(needle: String): Pair<Int, Int> {
            val i = text.indexOf(needle)
            return text.substring(0, i).count { it == '\n' } + 1 to i - text.lastIndexOf('\n', i - 1)
        }
        val s = LanguageService()
        assertEquals(emptyList<String>(), s.errors(text, path).map { it.message })
        val declared = at("Page(pub number")
        for (use in listOf("Page] = []", "Page? = nil")) {
            val (l, c) = at(use)
            val def = s.definition(text, path, l, c)
            assertEquals(declared, def?.let { it.line to it.column }, use)
        }
        val (dl, dc) = at("Document) → int")
        assertEquals(at("Document(pub name"), s.definition(text, path, dl, dc)?.let { it.line to it.column })
        // What the derivation wrote is elaborated at the annotation: none of it is a name or a colour there.
        val annotations = text.split('\n').withIndex().filter { it.value.startsWith("@derive") }.map { it.index + 1 }
        // Except the `Value` it names, which is the type of std.value.
        for (line in annotations) for (column in 1..14) {
            val def = s.definition(text, path, line, column)
            if (column in 9..13) {
                assertEquals("<std>/value.nv", def?.file, "$line:$column")
                assertTrue(s.sourceOf(def!!.file)!!.split('\n')[def.line - 1].substring(def.column - 1).startsWith("Value"), "$line:$column")
            } else assertNull(def, "$line:$column")
        }
        assertEquals(annotations.map { "$it:9" }, s.meanings(text, path).filter { it.line in annotations && it.meaning != Meaning.WORD }.map { "${it.line}:${it.column}" })
    }

    @Test fun `a type of the library or an enum, named as a type, goes to its declaration`() {
        val text = """
            import std.sql
            import std.bytes

            enum Colour
                Red
                Green

            fn open(s: Session?, m: Mapped<int>?, order: ByteOrder, c: Colour) → int
                → 1

            fn main()
                print(1)
        """.trimIndent() + "\n"
        val s = LanguageService()
        assertEquals(emptyList<String>(), s.errors(text, path).map { it.message })
        val line = text.split('\n').indexOfFirst { it.startsWith("fn open") } + 1
        fun declared(name: String): String {
            val def = s.definition(text, path, line, text.split('\n')[line - 1].indexOf(name) + 1) ?: return "$name: nothing"
            val source = if (def.file == path) text else s.sourceOf(def.file)!!
            return def.file.substringAfterLast('/') + ": " + source.split('\n')[def.line - 1].substring(def.column - 1).take(name.length)
        }
        assertEquals(listOf("sql.nv: Session", "sql.nv: Mapped", "bytes.nv: ByteOrder", "prog.nv: Colour"),
            listOf("Session", "Mapped", "ByteOrder", "Colour").map { declared(it) })
    }

    @Test fun `completion after a dot gives the members of the receiver`() {
        val s = LanguageService()
        s.errors(program, path)
        val typed = program.replace("print(total + c.bump())", "c.")
        val line = typed.trimEnd().count { it == '\n' } + 1
        val items = s.completions(typed, path, line, typed.trimEnd().substringAfterLast('\n').length + 1)
        assertTrue(items.any { it.label == "bump" && it.kind == CompletionKind.METHOD }, items.map { it.label }.toString())
        assertTrue(items.none { it.label == "toUpper" })
        val words = s.completions(program, path, 1, 1)
        assertTrue(words.any { it.label == "requires" } && words.any { it.label == "∀" } && words.any { it.label == "fn" })
    }

    @Test fun `completion elsewhere gives the names of the file, without the one being typed`() {
        val src = "fn find(xs: [int], key: int) → int\n    ensures result == ke\n    → -1\n"
        val names = LanguageService().completions(src, path, 2, 23).filter { it.kind == CompletionKind.NAME }.map { it.label }
        assertEquals(listOf("find", "int", "key", "old", "result", "xs"), names)
    }

    @Test fun `the line after a line that opens a block is indented`() {
        fun after(line: String) = nv.compiler.editor.Indentation.after(line)
        for (opens in listOf("pure fn find(xs: [int], key: int) → int", "pub(pkg) class C(x: int) // a class", "    for x in xs",
            "if x == key", "else", "else if y", "0:", "    _: // the rest", "guard let v = f() else", "@outer for i in [0, n[",
            "@c", "model → [int]", "set(v)", "while i < n", "match value", "sealed class Shape", "defer", "static fn make() → C"))
            assertEquals(1, after(opens), opens)
        for (stays in listOf("let y = 1", "let y = if a then b else c", "if a then print(b)", "@test", "@derive(All)", "",
            "// fn f()", "model.add(1)", "set = [1]", "print(\"for x in xs:\") // if", "0: → \"zero\"", "ensures result ≥ 0"))
            assertEquals(0, after(stays), stays)
        for (leaves in listOf("→ i", "    -> -1", "return", "break @outer", "continue"))
            assertEquals(-1, after(leaves), leaves)
    }

    @Test fun `meanings are the parser's marks and the resolved functions and types`() {
        val m = LanguageService().meanings(program, path)
        fun at(needle: String, occurrence: Int = 1) = place(needle, occurrence).let { (l, c) -> m.firstOrNull { it.line == l && it.column == c }?.meaning }
        assertEquals(Meaning.WORD, at("ensures"))
        assertEquals(Meaning.FUNCTION, at("double(n"))
        assertEquals(Meaning.FUNCTION, at("double(21)"))
        assertEquals(Meaning.TYPE, at("Counter(start"))
        assertEquals(Meaning.TYPE, at("Counter(0)"))
        assertEquals(Meaning.FUNCTION, at("bump())"))
        assertEquals(Meaning.TYPE, at("int"))
        assertNull(at("total + c"))
    }

    // ── Colours ───────────────────────────────────────────────────────────

    private fun colours(text: String): List<Pair<Colour, String>> {
        val lines = text.split("\n")
        return LanguageService().colours(text, path).map { it.colour to lines[it.line - 1].substring(it.column - 1, it.column - 1 + it.length) }
    }

    @Test fun `colours are the lexer's pieces, with names by their meaning`() {
        assertEquals(
            listOf(Colour.KEYWORD to "fn", Colour.FUNCTION to "half", Colour.VARIABLE to "n", Colour.TYPE to "int", Colour.OPERATOR to "→", Colour.TYPE to "int",
                Colour.WORD to "requires", Colour.VARIABLE to "n", Colour.OPERATOR to ">", Colour.NUMBER to "0",
                Colour.OPERATOR to "→", Colour.VARIABLE to "n", Colour.WORD to "div", Colour.NUMBER to "2"),
            colours("fn half(n: int) → int\n    requires n > 0\n    → n div 2\n"))
        assertEquals(
            listOf(Colour.ANNOTATION to "@", Colour.ANNOTATION to "test", Colour.KEYWORD to "fn", Colour.FUNCTION to "t",
                Colour.KEYWORD to "let", Colour.VARIABLE to "x", Colour.OPERATOR to "=", Colour.NUMBER to "π", Colour.COMMENT to "// the constant"),
            colours("@test\nfn t()\n    let x = π  // the constant\n"))
    }

    @Test fun `reserved words have four colours, a quantifier is a keyword, and a name after a dot a property`() {
        assertEquals(
            listOf(Colour.CONTROL to "if", Colour.VARIABLE to "ok", Colour.CONTROL to "then", Colour.LITERAL to "true", Colour.CONTROL to "else", Colour.LITERAL to "nil"),
            colours("if ok then true else nil"))
        assertEquals(
            listOf(Colour.CONTROL to "return", Colour.SELF to "self", Colour.PROPERTY to "count", Colour.KEYWORD to "is", Colour.VARIABLE to "T"),
            colours("return self.count is T"))
        assertEquals(
            listOf(Colour.KEYWORD to "∀", Colour.VARIABLE to "x", Colour.OPERATOR to "∈", Colour.VARIABLE to "xs", Colour.VARIABLE to "x", Colour.OPERATOR to "≥", Colour.NUMBER to "0"),
            colours("∀ x ∈ xs: x ≥ 0"))
        assertEquals(listOf(Colour.VARIABLE to "user", Colour.OPERATOR to "?.", Colour.PROPERTY to "name", Colour.OPERATOR to "??", Colour.STRING to "\"", Colour.STRING to "\""), colours("user?.name ?? \"\""))
        // Every reserved word has one of the four.
        for ((word, kind) in nv.compiler.lexer.KEYWORDS)
            assertTrue(LanguageService.keyword(kind) in setOf(Colour.KEYWORD, Colour.CONTROL, Colour.LITERAL, Colour.SELF), word)
    }

    @Test fun `a string is coloured in its parts, and what is interpolated as code`() {
        assertEquals(
            listOf(Colour.KEYWORD to "let", Colour.VARIABLE to "s", Colour.OPERATOR to "=", Colour.STRING to "\"", Colour.STRING to "a", Colour.ESCAPE to "\\n", Colour.STRING to "b ",
                Colour.INTERPOLATION to "{", Colour.VARIABLE to "x", Colour.OPERATOR to "+", Colour.NUMBER to "1", Colour.STRING to ".2f", Colour.INTERPOLATION to "}",
                Colour.ESCAPE to "\\{", Colour.ESCAPE to "\\u00e5", Colour.STRING to "\""),
            colours("let s = \"a\\nb {x + 1:.2f}\\{\\u00e5\"\n"))
        assertEquals(listOf(Colour.STRING to "'", Colour.ESCAPE to "\\n", Colour.STRING to "'", Colour.STRING to "r\"a\\nb\""), colours("'\\n' r\"a\\nb\"").takeLast(4))
    }

    @Test fun `what spans lines is coloured a line at a time, and C not at all`() {
        assertEquals(
            listOf(Colour.DOC_COMMENT to "/** One.", Colour.DOC_COMMENT to "    Two. */", Colour.KEYWORD to "let", Colour.VARIABLE to "s", Colour.OPERATOR to "=", Colour.STRING to "r\"\"\"a", Colour.STRING to "  b\"\"\""),
            colours("/** One.\n    Two. */\nlet s = r\"\"\"a\n  b\"\"\"\n"))
        assertEquals(
            listOf(Colour.KEYWORD to "fn", Colour.FUNCTION to "f", Colour.KEYWORD to "var", Colour.VARIABLE to "n", Colour.OPERATOR to "=", Colour.NUMBER to "0", Colour.ANNOTATION to "@", Colour.ANNOTATION to "c"),
            colours("fn f()\n    var n = 0\n    @c\n        n = 1;  // \"C\"\n"))
    }

    @Test fun `the colours of every program are in order and each on one line`() {
        for (f in programs()) {
            val text = f.readText()
            val lines = text.split("\n")
            var line = 1; var column = 1
            for (c in LanguageService().colours(text, f.path)) {
                assertTrue(c.line > line || (c.line == line && c.column >= column), "${f.name}:${c.line}:${c.column} is out of order")
                assertTrue(c.length > 0 && c.column - 1 + c.length <= lines[c.line - 1].trimEnd('\r').length, "${f.name}:${c.line}:${c.column} runs off its line")
                line = c.line; column = c.column + c.length
            }
        }
    }

    // ── Typing symbols ────────────────────────────────────────────────────

    @Test fun `after a backslash the symbols are offered by their names, and not in a string`() {
        val text = "fn f(xs: [int]) → bool\n    → \\fo\n"
        val offered = LanguageService().completions(text, path, 2, 10)
        val forall = offered.first { it.label == "\\forall" }
        assertEquals("∀", forall.insert)
        assertEquals(3, forall.replaces)            // \fo
        assertEquals("α", offered.first { it.label == "\\alpha" }.insert)
        assertEquals("→", offered.first { it.label == "\\->" }.insert)
        assertTrue(offered.all { it.insert != null }, "only symbols after a backslash")
        // Every name of the table is there once.
        assertEquals((Symbols.all.flatMap { it.names } + Symbols.letters.map { it.name }).map { "\\$it" }.sorted(), offered.map { it.label }.sorted())
        // In a string and in a comment a backslash is not the start of a symbol.
        assertTrue(LanguageService().completions("let s = \"a\\n\"\n", path, 1, 13).isEmpty())
        assertTrue(LanguageService().completions("// see \\fo\n", path, 1, 11).isEmpty())
    }

    @Test fun `an ASCII operator becomes its symbol as its last character is typed`() {
        val s = LanguageService()
        fun typed(text: String) = s.typed(text, path, 1, text.length + 1)?.let { text.substring(0, it.column - 1) + it.text + text.substring(it.endColumn - 1) }
        assertEquals("fn f() →", typed("fn f() ->"))
        assertEquals("a ≤", typed("a <="))
        assertEquals("a ≥", typed("a >="))
        assertEquals("a ≠", typed("a !="))
        assertEquals("a ∧", typed("a &&"))
        assertEquals("a ∨", typed("a ||"))
        assertEquals("a ⇒", typed("a ==>"))
        for ((ascii, symbol) in Symbols.operators) assertEquals("x $symbol", typed("x $ascii"), ascii)
        // Not where the characters are something else, or nothing at all.
        assertNull(typed("let s = \"a ->"))
        assertNull(typed("// a ->"))
        assertNull(typed("a >"))
        assertNull(typed("a =="))
        assertNull(typed("a -"))
    }

    @Test fun `ASCII spellings are the operators, and the words where they are the symbol`() {
        val text = "fn f(xs: [int], sum: int) -> bool\n    let div = sum div 2\n    -> forall x in xs: x >= div && \"a -> b\" != \"\"  // <=\n"
        val found = LanguageService().spellings(text, path).map { Triple(it.line, it.ascii, it.symbol) }
        assertEquals(listOf(
            Triple(1, "->", "→"), Triple(2, "div", "÷"), Triple(3, "->", "→"), Triple(3, "forall", "∀"), Triple(3, ">=", "≥"), Triple(3, "&&", "∧"), Triple(3, "!=", "≠"),
        ), found)
        // Writing each symbol where it says gives what the formatter gives for those spellings.
        val lines = text.split("\n").toMutableList()
        for (sp in LanguageService().spellings(text, path).reversed())
            lines[sp.line - 1] = lines[sp.line - 1].let { it.substring(0, sp.column - 1) + sp.symbol + it.substring(sp.column - 1 + sp.length) }
        assertEquals("    → ∀ x in xs: x ≥ div ∧ \"a -> b\" ≠ \"\"  // <=", lines[2])
        assertEquals("    let div = sum ÷ 2", lines[1])
        // What the formatter has written has none left: the two agree on what an ASCII spelling is.
        val s = LanguageService()
        for (f in programs()) s.format(f.readText(), f.path)?.let { formatted -> s.spellings(formatted, f.path).let { assertTrue(it.isEmpty(), "${f.name}: $it") } }
    }

    // ── Running, finding, hovering ────────────────────────────────────────

    @Test fun `main and the test functions are what can be run`() {
        val text = "fn helper() → int\n    → 1\n\n@test\nfn adds()\n    assert helper() == 1\n\n@test fn inline()\n    assert true\n\n@derive(Show)\nstruct P(x: int)\n\nfn main()\n    print(helper())\n"
        assertEquals(
            listOf(Runnable(5, RunKind.TEST, "adds"), Runnable(8, RunKind.TEST, "inline"), Runnable(14, RunKind.MAIN, "main")),
            LanguageService().runnables(text, path))
        assertTrue(LanguageService().runnables("class C\n    fn main()\n        print(1)\n", path).isEmpty(), "a method named main is not the program")
    }

    @Test fun `declarations are found by name across the files of a folder`() {
        val dir = java.nio.file.Files.createTempDirectory("nv-symbols").toFile()
        try {
            File(dir, "geometry.nv").writeText("pub class Vector(pub x: float, pub y: float)\n    fn length() → float\n        → 0.0\n\nfn vectorSum(a: Vector, b: Vector) → Vector\n    → a\n")
            File(dir, "sub").mkdir()
            File(dir, "sub/main.nv").writeText("fn main()\n    print(1)\n")
            File(dir, "build").mkdir()
            File(dir, "build/generated.nv").writeText("fn vectorBuilt()\n    print(1)\n")
            val s = LanguageService()
            val found = s.symbols(listOf(dir.path), "vec")
            assertEquals(listOf("Vector", "vectorSum"), found.map { it.name })
            assertEquals(Found("Vector", "", "class", File(dir, "geometry.nv").path, 1, 11), found[0])
            assertEquals("Vector", s.symbols(listOf(dir.path), "length").single().container)
            assertEquals(listOf("vectorSum"), s.symbols(listOf(dir.path), "vsm").map { it.name }, "the letters in order are enough")
            assertEquals("main.nv", File(s.symbols(listOf(dir.path), "main").single().file).name)
            assertTrue(s.symbols(listOf(dir.path), "").map { it.name }.containsAll(listOf("Vector", "length", "vectorSum", "main")), "an empty query gives them all")
            assertTrue(s.symbols(listOf(dir.path), "").none { it.name == "vectorBuilt" }, "not what is in build/")
            // A file open in the editor is read as it is there; a file changed on disk is read again.
            val open = mapOf(File(dir, "sub/main.nv").path to "fn mainly()\n    print(1)\n")
            assertEquals(listOf("mainly"), s.symbols(listOf(dir.path), "main", open).map { it.name })
            File(dir, "geometry.nv").writeText("fn renamedEntirely()\n    print(1)\n")
            assertTrue(s.symbols(listOf(dir.path), "vec").isEmpty())
        } finally { dir.deleteRecursively() }
    }

    @Test fun `hover on the name a declaration declares gives the declaration`() {
        val text = "/** Twice the number. */\nfn double(n: int) → int\n    ensures result == n * 2\n    → n * 2\n\nfn main()\n    print(double(2))\n"
        val s = LanguageService()
        val declared = s.hover(text, path, 2, 5)!!
        assertEquals("fn double(n: int) → int", declared.signature)
        assertEquals(listOf("ensures result == n * 2"), declared.clauses)
        assertEquals(s.hover(text, path, 7, 12)!!.signature, declared.signature, "the same as on a call")
        assertEquals("fn main()", s.hover(text, path, 6, 5)!!.signature)
        assertNull(s.hover(text, path, 6, 1), "not on the word fn")
    }

    @Test fun `a half typed string keeps the words and types of the rest of the file`() {
        val text = "fn f(n: int) → int\n    requires n > 0\n    let s = \"abc\n    → n\n"
        val m = LanguageService().meanings(text, path)
        assertTrue(m.any { it.line == 2 && it.meaning == Meaning.WORD }, m.toString())
        assertTrue(m.any { it.line == 1 && it.meaning == Meaning.TYPE })
    }

    @Test fun `format and outline`() {
        val s = LanguageService()
        assertEquals("fn f() → int\n    → 1\n", s.format("fn f() -> int\n    -> 1\n", path))
        assertNull(s.format("fn f( -> int\n", path))
        assertEquals(listOf("double", "Counter", "main"), s.outline(program, path)!!.entries.map { it.name })
        assertEquals(listOf("count", "bump"), s.outline(program, path)!!.entries[1].members.map { it.name })
    }
}
