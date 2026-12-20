package nv.tools

import nv.compiler.CompileError
import nv.compiler.CompileResult
import nv.compiler.Compiler
import nv.compiler.ErrorCodes
import java.io.File

/** What `nv check` found: the files it compiled and their errors, each once, in order. */
class CheckReport(val files: List<String>, val errors: List<CompileError>, val holes: List<nv.compiler.Hole> = emptyList()) {

    /**
     * The report as JSON, for tools:
     *
     *     { "version": 1, "files": 2, "errors": 1,
     *       "diagnostics": [ { "code", "severity", "message", "file",
     *                          "line", "column", "endLine", "endColumn",
     *                          "expected"?, "found"?,
     *                          "fixes": [ { "title", "edits": [ { "file", "line", "column", "endLine", "endColumn", "text" } ] } ] } ] }
     *
     * A span runs from (line, column) up to but not including (endLine, endColumn). Lines and
     * columns count from 1; a column is a character. `nv explain <code>` describes a code.
     */
    fun toJson(): String {
        val sb = StringBuilder()
        sb.append("{\"version\":1,\"files\":${files.size},\"errors\":${errors.size},\"diagnostics\":[")
        errors.forEachIndexed { i, e ->
            if (i > 0) sb.append(',')
            sb.append("\n  {\"code\":${str(e.code)},\"severity\":\"error\",\"message\":${str(e.message)},\"file\":${str(e.sourcePath)}")
            sb.append(",\"line\":${e.line},\"column\":${e.column},\"endLine\":${e.endLine},\"endColumn\":${e.endColumn}")
            if (e.expected != null) sb.append(",\"expected\":${str(e.expected!!)}")
            if (e.found != null) sb.append(",\"found\":${str(e.found!!)}")
            sb.append(",\"fixes\":[")
            sb.append(e.fixes.joinToString(",") { f ->
                "{\"title\":${str(f.title)},\"edits\":[" + f.edits.joinToString(",") { d ->
                    "{\"file\":${str(d.file)},\"line\":${d.line},\"column\":${d.column},\"endLine\":${d.endLine},\"endColumn\":${d.endColumn},\"text\":${str(d.text)}}"
                } + "]}"
            })
            sb.append("]}")
        }
        // A `todo()` is not an error: a note, with the type the code that replaces it must have.
        holes.forEachIndexed { i, h ->
            if (i > 0 || errors.isNotEmpty()) sb.append(',')
            sb.append("\n  {\"code\":\"hole\",\"severity\":\"note\",\"message\":${str(holeMessage(h))},\"file\":${str(h.file)}")
            sb.append(",\"line\":${h.line},\"column\":${h.column},\"endLine\":${h.endLine},\"endColumn\":${h.endColumn}")
            if (h.expected != null) sb.append(",\"expected\":${str(h.expected!!)}")
            sb.append(",\"function\":${str(h.function)},\"fixes\":[]}")
        }
        if (errors.isNotEmpty() || holes.isNotEmpty()) sb.append('\n')
        sb.append("]}")
        return sb.toString()
    }

    /** The report for a reader: each error with its line, then a count. */
    fun toText(): String {
        val sb = StringBuilder()
        val sources = HashMap<String, List<String>>()
        for (e in errors) sb.append(describe(e, sources.getOrPut(e.sourcePath) { try { File(e.sourcePath).readLines() } catch (_: Exception) { emptyList() } }))
        for (h in holes) sb.append("${h.file}:${h.line}:${h.column}: note[hole]: ${holeMessage(h)}\n")
        val n = files.size
        sb.append("nv check: $n file${if (n == 1) "" else "s"}, ${if (errors.isEmpty()) "no errors" else "${errors.size} error${if (errors.size == 1) "" else "s"}"}" +
            (if (holes.isEmpty()) "" else ", ${holes.size} hole${if (holes.size == 1) "" else "s"} (`todo()`)") + "\n")
        return sb.toString()
    }

    companion object {
        fun holeMessage(h: nv.compiler.Hole): String =
            "not implemented in '${h.function}': " + (if (h.expected != null) "this must be a `${h.expected}`" else "nothing here says what type this must be")

        private fun str(s: String): String {
            val sb = StringBuilder("\"")
            for (c in s) when {
                c == '"' -> sb.append("\\\"")
                c == '\\' -> sb.append("\\\\")
                c == '\n' -> sb.append("\\n")
                c == '\r' -> sb.append("\\r")
                c == '\t' -> sb.append("\\t")
                c < ' ' -> sb.append("\\u%04x".format(c.code))
                else -> sb.append(c)
            }
            return sb.append('"').toString()
        }

        /** `file:line:column: error[code]: message`, the source line, and a mark under the span. */
        fun describe(e: CompileError, sourceLines: List<String>): String {
            val loc = if (e.line > 0) "${e.sourcePath}:${e.line}:${e.column}" else e.sourcePath
            val sb = StringBuilder("$loc: error[${e.code.ifEmpty { ErrorCodes.OTHER }}]: ${e.message}\n")
            if (e.line > 0 && e.line <= sourceLines.size) {
                val src = sourceLines[e.line - 1]
                val col = (e.column - 1).coerceAtLeast(0)
                val width = if (e.endLine == e.line) (e.endColumn - e.column).coerceIn(1, (src.length - col).coerceAtLeast(1)) else 1
                sb.append("    $src\n    ${" ".repeat(col)}${"^".repeat(width)}\n")
            }
            return sb.toString()
        }

        /** Compile each `.nv` file named by [paths], or found under a directory among them, without linking. */
        fun of(paths: List<String>): CheckReport {
            val files = paths.flatMap { p ->
                val f = File(p)
                if (f.isDirectory) f.walkTopDown().onEnter { it.name != ".nv-cache" && it.name != "build" && !it.name.startsWith(".") || it == f }
                    .filter { it.isFile && it.extension == "nv" }.sortedBy { it.path }.toList()
                else listOf(f)
            }
            val errors = LinkedHashSet<CompileError>()
            val holes = ArrayList<nv.compiler.Hole>()
            for (f in files) {
                val source = try { f.readText() } catch (e: Exception) {
                    errors += CompileError("cannot read the file: ${e.message}", f.path, 0, 0, code = ErrorCodes.OTHER); continue
                }
                (Compiler.compile(source, f.path) as? CompileResult.Failure)?.let { errors += it.errors }
                if ("todo(" in source) holes += try { Compiler.analyze(source, f.path).holes } catch (_: Exception) { emptyList() }
            }
            // A file is compiled by itself and again by each file that imports it, and a package names
            // its files by their full paths: the same error is one error, under the path it was first seen by.
            fun same(path: String) = runCatching { File(path).canonicalPath }.getOrDefault(path)
            return CheckReport(files.map { it.path }, errors.distinctBy { listOf(same(it.sourcePath), it.line, it.column, it.message) }, holes)
        }
    }
}
