package nv.compiler.editor

import nv.compiler.CompileError
import nv.compiler.CompileResult
import nv.compiler.Compiler
import nv.compiler.FileAnalysis
import nv.compiler.NameKind
import nv.compiler.doc.DocComment
import nv.compiler.doc.FileOutline
import nv.compiler.doc.Outline
import nv.compiler.doc.OutlineEntry
import nv.compiler.lexer.KEYWORDS
import nv.compiler.lexer.Lexer
import nv.compiler.lexer.Symbols
import nv.compiler.parser.CONTEXTUAL_WORDS
import nv.compiler.parser.MarkKind
import nv.compiler.parser.ParseResult
import nv.compiler.parser.Parser

/** What to show for the thing at a place: its declaration with its clauses and doc comment, or just a type. */
class Hover(val signature: String, val clauses: List<String>, val doc: List<String>)

/** A name at a place in a file. Lines and columns count from 1, as everywhere in the compiler. */
data class Occurrence(val file: String, val line: Int, val column: Int, val length: Int)

enum class CompletionKind { KEYWORD, SYMBOL, METHOD, FIELD, NAME }
class Completion(val label: String, val kind: CompletionKind, val detail: String? = null, val documentation: String? = null)

/** What a name means, where the characters do not show it. */
enum class Meaning { WORD, TYPE, FUNCTION }
data class Meant(val line: Int, val column: Int, val length: Int, val meaning: Meaning)

/**
 * What an editor asks about a file, answered by the compiler's own front end: there is no second
 * one. `nv lsp` and the IntelliJ plugin both sit on this and add only their own protocol.
 *
 * A file is given as its text and its path; the files it imports are read from disk. Lines and
 * columns count from 1 and a column is a character. One instance remembers the last analysis of
 * each file. The compiler is not written for several threads, so every call takes one lock.
 */
class LanguageService {

    /** The last analysis of each file that parsed, so a half-typed line still gets answers. */
    private val analyses = HashMap<String, Pair<String, FileAnalysis>>()

    /** Analyses this text, and remembers the result if the file parsed. */
    private fun analyze(source: String, path: String): FileAnalysis? {
        val fresh = try { Compiler.analyze(source, path) } catch (_: Throwable) { null }
        // A file that does not parse yields no types; keep what the last good version gave.
        if (fresh != null && (fresh.types.isNotEmpty() || analyses[path] == null)) analyses[path] = source to fresh
        return fresh
    }

    /** The analysis of this text, or failing that of the last text of the file that parsed. */
    private fun analysisOf(source: String, path: String): FileAnalysis? {
        analyses[path]?.let { (text, a) -> if (text == source) return a }
        analyze(source, path)
        return analyses[path]?.second
    }

    /** Forgets a file that is no longer open. */
    fun close(path: String) = synchronized(LOCK) { analyses.remove(path); Unit }

    /**
     * The errors of the file. With [backEnd], a file that checks is also compiled, since the back
     * end can still refuse something it cannot compile.
     */
    fun errors(source: String, path: String, backEnd: Boolean = true): List<CompileError> = synchronized(LOCK) {
        val checked = analyze(source, path)?.errors
        if (!checked.isNullOrEmpty() || !backEnd) return checked ?: emptyList()
        when (val result = try { Compiler.compile(source, path) } catch (_: Throwable) { null }) {
            is CompileResult.Failure -> result.errors
            else -> emptyList()
        }
    }

    /** The declaration of the name at the place, as the outline has it; else the type of the smallest expression there. */
    fun hover(source: String, path: String, line: Int, column: Int): Hover? = synchronized(LOCK) {
        val a = analysisOf(source, path) ?: return null
        declarationAt(a, source, path, line, column)?.let { d ->
            return Hover(d.signature, d.clauses, d.rawDoc?.let { DocComment.lines(it) } ?: emptyList())
        }
        val type = a.types.filter { it.contains(line, column) }.minByOrNull { it.length }?.type ?: return null
        Hover(type, emptyList(), emptyList())
    }

