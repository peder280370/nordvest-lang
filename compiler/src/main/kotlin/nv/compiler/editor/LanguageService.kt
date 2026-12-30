package nv.compiler.editor

import nv.compiler.CompileError
import nv.compiler.CompileResult
import nv.compiler.Compiler
import nv.compiler.FileAnalysis
import nv.compiler.NameKind
import nv.compiler.TextEdit
import nv.compiler.doc.DocComment
import nv.compiler.doc.FileOutline
import nv.compiler.doc.Outline
import nv.compiler.doc.OutlineEntry
import nv.compiler.lexer.KEYWORDS
import nv.compiler.lexer.Lexer
import nv.compiler.lexer.Symbols
import nv.compiler.lexer.TokenKind
import nv.compiler.parser.CONTEXTUAL_WORDS
import nv.compiler.parser.MarkKind
import nv.compiler.parser.ParseResult
import nv.compiler.parser.Parser
import nv.compiler.parser.QUANTIFIER_WORDS

/** What to show for the thing at a place: its declaration with its clauses and doc comment, or just a type. */
class Hover(val signature: String, val clauses: List<String>, val doc: List<String>)

/** A name at a place in a file. Lines and columns count from 1, as everywhere in the compiler. */
data class Occurrence(val file: String, val line: Int, val column: Int, val length: Int)

enum class CompletionKind { KEYWORD, SYMBOL, METHOD, FIELD, NAME }
/**
 * Something to write at a place. Where [insert] is set, it is written in place of the [replaces]
 * characters before the place and not after them: `∀` for the `\fo` that was typed.
 */
class Completion(
    val label: String, val kind: CompletionKind, val detail: String? = null, val documentation: String? = null,
    val insert: String? = null, val replaces: Int = 0,
)

/** An operator or word in its ASCII spelling, and the symbol that can be written for it. */
data class Spelling(val line: Int, val column: Int, val length: Int, val ascii: String, val symbol: String)

/** What an editor can offer to run beside a line: the program, at its `main`; the file's tests, at a `@test` function. */
enum class RunKind { MAIN, TEST }
data class Runnable(val line: Int, val kind: RunKind, val name: String)

/** A declaration found by name in some file: its kind is the outline's (`fn`, `class`, `field`, …), and [container] what it is inside. */
data class Found(val name: String, val container: String, val kind: String, val file: String, val line: Int, val column: Int)

/** What a name means, where the characters do not show it. */
enum class Meaning { WORD, TYPE, FUNCTION }
data class Meant(val line: Int, val column: Int, val length: Int, val meaning: Meaning)

/**
 * What a stretch of text is coloured as. The first three are a name's [Meaning]; the rest the
 * characters show. Brackets and punctuation have no colour.
 */
