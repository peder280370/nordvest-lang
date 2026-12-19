package nv.tools

import nv.compiler.Compiler
import nv.compiler.CompileError
import nv.compiler.CompileResult
import nv.compiler.lexer.Lexer
import nv.compiler.lexer.LexerError
import nv.compiler.parser.Parser
import nv.compiler.parser.ParseResult
import java.io.BufferedReader
import java.io.OutputStream
import java.io.PrintStream

// ── Minimal JSON builder ───────────────────────────────────────────────────────

class JsonBuilder {
    private val parts = mutableListOf<String>()

    fun str(key: String, value: String?) {
        if (value == null) {
            parts += "\"${escapeJson(key)}\":null"
        } else {
            parts += "\"${escapeJson(key)}\":\"${escapeJson(value)}\""
        }
    }

    fun num(key: String, value: Number?) {
        parts += "\"${escapeJson(key)}\":${value ?: "null"}"
    }

    fun bool(key: String, value: Boolean?) {
        parts += "\"${escapeJson(key)}\":${value ?: "null"}"
    }

    fun nil(key: String) {
        parts += "\"${escapeJson(key)}\":null"
    }

    fun obj(key: String, block: JsonBuilder.() -> Unit) {
        val inner = JsonBuilder()
        inner.block()
        parts += "\"${escapeJson(key)}\":${inner.build()}"
    }

    fun arr(key: String, items: List<String>) {
        parts += "\"${escapeJson(key)}\":[${items.joinToString(",")}]"
    }

    fun arrObj(key: String, items: List<JsonBuilder.() -> Unit>) {
        val rendered = items.map { block ->
            val b = JsonBuilder()
            b.block()
            b.build()
        }
        parts += "\"${escapeJson(key)}\":[${rendered.joinToString(",")}]"
    }

    fun raw(key: String, value: String) {
        parts += "\"${escapeJson(key)}\":$value"
    }

    fun build(): String = "{${parts.joinToString(",")}}"
}

fun buildJson(block: JsonBuilder.() -> Unit): String {
    val b = JsonBuilder()
    b.block()
    return b.build()
}

fun jsonString(value: String): String = "\"${escapeJson(value)}\""
fun jsonNull(): String = "null"

private fun escapeJson(s: String): String = buildString {
    for (ch in s) {
        when (ch) {
            '"'  -> append("\\\"")
            '\\' -> append("\\\\")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (ch.code < 0x20) append("\\u${ch.code.toString(16).padStart(4, '0')}") else append(ch)
        }
    }
}

// ── Minimal JSON parser ────────────────────────────────────────────────────────

fun parseJson(input: String): Any? {
    val (value, _) = JsonParser(input, 0).parseValue()
    return value
}

private class JsonParser(private val src: String, private var pos: Int) {
    fun parseValue(): Pair<Any?, Int> {
        skipWs()
        if (pos >= src.length) return null to pos
        return when (src[pos]) {
            '{' -> parseObject()
            '[' -> parseArray()
            '"' -> parseString()
            't' -> { pos += 4; true to pos }
            'f' -> { pos += 5; false to pos }
            'n' -> { pos += 4; null to pos }
            else -> parseNumber()
        }
    }

    private fun parseObject(): Pair<Map<String, Any?>, Int> {
        pos++ // '{'
        val map = mutableMapOf<String, Any?>()
        skipWs()
        while (pos < src.length && src[pos] != '}') {
            skipWs()
            val (rawKey, _) = parseString()
            val key = rawKey as String
            skipWs()
            if (pos < src.length && src[pos] == ':') pos++
            skipWs()
            val (value, _) = parseValue()
            map[key] = value
            skipWs()
            if (pos < src.length && src[pos] == ',') pos++
            skipWs()
        }
        if (pos < src.length) pos++ // '}'
        return map to pos
    }

    private fun parseArray(): Pair<List<Any?>, Int> {
        pos++ // '['
        val list = mutableListOf<Any?>()
        skipWs()
        while (pos < src.length && src[pos] != ']') {
            val (value, _) = parseValue()
            list += value
            skipWs()
            if (pos < src.length && src[pos] == ',') pos++
            skipWs()
        }
        if (pos < src.length) pos++ // ']'
        return list to pos
    }