    private fun declarationAt(a: FileAnalysis, source: String, path: String, line: Int, column: Int): OutlineEntry? {
        val use = a.uses.firstOrNull { it.contains(line, column) } ?: return null
        val def = use.definition ?: return null
        val outline = try {
            when {
                def.file.startsWith("<std>/") -> Outline.ofModule(def.file.removePrefix("<std>/").removeSuffix(".nv"))
                def.file == path -> Outline.of(source, path)
                else -> java.io.File(def.file).takeIf { it.isFile }?.let { Outline.of(it.readText(), def.file) }
            }
        } catch (_: Throwable) { null } ?: return null
        return Outline.at(outline, def.line)?.takeIf { it.name == use.name }
    }

    /** Where the name at the place is declared. A file that starts with `<` is the compiler's own library. */
    fun definition(source: String, path: String, line: Int, column: Int): Occurrence? = synchronized(LOCK) {
        val a = analysisOf(source, path) ?: return null
        val use = a.uses.firstOrNull { it.contains(line, column) } ?: return null
        val def = use.definition ?: return null
        // In another file the analysis has only where the declaration starts: the name is found on that line.
        val text = if (def.file == path) null else sourceOf(def.file)?.split('\n')?.getOrNull(def.line - 1)
        val at = text?.let { Regex("(?<![\\p{L}\\p{N}_])" + Regex.escape(use.name) + "(?![\\p{L}\\p{N}_])").find(it, (def.column - 1).coerceIn(0, it.length)) }
        Occurrence(def.file, def.line, at?.let { it.range.first + 1 } ?: def.column, use.name.length)
    }

    /** The text of a file the analysed one uses: a module of the library (`<std>/…`), or a file on disk. */
    fun sourceOf(file: String): String? = try {
        if (file.startsWith("<std>/")) Compiler::class.java.getResourceAsStream("/std/${file.removePrefix("<std>/")}")?.bufferedReader()?.use { it.readText() }
        else java.io.File(file).takeIf { it.isFile }?.readText()
    } catch (_: Throwable) { null }

    /** Every use, in this file, of the thing named at the place, and first its declaration when that is in this file. */
    fun references(source: String, path: String, line: Int, column: Int): List<Occurrence> = synchronized(LOCK) {
        val a = analysisOf(source, path) ?: return emptyList()
        // The place is either on a use, or on a declaration that uses point at.
        val target = a.uses.firstOrNull { it.contains(line, column) }?.definition
            ?: a.uses.firstNotNullOfOrNull { u -> u.definition?.takeIf { d -> d.file == path && d.line == line && column >= d.column && column < d.column + u.name.length } }
            ?: return emptyList()
        val same = a.uses.filter { it.definition == target }
        val out = LinkedHashSet<Occurrence>()
        if (target.file == path && same.isNotEmpty()) out += Occurrence(path, target.line, target.column, same[0].name.length)
        for (u in same) out += Occurrence(path, u.line, u.column, u.name.length)
        out.toList()
    }

    /**
     * What can be written at the place. After a dot: the members of the receiver's type when it
     * is known, otherwise of every type. Anywhere else: the keywords, the symbols, and the names written
     * in the file (wherever they are in scope: the analysis does not report scopes), with
     * `result` and `old` for the clause being typed. The name being typed at the place is left out.
     */
    fun completions(source: String, path: String, line: Int, column: Int): List<Completion> = synchronized(LOCK) {
        val prefix = source.split('\n').getOrElse(line - 1) { "" }.take(column - 1)
        val afterDot = prefix.endsWith(".")
        if (!afterDot) {
            val words = WORDS.mapTo(HashSet()) { it.label }
            val lines = source.split('\n')
            val here = lines.take(line - 1).sumOf { it.length + 1 } + column - 1
            val names = PieceScanner.all(source).filter { it.kind == PieceKind.NAME && it.start != here }
                .mapTo(LinkedHashSet()) { source.substring(it.start, it.end) }
            names += listOf("result", "old")
            return WORDS + (names - words).sorted().map { Completion(it, CompletionKind.NAME) } + SYMBOLS
        }
        val a = analysisOf(source, path) ?: return emptyList()
        val dot = prefix.length - (if (prefix.endsWith("?.")) 2 else 1)
        // The expression that ends at the dot; or, on a line typed since the last analysis
        // that parsed, the type the name before the dot had there.
        val word = prefix.take(dot).takeLastWhile { it.isLetterOrDigit() || it == '_' }
        val receiver = (a.types.filter { it.endLine == line && it.endColumn == dot + 1 }.maxByOrNull { it.length }
            ?: a.uses.lastOrNull { it.name == word && word.isNotEmpty() }?.let { u ->
                a.types.firstOrNull { it.startLine == u.line && it.startColumn == u.column && it.length == word.length }
            })?.type?.removeSuffix("?")?.substringBefore('<')
        val owned = a.members.filter { it.owner == receiver }
        val seen = HashSet<String>()
        (owned.ifEmpty { a.members }).filter { seen.add(it.name + "/" + it.type) }.map { m ->
            Completion(m.name, if (m.isMethod) CompletionKind.METHOD else CompletionKind.FIELD, m.type, "${m.owner}.${m.name}: ${m.type}")
        }
    }

