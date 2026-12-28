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

    /** What the server said in the last session without being asked: the diagnostics of each version of the file. */
    private val notifications = ArrayList<String>()

    private fun initialize(id: Int, root: String? = null, options: String = "{}") = buildJson {
        str("jsonrpc", "2.0"); num("id", id); str("method", "initialize")
        obj("params") { if (root != null) str("rootUri", root); raw("initializationOptions", options) }
    }

    private fun request(id: Int, method: String, line: Int, char: Int) = buildJson {
        str("jsonrpc", "2.0"); num("id", id); str("method", method)
        obj("params") {
            obj("textDocument") { str("uri", uri) }
            obj("position") { num("line", line); num("character", char) }
            obj("context") { bool("includeDeclaration", true) }
        }
    }

    /** Opens [text], sends [requests], and returns the raw result JSON of each by request id. */
    private fun session(text: String, vararg requests: String, change: String? = null, uri: String = this.uri): Map<Long, String> {
        val messages = mutableListOf(buildJson {
            str("jsonrpc", "2.0"); str("method", "textDocument/didOpen")
            obj("params") { obj("textDocument") { str("uri", uri); str("text", text) } }
        })
        if (change != null) messages += buildJson {
            str("jsonrpc", "2.0"); str("method", "textDocument/didChange")
            obj("params") {
                obj("textDocument") { str("uri", uri) }
                arr("contentChanges", listOf(mapOf("text" to change)))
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
        notifications.clear()
        for (part in out.toString(Charsets.UTF_8).split(Regex("Content-Length: \\d+\r\n\r\n")).filter { it.isNotBlank() }) {
            val id = (parseJson(part).asMap()?.get("id") as? Number)?.toLong()
            if (id == null) { notifications += part; continue }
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
    fun `definition of a library type is in a copy of the module, which gets no diagnostics`() {
        val text = "import std.value\n\n@derive(Value)\nclass Page(number: int)\n\nfn main()\n    print(Page(1).toValue())\n"
        val r = session(text, request(1, "textDocument/definition", 2, 9))
        val found = parseJson(r[1]!!).asMap()!!
        val copy = java.io.File(java.net.URI(found["uri"] as String))
        assertTrue(copy.path.endsWith("std/value.nv") && copy.isFile && !copy.canWrite(), copy.path)
        val start = found["range"].asMap()!!["start"].asMap()!!
        val line = copy.readText().split('\n')[(start["line"] as Number).toInt()]
        assertTrue(line.substring((start["character"] as Number).toInt()).startsWith("Value"), line)
        notifications.clear()
        session(copy.readText(), uri = found["uri"] as String)
        assertTrue(notifications.isNotEmpty() && notifications.all { it.contains("\"diagnostics\":[]") }, notifications.toString())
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

    private val legend = listOf("keyword", "type", "function", "comment", "string", "escapeSequence", "interpolation", "number", "operator", "decorator", "property", "variable")
    private val modifiers = listOf("controlFlow", "constant", "self", "documentation")

    @Test fun `semantic tokens are everything with a colour, and names by what they mean`() {
        val text = "fn half(n: int) → int\n    requires n > 0  // more\n    return \"a\\n\"\n"
        val r = session(text, request(1, "textDocument/semanticTokens/full", 0, 0))
        @Suppress("UNCHECKED_CAST")
        val data = (parseJson(r[1]!!).asMap()!!["data"] as List<Long>).chunked(5)
        // Each is line and column relative to the one before, length, kind (an index into the legend), modifiers (a bit for each).
        fun kind(name: String) = legend.indexOf(name).toLong()
        fun bit(name: String) = 1L shl modifiers.indexOf(name)
        assertEquals(listOf(
            listOf(0L, 0L, 2L, kind("keyword"), 0L),                     // fn
            listOf(0L, 3L, 4L, kind("function"), 0L),                    // half
            listOf(0L, 5L, 1L, kind("variable"), 0L),                    // n
            listOf(0L, 3L, 3L, kind("type"), 0L),                        // int
            listOf(0L, 5L, 1L, kind("operator"), 0L),                    // →
            listOf(0L, 2L, 3L, kind("type"), 0L),                        // int
            listOf(1L, 4L, 8L, kind("keyword"), 0L),                     // requires
            listOf(0L, 9L, 1L, kind("variable"), 0L),                    // n
            listOf(0L, 2L, 1L, kind("operator"), 0L),                    // >
            listOf(0L, 2L, 1L, kind("number"), 0L),                      // 0
            listOf(0L, 3L, 7L, kind("comment"), 0L),                     // the comment
            listOf(1L, 4L, 6L, kind("keyword"), bit("controlFlow")),     // return
            listOf(0L, 7L, 1L, kind("string"), 0L),                      // "
            listOf(0L, 1L, 1L, kind("string"), 0L),                      // a
            listOf(0L, 1L, 2L, kind("escapeSequence"), 0L),              // \n
            listOf(0L, 2L, 1L, kind("string"), 0L),                      // "
        ), data)
    }

    @Test fun `the legend of the semantic tokens names each kind, and a doc comment is a comment with a modifier`() {
        val tokens = request(1, "textDocument/semanticTokens/full", 0, 0)
        val r = session("/** What it is. */\nlet x = true\n", initialize(7), tokens)
        val provider = parseJson(r[7]!!).asMap()!!["capabilities"].asMap()!!["semanticTokensProvider"].asMap()!!["legend"].asMap()!!
        assertEquals(legend, provider["tokenTypes"])
        assertEquals(modifiers, provider["tokenModifiers"])
        @Suppress("UNCHECKED_CAST")
        val data = (parseJson(r[1]!!).asMap()!!["data"] as List<Long>).chunked(5)
        assertEquals(listOf(0L, 0L, 18L, legend.indexOf("comment").toLong(), 1L shl modifiers.indexOf("documentation")), data.first())
        assertEquals(listOf(0L, 2L, 4L, legend.indexOf("keyword").toLong(), 1L shl modifiers.indexOf("constant")), data.last())   // true
    }

    @Test fun `a backslash and a name complete to the symbol, which replaces what was typed`() {
        val r = session("fn f() → bool\n    → \\fo\n", request(1, "textDocument/completion", 1, 9))
        @Suppress("UNCHECKED_CAST")
        val items = parseJson(r[1]!!) as List<Map<String, Any?>>
        val forall = items.first { it["label"] == "\\forall" }
        val edit = forall["textEdit"].asMap()!!
        assertEquals("∀", edit["newText"])
        assertEquals(mapOf("line" to 1L, "character" to 6L), edit["range"].asMap()!!["start"])
        assertEquals(mapOf("line" to 1L, "character" to 9L), edit["range"].asMap()!!["end"])
        assertEquals("\\forall", forall["filterText"])
        assertEquals(listOf(" "), forall["commitCharacters"])
    }

    @Test fun `typing the last character of an ASCII operator gives an edit to its symbol`() {
        val r = session("fn f() ->\n", request(1, "textDocument/onTypeFormatting", 0, 9), request(2, "textDocument/onTypeFormatting", 0, 4))
        @Suppress("UNCHECKED_CAST")
        val edit = (parseJson(r[1]!!) as List<Map<String, Any?>>).single()
        assertEquals("→", edit["newText"])
        assertEquals(mapOf("line" to 0L, "character" to 7L), edit["range"].asMap()!!["start"])
        assertEquals(mapOf("line" to 0L, "character" to 9L), edit["range"].asMap()!!["end"])
        assertEquals("[]", r[2])
    }

    @Test fun `an ASCII spelling is a hint with a fix, unless the editor wants none`() {
        val text = "fn half(n: int) -> int\n    → n div 2\n"
        val action = buildJson {
            str("jsonrpc", "2.0"); num("id", 1); str("method", "textDocument/codeAction")
            obj("params") {
                obj("textDocument") { str("uri", uri) }
                obj("range") { obj("start") { num("line", 0); num("character", 0) }; obj("end") { num("line", 0); num("character", 0) } }
            }
        }
        val r = session(text, action)
        @Suppress("UNCHECKED_CAST")
        val diagnostics = parseJson(notifications.first()).asMap()!!["params"].asMap()!!["diagnostics"] as List<Map<String, Any?>>
        assertEquals(listOf("'->' can be written '→'", "'div' can be written '÷'"), diagnostics.map { it["message"] })
        assertTrue(diagnostics.all { it["severity"] == 4L && it["code"] == "ascii-spelling" }, diagnostics.toString())
        @Suppress("UNCHECKED_CAST")
        val fixes = parseJson(r[1]!!) as List<Map<String, Any?>>
        assertEquals(listOf("Write '→'"), fixes.map { it["title"] }, "only the one on the line asked about")
        @Suppress("UNCHECKED_CAST")
        val edit = (fixes[0]["edit"].asMap()!!["changes"].asMap()!![uri] as List<Map<String, Any?>>).single()
        assertEquals("→", edit["newText"])
        assertEquals(mapOf("line" to 0L, "character" to 16L), edit["range"].asMap()!!["start"])

        session(text, change = text + "\n")
        assertTrue(notifications.isNotEmpty())
        // The server is told at the start; the file is then opened afresh by a session that says no.
        val quiet = LspServerSession(listOf(initialize(1, options = "{\"spellingHints\":false}"), opened(text)))
        assertEquals(emptyList<Any?>(), parseJson(quiet.notifications.first()).asMap()!!["params"].asMap()!!["diagnostics"])
    }

    @Test fun `run buttons are offered to an editor that has the commands, and only to it`() {
        val text = "@test\nfn works()\n    assert true\n\nfn main()\n    print(1)\n"
        val lens = buildJson { str("jsonrpc", "2.0"); num("id", 2); str("method", "textDocument/codeLens"); obj("params") { obj("textDocument") { str("uri", uri) } } }
        val with = LspServerSession(listOf(initialize(1, options = "{\"runCommands\":true}"), opened(text), lens))
        assertTrue(with.results[1]!!.contains("\"codeLensProvider\""), with.results[1])
        @Suppress("UNCHECKED_CAST")
        val lenses = parseJson(with.results[2]!!) as List<Map<String, Any?>>
        assertEquals(
            listOf(Triple(1L, "Run tests", "nordvest.test"), Triple(4L, "Run", "nordvest.run"), Triple(4L, "Debug", "nordvest.debug")),
            lenses.map { Triple(it["range"].asMap()!!["start"].asMap()!!["line"], it["command"].asMap()!!["title"], it["command"].asMap()!!["command"]) })
        assertEquals(listOf(uri), lenses[0]["command"].asMap()!!["arguments"])
        val without = LspServerSession(listOf(initialize(1), opened(text)))
        assertTrue(!without.results[1]!!.contains("codeLensProvider"), without.results[1])
    }

    @Test fun `symbols of the workspace are found by name, in a folder whose name has a space`() {
        val dir = java.io.File(java.nio.file.Files.createTempDirectory("nv lsp").toFile(), "my project").apply { mkdirs() }
        try {
            java.io.File(dir, "shapes.nv").writeText("pub class Circle(pub radius: float)\n    pub fn area() → float\n        → 0.0\n")
            val file = java.io.File(dir, "main.nv")
            val text = "import shapes\n\nfn main()\n    let c = Circle(1.0)\n    print(c.area())\n"
            file.writeText(text)
            val here = file.toURI().toString().replaceFirst("file:/", "file:///")
            assertTrue(here.contains("%20"), here)
            val symbols = buildJson { str("jsonrpc", "2.0"); num("id", 2); str("method", "workspace/symbol"); obj("params") { str("query", "circ") } }
            val s = LspServerSession(listOf(initialize(1, root = dir.toURI().toString().replaceFirst("file:/", "file:///")), opened(text, here), symbols))
            @Suppress("UNCHECKED_CAST")
            val found = (parseJson(s.results[2]!!) as List<Map<String, Any?>>).single()
            assertEquals("Circle", found["name"])
            assertEquals(5L, found["kind"])
            val location = found["location"].asMap()!!
            assertEquals(java.io.File(dir, "shapes.nv").canonicalPath, java.io.File(java.net.URI(location["uri"] as String)).canonicalPath)
            assertEquals(mapOf("line" to 0L, "character" to 10L), location["range"].asMap()!!["start"])
            // The file with the space in its path was read as that file: it has no errors, though it uses the other one.
            assertEquals(emptyList<Any?>(), parseJson(s.notifications.first()).asMap()!!["params"].asMap()!!["diagnostics"])
        } finally { dir.parentFile.deleteRecursively() }
    }

    private fun opened(text: String, uri: String = this.uri) = buildJson {
        str("jsonrpc", "2.0"); str("method", "textDocument/didOpen")
        obj("params") { obj("textDocument") { str("uri", uri); str("text", text) } }
    }

    /** A server given [messages] and then told to exit: its answers by request id, and what it said unasked. */
    private class LspServerSession(messages: List<String>) {
        val results = HashMap<Long, String>()
        val notifications = ArrayList<String>()
        init {
            val input = ByteArrayOutputStream()
            for (m in messages + buildJson { str("jsonrpc", "2.0"); str("method", "exit") }) {
                val bytes = m.toByteArray(Charsets.UTF_8)
                input.write("Content-Length: ${bytes.size}\r\n\r\n".toByteArray()); input.write(bytes)
            }
            val out = ByteArrayOutputStream()
            val server = LspServer(ByteArrayInputStream(input.toByteArray()), out, PrintStream(ByteArrayOutputStream()))
            val t = Thread { try { server.run() } catch (_: Exception) {} }
            t.isDaemon = true; t.start(); t.join(20000)
            for (part in out.toString(Charsets.UTF_8).split(Regex("Content-Length: \\d+\r\n\r\n")).filter { it.isNotBlank() }) {
                val id = (parseJson(part).asMap()?.get("id") as? Number)?.toLong()
                if (id == null) notifications += part else results[id] = part.substringAfter("\"result\":").removeSuffix("}")
            }
        }
    }
}