    private fun parseString(): Pair<String, Int> {
        pos++ // '"'
        val sb = StringBuilder()
        while (pos < src.length && src[pos] != '"') {
            if (src[pos] == '\\' && pos + 1 < src.length) {
                pos++
                when (src[pos]) {
                    '"'  -> sb.append('"')
                    '\\' -> sb.append('\\')
                    'n'  -> sb.append('\n')
                    'r'  -> sb.append('\r')
                    't'  -> sb.append('\t')
                    'u'  -> {
                        val hex = src.substring(pos + 1, (pos + 5).coerceAtMost(src.length))
                        sb.append(hex.toIntOrNull(16)?.toChar() ?: '?')
                        pos += 4
                    }
                    else -> sb.append(src[pos])
                }
            } else {
                sb.append(src[pos])
            }
            pos++
        }
        if (pos < src.length) pos++ // '"'
        return sb.toString() to pos
    }

    private fun parseNumber(): Pair<Any?, Int> {
        val start = pos
        if (pos < src.length && src[pos] == '-') pos++
        while (pos < src.length && (src[pos].isDigit() || src[pos] == '.' || src[pos] == 'e' || src[pos] == 'E' || src[pos] == '+' || src[pos] == '-')) pos++
        val text = src.substring(start, pos)
        return (text.toLongOrNull() ?: text.toDoubleOrNull()) to pos
    }

    private fun skipWs() {
        while (pos < src.length && src[pos].isWhitespace()) pos++
    }
}

// ── Convenience accessors on parsed JSON ─────────────────────────────────────

@Suppress("UNCHECKED_CAST")
fun Any?.asMap(): Map<String, Any?>? = this as? Map<String, Any?>
fun Any?.asStr(): String? = this as? String
fun Any?.asLong(): Long? = when (this) {
    is Long   -> this
    is Int    -> this.toLong()
    is Double -> this.toLong()
    else      -> null
}
fun Any?.asInt(): Int? = asLong()?.toInt()

// ── Document store ────────────────────────────────────────────────────────────

class DocumentStore {
    val documents: MutableMap<String, String> = mutableMapOf()

    fun open(uri: String, text: String) { documents[uri] = text }
    fun change(uri: String, text: String) { documents[uri] = text }
    fun get(uri: String): String? = documents[uri]
}

// ── LSP diagnostics helper ────────────────────────────────────────────────────

data class LspDiagnostic(
    val startLine: Int,
    val startChar: Int,
    val endLine: Int,
    val endChar: Int,
    val severity: Int,   // 1=Error, 2=Warning, 3=Info, 4=Hint
    val message: String,
    val source: String = "nv",
    /** The error code, which `nv explain` describes. */
    val code: String = "",
)

/** The range is the span of the error; an error with no extent covers one character. */
fun CompileError.toLspDiagnostic(): LspDiagnostic {
    val ln = (line - 1).coerceAtLeast(0)
    val ch = (column - 1).coerceAtLeast(0)
    val endLn = (endLine - 1).coerceAtLeast(ln)
    val endCh = (endColumn - 1).coerceAtLeast(0)
    val empty = endLn == ln && endCh <= ch
    return LspDiagnostic(ln, ch, endLn, if (empty) ch + 1 else endCh, 1, message, code = code)
}

/** A fix as a code action: the edits it stands for, on the document they were computed from. */
fun nv.compiler.Fix.toCodeAction(uri: String, of: CompileError): String = buildJson {
    str("title", title)
    str("kind", "quickfix")
    bool("isPreferred", true)
    arr("diagnostics", listOf(of.toLspDiagnostic().toJson()))
    obj("edit") {
        obj("changes") {
            arr(uri, edits.map { e ->
                buildJson {
                    obj("range") {
                        obj("start") { num("line", e.line - 1); num("character", e.column - 1) }
                        obj("end")   { num("line", e.endLine - 1); num("character", e.endColumn - 1) }
                    }
                    str("newText", e.text)
                }
            })
        }
    }
}

