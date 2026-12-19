package nv.tests

import nv.tools.LspServer
import nv.tools.asMap
import nv.tools.asStr
import nv.tools.buildJson
import nv.tools.parseJson
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.PrintStream

/** Hover, definition, references and completion, asked of a running server about a real program. */
class LspAnalysisTest {
    private val uri = "file:///tmp/nv-lsp-analysis/prog.nv"
    private val program = """
        fn double(n: int) → int
            → n * 2

        class Counter(start: int)
            var count: int = 0
            fn bump() → int
                count = count + 1
                → count

        fn main()
            let total = double(21)
            let c = Counter(0)
            print(total)
            print(c.bump())
    """.trimIndent() + "\n"

    private fun request(id: Int, method: String, line: Int, char: Int) = buildJson {
        str("jsonrpc", "2.0"); num("id", id); str("method", method)
        obj("params") {
            obj("textDocument") { str("uri", uri) }
            obj("position") { num("line", line); num("character", char) }
            obj("context") { bool("includeDeclaration", true) }
        }
    }

    /** Opens [text], sends [requests], and returns the raw result JSON of each by request id. */
    private fun session(text: String, vararg requests: String, change: String? = null): Map<Long, String> {
        val messages = mutableListOf(buildJson {
            str("jsonrpc", "2.0"); str("method", "textDocument/didOpen")
            obj("params") { obj("textDocument") { str("uri", uri); str("text", text) } }
        })
        if (change != null) messages += buildJson {
            str("jsonrpc", "2.0"); str("method", "textDocument/didChange")
            obj("params") {
                obj("textDocument") { str("uri", uri) }
                arr("contentChanges", listOf(buildJson { str("text", change) }))
            }
        }
        messages += requests
        messages += buildJson { str("jsonrpc", "2.0"); str("method", "exit") }
        val input = ByteArrayOutputStream()
        for (m in messages) {
            val bytes = m.toByteArray(Charsets.UTF_8)
            input.write("Content-Length: ${bytes.size}\r\n\r\n".toByteArray()); input.write(bytes)
        }
        val out = ByteArrayOutputStream()
        val server = LspServer(ByteArrayInputStream(input.toByteArray()), out, PrintStream(ByteArrayOutputStream()))
        val t = Thread { try { server.run() } catch (_: Exception) {} }
        t.isDaemon = true; t.start(); t.join(20000)
        val results = HashMap<Long, String>()
        for (part in out.toString(Charsets.UTF_8).split(Regex("Content-Length: \\d+\r\n\r\n")).filter { it.isNotBlank() }) {
            val id = (parseJson(part).asMap()?.get("id") as? Number)?.toLong() ?: continue
            results[id] = part.substringAfter("\"result\":").removeSuffix("}")
        }
        return results
    }

    @Test
    fun `hover gives the type of a local and of a call`() {
        val r = session(program, request(1, "textDocument/hover", 12, 11), request(2, "textDocument/hover", 11, 13))
        assertTrue(r[1]!!.contains("```\\nint\\n```"), r[1])
        assertTrue(r[2]!!.contains("Counter"), r[2])
    }

    @Test
    fun `hover on a call gives the declaration with its contract and doc comment`() {
        val text = "/** Notes. */\nmodule m\n\n/**\n * Half of an even number.\n *\n * panics: n is odd.\n */\nfn half(n: int) → int\n    requires n % 2 == 0\n    → n ÷ 2\n\n" +
            "fn main()\n    print(half(4))\n    print(Path(\"a\").exists())\n"
        val r = session(text, request(1, "textDocument/hover", 13, 11), request(2, "textDocument/hover", 14, 22), request(3, "textDocument/hover", 10, 6))
        assertTrue(r[1]!!.contains("fn half(n: int) → int") && r[1]!!.contains("requires n % 2 == 0") && r[1]!!.contains("Half of an even number.") && r[1]!!.contains("panics: n is odd."), r[1])
        assertTrue(r[2]!!.contains("fn exists() → bool") && r[2]!!.contains("True if something exists at this path."), r[2])
        assertTrue(r[3]!!.contains("int") && !r[3]!!.contains("Half"), r[3])       // a parameter is not the function it is declared in
    }

    @Test
    fun `definition of a function call is the function's name`() {
        val r = session(program, request(1, "textDocument/definition", 10, 17))
        val start = parseJson(r[1]!!).asMap()!!["range"].asMap()!!["start"].asMap()!!
        assertEquals(0L, (start["line"] as Number).toLong())
        assertEquals(3L, (start["character"] as Number).toLong())
    }