    /** The file as `nv fmt` writes it, or null when it has syntax errors: formatting what was recovered would drop the rest. */
    fun format(source: String, path: String): String? = synchronized(LOCK) {
        try {
            val lexer = Lexer(source)
            val file = (Parser(lexer.tokenize(), path).parse() as? ParseResult.Success)?.file ?: return null
            nv.compiler.format.Formatter().format(file, lexer.comments)
        } catch (_: Throwable) { null }
    }

    /** The declarations of the file without their bodies, or null when it cannot be read as a program at all. */
    fun outline(source: String, path: String): FileOutline? = synchronized(LOCK) {
        try { Outline.of(source, path) } catch (_: Throwable) { null }
    }

    /**
     * The names of the file that are more than the characters show: the contextual words, types
     * and declared functions as the parser read them, and the functions and types that names
     * were resolved to. The second part is there only when this very text was analysed.
     */
    fun meanings(source: String, path: String): List<Meant> = synchronized(LOCK) {
        val out = LinkedHashMap<Pair<Int, Int>, Meant>()
        try {
            // Tolerantly, so that a half-typed string does not take the colours off the whole file.
            val parser = Parser(Lexer(source, tolerant = true).tokenize(), path)
            try { parser.parse() } catch (_: Throwable) {}
            for (m in parser.marks) {
                val meaning = when (m.kind) { MarkKind.WORD -> Meaning.WORD; MarkKind.TYPE -> Meaning.TYPE; MarkKind.FUNCTION -> Meaning.FUNCTION }
                if (m.span.end.line == m.span.start.line)
                    out[m.span.start.line to m.span.start.col] = Meant(m.span.start.line, m.span.start.col, m.span.end.col - m.span.start.col, meaning)
            }
        } catch (_: Throwable) {}
        analysisOf(source, path)
        analyses[path]?.takeIf { it.first == source }?.second?.uses?.forEach { u ->
            val meaning = when (u.kind) { NameKind.FUNCTION -> Meaning.FUNCTION; NameKind.TYPE -> Meaning.TYPE; NameKind.VARIABLE -> null }
            if (meaning != null) out.putIfAbsent(u.line to u.column, Meant(u.line, u.column, u.name.length, meaning))
        }
        out.values.sortedWith(compareBy({ it.line }, { it.column }))
    }

    companion object {
        private val LOCK = Any()

        /** Reserved so that their use can be explained, but not part of the language. */
        private val NOT_WRITTEN = setOf("try", "catch", "finally", "pkg", "xor")

        private val WORDS: List<Completion> = (KEYWORDS.keys - NOT_WRITTEN + CONTEXTUAL_WORDS).sorted().map { Completion(it, CompletionKind.KEYWORD) }
        private val SYMBOLS: List<Completion> = Symbols.all.map { Completion(it.text, CompletionKind.SYMBOL, "${it.meaning} (${it.ascii})") } +
            Completion("e", CompletionKind.SYMBOL, "the constant e")
    }
}