enum class Colour {
    WORD, TYPE, FUNCTION,
    /** A reserved word that is none of the next three: `fn`, `let`, `class`, `pub`, `in`, `is`; and a quantifier, `∀` or `forall`. */
    KEYWORD,
    /** A reserved word that says where the program goes next: `if`, `for`, `match`, `return`, `break`. */
    CONTROL,
    /** `true`, `false`, `nil`. */
    LITERAL,
    /** `self`, `super`. */
    SELF,
    COMMENT, DOC_COMMENT, STRING, ESCAPE, INTERPOLATION, NUMBER, OPERATOR, ANNOTATION,
    /** A name that is no type, function or contextual word, after a dot: a field, or a method the analysis did not reach. */
    PROPERTY,
    /** Any other such name: a variable, a parameter, a module. */
    VARIABLE,
}
/** A stretch of one line: a column is a UTF-16 unit of the line, as an offset into a string is. */
data class Coloured(val line: Int, val column: Int, val length: Int, val colour: Colour)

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
        declaredAt(source, path, line, column)?.let { d ->
            return Hover(d.signature, d.clauses, d.rawDoc?.let { DocComment.lines(it) } ?: emptyList())
        }
        val type = a.types.filter { it.contains(line, column) }.minByOrNull { it.length }?.type ?: return null
        Hover(type, emptyList(), emptyList())
    }

    /** The declaration whose own name is at the place: `main` in `fn main()`. No use points at that. */
    private fun declaredAt(source: String, path: String, line: Int, column: Int): OutlineEntry? {
        val text = source.split('\n').getOrNull(line - 1) ?: return null
        val outline = try { Outline.of(source, path) } catch (_: Throwable) { null } ?: return null
        return outline.entries.flatMap { it.flat() }.map { it.second }.firstOrNull { e ->
            e.line == line && e.name.isNotEmpty() && nameIn(text, e.name)?.let { column - 1 in it until it + e.name.length } == true
        }
    }

    /** Where [name] stands as a whole name in [text], from 0, or null. */
    private fun nameIn(text: String, name: String): Int? =
        Regex("(?<![\\p{L}\\p{N}_])" + Regex.escape(name) + "(?![\\p{L}\\p{N}_])").find(text)?.range?.first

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
        val lines = source.split('\n')
        val here = lines.take(line - 1).sumOf { it.length + 1 } + column - 1
        // After a backslash: the symbols by the names they are typed with. In a string a backslash is an escape.
        Regex("""\\[^\s\\]*$""").find(prefix)?.let { typed ->
            val at = here - typed.value.length
            val inside = PieceScanner.all(source).firstOrNull { at >= it.start && at < it.end }?.kind
            if (inside == PieceKind.STRING || inside == PieceKind.CHAR || inside == PieceKind.COMMENT || inside == PieceKind.DOC_COMMENT || inside == PieceKind.C_SOURCE)
                return emptyList()
            return NAMED.map { Completion(it.label, it.kind, it.detail, insert = it.insert, replaces = typed.value.length) }
        }
        val afterDot = prefix.endsWith(".")
        if (!afterDot) {
            val words = WORDS.mapTo(HashSet()) { it.label }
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

    /**
     * The symbol for the ASCII operator that was just completed by the character typed before the
     * place: `→` once the `>` of `->` is there. Null when what ends there is no such operator, the
     * lexer being the judge: in a string or a comment nothing is, and `>>=` is not `>` and `≥`.
     */
    fun typed(source: String, path: String, line: Int, column: Int): TextEdit? {
        val start = source.split('\n').take(line - 1).sumOf { it.length + 1 }
        val here = start + column - 1
        val piece = PieceScanner.all(source).firstOrNull { it.end == here && it.kind == PieceKind.SYMBOL } ?: return null
        val symbol = Symbols.operators[source.substring(piece.start, piece.end)] ?: return null
        if (piece.start < start) return null
        return TextEdit(path, line, piece.start - start + 1, line, column, symbol)
    }

    /**
     * The ASCII spellings in the file that `nv fmt` would write as symbols: the operators that
     * can only be their symbol (`->`, `<=`), and the words where the parser read them as the
     * quantifier or the operator (`forall`, `div`), which are names anywhere else.
     */
    fun spellings(source: String, path: String): List<Spelling> {
        val out = ArrayList<Spelling>()
        val lines = source.split('\n')
        var line = 1; var lineStart = 0; var at = 0
        for (p in PieceScanner.all(source)) {
            while (at < p.start) { if (source[at] == '\n') { line++; lineStart = at + 1 }; at++ }
            if (p.kind != PieceKind.SYMBOL) continue
            val ascii = source.substring(p.start, p.end)
            Symbols.operators[ascii]?.let { out += Spelling(line, p.start - lineStart + 1, ascii.length, ascii, it) }
        }
        for (m in meanings(source, path)) {
            if (m.meaning != Meaning.WORD) continue
            val word = lines.getOrNull(m.line - 1)?.drop(m.column - 1)?.take(m.length) ?: continue
            WORD_SYMBOLS[word]?.let { out += Spelling(m.line, m.column, m.length, word, it) }
        }
        return out.sortedWith(compareBy({ it.line }, { it.column }))
    }

    /** The lines an editor can put a run button beside: `fn main`, and each function marked `@test`. */
    fun runnables(source: String, path: String): List<Runnable> {
        val outline = outline(source, path) ?: return emptyList()
        val lines = source.split('\n')
        fun marked(line: Int): Boolean {
            if (lines.getOrNull(line - 1)?.trimStart()?.startsWith("@test") == true) return true
            // The annotations of a function are the lines above it, down to the first that is none.
            var i = line - 2
            while (i >= 0 && lines[i].trimStart().startsWith("@")) { if (Regex("""^\s*@test\b""").containsMatchIn(lines[i])) return true; i-- }
            return false
        }
        return outline.entries.filter { it.kind == "fn" }.mapNotNull { e ->
            when {
                marked(e.line) -> Runnable(e.line, RunKind.TEST, e.name)
                e.name == "main" -> Runnable(e.line, RunKind.MAIN, e.name)
                else -> null
            }
        }
    }

    /** The outline of each file last read by [symbols], with the time and size it had then. */
    private val outlines = HashMap<String, Triple<Long, Long, FileOutline?>>()

    /**
     * The declarations under [roots] whose name contains the letters of [query] in order, whatever
     * their case; with an empty query, all of them. [open] holds the files an editor has open, by
     * path, as they are there and not as they are on disk. At most [limit], the closest matches first.
     */
    fun symbols(roots: List<String>, query: String, open: Map<String, String> = emptyMap(), limit: Int = 200): List<Found> = synchronized(LOCK) {
        val files = LinkedHashSet<String>()
        for (root in roots) java.io.File(root).walkTopDown()
            .onEnter { it.name !in SKIPPED && !(it.name.startsWith(".") && it.path != root) }
            .filter { it.isFile && (it.extension == "nv" || it.extension == "nvi") }.forEach { files += it.path }
        files += open.keys.filter { it.endsWith(".nv") || it.endsWith(".nvi") }
        val wanted = query.lowercase()
        /** How far [name] is from [query]: 0 the same, 1 starts with it, 2 contains it, 3 has its letters in order; null not at all. */
        fun distance(name: String): Int? {
            val n = name.lowercase()
            return when {
                wanted.isEmpty() -> 3
                n == wanted -> 0
                n.startsWith(wanted) -> 1
                wanted in n -> 2
                else -> { var i = 0; for (c in n) if (i < wanted.length && c == wanted[i]) i++; if (i == wanted.length) 3 else null }
            }
        }
        val found = ArrayList<Pair<Int, Found>>()
        for (path in files) {
            val text = open[path]
            val outline = if (text != null) outline(text, path) else {
                val f = java.io.File(path)
                val known = outlines[path]
                if (known != null && known.first == f.lastModified() && known.second == f.length()) known.third
                else (try { outline(f.readText(), path) } catch (_: Throwable) { null }).also { outlines[path] = Triple(f.lastModified(), f.length(), it) }
            } ?: continue
            val lines = (text ?: sourceOf(path) ?: "").split('\n')
            for ((qualified, e) in outline.entries.flatMap { it.flat() }) {
                if (e.name.isEmpty() || e.kind == "invariant" || e.kind == "law") continue
                val d = distance(e.name) ?: continue
                val column = lines.getOrNull(e.line - 1)?.let { nameIn(it, e.name) }?.plus(1) ?: 1
                found += d to Found(e.name, qualified.substringBeforeLast('.', ""), e.kind, path, e.line, column)
            }
        }
        found.sortedWith(compareBy({ it.first }, { it.second.name.length }, { it.second.name })).take(limit).map { it.second }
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

    /**
     * Everything in the text that has a colour, in order and without overlap, each stretch on one
     * line: the pieces of the compiler's lexer ([PieceScanner]), with the names coloured by their
     * [meanings]. For an editor that has no lexer of its own and takes all its colours from here.
     * The C of an `@c` block is left out: it is another language.
     */
    fun colours(source: String, path: String): List<Coloured> {
        val meant = meanings(source, path).associateBy { it.line to it.column }
        val out = ArrayList<Coloured>()
        var line = 1; var lineStart = 0; var at = 0
        /** Moves to [offset], counting the lines passed. */
        fun moveTo(offset: Int) {
            while (at < offset) { if (source[at] == '\n') { line++; lineStart = at + 1 }; at++ }
        }
        /** Adds [from, to) as [colour], a line at a time. */
        fun add(from: Int, to: Int, colour: Colour) {
            var i = from
            while (i < to) {
                var e = i
                while (e < to && source[e] != '\n' && source[e] != '\r') e++
                moveTo(i)
                if (e > i) out += Coloured(line, i - lineStart + 1, e - i, colour)
                i = if (e < to) e + 1 else e
            }
        }
        /** A string's text, with each escape apart: `\n`, `\{`, `\u00e5`. */
        fun text(from: Int, to: Int) {
            var i = from; var plain = from
            while (i < to) {
                if (source[i] != '\\' || i + 1 >= to || source[i + 1] == '\n' || source[i + 1] == '\r') { i++; continue }
                add(plain, i, Colour.STRING)
                val e = (if (source[i + 1] == 'u') i + 6 else i + 2).coerceAtMost(to)
                add(i, e, Colour.ESCAPE)
                i = e; plain = e
            }
            add(plain, to, Colour.STRING)
        }
        var afterDot = false
        for (p in PieceScanner.all(source)) {
            if (p.kind == PieceKind.WHITESPACE) continue
            moveTo(p.start)
            val member = afterDot
            afterDot = p.token == TokenKind.DOT || p.token == TokenKind.DOT_QUEST
            val meaning = if (p.kind == PieceKind.NAME || p.kind == PieceKind.KEYWORD) meant[line to p.start - lineStart + 1]?.meaning else null
            val colour = when (p.kind) {
                PieceKind.NAME, PieceKind.KEYWORD -> when (meaning) {
                    Meaning.WORD -> Colour.WORD
                    Meaning.TYPE -> Colour.TYPE
                    Meaning.FUNCTION -> Colour.FUNCTION
                    null -> if (p.kind == PieceKind.KEYWORD && !member) keyword(p.token!!) else if (member) Colour.PROPERTY else Colour.VARIABLE
                }
                PieceKind.COMMENT -> Colour.COMMENT
                PieceKind.DOC_COMMENT -> Colour.DOC_COMMENT
                PieceKind.NUMBER -> Colour.NUMBER
                PieceKind.STRING, PieceKind.CHAR -> Colour.STRING
                PieceKind.INTERPOLATION -> Colour.INTERPOLATION
                // π and ∞ are in the table of symbols, and are numbers; a quantifier opens a construct, as a keyword does.
                PieceKind.SYMBOL -> when (p.token) {
                    TokenKind.CONST_PI, TokenKind.CONST_INF, TokenKind.CONST_E -> Colour.NUMBER
                    TokenKind.FORALL, TokenKind.EXISTS, TokenKind.SUM, TokenKind.PRODUCT -> Colour.KEYWORD
                    else -> Colour.OPERATOR
                }
                PieceKind.OPERATOR -> Colour.OPERATOR
                PieceKind.ANNOTATION -> Colour.ANNOTATION
                else -> null
            } ?: continue
            if (colour == Colour.STRING && p.token != TokenKind.RAW_STRING_LIT) text(p.start, p.end) else add(p.start, p.end, colour)
        }
        return out
    }

    companion object {
        private val LOCK = Any()

        private val CONTROL = setOf(
            TokenKind.RETURN, TokenKind.IF, TokenKind.ELSE, TokenKind.THEN, TokenKind.FOR, TokenKind.WHILE, TokenKind.BREAK, TokenKind.CONTINUE,
            TokenKind.MATCH, TokenKind.THROW, TokenKind.TRY, TokenKind.CATCH, TokenKind.FINALLY, TokenKind.DEFER, TokenKind.SPAWN, TokenKind.SELECT,
            TokenKind.YIELD, TokenKind.GUARD,
        )

        /** Which of the four colours of a reserved word the token has. A word this does not know is a plain [Colour.KEYWORD]. */
        fun keyword(kind: TokenKind): Colour = when (kind) {
            in CONTROL -> Colour.CONTROL
            TokenKind.TRUE, TokenKind.FALSE, TokenKind.NIL -> Colour.LITERAL
            TokenKind.SELF, TokenKind.SUPER -> Colour.SELF
            else -> Colour.KEYWORD
        }

        /** Reserved so that their use can be explained, but not part of the language. */
        private val NOT_WRITTEN = setOf("try", "catch", "finally", "pkg", "xor")

        private val WORDS: List<Completion> = (KEYWORDS.keys - NOT_WRITTEN + CONTEXTUAL_WORDS).sorted().map { Completion(it, CompletionKind.KEYWORD) }
        /** The symbols and Greek letters by each name an editor accepts after a backslash: `\forall`, `\->`, `\alpha`. */
        private val NAMED: List<Completion> =
            Symbols.all.flatMap { s -> s.names.map { Completion("\\$it", CompletionKind.SYMBOL, "${s.text}  ${s.meaning}", insert = s.text) } } +
            Symbols.letters.map { Completion("\\${it.name}", CompletionKind.SYMBOL, it.text, insert = it.text) }

        /** The words that are a symbol where the parser reads them as one. */
        private val WORD_SYMBOLS: Map<String, String> = Symbols.all.filter { it.ascii in QUANTIFIER_WORDS.keys || it.ascii == "div" }.associate { it.ascii to it.text }

        /** Directories that hold no programs of the workspace's own. */
        private val SKIPPED = setOf("build", "node_modules", "out", "dist", "target")

        private val SYMBOLS: List<Completion> = Symbols.all.map { Completion(it.text, CompletionKind.SYMBOL, "${it.meaning} (${it.ascii})") } +
            Completion("e", CompletionKind.SYMBOL, "the constant e")
    }
}