    @Test
    fun `definition of a local is its let, of a parameter its declaration, of a constructor its class`() {
        val r = session(program, request(1, "textDocument/definition", 12, 10), request(2, "textDocument/definition", 1, 6),
            request(3, "textDocument/definition", 11, 13))
        fun start(id: Long) = parseJson(r[id]!!).asMap()!!["range"].asMap()!!["start"].asMap()!!.let {
            (it["line"] as Number).toInt() to (it["character"] as Number).toInt()
        }
        assertEquals(10 to 8, start(1))
        assertEquals(0 to 10, start(2))
        assertEquals(3 to 6, start(3))
        assertEquals(uri, parseJson(r[1]!!).asMap()!!["uri"].asStr())
    }

    @Test
    fun `references list the declaration and each use`() {
        val twice = program + "    print(total + total)\n"
        val r = session(twice, request(1, "textDocument/references", 12, 10), request(2, "textDocument/references", 10, 9))
        for (id in listOf(1L, 2L)) {
            val lines = Regex("\"start\":\\{\"line\":(\\d+)").findAll(r[id]!!).map { it.groupValues[1].toInt() }.toList()
            assertEquals(listOf(10, 12, 14, 14), lines, r[id])
        }
    }

    @Test
    fun `completion after a dot offers the members of the receiver's type`() {
        val r = session(program, request(1, "textDocument/completion", 13, 12))
        assertTrue(r[1]!!.contains("\"label\":\"bump\""), r[1])
        assertTrue(r[1]!!.contains("\"label\":\"count\""), r[1])
        assertTrue(!r[1]!!.contains("\"label\":\"toUpper\""), "only Counter's members")
    }

    @Test
    fun `completion still knows the receiver on a line that does not parse yet`() {
        val r = session(program, request(1, "textDocument/completion", 14, 6), change = program + "    c.\n")
        assertTrue(r[1]!!.contains("\"label\":\"bump\""), r[1])
        assertTrue(!r[1]!!.contains("\"label\":\"toUpper\""), "only Counter's members")
    }

    @Test
    fun `an error is published as a diagnostic at its line`() {
        val out = ByteArrayOutputStream()
        val bad = "fn main()\n    print(missing)\n"
        val msgs = listOf(buildJson {
            str("jsonrpc", "2.0"); str("method", "textDocument/didOpen")
            obj("params") { obj("textDocument") { str("uri", uri); str("text", bad) } }
        }, buildJson { str("jsonrpc", "2.0"); str("method", "exit") })
        val input = ByteArrayOutputStream()
        for (m in msgs) { val b = m.toByteArray(); input.write("Content-Length: ${b.size}\r\n\r\n".toByteArray()); input.write(b) }
        val t = Thread { try { LspServer(ByteArrayInputStream(input.toByteArray()), out, PrintStream(ByteArrayOutputStream())).run() } catch (_: Exception) {} }
        t.isDaemon = true; t.start(); t.join(20000)
        val text = out.toString(Charsets.UTF_8)
        assertTrue(text.contains("undefined name 'missing'"), text)
        assertTrue(text.contains("\"start\":{\"line\":1"), text)
    }

    @Test fun `document symbols are the outline, with members inside their type`() {
        val r = session(program, request(1, "textDocument/documentSymbol", 0, 0))
        @Suppress("UNCHECKED_CAST")
        val symbols = parseJson(r[1]!!) as List<Map<String, Any?>>
        assertEquals(listOf("double", "Counter", "main"), symbols.map { it["name"] })
        @Suppress("UNCHECKED_CAST")
        val members = symbols[1]["children"] as List<Map<String, Any?>>
        assertEquals(listOf("count", "bump"), members.map { it["name"] })
        assertEquals(12L, symbols[0]["kind"])
        // The name itself is what is selected: `double` in `fn double(…)`.
        val selection = symbols[0]["selectionRange"].asMap()!!
        assertEquals(3L, selection["start"].asMap()!!["character"])
        assertEquals(9L, selection["end"].asMap()!!["character"])
    }

    @Test fun `semantic tokens are the types, functions and contextual words`() {
        val text = "fn half(n: int) → int\n    requires n > 0\n    → n div 2\n"
        val r = session(text, request(1, "textDocument/semanticTokens/full", 0, 0))
        @Suppress("UNCHECKED_CAST")
        val data = (parseJson(r[1]!!).asMap()!!["data"] as List<Long>).chunked(5)
        // Each is line and column relative to the one before, length, kind (0 keyword, 1 type, 2 function), modifiers.
        assertEquals(listOf(
            listOf(0L, 3L, 4L, 2L, 0L),    // half
            listOf(0L, 8L, 3L, 1L, 0L),    // int
            listOf(0L, 7L, 3L, 1L, 0L),    // int
            listOf(1L, 4L, 8L, 0L, 0L),    // requires
            listOf(1L, 8L, 3L, 0L, 0L),    // div
        ), data)
    }
}
