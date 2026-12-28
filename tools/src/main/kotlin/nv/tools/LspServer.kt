package nv.tools

import nv.compiler.CompileError
import nv.compiler.Json
import nv.compiler.doc.OutlineEntry
import nv.compiler.editor.Colour
import nv.compiler.editor.CompletionKind
import nv.compiler.editor.LanguageService
import nv.compiler.editor.RunKind
import nv.compiler.editor.Spelling
import nv.compiler.lexer.Symbols
import java.io.OutputStream
import java.io.PrintStream

// ── JSON: the compiler's (nv.compiler.Json), under the names the server and its tests use ──────

/** The text of an object written member by member. */
fun buildJson(block: Json.Obj.() -> Unit): String = Json.write(Json.obj(block))

fun parseJson(input: String): Any? = Json.parse(input)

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
fun nv.compiler.Fix.toCodeAction(uri: String, of: CompileError): Map<String, Any?> = Json.obj {
    str("title", title)
    str("kind", "quickfix")
    bool("isPreferred", true)
    arr("diagnostics", listOf(of.toLspDiagnostic().toJson()))
    obj("edit") {
        obj("changes") {
            arr(uri, edits.map { it.toJson() })
        }
    }
}

/** A range as the protocol writes one: lines and characters from 0. */
internal fun lspRange(line: Int, character: Int, endLine: Int, endCharacter: Int): Map<String, Any?> = Json.obj {
    obj("start") { num("line", line); num("character", character) }
    obj("end")   { num("line", endLine); num("character", endCharacter) }
}

fun nv.compiler.TextEdit.toJson(): Map<String, Any?> = Json.obj {
    put("range", lspRange(line - 1, column - 1, endLine - 1, endColumn - 1))
    str("newText", text)
}

/** An ASCII spelling as a hint: the faintest mark an editor has, since the spelling is not wrong. */
fun Spelling.toLspDiagnostic(): LspDiagnostic =
    LspDiagnostic(line - 1, column - 1, line - 1, column - 1 + length, 4, "'$ascii' can be written '$symbol'", code = "ascii-spelling")

fun Spelling.toCodeAction(uri: String, path: String): Map<String, Any?> = Json.obj {
    str("title", "Write '$symbol'")
    str("kind", "quickfix")
    arr("diagnostics", listOf(toLspDiagnostic().toJson()))
    obj("edit") { obj("changes") { arr(uri, listOf(nv.compiler.TextEdit(path, line, column, line, column + length, symbol).toJson())) } }
}

fun LspDiagnostic.toJson(): Map<String, Any?> = Json.obj {
    put("range", lspRange(startLine, startChar, endLine, endChar))
    num("severity", severity)
    str("message", message)
    str("source", source)
    if (code.isNotEmpty()) str("code", code)
}

// ── LSP server ────────────────────────────────────────────────────────────────

/**
 * `nv lsp`: the Language Server Protocol over [LanguageService], which answers every question.
 * What is here is the protocol: framing, JSON, and positions that count from 0.
 */

/** Thrown internally when the LSP client requests exit. */
internal class LspExitException(val code: Int) : Exception()