fun LspDiagnostic.toJson(): String = buildJson {
    obj("range") {
        obj("start") { num("line", startLine); num("character", startChar) }
        obj("end")   { num("line", endLine);   num("character", endChar)   }
    }
    num("severity", severity)
    str("message", message)
    str("source", source)
    if (code.isNotEmpty()) str("code", code)
}

// ── Completion keywords & math symbols ───────────────────────────────────────

private val KEYWORD_COMPLETIONS = listOf(
    "let", "var", "fn", "class", "struct", "record", "interface", "sealed", "enum",
    "if", "else", "for", "while", "match", "return", "import", "module", "pub",
    "spawn", "parallel", "par", "select", "defer", "guard", "unsafe", "yield",
    "true", "false", "nil", "extend", "where", "throws", "is", "as", "in",
    "break", "continue", "weak", "unowned", "override",
)

private val MATH_COMPLETIONS = listOf(
    "π", "e", "∞", "→", "∀", "∃", "∑", "∏", "∈", "∧", "∨", "¬",
)

// ── LSP server ────────────────────────────────────────────────────────────────

/** Thrown internally when the LSP client requests exit. */
internal class LspExitException(val code: Int) : Exception()

class LspServer(
    private val rawInput: java.io.InputStream = System.`in`,
    private val output: OutputStream = System.out,
    private val err: PrintStream = System.err,
) {
    private val store = DocumentStore()
    private var shutdownRequested = false
    private var initialized = false

    /**
     * Run the server loop. Blocks until the client sends `exit`.
     * When running as the real CLI entry point, callers should call [System.exit] with the returned code.
     * @return exit code (0 = clean shutdown, 1 = abrupt exit without prior shutdown)
     */
    fun run(): Int {
        try {
            while (true) {
                val message = try {
                    readMessage() ?: break
                } catch (e: java.io.IOException) {
                    // Pipe closed or broken — client disconnected; clean exit.
                    err.println("[nv lsp] I/O error reading from client: ${e.message}")
                    break
                }
                try {
                    val parsed = parseJson(message).asMap() ?: continue
                    val response = handleMessage(parsed)
                    if (response != null) writeMessage(response)
                } catch (e: LspExitException) {
                    return e.code
                } catch (e: Throwable) {
                    err.println("[nv lsp] error handling message: ${e.message}")
                }
            }
        } catch (e: LspExitException) {
            return e.code
        }
        return 0
    }

    // ── I/O ──────────────────────────────────────────────────────────────────

    // LSP framing: headers are ASCII (Content-Length is in UTF-8 bytes), body
    // must be read as raw bytes then decoded.  Using a BufferedReader for the
    // body is wrong because it counts *characters* not bytes, causing stream
    // corruption whenever the document contains multi-byte Unicode (e.g. ∀).
    private fun readMessage(): String? {
        // Read header lines byte-by-byte so no characters are buffered past
        // the header/body boundary.
        var contentLength = -1
        val lineBuf = StringBuilder()
        var prevCr = false
        while (true) {
            val b = rawInput.read()
            if (b < 0) return null        // EOF
            val ch = b.toChar()
            if (ch == '\n') {
                val line = if (prevCr) lineBuf.dropLast(1).toString() else lineBuf.toString()
                lineBuf.clear()
                prevCr = false
                if (line.isBlank()) break   // blank line = end of headers
                if (line.startsWith("Content-Length:", ignoreCase = true)) {
                    contentLength = line.substringAfter(":").trim().toIntOrNull() ?: -1
                }
            } else {
                prevCr = (ch == '\r')
                lineBuf.append(ch)
            }
        }
        if (contentLength <= 0) return null
        // Read exactly contentLength *bytes*, then decode as UTF-8.
        val buf = ByteArray(contentLength)
        var read = 0
        while (read < contentLength) {
            val n = rawInput.read(buf, read, contentLength - read)
            if (n < 0) return null
            read += n
        }
        return String(buf, Charsets.UTF_8)
    }

    private fun writeMessage(json: String) {
        val bytes = json.toByteArray(Charsets.UTF_8)
        val header = "Content-Length: ${bytes.size}\r\n\r\n"
        synchronized(output) {
            output.write(header.toByteArray(Charsets.UTF_8))
            output.write(bytes)
            output.flush()
        }
    }

    // ── Dispatch ─────────────────────────────────────────────────────────────

    private fun handleMessage(msg: Map<String, Any?>): String? {
        val method = msg["method"].asStr() ?: return null
        val id     = msg["id"]
        val params = msg["params"].asMap() ?: emptyMap()

        // Notifications have no id and need no response
        val isNotification = id == null

        // Handle exit before entering the generic try/catch so LspExitException
        // propagates to the caller rather than being swallowed as a generic error.
        if (method == "exit") throw LspExitException(if (shutdownRequested) 0 else 1)

        val result: Any? = try {
            when (method) {
                "initialize"                    -> handleInitialize(params)
                "initialized"                   -> { initialized = true; null }
                "shutdown"                      -> { shutdownRequested = true; null }
                "textDocument/didOpen"          -> { handleDidOpen(params); null }
                "textDocument/didChange"        -> { handleDidChange(params); null }
                "textDocument/didClose"         -> null
                "textDocument/hover"            -> handleHover(params)
                "textDocument/definition"       -> handleDefinition(params)
                "textDocument/references"       -> handleReferences(params)
                "textDocument/completion"       -> handleCompletion(params)
                "textDocument/formatting"       -> handleFormatting(params)
                "textDocument/codeAction"       -> handleCodeAction(params)
                "$/cancelRequest"               -> null
                else                            -> if (isNotification) null else errorResponse(-32601, "Method not found: $method")
            }
        } catch (e: Throwable) {
            err.println("[nv lsp] exception in $method: ${e.message}")
            if (isNotification) null else errorResponse(-32603, "Internal error: ${e.message}")
        }

        if (isNotification) return null
        return buildResponseJson(id, result)
    }

    private fun errorResponse(code: Int, message: String): String =
        buildJson {
            obj("error") {
                num("code", code)
                str("message", message)
            }
        }

    private fun buildResponseJson(id: Any?, result: Any?): String {
        return buildJson {
            str("jsonrpc", "2.0")
            when (id) {
                is String -> str("id", id)
                is Long   -> num("id", id)
                is Int    -> num("id", id)
                is Double -> num("id", id.toLong())
                null      -> nil("id")
                else      -> str("id", id.toString())
            }
            when (result) {
                null      -> nil("result")
                is String -> if (result.startsWith("{") || result.startsWith("[") || result == "null") {
                    raw("result", result)
                } else {
                    raw("result", jsonString(result))
                }
                else      -> raw("result", result.toString())
            }
        }
    }

    // ── initialize ───────────────────────────────────────────────────────────

    private fun handleInitialize(params: Map<String, Any?>): String = buildJson {
        obj("capabilities") {
            obj("textDocumentSync") {
                bool("openClose", true)
                num("change", 1)   // 1 = Full text sync (TextDocumentSyncKind)
            }
            bool("hoverProvider", true)
            bool("definitionProvider", true)
            bool("referencesProvider", true)
            obj("completionProvider") {
                arr("triggerCharacters", listOf(jsonString("."), jsonString("?")))
                bool("resolveProvider", false)
            }
            bool("documentFormattingProvider", true)
            obj("codeActionProvider") { arr("codeActionKinds", listOf(jsonString("quickfix"))) }
        }
        obj("serverInfo") {
            str("name", "nv-lsp")
            str("version", nv.compiler.Compiler.VERSION)
        }
    }

    // ── textDocument/didOpen ─────────────────────────────────────────────────

    private fun handleDidOpen(params: Map<String, Any?>) {
        val textDoc = params["textDocument"].asMap() ?: return
        val uri  = textDoc["uri"].asStr() ?: return
        val text = textDoc["text"].asStr() ?: ""
        store.open(uri, text)
        publishDiagnostics(uri, text)
    }

    // ── textDocument/didChange ────────────────────────────────────────────────

    private fun handleDidChange(params: Map<String, Any?>) {
        val uri     = params["textDocument"].asMap()?.get("uri").asStr() ?: return
        @Suppress("UNCHECKED_CAST")
        val changes = params["contentChanges"] as? List<Any?> ?: return
        // Full-text sync: take last change's text
        val lastChange = changes.lastOrNull().asMap() ?: return
        val text = lastChange["text"].asStr() ?: return
        store.change(uri, text)
        publishDiagnostics(uri, text)
    }

    // ── diagnostics ──────────────────────────────────────────────────────────

    private fun publishDiagnostics(uri: String, text: String) {
        val errors = collectErrors(text, uriToPath(uri))
        val diagnosticsJson = errors.map { it.toLspDiagnostic().toJson() }
        val notification = buildJson {
            str("jsonrpc", "2.0")
            str("method", "textDocument/publishDiagnostics")
            obj("params") {
                str("uri", uri)
                arr("diagnostics", diagnosticsJson)
            }
        }
        writeMessage(notification)
    }

    private fun collectErrors(source: String, path: String): List<CompileError> {
        val checked = analyze(source, path)?.errors
        if (!checked.isNullOrEmpty()) return checked
        // The file checks; the back end can still refuse something it cannot compile.
        return when (val result = Compiler.compile(source, path)) {
            is CompileResult.Failure   -> result.errors
            is CompileResult.IrSuccess -> emptyList()
            is CompileResult.Success   -> emptyList()
        }
    }

    // ── textDocument/hover ────────────────────────────────────────────────────

    private fun handleHover(params: Map<String, Any?>): String {
        val uri    = params["textDocument"].asMap()?.get("uri").asStr() ?: return jsonNull()
        val pos    = params["position"].asMap() ?: return jsonNull()
        val line   = pos["line"].asInt() ?: return jsonNull()
        val char   = pos["character"].asInt() ?: return jsonNull()
        val source = store.get(uri) ?: return jsonNull()
        val path   = uriToPath(uri)

        val typeInfo = findTypeAtPosition(source, path, line, char)
        val declared = declarationAt(source, path, line, char)
        if (typeInfo == null && declared == null) return jsonNull()
        val text = if (declared == null) "```\n$typeInfo\n```" else {
            val doc = declared.rawDoc?.let { nv.compiler.doc.DocComment.lines(it).joinToString("\n") }
            (listOf("```\n${declared.signature}\n```") + declared.clauses.map { "`$it`" } + listOfNotNull(doc)).joinToString("\n\n")
        }
        return buildJson {
            obj("contents") {
                str("kind", "markdown")
                str("value", text)
            }
        }
    }

    /** The declaration of the name at the position as the outline has it: its header, clauses and doc comment. */
    private fun declarationAt(source: String, path: String, line: Int, char: Int): nv.compiler.doc.OutlineEntry? {
        val use = analysisOf(source, path)?.uses?.firstOrNull { it.contains(line + 1, char + 1) } ?: return null
        val def = use.definition ?: return null
        val outline = try {
            when {
                def.file.startsWith("<std>/") -> nv.compiler.doc.Outline.ofModule(def.file.removePrefix("<std>/").removeSuffix(".nv"))
                def.file == path -> nv.compiler.doc.Outline.of(source, path)
                else -> java.io.File(def.file).takeIf { it.isFile }?.let { nv.compiler.doc.Outline.of(it.readText(), def.file) }
            }
        } catch (_: Throwable) { null } ?: return null
        return nv.compiler.doc.Outline.at(outline, def.line)?.takeIf { it.name == use.name }
    }

    /** The last analysis of each open document that parsed, so a half-typed line still gets answers. */
    private val analyses = HashMap<String, Pair<String, nv.compiler.FileAnalysis>>()

    /** Analyses this text, and remembers the result if the file parsed. */
    private fun analyze(source: String, path: String): nv.compiler.FileAnalysis? {
        val fresh = try { Compiler.analyze(source, path) } catch (_: Throwable) { null }
        // A file that does not parse yields no types; keep what the last good version gave.
        if (fresh != null && (fresh.types.isNotEmpty() || analyses[path] == null)) analyses[path] = source to fresh
        return fresh
    }

    private fun analysisOf(source: String, path: String): nv.compiler.FileAnalysis? {
        analyses[path]?.let { (text, a) -> if (text == source) return a }
        analyze(source, path)
        return analyses[path]?.second
    }

    private fun findTypeAtPosition(source: String, path: String, line: Int, char: Int): String? {
        val a = analysisOf(source, path) ?: return null
        // The smallest expression that contains the position.
        return a.types.filter { it.contains(line + 1, char + 1) }.minByOrNull { it.length }?.type
    }

    // ── textDocument/definition ───────────────────────────────────────────────

    private fun handleDefinition(params: Map<String, Any?>): String {
        val uri    = params["textDocument"].asMap()?.get("uri").asStr() ?: return jsonNull()
        val pos    = params["position"].asMap() ?: return jsonNull()
        val line   = pos["line"].asInt() ?: return jsonNull()
        val char   = pos["character"].asInt() ?: return jsonNull()
        val source = store.get(uri) ?: return jsonNull()
        val path   = uriToPath(uri)

        val defLoc = findDefinition(source, path, line, char, uri)
        return defLoc ?: jsonNull()
    }

    private fun locationJson(uri: String, line: Int, column: Int, length: Int): String = buildJson {
        str("uri", uri)
        obj("range") {
            obj("start") { num("line", line - 1); num("character", column - 1) }
            obj("end")   { num("line", line - 1); num("character", column - 1 + length) }
        }
    }

    private fun pathToUri(path: String, sameAs: String, sameUri: String): String =
        if (path == sameAs) sameUri else java.io.File(path).absoluteFile.toURI().toString()

    private fun findDefinition(source: String, path: String, line: Int, char: Int, uri: String): String? {
        val a = analysisOf(source, path) ?: return null
        val use = a.uses.firstOrNull { it.contains(line + 1, char + 1) } ?: return null
        val def = use.definition ?: return null
        if (def.file.startsWith("<")) return null          // inside the compiler's own library
        return locationJson(pathToUri(def.file, path, uri), def.line, def.column, use.name.length)
    }

    // ── textDocument/references ───────────────────────────────────────────────

    /** Every use, in this file, of the thing named at the position, and its declaration when that is in this file. */
    private fun handleReferences(params: Map<String, Any?>): String {
        val uri    = params["textDocument"].asMap()?.get("uri").asStr() ?: return "[]"
        val pos    = params["position"].asMap() ?: return "[]"
        val line   = (pos["line"].asInt() ?: return "[]") + 1
        val char   = (pos["character"].asInt() ?: return "[]") + 1
        val source = store.get(uri) ?: return "[]"
        val path   = uriToPath(uri)
        val a = analysisOf(source, path) ?: return "[]"
        // The position is either on a use, or on a declaration that uses point at.
        val target = a.uses.firstOrNull { it.contains(line, char) }?.definition
            ?: a.uses.mapNotNull { u -> u.definition?.takeIf { d -> d.file == path && d.line == line && char >= d.column && char < d.column + u.name.length } }.firstOrNull()
            ?: return "[]"
        val same = a.uses.filter { it.definition == target }
        val out = LinkedHashSet<String>()
        if (target.file == path && same.isNotEmpty()) out += locationJson(uri, target.line, target.column, same[0].name.length)
        for (u in same) out += locationJson(uri, u.line, u.column, u.name.length)
        return "[${out.joinToString(",")}]"
    }

    // ── textDocument/completion ───────────────────────────────────────────────

    private fun handleCompletion(params: Map<String, Any?>): String {
        val uri    = params["textDocument"].asMap()?.get("uri").asStr()
        val pos    = params["position"].asMap()
        val line   = pos?.get("line").asInt() ?: 0
        val char   = pos?.get("character").asInt() ?: 0
        val source = uri?.let { store.get(it) } ?: ""

        // Determine prefix before cursor
        val lines  = source.split('\n')
        val curLine = lines.getOrElse(line) { "" }
        val prefix  = curLine.take(char)
        val afterDot = prefix.endsWith(".") || prefix.endsWith("?.")

        val items = mutableListOf<String>()

        if (!afterDot) {
            for (kw in KEYWORD_COMPLETIONS) {
                items += buildJson {
                    str("label", kw)
                    num("kind", 14) // Keyword
                }
            }
            for (sym in MATH_COMPLETIONS) {
                items += buildJson {
                    str("label", sym)
                    num("kind", 14)
                    str("detail", "math symbol")
                }
            }
        }

        // Members: those of the receiver's type when it is known, otherwise of every type.
        if (uri != null && afterDot) {
            val path = uriToPath(uri)
            val a = analysisOf(source, path)
            if (a != null) {
                val dot = prefix.length - (if (prefix.endsWith("?.")) 2 else 1)
                // The expression that ends at the dot; or, on a line typed since the last analysis
                // that parsed, the type the name before the dot had there.
                val word = prefix.take(dot).takeLastWhile { it.isLetterOrDigit() || it == '_' }
                val receiver = (a.types.filter { it.endLine == line + 1 && it.endColumn == dot + 1 }.maxByOrNull { it.length }
                    ?: a.uses.lastOrNull { it.name == word && word.isNotEmpty() }?.let { u ->
                        a.types.firstOrNull { it.startLine == u.line && it.startColumn == u.column && it.length == word.length }
                    })?.type?.removeSuffix("?")?.substringBefore('<')
                val owned = a.members.filter { it.owner == receiver }
                val seen = HashSet<String>()
                for (m in owned.ifEmpty { a.members }) {
                    if (!seen.add(m.name + "/" + m.type)) continue
                    items += buildJson {
                        str("label", m.name)
                        num("kind", if (m.isMethod) 2 else 5) // Method or Field
                        str("detail", m.type)
                        str("documentation", "${m.owner}.${m.name}: ${m.type}")
                    }
                }
            }
        }

        return "[${items.joinToString(",")}]"
    }

    // ── textDocument/formatting ───────────────────────────────────────────────

    // ── textDocument/codeAction ───────────────────────────────────────────────

    /** The fixes of the errors on the lines asked about. A fix is offered only when it needs no judgement. */
    private fun handleCodeAction(params: Map<String, Any?>): String {
        val uri    = params["textDocument"].asMap()?.get("uri").asStr() ?: return "[]"
        val source = store.get(uri) ?: return "[]"
        val range  = params["range"].asMap()
        val from   = (range?.get("start").asMap()?.get("line") as? Number)?.toInt() ?: 0
        val to     = (range?.get("end").asMap()?.get("line") as? Number)?.toInt() ?: Int.MAX_VALUE
        val path   = uriToPath(uri)
        val actions = collectErrors(source, path)
            .filter { it.line - 1 <= to && maxOf(it.endLine, it.line) - 1 >= from }
            .flatMap { e -> e.fixes.filter { f -> f.edits.all { it.file == path } }.map { it.toCodeAction(uri, e) } }
        return "[${actions.joinToString(",")}]"
    }

    private fun handleFormatting(params: Map<String, Any?>): String {
        val uri    = params["textDocument"].asMap()?.get("uri").asStr() ?: return "[]"
        val source = store.get(uri) ?: return "[]"
        val path   = uriToPath(uri)

        val lexer = Lexer(source)
        val tokens = try { lexer.tokenize() } catch (_: Throwable) { return "[]" }
        // A file with syntax errors is left alone: formatting what was recovered would drop the rest.
        val file = when (val r = try { Parser(tokens, path).parse() } catch (_: Throwable) { return "[]" }) {
            is ParseResult.Success   -> r.file
            is ParseResult.Recovered -> return "[]"
            is ParseResult.Failure   -> return "[]"
        }
        val formatted = try { nv.compiler.format.Formatter().format(file, lexer.comments) } catch (_: Throwable) { return "[]" }
        if (formatted == source) return "[]"

        // Return a single full-text replacement edit
        val lineCount = source.count { it == '\n' }
        val lastLineLen = source.substringAfterLast('\n').length

        val edit = buildJson {
            obj("range") {
                obj("start") { num("line", 0); num("character", 0) }
                obj("end")   { num("line", lineCount); num("character", lastLineLen) }
            }
            str("newText", formatted)
        }
        return "[$edit]"
    }

    // ── Internal helpers ──────────────────────────────────────────────────────

    private fun uriToPath(uri: String): String =
        if (uri.startsWith("file://")) uri.removePrefix("file://") else uri

    private fun lineCharToOffset(source: String, line: Int, char: Int): Int {
        var offset = 0
        var currentLine = 0
        for (ch in source) {
            if (currentLine == line) break
            if (ch == '\n') currentLine++
            offset++
        }
        return offset + char
    }
}
