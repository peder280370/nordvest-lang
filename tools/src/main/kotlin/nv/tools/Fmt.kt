package nv.tools

import nv.compiler.format.Formatter
import java.io.File

// ── nv fmt ────────────────────────────────────────────────────────────────────

/** `nv fmt <file.nv>… [--check] [--stdout] [--ascii]`: rewrites each file in the one form; 1 when `--check` finds one that is not in it. */
internal fun cmdFmt(given: List<String>): Int {
    val args = Args("fmt", given, flags = setOf("--ascii", "--check", "--stdout"))
    val ascii  = args.has("--ascii")
    val check  = args.has("--check")
    val stdout = args.has("--stdout")
    val files  = args.rest
    if (files.isEmpty()) stop("nv fmt: expected <file.nv>")

    var anyChanged = false

    for (path in files) {
        val file = File(path)
        if (!file.exists()) stop("nv fmt: file not found: $path")
        val source = file.readText()
        val lexer = nv.compiler.lexer.Lexer(source)
        val tokens = try {
            lexer.tokenize()
        } catch (e: Exception) {
            stop("nv fmt: lex error in $path: ${e.message}")
        }
        val parseResult = nv.compiler.parser.Parser(tokens, path).parse()
        val parsedFile = when (parseResult) {
            is nv.compiler.parser.ParseResult.Success   -> parseResult.file
            // A file with syntax errors is left alone: formatting what was recovered would drop the rest.
            is nv.compiler.parser.ParseResult.Recovered -> stop("nv fmt: parse error in $path: ${parseResult.errors.firstOrNull()?.message}")
            is nv.compiler.parser.ParseResult.Failure   -> stop("nv fmt: parse error in $path: ${parseResult.errors.firstOrNull()?.message}")
        }

        val formatted = Formatter(asciiMode = ascii).format(parsedFile, lexer.comments)

        when {
            stdout -> print(formatted)
            check  -> {
                if (source != formatted) {
                    System.err.println("nv fmt: $path would be reformatted")
                    anyChanged = true
                }
            }
            else -> {
                if (source != formatted) {
                    file.writeText(formatted)
                    println("nv fmt: formatted $path")
                } else {
                    println("nv fmt: $path already canonical")
                }
            }
        }
    }

    return if (check && anyChanged) 1 else 0
}