class LspServer(
    private val rawInput: java.io.InputStream = System.`in`,
    private val output: OutputStream = System.out,
    private val err: PrintStream = System.err,
) {
    private val store = DocumentStore()
    private val service = LanguageService()
    private var shutdownRequested = false
    private var initialized = false
    /** The folders the editor has open, where `workspace/symbol` looks. */
    private var roots: List<String> = emptyList()
    /** The editor has the commands the run buttons name: it said so when it started. */
    private var runCommands = false
    /** Whether an ASCII spelling is hinted at; an editor can say no when it starts. */
    private var spellingHints = true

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
                "textDocument/didClose"         -> { params["textDocument"].asMap()?.get("uri").asStr()?.let { service.close(uriToPath(it)) }; null }
                "textDocument/hover"            -> handleHover(params)
                "textDocument/definition"       -> handleDefinition(params)
                "textDocument/references"       -> handleReferences(params)
                "textDocument/completion"       -> handleCompletion(params)
                "textDocument/formatting"       -> handleFormatting(params)
                "textDocument/codeAction"       -> handleCodeAction(params)
                "textDocument/documentSymbol"   -> handleDocumentSymbol(params)
                "textDocument/semanticTokens/full" -> handleSemanticTokens(params)
                "textDocument/onTypeFormatting" -> handleOnTypeFormatting(params)
                "textDocument/codeLens"         -> handleCodeLens(params)
                "workspace/symbol"              -> handleWorkspaceSymbol(params)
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

    /** A request that failed: answered with the protocol's `error` member, where a result would have been. */
    private class Failed(val code: Int, val message: String)

    private fun errorResponse(code: Int, message: String) = Failed(code, message)

    /** The answer to request [id]: its result, or the error where it failed. An id goes back as it came. */
    private fun buildResponseJson(id: Any?, result: Any?): String = buildJson {
        str("jsonrpc", "2.0")
        put("id", if (id is Double) id.toLong() else id)
        if (result is Failed) obj("error") { num("code", result.code); str("message", result.message) }
        else put("result", result)
    }

    // ── What a request is about ──────────────────────────────────────────────

    /** An open document, and a position in it where the request names one: line and column count from 1, as in the service. */
    private class At(val uri: String, val path: String, val source: String, val line: Int, val column: Int)

    /** The open document that a request names, or null when it names none or one that is not open. */
    private fun document(params: Map<String, Any?>): At? {
        val uri = params["textDocument"].asMap()?.get("uri").asStr() ?: return null
        return At(uri, uriToPath(uri), store.get(uri) ?: return null, 1, 1)
    }

    /** The same with the position the request gives, which the protocol counts from 0. */
    private fun position(params: Map<String, Any?>): At? {
        val d = document(params) ?: return null
        val pos = params["position"].asMap() ?: return null
        return At(d.uri, d.path, d.source, (pos["line"].asInt() ?: return null) + 1, (pos["character"].asInt() ?: return null) + 1)
    }

    /** A stretch of one line, in the protocol's numbers; [line] counts from 0 here. */
    private fun range(line: Int, from: Int, to: Int) = lspRange(line, from, line, to)

    // ── initialize ───────────────────────────────────────────────────────────

    /**
     * What the editor may say of itself in `initializationOptions`: `runCommands: true` when it has
     * the commands `nordvest.run`, `nordvest.debug` and `nordvest.test`, each taking the URI of a
     * file, and wants buttons for them above `fn main` and `@test` functions; `spellingHints: false`
     * when it wants no hint at an ASCII spelling.
     */
    private fun handleInitialize(params: Map<String, Any?>): Any? {
        val folders = (params["workspaceFolders"] as? List<*>)?.mapNotNull { it.asMap()?.get("uri").asStr() }
        roots = (folders?.takeIf { it.isNotEmpty() } ?: listOfNotNull(params["rootUri"].asStr())).map { uriToPath(it) }
        val options = params["initializationOptions"].asMap()
        runCommands = options?.get("runCommands") == true
        spellingHints = options?.get("spellingHints") != false
        return capabilities()
    }

    private fun capabilities() = Json.obj {
        obj("capabilities") {
            obj("textDocumentSync") {
                bool("openClose", true)
                num("change", 1)   // 1 = Full text sync (TextDocumentSyncKind)
            }
            bool("hoverProvider", true)
            bool("definitionProvider", true)
            bool("referencesProvider", true)
            obj("completionProvider") {
                arr("triggerCharacters", listOf(".", "?", "\\"))
                bool("resolveProvider", false)
            }
            bool("documentFormattingProvider", true)
            obj("codeActionProvider") { arr("codeActionKinds", listOf("quickfix")) }
            bool("documentSymbolProvider", true)
            bool("workspaceSymbolProvider", true)
            if (runCommands) obj("codeLensProvider") { bool("resolveProvider", false) }
            // The characters that end an ASCII operator: `->` is `→` once its `>` is typed.
            obj("documentOnTypeFormattingProvider") {
                val last = Symbols.operators.keys.map { it.last().toString() }.distinct()
                str("firstTriggerCharacter", last.first())
                arr("moreTriggerCharacter", last.drop(1))
            }
            obj("semanticTokensProvider") {
                obj("legend") {
                    arr("tokenTypes", SEMANTIC_TYPES)
                    arr("tokenModifiers", SEMANTIC_MODIFIERS)
                }
                bool("full", true)
            }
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
        val changes = params["contentChanges"] as? List<*> ?: return
        // Full-text sync: take last change's text
        val text = changes.lastOrNull().asMap()?.get("text").asStr() ?: return
        store.change(uri, text)
        publishDiagnostics(uri, text)
    }

    // ── diagnostics ──────────────────────────────────────────────────────────

    private fun publishDiagnostics(uri: String, text: String) {
        val path = uriToPath(uri)
        val diagnostics = if (isLibraryCopy(path)) emptyList() else collectErrors(text, path).map { it.toLspDiagnostic().toJson() } + spellings(text, path).map { it.toLspDiagnostic().toJson() }
        writeMessage(buildJson {
            str("jsonrpc", "2.0")
            str("method", "textDocument/publishDiagnostics")
            obj("params") {
                str("uri", uri)
                arr("diagnostics", diagnostics)
            }
        })
    }

    private fun collectErrors(source: String, path: String): List<CompileError> = service.errors(source, path)

    private fun spellings(source: String, path: String): List<Spelling> = if (spellingHints) service.spellings(source, path) else emptyList()

    // ── textDocument/hover ────────────────────────────────────────────────────

    private fun handleHover(params: Map<String, Any?>): Any? {
        val at = position(params) ?: return null
        val h = service.hover(at.source, at.path, at.line, at.column) ?: return null
        val text = (listOf("```\n${h.signature}\n```") + h.clauses.map { "`$it`" } + listOfNotNull(h.doc.takeIf { it.isNotEmpty() }?.joinToString("\n"))).joinToString("\n\n")
        return Json.obj {
            obj("contents") {
                str("kind", "markdown")
                str("value", text)
            }
        }
    }

    // ── textDocument/definition ───────────────────────────────────────────────

    private fun handleDefinition(params: Map<String, Any?>): Any? {
        val at = position(params) ?: return null
        val def = service.definition(at.source, at.path, at.line, at.column) ?: return null
        if (def.file.startsWith("<std>/")) return libraryCopy(def.file.removePrefix("<std>/"))?.let { location(fileUri(it.path), def.line, def.column, def.length) }
        if (def.file.startsWith("<")) return null
        return location(if (def.file == at.path) at.uri else fileUri(def.file), def.line, def.column, def.length)
    }

    /** Where the copies of the library's modules are, for an editor to open: a directory of this release in the user's cache. */
    private val libraryCopies: java.io.File by lazy { nv.compiler.backend.Toolchain.cacheDir("library/" + nv.compiler.Compiler.VERSION) }

    /**
     * A module of the library, which lives inside the compiler, as a file an editor can go to:
     * written on first use and when this compiler's text of it is another, and not to be written to.
     */
    private fun libraryCopy(name: String): java.io.File? {
        val text = service.sourceOf("<std>/$name") ?: return null
        val file = java.io.File(libraryCopies, "std/$name")
        return try {
            if (!file.isFile || file.readText() != text) {
                file.parentFile.mkdirs()
                if (file.exists()) file.setWritable(true)
                file.writeText(text)
                file.setReadOnly()
            }
            file
        } catch (_: java.io.IOException) { null }
    }

    /** True for a copy of a library module: it is read there, and is no program to report on. */
    private fun isLibraryCopy(path: String) = java.io.File(path).absoluteFile.toPath().startsWith(libraryCopies.absoluteFile.toPath())

    /** A place in a file: [line] and [column] count from 1. */
    private fun location(uri: String, line: Int, column: Int, length: Int) = Json.obj {
        str("uri", uri)
        put("range", range(line - 1, column - 1, column - 1 + length))
    }

    /** The `file:///…` URI of a path, with what a URI cannot hold as it is escaped. */
    private fun fileUri(path: String): String = "file://" + java.io.File(path).absoluteFile.toURI().rawPath

    // ── textDocument/references ───────────────────────────────────────────────

    /** Every use, in this file, of the thing named at the position, and its declaration when that is in this file. */
    private fun handleReferences(params: Map<String, Any?>): Any? {
        val at = position(params) ?: return NONE
        return service.references(at.source, at.path, at.line, at.column).map { location(at.uri, it.line, it.column, it.length) }
    }

    // ── textDocument/completion ───────────────────────────────────────────────

    private fun handleCompletion(params: Map<String, Any?>): Any? {
        // A document that is not open is an empty one: the words of the language are still offered.
        val uri    = params["textDocument"].asMap()?.get("uri").asStr()
        val pos    = params["position"].asMap()
        val line   = pos?.get("line").asInt() ?: 0
        val char   = pos?.get("character").asInt() ?: 0
        val source = uri?.let { store.get(it) } ?: ""

        return service.completions(source, uri?.let { uriToPath(it) } ?: "", line + 1, char + 1).map { c ->
            Json.obj {
                str("label", c.label)
                num("kind", when (c.kind) { CompletionKind.METHOD -> 2; CompletionKind.FIELD -> 5; CompletionKind.NAME -> 6; else -> 14 })
                if (c.detail != null) str("detail", c.detail)
                if (c.documentation != null) str("documentation", c.documentation)
                val insert = c.insert
                if (insert != null) {
                    // The name typed so far is what the label is matched against, and what the symbol replaces.
                    str("filterText", c.label)
                    obj("textEdit") {
                        put("range", range(line, char - c.replaces, char))
                        str("newText", insert)
                    }
                    // A space takes the symbol, as it ends a word.
                    arr("commitCharacters", listOf(" "))
                }
            }
        }
    }

    // ── textDocument/onTypeFormatting ─────────────────────────────────────────

    /** The symbol for the ASCII operator whose last character was just typed, as one edit; else nothing. */
    private fun handleOnTypeFormatting(params: Map<String, Any?>): Any? {
        val at = position(params) ?: return NONE
        return listOfNotNull(service.typed(at.source, at.path, at.line, at.column)?.toJson())
    }

    // ── textDocument/codeLens ─────────────────────────────────────────────────

    /** Run and Debug above `fn main`, Run tests above a `@test` function: commands of the editor's, on the file. */
    private fun handleCodeLens(params: Map<String, Any?>): Any? {
        val at = document(params) ?: return NONE
        fun lens(line: Int, title: String, command: String) = Json.obj {
            put("range", range(line - 1, 0, 0))
            obj("command") { str("title", title); str("command", command); arr("arguments", listOf(at.uri)) }
        }
        return service.runnables(at.source, at.path).flatMap { r ->
            when (r.kind) {
                RunKind.MAIN -> listOf(lens(r.line, "Run", "nordvest.run"), lens(r.line, "Debug", "nordvest.debug"))
                RunKind.TEST -> listOf(lens(r.line, "Run tests", "nordvest.test"))
            }
        }
    }

    // ── workspace/symbol ──────────────────────────────────────────────────────

    /** The declarations of the workspace's files whose name matches the query, the open files as they are in the editor. */
    private fun handleWorkspaceSymbol(params: Map<String, Any?>): Any? {
        val query = params["query"].asStr() ?: ""
        val open = store.documents.mapKeys { uriToPath(it.key) }
        return service.symbols(roots, query, open).map { f ->
            Json.obj {
                str("name", f.name)
                num("kind", symbolKind(f.kind))
                if (f.container.isNotEmpty()) str("containerName", f.container)
                put("location", location(fileUri(f.file), f.line, f.column, f.name.length))
            }
        }
    }

    // ── textDocument/codeAction ───────────────────────────────────────────────

    /** The fixes of the errors on the lines asked about. A fix is offered only when it needs no judgement. */
    private fun handleCodeAction(params: Map<String, Any?>): Any? {
        val at = document(params) ?: return NONE
        val range  = params["range"].asMap()
        val from   = range?.get("start").asMap()?.get("line").asInt() ?: 0
        val to     = range?.get("end").asMap()?.get("line").asInt() ?: Int.MAX_VALUE
        val actions = collectErrors(at.source, at.path)
            .filter { it.line - 1 <= to && maxOf(it.endLine, it.line) - 1 >= from }
            .flatMap { e -> e.fixes.filter { f -> f.edits.all { it.file == at.path } }.map { it.toCodeAction(at.uri, e) } }
        val symbols = spellings(at.source, at.path).filter { it.line - 1 in from..to }.map { it.toCodeAction(at.uri, at.path) }
        return actions + symbols
    }

    // ── textDocument/formatting ───────────────────────────────────────────────

    private fun handleFormatting(params: Map<String, Any?>): Any? {
        val at = document(params) ?: return NONE
        val formatted = service.format(at.source, at.path) ?: return NONE
        if (formatted == at.source) return NONE
        // One edit that replaces the whole text.
        return listOf(Json.obj {
            put("range", lspRange(0, 0, at.source.count { it == '\n' }, at.source.substringAfterLast('\n').length))
            str("newText", formatted)
        })
    }

    // ── Internal helpers ──────────────────────────────────────────────────────

    /** The path a `file:` URI names, with what the editor escaped in it (a space is `%20`) read back. */
    private fun uriToPath(uri: String): String =
        if (!uri.startsWith("file:")) uri
        else try { java.io.File(java.net.URI(uri)).path } catch (_: Exception) { uri.removePrefix("file://") }

    /** The protocol's number for a kind of the outline. */
    private fun symbolKind(kind: String): Int = when (kind) {
        "fn" -> 12; "class", "sealed", "record", "extend", "case" -> 5; "struct" -> 23; "interface" -> 11; "enum" -> 10
        "property", "model" -> 7; "field" -> 8; "let" -> 14; "var" -> 13; "type" -> 26; "subscript" -> 25; else -> 15
    }

    // ── textDocument/documentSymbol ───────────────────────────────────────────

    /** The outline of the file as a tree of symbols. */
    private fun handleDocumentSymbol(params: Map<String, Any?>): Any? {
        val doc = document(params) ?: return NONE
        val lines  = doc.source.split('\n')
        fun symbol(e: OutlineEntry): Map<String, Any?> = Json.obj {
            val text = lines.getOrElse(e.line - 1) { "" }
            val at = Regex("(?<![\\p{L}\\p{N}_])" + Regex.escape(e.name) + "(?![\\p{L}\\p{N}_])").find(text)?.range?.first ?: 0
            val length = if (e.name.isEmpty() || !text.startsWith(e.name, at)) 0 else e.name.length
            str("name", e.name.ifEmpty { e.kind })
            str("detail", e.signature)
            num("kind", symbolKind(e.kind))
            put("range", range(e.line - 1, 0, text.length))
            put("selectionRange", range(e.line - 1, at, at + length))
            arr("children", e.members.map { symbol(it) })
        }
        val outline = service.outline(doc.source, doc.path) ?: return NONE
        return outline.entries.map { symbol(it) }
    }

    // ── textDocument/semanticTokens/full ──────────────────────────────────────

    /**
     * Every stretch of the file that has a colour, from the compiler's own lexer, with the names
     * coloured by what they mean: an editor needs no description of the syntax of its own.
     */
    private fun handleSemanticTokens(params: Map<String, Any?>): Any? {
        val at = document(params) ?: return null
        val data = ArrayList<Int>()
        var line = 0; var char = 0
        for (t in service.colours(at.source, at.path)) {
            val l = t.line - 1; val c = t.column - 1
            data += l - line; data += if (l == line) c - char else c; data += t.length
            data += SEMANTIC_TYPES.indexOf(semanticType(t.colour))
            data += semanticModifier(t.colour)?.let { 1 shl SEMANTIC_MODIFIERS.indexOf(it) } ?: 0
            line = l; char = c
        }
        return mapOf("data" to data)
    }

    private companion object {
        /** The answer to a request for a list when there is nothing to list. */
        val NONE = emptyList<Any?>()
        /**
         * The name the protocol has for each colour. `escapeSequence` and `interpolation` are not
         * among its standard names: a client that knows them colours them, and any other leaves them plain.
         */
        fun semanticType(colour: Colour): String = when (colour) {
            Colour.WORD, Colour.KEYWORD, Colour.CONTROL, Colour.LITERAL, Colour.SELF -> "keyword"
            Colour.TYPE -> "type"
            Colour.FUNCTION -> "function"
            Colour.COMMENT, Colour.DOC_COMMENT -> "comment"
            Colour.STRING -> "string"
            Colour.ESCAPE -> "escapeSequence"
            Colour.INTERPOLATION -> "interpolation"
            Colour.NUMBER -> "number"
            Colour.OPERATOR -> "operator"
            Colour.ANNOTATION -> "decorator"
            Colour.PROPERTY -> "property"
            Colour.VARIABLE -> "variable"
        }

        /**
         * What a colour is beyond its type. Only `documentation` is a standard name; a client that
         * does not know the others still has a keyword to colour.
         */
        fun semanticModifier(colour: Colour): String? = when (colour) {
            Colour.DOC_COMMENT -> "documentation"
            Colour.CONTROL -> "controlFlow"
            Colour.LITERAL -> "constant"
            Colour.SELF -> "self"
            else -> null
        }
        val SEMANTIC_TYPES = Colour.entries.map { semanticType(it) }.distinct()
        val SEMANTIC_MODIFIERS = Colour.entries.mapNotNull { semanticModifier(it) }.distinct()
    }

}
