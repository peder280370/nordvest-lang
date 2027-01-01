package nv.compiler.parser

import nv.compiler.lexer.SourceSpan
import nv.compiler.lexer.Token
import nv.compiler.lexer.TokenKind
import nv.compiler.lexer.TokenKind.*

private val FN_MODIFIERS = setOf("pure", "static", "override")
private val ORDER = setOf(BinaryOp.LT, BinaryOp.GT, BinaryOp.LEQ, BinaryOp.GEQ)
private val MEMBERSHIP = setOf(BinaryOp.ELEM_OF, BinaryOp.NOT_ELEM_OF)

/**
 * Every annotation that can be written, with the names of the arguments it takes where those are
 * few enough to hold it to (null: not checked here). `@gpu` and `@CLayout` are in the list because
 * the elaborator has an error of its own for each, which says what to write.
 */
val ANNOTATIONS: Map<String, Set<String>?> = linkedMapOf(
    "test" to setOf("description"), "derive" to null, "builder" to emptySet(), "newtype" to emptySet(), "lazy" to emptySet(),
    "since" to emptySet(), "literal" to emptySet(), "extern" to setOf("fn", "lib", "cxx"), "include" to setOf("define"),
    "c" to emptySet(), "cpp" to emptySet(), "asm" to null, "bytes" to null, "if" to null, "else" to null,
    "gpu" to null, "CLayout" to null,
)

/** The quantifiers as `nv fmt --ascii` writes them. */
internal val QUANTIFIER_WORDS = mapOf(
    "forall" to QuantifierOp.FORALL, "exists" to QuantifierOp.EXISTS,
    "sum" to QuantifierOp.SUM, "product" to QuantifierOp.PRODUCT,
)

/**
 * Every word that is a keyword only where the grammar needs it, and a name anywhere else.
 * Whether one of them is a word at some place is the parser's to say: see [Parser.marks].
 */
val CONTEXTUAL_WORDS: Set<String> = FN_MODIFIERS + QUANTIFIER_WORDS.keys + setOf(
    "requires", "ensures", "example", "invariant", "decreases", "assert", "model", "get", "set",
    "parallel", "par", "gpu", "copy", "after", "default", "from", "div",
)

/** What a name is where only the grammar can tell: a contextual word, a type, or the name of a function being declared. */
enum class MarkKind { WORD, TYPE, FUNCTION }
class Mark(val span: SourceSpan, val kind: MarkKind)

class Parser(private val tokens: List<Token>, private val sourcePath: String) {

    /** Going back over tokens (a construct that was tried and was not there) takes back what was marked on the way. */
    private var pos: Int = 0
        set(value) {
            if (value < field) while (marked.isNotEmpty() && marked.last().first >= value) marked.removeLast()
            field = value
        }
    private val marked = ArrayList<Pair<Int, Mark>>()

    /** For an editor's colouring: the names this parser read as something other than plain names, in source order. */
    val marks: List<Mark> get() = marked.map { it.second }

    private fun mark(span: SourceSpan, kind: MarkKind) {
        if (span.start.line > 0) marked += (pos - 1) to Mark(span, kind)
    }

    /** Takes the name at the cursor as a contextual word. */
    private fun word(): Token { val t = advance(); mark(t.span, MarkKind.WORD); return t }

    /** Takes the name being declared: of a type, or of a function. */
    private fun declared(kind: MarkKind): String { val t = expect(IDENT); mark(t.span, kind); return t.text }
    /**
     * After a `.` a reserved word is a name, as it is in Swift, Kotlin and JavaScript: `query.where(…)`,
     * `task.then(…)`. So a method or a property of a type may be named by one; nothing else may.
     */
    /** Declarations that one piece of source makes beside the one it is: the methods in the body of a sealed class. */
    private val after = mutableListOf<Decl>()
    private fun wordNames(offset: Int = 0) = peek(offset).kind in MEMBER_WORDS
    private fun memberName(): String = if (wordNames()) advance().also { mark(it.span, MarkKind.FUNCTION) }.text else expect(IDENT).text
    private val errors: MutableList<ParseError> = mutableListOf()

    companion object {
        private val RISING = setOf(BinaryOp.LT, BinaryOp.LEQ, BinaryOp.EQ)
        private val FALLING = setOf(BinaryOp.GT, BinaryOp.GEQ, BinaryOp.EQ)
        private val CHAINED = RISING + FALLING
        private val MEMBER_WORDS = nv.compiler.lexer.KEYWORDS.values.toSet() - setOf(TRUE, FALSE, NIL, SELF, SUPER)
        private val DECL_STARTERS = setOf(
            FN, CLASS, STRUCT, RECORD, INTERFACE, SEALED, ENUM, EXTEND,
            TYPE, LET, VAR, PUB, AT, WEAK, MODULE, IMPORT,
        )
    }

    // ── Cursor primitives ─────────────────────────────────────────────────

    private fun peek(offset: Int = 0): Token {
        val idx = pos + offset
        return if (idx < tokens.size) tokens[idx] else tokens.last() // last is EOF
    }

    private fun at(kind: TokenKind, offset: Int = 0): Boolean = peek(offset).kind == kind

    private fun advance(): Token {
        val t = peek()
        if (pos < tokens.size - 1) pos++
        return t
    }

    private fun expect(kind: TokenKind): Token {
        val t = peek()
        return if (t.kind == kind) {
            advance()
        } else {
            val expected = kind.name.lowercase().replace('_', ' ')
            errors += if (t.kind == EOF)
                ParseError.UnexpectedEof(expected, t.span)
            else
                ParseError.UnexpectedToken(t.kind, t.text, expected, t.span)
            Token(kind, "", SourceSpan.SYNTHETIC)
        }
    }

    private fun match(vararg kinds: TokenKind): Token? {
        return if (peek().kind in kinds) advance() else null
    }

    private fun expectNewline() {
        // Allow optional trailing semicolons or actual NEWLINEs
        if (at(SEMICOLON)) { advance() }
        else if (at(NEWLINE)) { advance() }
        else if (at(DEDENT) || at(EOF)) { /* acceptable */ }
        // The statement ended in a block, as `let x = match …` does: the block's last line was the statement's.
        else if (pos > 0 && tokens[pos - 1].kind == DEDENT) { /* acceptable */ }
        else if (pos > 0 && tokens[pos - 1].kind == NEWLINE && errors.isNotEmpty()) { /* recovery from an error on this line has already read past its end */ }
        else {
            errors += ParseError.UnexpectedToken(peek().kind, peek().text, "newline", peek().span)
        }
    }

    /**
     * Like [expectNewline] but skips the check when [expr] is a [BuilderCallExpr].
     * A builder block already consumed the line terminator (the NEWLINE before its INDENT),
     * so no additional newline token remains after the DEDENT.
     */
    private fun expectNewlineAfter(expr: Expr?) {
        if (expr is BuilderCallExpr) return
        // A block-form `spawn` used as a value has likewise consumed its lines.
        if (expr is SpawnExpr && expr.expr is LambdaExpr && expr.expr.body is BlockLambdaBody && expr.expr.params.isEmpty()) return
        expectNewline()
    }

    private fun expectIndent(context: String = "block") {
        if (!at(INDENT)) {
            errors += ParseError.InvalidIndent(context, peek().span)
            noBlockAt = pos
        } else {
            advance()
        }
    }

    /**
     * Where a block was expected and not found. The statements from there on belong to the
     * enclosing block, so the list that would have been the block is empty and closes nothing.
     */
    private var noBlockAt = -1

    private fun expectDedent() { if (pos == noBlockAt) noBlockAt = -1 else match(DEDENT) }

    private fun spanFrom(start: SourceSpan): SourceSpan {
        val end = if (pos > 0) tokens[pos - 1].span else peek().span
        return SourceSpan(start.start, end.end)
    }


    // ── Error recovery ────────────────────────────────────────────────────

    private fun syncToStmtBoundary() {
        while (!at(NEWLINE) && !at(DEDENT) && !at(EOF)) advance()
        if (at(NEWLINE)) advance()
    }

    private fun syncToDeclBoundary() {
        while (!at(EOF)) {
            val k = peek().kind
            // DEDENT is structural — stop without consuming it so the enclosing scope can terminate.
            if (k == DEDENT) break
            if (k == INDENT || k == NEWLINE) { advance(); continue }
            if (k in DECL_STARTERS) break
            advance()
        }
    }

    // ── Lambda lookahead helpers ──────────────────────────────────────────

    private fun findMatchingParen(fromPos: Int): Int {
        var depth = 0
        var i = fromPos
        while (i < tokens.size) {
            when (tokens[i].kind) {
                LPAREN -> depth++
                RPAREN -> {
                    depth--
                    if (depth == 0) return i
                }
                EOF -> return -1
                else -> {}
            }
            i++
        }
        return -1
    }

    private fun isLambdaStart(): Boolean {
        // Single param: IDENT ARROW
        if (at(IDENT) && at(ARROW, 1)) return true
        // Multi-param: ( ... ) ARROW
        if (at(LPAREN)) {
            val closeIdx = findMatchingParen(pos)
            if (closeIdx != -1 && closeIdx + 1 < tokens.size && tokens[closeIdx + 1].kind == ARROW) return true
        }
        return false
    }

    // ── Lookahead for if-expr vs if-stmt ─────────────────────────────────

    private fun hasInlineIfThen(): Boolean {
        var i = pos
        var depth = 0
        while (i < tokens.size) {
            when (tokens[i].kind) {
                THEN -> if (depth == 0) return true
                NEWLINE, INDENT, EOF -> return false
                LPAREN, LBRACE -> depth++
                RPAREN, RBRACE -> depth--
                // An interval may open with `]` and close with `[`: `if i ∈ [a, b[ then …`.
                LBRACKET -> if (tokens[i].rangeClose) depth-- else depth++
                RBRACKET -> if (tokens[i].rangeOpen) depth++ else depth--
                else -> {}
            }
            i++
        }
        return false
    }

    // ── Entry point ───────────────────────────────────────────────────────

    fun parse(): ParseResult {
        return try {
            val file = parseFile()
            if (errors.isEmpty()) ParseResult.Success(file)
            else reported().let { if (braces) ParseResult.Failure(it) else ParseResult.Recovered(file, it) }
        } catch (_: FatalParseError) {
            ParseResult.Failure(reported())
        }
    }

    /**
     * The errors worth showing: the first on each line, and where the tokens around it are another
     * language's way of writing something, a message that gives the Nordvest form instead.
     */
    private var braces = false

    private fun reported(): List<ParseError> {
        val indexOf = java.util.IdentityHashMap<SourceSpan, Int>()
        tokens.forEachIndexed { i, t -> indexOf[t.span] = i }
        val seen = HashSet<Int>()
        val out = mutableListOf<ParseError>()
        for (e in errors.sortedBy { it.span.start.offset }) {
            val i = indexOf[e.span]
            val line = if (e.span.start.line > 0) e.span.start.line else i?.let { tokens[it].span.start.line } ?: 0
            if (!seen.add(line)) continue
            val idiom = if (i != null && e !is ParseError.Idiom) (misplaced(i, e) ?: foreignIdiom(i, e.span)) else null
            out += idiom ?: e
            // Everything inside the braces was read as one line: nothing after this is worth saying.
            if (idiom?.code == "braces-for-block") { braces = true; break }
        }
        return out
    }

    /** The Nordvest form of what is written around token `i`, if it is a known habit from another language. */
    /**
     * A word of this language in a place that does not take it: a reserved word where a name is
     * wanted, or a contract clause that does not open a body. The parser's own message names the
     * token and not the reason.
     */
    private fun misplaced(i: Int, e: ParseError): ParseError.Idiom? {
        val u = e as? ParseError.UnexpectedToken ?: return null
        val t = tokens[i]
        var first = i
        while (first > 0 && tokens[first - 1].kind != NEWLINE && tokens[first - 1].kind != INDENT && tokens[first - 1].kind != DEDENT) first--
        val clauseWords = setOf("requires", "ensures", "example")
        return when {
            (u.expected == "ident" || (u.expected == "type" && tokens.getOrNull(i + 1)?.kind == COLON)) && t.kind != IDENT && t.text.isNotEmpty() && t.text.all { it.isLetter() } ->
                ParseError.Idiom("reserved-word", "`${t.text}` is a word of the language and cannot be used as a name here; choose another name (a method or a property of a type may have it, and is used after a `.`)", e.span)
            u.expected == "class member" && t.kind == IDENT && t.text in clauseWords ->
                ParseError.Idiom("contract-misplaced", "the body of a class takes `requires` (what its constructor needs of its arguments) and `invariant` " +
                    "(what holds of its fields); `${t.text}` goes at the top of the body of a method, a property or a subscript", e.span)
            u.expected == "newline" && i == first + 1 && tokens[first].kind == IDENT && tokens[first].text in clauseWords ->
                ParseError.Idiom("contract-misplaced", "`${tokens[first].text}` is a clause only at the top of a body, before its first statement: " +
                    "move it up, or write `assert` for a condition that holds at this point", e.span)
            else -> null
        }
    }

    private fun foreignIdiom(i: Int, at: SourceSpan): ParseError.Idiom? {
        fun kind(j: Int) = tokens.getOrNull(j)?.kind
        fun text(j: Int) = tokens.getOrNull(j)?.text
        fun idiom(code: String, message: String, fix: nv.compiler.Suggestion? = null) = ParseError.Idiom(code, message, at, fix)
        /** Replace tokens [from]..[to] with [with]. */
        fun rewrite(title: String, from: Int, to: Int, with: String) =
            nv.compiler.Suggestion(title, SourceSpan(tokens[from].span.start, tokens[to].span.end), with)
        /** Remove token [j] and the space after it. */
        fun drop(title: String, j: Int) = nv.compiler.Suggestion(title, SourceSpan(tokens[j].span.start, tokens[j + 1].span.start), "")
        /**
         * True when tokens [l] and [r] are each a whole operand: a name or a number, with something
         * before [l] that starts an expression and something after [r] that ends one. Only then
         * can the two be moved about without changing what the rest of the line means.
         */
        fun operands(l: Int, r: Int) = kind(l) in setOf(IDENT, INT_LIT) && kind(r) in setOf(IDENT, INT_LIT) &&
            kind(l - 1) in setOf(LPAREN, COMMA, ASSIGN, ARROW, RETURN, IF, WHILE, IN, ELEM_OF, AND, OR, NOT, COLON, NEWLINE, INDENT) &&
            kind(r + 1) in setOf(RPAREN, COMMA, NEWLINE, AND, OR, THEN, COLON, EOF, DEDENT)
        val t = tokens[i]
        var first = i
        while (first > 0 && tokens[first - 1].kind != NEWLINE && tokens[first - 1].kind != INDENT && tokens[first - 1].kind != DEDENT) first--
        var end = i
        while (end < tokens.size - 1 && tokens[end].kind != NEWLINE && tokens[end].kind != EOF) end++
        val lineKinds = (first until end).map { tokens[it].kind }
        val opener = lineKinds.firstOrNull { it != PUB && it != DOC_COMMENT }
        // `f(x →` with statements on the lines below, inside the brackets: the lambda of several statements of other languages.
        val arrow = (first until i).lastOrNull { kind(it) == ARROW && kind(it - 1) in setOf(IDENT, RPAREN) && tokens[it + 1].span.start.line > tokens[it].span.start.line }
        val inBrackets = arrow != null && (first until arrow).count { kind(it) == LPAREN } > (first until arrow).count { kind(it) == RPAREN } &&
            (first until arrow).none { kind(it) == LBRACE }
        return when {
            // `weak` says of a field that it is a way back; memory is collected, so nothing else needs the word.
            (kind(first) == WEAK || text(first) == "unowned") && kind(first + 1) in setOf(LET, VAR) ->
                idiom("weak-field", "`weak` marks a field in the body of a class as a way back to what the object belongs to, which is no part of its value " +
                    "(it is not shown, compared or hashed with it). A variable needs no such word, and there is no `unowned`: memory is collected, cycles and all")
            // `sleep(1500ms)`: a time with its unit, which is written in one place only.
            t.kind == IDENT && t.text in setOf("ms", "s", "m", "h") && kind(i - 1) == INT_LIT && tokens[i - 1].span.end == t.span.start ->
                idiom("duration-unit", "a time with its unit, `${text(i - 1)}${t.text}`, is written only after `after` in a `select`. Anywhere else a time is a number, " +
                    "and the function says the unit in its name or its doc comment: `sleepMs(1500)`")
            inBrackets && t.span.start.line > tokens[arrow!!].span.start.line ->
                idiom("lambda-block", "a lambda inside the brackets of a call is one expression. One of several statements stands after the brackets, in braces, " +
                    "with its statements on the lines below: `xs.forEach { x →`, the lines indented, and `}` under them")
            // `class Square(side: float) : Rect(side, side)`: the call of a superclass's constructor in other languages.
            t.kind == LPAREN && kind(i - 1) == IDENT && opener in setOf(CLASS, STRUCT, RECORD) &&
                (first until i - 1).any { kind(it) == COLON && kind(it - 1) in setOf(RPAREN, IDENT, GT) } ->
                idiom("superclass-arguments", "a superclass is named without arguments: its constructor is given the parameters of this class that have the same names, " +
                    "so write `class Square(w: float, h: float) : Rect` for a `class Rect(w: float, h: float)`")
            kind(i - 1) == QUEST && (i until end).any { tokens[it].kind == COLON } ->
                idiom("no-ternary", "there is no `c ? a : b`; write `if c then a else b`")
            t.kind == DOT && (kind(i + 1) == DOT || kind(i - 1) == DOT) -> {
                val d = if (kind(i + 1) == DOT) i else i - 1          // the first of the two dots
                val open = kind(d + 2) == LT
                val hi = if (open) d + 3 else d + 2
                val fix = if (operands(d - 1, hi))
                    rewrite("write the interval", d - 1, hi, "[${text(d - 1)}, ${text(hi)}" + if (open) "[" else "]") else null
                idiom("no-dot-range", "there is no `..`; a range is an interval: `[a, b]` includes b, `[a, b[` leaves it out, as in `for i in [0, n[`", fix)
            }
            // `pair.0`, `p.1`: the element of a tuple by its number, as in Rust and Swift.
            t.kind == DOT && kind(i - 1) in setOf(IDENT, RPAREN) && kind(i + 1) == INT_LIT ->
                idiom("no-tuple-index", "a tuple has no `.${text(i + 1)}`: take it apart by name, as in `let (a, b) = pair`, `for (a, b) in pairs`, or `(a, b) → …` for a lambda's parameter")
            t.kind == IDENT && t.text == "async" ->
                idiom("no-async", "there is no `async`: every function is ordinary and a waiting call blocks its task. Remove `async`; run something concurrently with `spawn f()`, which gives a `Task<T>`",
                    drop("remove `async`", i))
            kind(i - 1) == IDENT && text(i - 1) == "await" ->
                idiom("no-await", "there is no `await`: call the function directly. For a `Task<T>` from `spawn`, write `task.wait()`", drop("remove `await`", i - 1))
            kind(i - 1) == IDENT && text(i - 1) == "go" && t.kind == IDENT ->
                idiom("no-go", "there is no `go`; write `spawn f()`, which gives a `Task<T>`", rewrite("write `spawn`", i - 1, i - 1, "spawn"))
            t.kind == IDENT && t.text == "and" -> idiom("word-operator", "there is no `and`; write `∧` or `&&`", rewrite("write `&&`", i, i, "&&"))
            t.kind == IDENT && t.text == "or" -> idiom("word-operator", "there is no `or`; write `∨` or `||`", rewrite("write `||`", i, i, "||"))
            t.kind == IDENT && t.text == "not" -> idiom("word-operator", "there is no `not`; write `¬x` or `!x`")
            t.kind == IDENT && t.text in setOf("def", "func", "function", "fun") && kind(i + 1) == IDENT ->
                idiom("fn-keyword", "a function is declared with `fn`: `fn name(x: int) → int`", rewrite("write `fn`", i, i, "fn"))
            kind(i - 1) == IDENT && text(i - 1) == "elif" && first == i - 1 ->
                idiom("no-elif", "there is no `elif`; write `else if`", rewrite("write `else if`", i - 1, i - 1, "else if"))
            t.kind == IDENT && t.text == "elif" -> idiom("no-elif", "there is no `elif`; write `else if`", rewrite("write `else if`", i, i, "else if"))
            kind(i - 1) == LET && t.kind == IDENT && t.text == "mut" ->
                idiom("no-let-mut", "there is no `let mut`; a variable that changes is `var x = …`", rewrite("write `var`", i - 1, i, "var"))
            kind(i - 2) == LET && kind(i - 1) == IDENT && text(i - 1) == "mut" ->
                idiom("no-let-mut", "there is no `let mut`; a variable that changes is `var x = …`", rewrite("write `var`", i - 2, i - 1, "var"))
            t.kind == IDENT && t.text in setOf("const", "val", "final", "auto") && kind(i + 1) == IDENT ->
                idiom("no-const", "there is no `${t.text}`; write `let x = …` for a value and `var x = …` for a variable", rewrite("write `let`", i, i, "let"))
            kind(i - 1) == IDENT && text(i - 1) in setOf("const", "val", "final", "auto") && t.kind == IDENT && first == i - 1 ->
                idiom("no-const", "there is no `${text(i - 1)}`; write `let x = …` for a value and `var x = …` for a variable", rewrite("write `let`", i - 1, i - 1, "let"))
            t.kind == STAR && kind(i - 1) == STAR -> idiom("no-double-star", "there is no `**`; exponentiation is `^`", rewrite("write `^`", i - 1, i, "^"))
            kind(i - 1) == PLUS && kind(i - 2) == PLUS -> idiom("no-increment", "there is no `++`; write `x += 1`", rewrite("write `+= 1`", i - 2, i - 1, " += 1"))
            t.kind == PLUS && kind(i - 1) == PLUS && kind(i + 1) == NEWLINE ->
                idiom("no-increment", "there is no `++`; write `x += 1`", rewrite("write `+= 1`", i - 1, i, " += 1"))
            kind(i - 1) == MINUS && kind(i - 2) == MINUS && t.kind == NEWLINE ->
                idiom("no-increment", "there is no `--`; write `x -= 1`", rewrite("write `-= 1`", i - 2, i - 1, " -= 1"))
            t.kind == COLON && kind(i + 1) == NEWLINE && opener in setOf(IF, ELSE, WHILE, FOR, FN, CLASS, STRUCT, TRY) ->
                idiom("colon-after-header", "no `:` at the end of this line; the block is the indented lines that follow", rewrite("remove `:`", i, i, ""))
            t.kind == LBRACE && opener in setOf(IF, ELSE, WHILE, FOR, FN, CLASS, STRUCT, MATCH, TRY, ENUM, INTERFACE) ->
                idiom("braces-for-block", "blocks are not written with `{` and `}`; a block is the indented lines under its first line")
            t.kind == RBRACE && first == i ->
                idiom("braces-for-block", "blocks are not written with `{` and `}`; a block ends where its indentation ends")
            t.kind == ARROW && opener == FN && lineKinds.count { it == ARROW } >= 2 ->
                idiom("body-on-fn-line", "a function's body goes on the next line, indented: `fn f() → T` and under it `→ expr`")
            else -> null
        }
    }

    private class FatalParseError : Exception()

    private val NO_TRY_CATCH = "there is no `try` / `catch`: a call that can fail gives a `Result`; take it apart with `match f()` and the arms " +
        "`Ok(v):` and `Err(e):`, or pass a failure to the caller with `f()?`. What must run on the way out goes in `defer`"

    private fun parseFile(): SourceFile {
        val start = peek().span
        // Skip leading newlines
        while (at(NEWLINE)) advance()
        // A doc comment in front of `module` or `import` describes the file.
        var fileDoc: String? = null
        if (at(DOC_COMMENT)) {
            var i = 1
            while (at(NEWLINE, i)) i++
            if (at(MODULE, i) || at(IMPORT, i)) { fileDoc = advance().text; while (at(NEWLINE)) advance() }
        }
        val module = if (at(MODULE)) parseModuleDecl() else null
        while (at(NEWLINE)) advance()
        val imports = mutableListOf<ImportDecl>()
        while (at(IMPORT)) {
            imports += parseImportDecl()
            while (at(NEWLINE)) advance()
        }
        val decls = mutableListOf<Decl>()
        while (!at(EOF)) {
            while (at(NEWLINE) || at(DEDENT)) advance()
            if (at(EOF)) break
            val before = pos
            if (at(FORALL) || at(EXISTS) || quantifierWord() == QuantifierOp.FORALL || quantifierWord() == QuantifierOp.EXISTS) {
                val from = peek().span
                val claim = parseExpr()
                if (!at(EOF)) expectNewline()
                decls += LawDecl(spanFrom(from), claim)
                continue
            }
            val decl = tryParseTopLevelDecl()
            if (decl != null) { decls += decl; decls += after; after.clear() }
            else {
                errors += ParseError.UnexpectedToken(peek().kind, peek().text, "declaration", peek().span)
                syncToDeclBoundary()
                if (pos == before && !at(EOF)) advance()      // always make progress
            }
        }
        return SourceFile(spanFrom(start), sourcePath, module, imports, decls, fileDoc)
    }

    private fun parseModuleDecl(): ModuleDecl {
        val start = peek().span
        expect(MODULE)
        val name = parseQualifiedName()
        expectNewline()
        return ModuleDecl(spanFrom(start), name)
    }

    private fun parseImportDecl(): ImportDecl {
        val start = peek().span
        expect(IMPORT)
        val isPub = match(PUB) != null
        val name = parseQualifiedName()
        val alias = if (match(AS) != null) expect(IDENT).text else null
        expectNewline()
        return ImportDecl(spanFrom(start), isPub, name, alias)
    }

    // ── Top-level declarations ─────────────────────────────────────────────

    private fun tryParseTopLevelDecl(): Decl? {
        // Collect doc comment
        var doc: String? = null
        if (at(DOC_COMMENT)) {
            doc = advance().text
            while (at(NEWLINE)) advance()
        }

        // Collect annotations
        val annotations = mutableListOf<Annotation>()
        while (at(AT)) {
            // @if / @else must be detected before parseAnnotation() consumes their args
            if (at(IF, 1)) {
                val atSpan = peek().span
                advance() // consume @
                advance() // consume if
                return parseConditionalCompilationBlock(atSpan)
            }
            val ann = parseAnnotation()
            annotations += ann
            while (at(NEWLINE)) advance()
        }

        return tryParseDecl(doc, annotations)
    }

    private fun tryParseDecl(docComment: String?, annotations: List<Annotation>): Decl? {
        val vis = parseVisibility()
        // `pure fn`: no effect on the world outside what it is given. A word only here.
        if (at(IDENT) && peek().text == "pure" && at(FN, 1)) {
            val t = word()
            return parseFunctionOrPropertyOrSubscriptDecl(docComment, annotations + Annotation(t.span, "pure", emptyList()), vis)
        }

        return when {
            at(FN) -> parseFunctionOrPropertyOrSubscriptDecl(docComment, annotations, vis)
            at(CLASS) -> parseClassDecl(docComment, annotations, vis)
            at(STRUCT) -> parseStructDecl(docComment, annotations, vis)
            at(RECORD) -> parseRecordDecl(docComment, annotations, vis)
            at(INTERFACE) -> parseInterfaceDecl(docComment, annotations, vis)
            at(SEALED) -> parseSealedClassDecl(docComment, annotations, vis)
            at(ENUM) -> parseEnumDecl(docComment, annotations, vis)
            at(EXTEND) -> parseExtendDecl()
            at(TYPE) -> parseTypeAliasDecl(annotations, vis)
            at(LET) -> parseLetDecl(annotations, vis)
            at(VAR) -> parseVarDecl(annotations, vis)
            at(AT) -> {
                val ann = parseAnnotation()
                val moreAnnotations = annotations + ann
                while (at(NEWLINE)) advance()
                tryParseDecl(docComment, moreAnnotations)
            }
            else -> null
        }
    }

    private fun parseVisibility(): Visibility {
        return when {
            at(PUB) && at(LPAREN, 1) -> {
                // pub(pkg)
                advance() // pub
                advance() // (
                expect(PKG)
                expect(RPAREN)
                Visibility.PACKAGE
            }
            at(PUB) -> {
                advance()
                Visibility.PUBLIC
            }
            else -> Visibility.FILE_PRIVATE
        }
    }

    // ── Annotation parsing ─────────────────────────────────────────────────

    private fun parseAnnotation(): Annotation {
        val start = peek().span
        expect(AT)
        val name = when {
            at(IDENT) -> advance().text
            at(IF) -> { advance(); "if" }
            at(ELSE) -> { advance(); "else" }
            else -> expect(IDENT).text
        }
        val args = mutableListOf<AnnotationArg>()
        if (match(LPAREN) != null) {
            if (!at(RPAREN)) {
                args += parseAnnotationArg()
                while (match(COMMA) != null) {
                    if (at(RPAREN)) break
                    args += parseAnnotationArg()
                }
            }
            expect(RPAREN)
        }
        val span = spanFrom(start)
        // An annotation nothing knows would do nothing and say nothing: a misspelt @test is a test that never runs.
        if (name == "config" || name == "env") {
            errors += ParseError.Idiom("unknown-annotation", "there is no @$name: the options of a program are a `Settings` of std.toml, whose defaults are a TOML text " +
                "and which a file, the environment (`settings.env(\"APP_\")`) and the command line may each say otherwise; `nv api toml Settings` shows it", span)
        } else if (name !in ANNOTATIONS) {
            val near = ANNOTATIONS.keys.filter { it != "gpu" && it != "CLayout" }.minByOrNull { distance(it.lowercase(), name.lowercase()) }
                ?.takeIf { distance(it.lowercase(), name.lowercase()) <= minOf(2, name.length - 1) }
            errors += ParseError.Idiom("unknown-annotation", "there is no @$name" + (if (near != null) "; did you mean @$near?" else ".") +
                " The annotations are " + ANNOTATIONS.keys.filter { it != "gpu" && it != "CLayout" }.joinToString(", ") { "@$it" },
                span, near?.let { nv.compiler.Suggestion("write @$it", SourceSpan(start.start, start.start.let { s -> s.copy(col = s.col + 1 + name.length, offset = s.offset + 1 + name.length) }), "@$it") })
        } else ANNOTATIONS[name]?.let { words ->
            args.firstOrNull { it.name != null && it.name !in words }?.let { a ->
                errors += ParseError.Idiom("unknown-annotation", "@$name has no argument '${a.name}'" +
                    (if (words.isEmpty()) "" else "; it takes " + words.filter { it != "cxx" }.joinToString(" and ") { "`$it:`" }), a.span)
            }
        }
        return Annotation(span, name, args)
    }

    /** Edit distance, for "did you mean". */
    private fun distance(a: String, b: String): Int {
        var row = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val next = IntArray(b.length + 1); next[0] = i
            for (j in 1..b.length) next[j] = minOf(row[j] + 1, next[j - 1] + 1, row[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            row = next
        }
        return row[b.length]
    }

    private fun parseAnnotationArg(): AnnotationArg {
        val start = peek().span
        // Named: ident: value — also allow keywords like 'fn', 'lib', 'cxx', etc. as arg names
        val isKeywordArgName = at(COLON, 1) && peek().kind != IDENT
        if ((at(IDENT) || isKeywordArgName) && at(COLON, 1)) {
            val name = advance().text
            advance() // colon
            val value = parseAnnotationArgValue()
            return AnnotationArg(name, value, spanFrom(start))
        }
        val value = parseAnnotationArgValue()
        return AnnotationArg(null, value, spanFrom(start))
    }

    private fun parseAnnotationArgValue(): AnnotationArgValue {
        val start = peek().span
        return when {
            at(STR_START) -> {
                val str = parseInterpolatedString()
                val text = (str as? InterpolatedStringExpr)?.parts
                    ?.filterIsInstance<StringTextPart>()
                    ?.joinToString("") { it.text } ?: ""
                AnnotationStrValue(spanFrom(start), text)
            }
            at(TRUE) -> { advance(); AnnotationBoolValue(spanFrom(start), true) }
            at(FALSE) -> { advance(); AnnotationBoolValue(spanFrom(start), false) }
            at(INT_LIT) -> { val t = advance(); AnnotationIntValue(spanFrom(start), t.text) }
            at(IDENT) -> {
                val parts = mutableListOf(advance().text)
                while (at(DOT) && at(IDENT, 1)) {
                    advance() // dot
                    parts += advance().text
                }
                val qn = QualifiedName(spanFrom(start), parts)
                AnnotationIdentValue(spanFrom(start), qn)
            }
            else -> {
                errors += ParseError.UnexpectedToken(peek().kind, peek().text, "annotation argument value", peek().span)
                AnnotationStrValue(spanFrom(start), "")
            }
        }
    }

    // ── Operator name helper ───────────────────────────────────────────────

    /**
     * If the current token is a binary operator symbol (+, -, *, /, ÷, %, ^, ==, !=, <, >, <=, >=, &, |),
     * consume it and return the symbol string.  Otherwise return null.
     * Used to allow operator overloading declarations: fn +(other: T) → T
     */
    private fun tryParseOperatorName(): String? {
        val sym = when {
            at(PLUS)  -> "+"
            at(MINUS) -> "-"
            at(STAR)  -> "*"
            at(SLASH) -> "/"
            at(INT_DIV) -> "÷"
            at(MOD)   -> "%"
            at(POWER) -> "^"
            at(EQ)    -> "=="
            at(NEQ)   -> "!="
            at(LT)    -> "<"
            at(GT)    -> ">"
            at(LEQ)   -> "<="
            at(GEQ)   -> ">="
            at(AMP)     -> "&"
            at(PIPE)    -> "|"
            at(XOR_OP)  -> "⊕"
            else        -> null
        } ?: return null
        advance()
        return sym
    }

    // ── Function / property / subscript dispatch ───────────────────────────

    private fun parseFunctionOrPropertyOrSubscriptDecl(
        docComment: String?,
        annotations: List<Annotation>,
        vis: Visibility,
        member: Boolean = false,
    ): Decl {
        val start = peek().span
        expect(FN)

        // Subscript: fn [](…) or fn []=(…)
        if (at(LBRACKET)) {
            return parseSubscriptBody(start, annotations, vis)
        }

        // Operator overloading: fn +(other: T) → T  inside class/struct body
        val name = tryParseOperatorName() ?: if (member && wordNames() && peek(1).kind in setOf(LPAREN, ARROW, LT)) memberName() else declared(MarkKind.FUNCTION)
        val typeParams = if (at(LT)) parseTypeParams() else emptyList()

        return when {
            // Computed property: fn name → Type
            at(ARROW) -> parseComputedPropertyBody(start, annotations, vis, name)
            // Function: fn name(...)
            at(LPAREN) -> parseFunctionBody(start, docComment, annotations, vis, name, typeParams)
            // No parens and no arrow - treat as function signature with empty params (interface member)
            else -> parseFunctionBody(start, docComment, annotations, vis, name, typeParams)
        }
    }

    private fun parseFunctionBody(
        start: SourceSpan,
        docComment: String?,
        annotations: List<Annotation>,
        vis: Visibility,
        name: String,
        typeParams: List<TypeParam>,
    ): Decl {
        val params = if (at(LPAREN)) {
            advance() // (
            val ps = if (!at(RPAREN)) parseParamList() else emptyList()
            expect(RPAREN)
            ps
        } else emptyList()

        // Accept both orderings: "→ T throws E" and "throws E → T"
        var returnType: TypeNode? = null
        var throwsType: TypeNode? = null
        if (at(THROWS)) { advance(); throwsType = parseType() }
        if (at(ARROW)) { advance(); returnType = parseType() }
        if (at(THROWS) && throwsType == null) { advance(); throwsType = parseType() }

        // Consume the trailing newline (present on both signatures and functions with bodies)
        if (at(NEWLINE) || at(SEMICOLON)) expectNewline()
        else if (!at(EOF) && !at(INDENT)) {
            // unexpected token after fn params - treat as signature
            return FunctionSignatureDecl(spanFrom(start), annotations, vis, name, typeParams, params, returnType, throwsType)
        }

        // If INDENT follows, there is a body; otherwise it's a bare signature (e.g. interface member)
        if (!at(INDENT)) {
            return FunctionSignatureDecl(spanFrom(start), annotations, vis, name, typeParams, params, returnType, throwsType)
        }
        expectIndent("fn $name")
        val (requires, ensures, examples) = parseClauses()
        // Clauses and nothing else: a declaration without a body (`@extern`, an interface method) that states its contract.
        if ((at(DEDENT) || at(EOF)) && requires.size + ensures.size + examples.size > 0) {
            expectDedent()
            return FunctionSignatureDecl(spanFrom(start), annotations, vis, name, typeParams, params, returnType, throwsType, requires, ensures, examples)
        }
        val body = parseStmtList()
        expectDedent()

        return FunctionDecl(spanFrom(start), docComment, annotations, vis, name, typeParams, params, returnType, throwsType, body, requires, ensures, examples)
    }

    /** The `requires`, `ensures` and `example` lines that open a body: of a function, a computed property, a subscript or a setter. */
    private fun parseClauses(): Triple<List<Contract>, List<Contract>, List<Example>> {
        val requires = mutableListOf<Contract>()
        val ensures = mutableListOf<Contract>()
        val examples = mutableListOf<Example>()
        while (atClause(FUNCTION_CLAUSES)) {
            val from = peek().span
            val word = word().text
            if (word == "example" && at(NEWLINE)) {
                // The block form: statements, and the last line is the condition.
                expectNewline()
                expectIndent("example")
                val stmts = parseStmtList()
                expectDedent()
                val last = stmts.lastOrNull()
                if (last is ExprStmt) examples += Example(spanFrom(from), stmts.dropLast(1), last.expr)
                else errors += ParseError.Idiom("example-without-condition", "the last line of an `example` block is the condition it states, such as `f(2) == 4`", last?.span ?: from)
                continue
            }
            val condition = parseExpr()
            when (word) {
                "requires" -> requires += Contract(spanFrom(from), condition)
                "ensures" -> ensures += Contract(spanFrom(from), condition)
                else -> examples += Example(spanFrom(from), emptyList(), condition)
            }
            if (!at(DEDENT) && !at(EOF)) expectNewline()
        }
        return Triple(requires, ensures, examples)
    }

    private val FUNCTION_CLAUSES = setOf("requires", "ensures", "example")
    private val LOOP_CLAUSES = setOf("invariant", "decreases")

    /**
     * `requires`, `ensures` and `example` are words only at the top of a function body, `invariant`
     * and `decreases` only at the top of a loop body, and only when a condition follows: a
     * variable of any of these names can still be assigned to or have a member taken.
     */
    private fun atClause(words: Set<String>): Boolean {
        if (!at(IDENT) || peek().text !in words) return false
        if (peek().text == "example" && at(NEWLINE, 1) && at(INDENT, 2)) return true
        return peek(1).kind !in setOf(
            ASSIGN, PLUS_ASSIGN, MINUS_ASSIGN, STAR_ASSIGN, SLASH_ASSIGN, INT_DIV_ASSIGN, MOD_ASSIGN, AMP_ASSIGN, PIPE_ASSIGN, XOR_ASSIGN, LSHIFT_ASSIGN, RSHIFT_ASSIGN,
            DOT, COLON, COMMA, NEWLINE, DEDENT, EOF,
        )
    }

    /** The `invariant` and `decreases` lines that open a loop body. */
    private fun parseLoopClauses(): Pair<List<Contract>, Contract?> {
        val invariants = mutableListOf<Contract>()
        var decreases: Contract? = null
        while (atClause(LOOP_CLAUSES)) {
            val from = peek().span
            val word = word().text
            val e = parseExpr()
            if (word == "invariant") invariants += Contract(spanFrom(from), e)
            else if (decreases == null) decreases = Contract(spanFrom(from), e)
            else errors += ParseError.Idiom("syntax", "a loop has one `decreases` clause", from)
            if (!at(DEDENT) && !at(EOF)) expectNewline()
        }
        return invariants to decreases
    }

    /**
     * `assert p` is a statement when a condition follows the word. `assert(p)` and
     * `assert(p, "why")` with nothing after the `)` stay calls of the library function.
     */
    private fun atAssert(): Boolean {
        if (!at(IDENT) || peek().text != "assert") return false
        if (at(LPAREN, 1)) {
            val close = findMatchingParen(pos + 1)
            return close != -1 && tokens[close + 1].kind !in setOf(NEWLINE, DEDENT, EOF, SEMICOLON)
        }
        return peek(1).kind !in setOf(
            ASSIGN, PLUS_ASSIGN, MINUS_ASSIGN, STAR_ASSIGN, SLASH_ASSIGN, INT_DIV_ASSIGN, MOD_ASSIGN, AMP_ASSIGN, PIPE_ASSIGN, XOR_ASSIGN, LSHIFT_ASSIGN, RSHIFT_ASSIGN,
            DOT, COLON, COMMA, NEWLINE, DEDENT, EOF, LBRACKET,
        )
    }

    private fun parseComputedPropertyBody(
        start: SourceSpan,
        annotations: List<Annotation>,
        vis: Visibility,
        name: String,
    ): Decl {
        expect(ARROW)
        val returnType = parseType()
        expectNewline()
        expectIndent("computed property $name")

        val getter: List<Stmt>
        val setter: SetterBlock?
        val clauses: Triple<List<Contract>, List<Contract>, List<Example>>

        // `get` and `set` are words only here: a `get` alone on its line opens the getter block.
        if (at(IDENT) && peek().text == "get" && at(NEWLINE, 1)) {
            // Explicit get/set blocks
            word() // get
            expectNewline()
            expectIndent("get")
            clauses = parseClauses()
            getter = parseStmtList()
            expectDedent()
            setter = if (at(IDENT) && peek().text == "set" && at(LPAREN, 1)) {
                val setStart = peek().span
                word() // set
                expect(LPAREN)
                val paramName = expect(IDENT).text
                expect(RPAREN)
                expectNewline()
                expectIndent("set")
                val (setRequires, setEnsures, setExamples) = parseClauses()
                setExamples.firstOrNull()?.let { errors += ParseError.Idiom("contract-misplaced", "a setter takes `requires` and `ensures`; an `example` of the property goes at the top of its `get` block", it.span) }
                val setBody = parseStmtList()
                expectDedent()
                SetterBlock(spanFrom(setStart), paramName, setBody, setRequires, setEnsures)
            } else null
        } else {
            // Implicit getter (body is the getter)
            clauses = parseClauses()
            getter = parseStmtList()
            setter = null
        }

        expectDedent()
        return ComputedPropertyDecl(spanFrom(start), annotations, vis, name, returnType, getter, setter, clauses.first, clauses.second, clauses.third)
    }

    private fun parseSubscriptBody(
        start: SourceSpan,
        annotations: List<Annotation>,
        vis: Visibility,
    ): Decl {
        // Getter: fn [](index, …) → T.  Setter: fn []=(index, …, value: T), the last parameter being the value.
        expect(LBRACKET)
        expect(RBRACKET)
        val isSetter = match(ASSIGN) != null
        expect(LPAREN)
        val all = if (at(RPAREN)) emptyList() else parseParamList()
        expect(RPAREN)
        if (all.size < (if (isSetter) 2 else 1)) {
            val what = if (isSetter) "an index and the value: fn []=(i: int, value: T)" else "an index: fn [](i: int) → T"
            errors += ParseError.UnexpectedToken(RPAREN, ")", what, spanFrom(start))
        }
        val setterValueParam: Param? = if (isSetter) all.lastOrNull() else null
        val params = if (isSetter) all.dropLast(1) else all

        val returnType = if (!isSetter && at(ARROW)) {
            advance()
            parseType()
        } else null

        expectNewline()
        expectIndent("subscript")
        val (requires, ensures, examples) = parseClauses()
        val body = parseStmtList()
        expectDedent()

        return SubscriptDecl(spanFrom(start), annotations, vis, params, returnType, isSetter, setterValueParam, body, requires, ensures, examples)
    }

    // ── Class member parsing ───────────────────────────────────────────────

    private fun parseClassMembers(): List<Decl> {
        val members = mutableListOf<Decl>()
        while (!at(DEDENT) && !at(EOF)) {
            while (at(NEWLINE)) advance()
            if (at(DEDENT) || at(EOF)) break
            val before = pos
            val member = tryParseClassMember()
            if (member != null) {
                members += member
            } else {
                if (at(NEWLINE)) { advance(); continue }
                if (at(DEDENT) || at(EOF)) break
                errors += ParseError.UnexpectedToken(peek().kind, peek().text, "class member", peek().span)
                syncToDeclBoundary()
            }
            // What could not be read is passed by, with the block under it: never loop without consuming input.
            if (pos == before) { advance(); skipDamage() }
        }
        return members
    }

    private fun tryParseClassMember(): Decl? {
        if (atClause(setOf("invariant", "requires"))) {
            val from = peek().span
            val word = word().text
            val condition = parseExpr()
            if (!at(DEDENT) && !at(EOF)) expectNewline()
            // `requires p` in the body of a class is the precondition of its constructor.
            return if (word == "requires") RequiresDecl(spanFrom(from), condition) else InvariantDecl(spanFrom(from), condition)
        }
        var doc: String? = null
        if (at(DOC_COMMENT)) { doc = advance().text; while (at(NEWLINE)) advance() }

        val annotations = mutableListOf<Annotation>()
        while (at(AT)) {
            annotations += parseAnnotation()
            while (at(NEWLINE)) advance()
        }

        val vis = parseVisibility()

        // `pure fn`, `static fn`, `override fn`: each is a word only in front of `fn`, so it stays
        // usable as a name elsewhere. They reach the tree as annotations.
        while (at(IDENT) && peek().text in FN_MODIFIERS && (at(FN, 1) || (at(IDENT, 1) && peek(1).text in FN_MODIFIERS))) {
            val t = word()
            annotations += Annotation(t.span, t.text, emptyList())
        }

        // `model → T` followed by an indented body: what the object is, for its contracts. `model`
        // is a word only at the start of such a line. It reaches the tree as a computed property.
        if (at(IDENT) && peek().text == "model" && at(ARROW, 1)) {
            val t = word()
            return parseComputedPropertyBody(t.span, annotations + Annotation(t.span, "model", emptyList()), Visibility.PUBLIC, "model")
        }

        return when {
            at(FN) -> parseFunctionOrPropertyOrSubscriptDecl(doc, annotations, vis, member = true)
            at(INIT) -> parseInitBlock()
            at(TYPE) -> parseAssocTypeDecl()
            at(LET) || (at(WEAK) && at(LET, 1)) -> parseFieldDecl(annotations, vis, isMutable = false)
            at(VAR) || (at(WEAK) && at(VAR, 1)) -> parseFieldDecl(annotations, vis, isMutable = true)
            at(NEWLINE) -> { advance(); null }
            else -> null
        }
    }

    private fun parseInitBlock(): Decl {
        val start = peek().span
        expect(INIT)
        expectNewline()
        expectIndent("init")
        val body = parseStmtList()
        expectDedent()
        return InitBlock(spanFrom(start), body)
    }

    private fun parseAssocTypeDecl(): Decl {
        val start = peek().span
        expect(TYPE)
        val name = declared(MarkKind.TYPE)
        val bound = if (at(COLON)) {
            advance()
            parseType()
        } else null
        expectNewline()
        return AssocTypeDecl(spanFrom(start), name, bound)
    }

    private fun parseFieldDecl(annotations: List<Annotation>, vis: Visibility, isMutable: Boolean): Decl {
        val start = peek().span
        val isWeak = match(WEAK) != null
        advance() // let or var
        val name = expect(IDENT).text
        // `let total = 0` in a type's body: the habit of a variable, whose type is read from its value.
        // The field is kept, as an `any`, so that the type it is in is still the type the rest of the file means.
        if (at(ASSIGN)) {
            errors += ParseError.Idiom("field-type", "a field states its type, which is part of what the type declares: " +
                "write `${if (isMutable) "var" else "let"} $name: T = …`, with the type of the value for T", peek().span)
            val at = advance().span
            val value = parseExpr()
            expectNewline()
            return FieldDecl(spanFrom(start), annotations, vis, isWeak, isMutable, name, NamedTypeNode(at, QualifiedName(at, listOf("any")), emptyList()), value)
        }
        expect(COLON)
        val type = parseType()
        val init = if (match(ASSIGN) != null) parseExpr() else null
        expectNewline()
        return FieldDecl(spanFrom(start), annotations, vis, isWeak, isMutable, name, type, init)
    }

    // ── Class/Struct/Record/Interface/Sealed/Enum declarations ────────────

    private fun parseClassDecl(docComment: String?, annotations: List<Annotation>, vis: Visibility): Decl {
        val start = peek().span
        expect(CLASS)
        val name = declared(MarkKind.TYPE)
        val typeParams = if (at(LT)) parseTypeParams() else emptyList()
        val ctorParams = if (at(LPAREN)) {
            advance()
            val ps = if (!at(RPAREN)) parseConstructorParamList() else emptyList()
            expect(RPAREN)
            ps
        } else emptyList()
        val superTypes = mutableListOf<TypeNode>()
        val delegations = mutableListOf<Pair<TypeNode, Expr>>()
        if (at(COLON)) {
            advance()
            val firstType = parseNamedType()
            superTypes += firstType
            if (at(BY)) {
                advance()
                delegations += firstType to parseExpr()
            }
            while (match(COMMA) != null) {
                val t = parseNamedType()
                superTypes += t
                if (at(BY)) {
                    advance()
                    delegations += t to parseExpr()
                }
            }
        }
        val whereClause = if (at(WHERE)) parseWhereClause() else emptyList()
        expectNewline()
        val members = if (at(INDENT)) {
            advance()
            val ms = parseClassMembers()
            expectDedent()
            ms
        } else emptyList()
        return ClassDecl(spanFrom(start), docComment, annotations, vis, name, typeParams, ctorParams, superTypes, whereClause, members, delegations)
    }

    private fun parseStructDecl(docComment: String?, annotations: List<Annotation>, vis: Visibility): Decl {
        val start = peek().span
        expect(STRUCT)
        val name = declared(MarkKind.TYPE)
        val typeParams = if (at(LT)) parseTypeParams() else emptyList()
        val ctorParams = if (at(LPAREN)) {
            advance()
            val ps = if (!at(RPAREN)) parseConstructorParamList() else emptyList()
            expect(RPAREN)
            ps
        } else emptyList()
        val superTypes = if (at(COLON)) {
            advance()
            parseTypeList()
        } else emptyList()
        val whereClause = if (at(WHERE)) parseWhereClause() else emptyList()
        expectNewline()
        val members = if (at(INDENT)) {
            advance()
            val ms = parseClassMembers()
            expectDedent()
            ms
        } else emptyList()
        return StructDecl(spanFrom(start), docComment, annotations, vis, name, typeParams, ctorParams, superTypes, whereClause, members)
    }

    private fun parseRecordDecl(docComment: String?, annotations: List<Annotation>, vis: Visibility): Decl {
        val start = peek().span
        expect(RECORD)
        val name = declared(MarkKind.TYPE)
        val typeParams = if (at(LT)) parseTypeParams() else emptyList()
        val ctorParams = if (at(LPAREN)) {
            advance()
            val ps = if (!at(RPAREN)) parseConstructorParamList() else emptyList()
            expect(RPAREN)
            ps
        } else emptyList()
        val superTypes = if (at(COLON)) {
            advance()
            parseTypeList()
        } else emptyList()
        val whereClause = if (at(WHERE)) parseWhereClause() else emptyList()
        expectNewline()
        val members = if (at(INDENT)) {
            advance()
            val ms = parseClassMembers()
            expectDedent()
            ms
        } else emptyList()
        return RecordDecl(spanFrom(start), docComment, annotations, vis, name, typeParams, ctorParams, superTypes, whereClause, members)
    }

    private fun parseInterfaceDecl(docComment: String?, annotations: List<Annotation>, vis: Visibility): Decl {
        val start = peek().span
        expect(INTERFACE)
        val name = declared(MarkKind.TYPE)
        val typeParams = if (at(LT)) parseTypeParams() else emptyList()
        val superTypes = if (at(COLON)) {
            advance()
            parseTypeList()
        } else emptyList()
        val whereClause = if (at(WHERE)) parseWhereClause() else emptyList()
        expectNewline()
        expectIndent("interface $name")
        val members = parseClassMembers()
        expectDedent()
        return InterfaceDecl(spanFrom(start), docComment, annotations, vis, name, typeParams, superTypes, whereClause, members)
    }

    private fun parseSealedClassDecl(docComment: String?, annotations: List<Annotation>, vis: Visibility): Decl {
        val start = peek().span
        expect(SEALED)
        expect(CLASS)
        val name = declared(MarkKind.TYPE)
        val typeParams = if (at(LT)) parseTypeParams() else emptyList()
        val superTypes = if (at(COLON)) {
            advance()
            parseTypeList()
        } else emptyList()
        expectNewline()
        expectIndent("sealed class $name")
        val variants = mutableListOf<SealedVariant>()
        while (!at(DEDENT) && !at(EOF)) {
            while (at(NEWLINE)) advance()
            if (at(DEDENT) || at(EOF)) break
            // Under the variants, the methods that every one of them has: they are those of an `extend` of the class.
            if (!at(IDENT) || (peek().text in FN_MODIFIERS && (at(FN, 1) || at(IDENT, 1)))) {
                val from = peek().span
                val members = parseClassMembers()
                val target = NamedTypeNode(from, QualifiedName(from, listOf(name)), typeParams.map { NamedTypeNode(it.span, QualifiedName(it.span, listOf(it.name)), emptyList()) })
                if (members.isNotEmpty()) after += ExtendDecl(spanFrom(from), target, emptyList(), emptyList(), members, inBody = true)
                break
            }
            variants += parseSealedVariant()
        }
        val whole = spanFrom(start)
        expectDedent()
        return SealedClassDecl(whole, docComment, annotations, vis, name, typeParams, superTypes, variants)
    }

    private fun parseSealedVariant(): SealedVariant {
        val start = peek().span
        val name = declared(MarkKind.TYPE)
        val params = if (at(LPAREN)) {
            advance()
            val ps = if (!at(RPAREN)) parseConstructorParamList() else emptyList()
            expect(RPAREN)
            ps
        } else emptyList()
        expectNewline()
        return SealedVariant(spanFrom(start), name, params)
    }

    private fun parseEnumDecl(docComment: String?, annotations: List<Annotation>, vis: Visibility): Decl {
        val start = peek().span
        expect(ENUM)
        val name = declared(MarkKind.TYPE)
        val rawType = if (at(COLON)) {
            advance()
            parseType()
        } else null
        expectNewline()
        expectIndent("enum $name")
        val cases = mutableListOf<EnumCase>()
        while (!at(DEDENT) && !at(EOF)) {
            while (at(NEWLINE)) advance()
            if (at(DEDENT) || at(EOF)) break
            val before = pos
            cases += parseEnumCase()
            if (pos == before) advance()        // never loop without consuming input
        }
        expectDedent()
        return EnumDecl(spanFrom(start), docComment, annotations, vis, name, rawType, cases)
    }

    private fun parseEnumCase(): EnumCase {
        val start = peek().span
        val name = expect(IDENT).text
        val rawValue = if (match(ASSIGN) != null) parseExpr() else null
        val assocParams = if (at(LPAREN)) {
            advance()
            val ps = if (!at(RPAREN)) parseConstructorParamList() else emptyList()
            expect(RPAREN)
            ps
        } else emptyList()
        if (at(COMMA)) { advance(); while (at(NEWLINE)) advance() } else expectNewline()
        return EnumCase(spanFrom(start), name, rawValue, assocParams)
    }

    private fun parseExtendDecl(): Decl {
        val start = peek().span
        expect(EXTEND)
        val target = parseNamedType()
        val conformances = if (at(COLON)) {
            advance()
            parseTypeList()
        } else emptyList()
        val whereClause = if (at(WHERE)) parseWhereClause() else emptyList()
        expectNewline()
        expectIndent("extend ${target.name.text}")
        val members = parseClassMembers()
        expectDedent()
        return ExtendDecl(spanFrom(start), target, conformances, whereClause, members)
    }

    private fun parseTypeAliasDecl(annotations: List<Annotation>, vis: Visibility): Decl {
        val start = peek().span
        expect(TYPE)
        val name = declared(MarkKind.TYPE)
        val typeParams = if (at(LT)) parseTypeParams() else emptyList()
        expect(ASSIGN)
        val aliasedType = parseType()
        expectNewline()
        return TypeAliasDecl(spanFrom(start), annotations, vis, name, typeParams, aliasedType)
    }

    private fun parseLetDecl(annotations: List<Annotation>, vis: Visibility): Decl {
        val start = peek().span
        val isWeak = match(WEAK) != null
        expect(LET)
        val name = expect(IDENT).text
        val typeAnnotation = if (at(COLON)) {
            advance()
            parseType()
        } else null
        val initializer = if (match(ASSIGN) != null) parseExpr() else null
        expectNewline()
        return LetDecl(spanFrom(start), annotations, vis, isWeak, name, typeAnnotation, initializer)
    }

    private fun parseVarDecl(annotations: List<Annotation>, vis: Visibility): Decl {
        val start = peek().span
        val isWeak = match(WEAK) != null
        expect(VAR)
        val name = expect(IDENT).text
        val typeAnnotation = if (at(COLON)) {
            advance()
            parseType()
        } else null
        val initializer = if (match(ASSIGN) != null) parseExpr() else null
        expectNewline()
        return VarDecl(spanFrom(start), annotations, vis, isWeak, name, typeAnnotation, initializer)
    }

    private fun parseConditionalCompilationBlock(atSpan: SourceSpan): Decl {
        val start = atSpan
        // @if(pred)
        expect(LPAREN)
        val pred = parseCCPred()
        expect(RPAREN)
        expectNewline()
        expectIndent("@if")
        val thenDecls = mutableListOf<Decl>()
        while (!at(DEDENT) && !at(EOF)) {
            while (at(NEWLINE)) advance()
            if (at(DEDENT) || at(EOF)) break
            val d = tryParseTopLevelDecl()
            if (d != null) thenDecls += d else {
                errors += ParseError.UnexpectedToken(peek().kind, peek().text, "declaration", peek().span)
                syncToDeclBoundary()
            }
        }
        expectDedent()
        val elseDecls = mutableListOf<Decl>()
        if (at(AT)) {
            val savedPos = pos
            advance() // @
            if (at(ELSE)) {
                advance() // else
                expectNewline()
                expectIndent("@else")
                while (!at(DEDENT) && !at(EOF)) {
                    while (at(NEWLINE)) advance()
                    if (at(DEDENT) || at(EOF)) break
                    val d = tryParseTopLevelDecl()
                    if (d != null) elseDecls += d else {
                        errors += ParseError.UnexpectedToken(peek().kind, peek().text, "declaration", peek().span)
                        syncToDeclBoundary()
                    }
                }
                expectDedent()
            } else {
                pos = savedPos
            }
        }
        return ConditionalCompilationBlock(spanFrom(start), pred, thenDecls, elseDecls)
    }

    private fun parseCCPred(): CCPredicate {
        val start = peek().span
        return when {
            at(IDENT) && peek().text == "platform" -> {
                advance()
                expect(EQ)
                val strVal = parseStringLiteralText()
                CCPlatform(spanFrom(start), strVal)
            }
            at(IDENT) && peek().text == "arch" -> {
                advance()
                expect(EQ)
                val strVal = parseStringLiteralText()
                CCArch(spanFrom(start), strVal)
            }
            at(IDENT) && peek().text == "debug" -> {
                advance()
                CCDebug(spanFrom(start))
            }
            at(IDENT) && peek().text == "release" -> {
                advance()
                CCRelease(spanFrom(start))
            }
            at(IDENT) && peek().text == "feature" -> {
                advance()
                expect(LPAREN)
                val feat = parseStringLiteralText()
                expect(RPAREN)
                CCFeature(spanFrom(start), feat)
            }
            else -> {
                errors += ParseError.UnexpectedToken(peek().kind, peek().text, "conditional compilation predicate", peek().span)
                CCDebug(spanFrom(start))
            }
        }
    }

    private fun parseStringLiteralText(): String {
        if (!at(STR_START)) {
            errors += ParseError.UnexpectedToken(peek().kind, peek().text, "string literal", peek().span)
            return ""
        }
        advance() // STR_START
        val sb = StringBuilder()
        while (at(STR_TEXT)) sb.append(advance().text)
        expect(STR_END)
        return sb.toString()
    }

    // ── Type parameters / where clause ────────────────────────────────────

    private fun parseTypeParams(): List<TypeParam> {
        expect(LT)
        val params = mutableListOf<TypeParam>()
        params += parseTypeParam()
        while (match(COMMA) != null) {
            if (at(GT)) break
            params += parseTypeParam()
        }
        expect(GT)
        return params
    }

    private fun parseTypeParam(): TypeParam {
        val start = peek().span
        val name = declared(MarkKind.TYPE)
        val bound = if (at(COLON)) {
            advance()
            parseType()
        } else null
        return TypeParam(name, bound, spanFrom(start))
    }

    private fun parseWhereClause(): List<WhereConstraint> {
        expect(WHERE)
        val constraints = mutableListOf<WhereConstraint>()
        constraints += parseWhereConstraint()
        while (match(COMMA) != null) {
            constraints += parseWhereConstraint()
        }
        return constraints
    }

    private fun parseWhereConstraint(): WhereConstraint {
        val start = peek().span
        val name = parseQualifiedName()
        expect(COLON)
        val bound = parseType()
        return WhereConstraint(name, bound, spanFrom(start))
    }

    // ── Parameter lists ───────────────────────────────────────────────────

    private fun parseParamList(): List<Param> {
        val params = mutableListOf<Param>()
        params += parseParam()
        while (match(COMMA) != null) {
            if (at(RPAREN) || at(RBRACKET)) break
            params += parseParam()
        }
        return params
    }

    private fun parseParam(): Param {
        val start = peek().span
        val name = expect(IDENT).text
        expect(COLON)
        val type = parseType()
        val isVariadic = match(DOT) != null && match(DOT) != null && match(DOT) != null
        val default = if (!isVariadic && match(ASSIGN) != null) parseExpr() else null
        return Param(name, type, default, isVariadic, spanFrom(start))
    }

    private fun parseConstructorParamList(): List<ConstructorParam> {
        val params = mutableListOf<ConstructorParam>()
        params += parseConstructorParam()
        while (match(COMMA) != null) {
            if (at(RPAREN)) break
            params += parseConstructorParam()
        }
        return params
    }

    private fun parseConstructorParam(): ConstructorParam {
        val start = peek().span
        // Parse optional field-level annotations (e.g. @env("DATABASE_URL"))
        // Newlines inside parens are suppressed by the lexer, so @env on its own line works.
        val annos = mutableListOf<Annotation>()
        while (at(AT)) annos += parseAnnotation()
        val vis = parseVisibility()
        // Optional mutability modifier: `var` or `let` (consumed; bootstrap treats all params as mutable)
        if (at(VAR) || at(LET)) advance()
        // Support @newtype-style type-only params: `UserId(int)` instead of `UserId(value: int)`.
        // Heuristic: IDENT followed by COLON → named param; anything else → type-only, name = "value".
        return if (at(IDENT) && at(COLON, 1)) {
            val name = advance().text   // consume IDENT
            advance()                   // consume COLON
            val type = parseType()
            val default = if (match(ASSIGN) != null) parseExpr() else null
            ConstructorParam(vis, name, type, default, spanFrom(start), annos)
        } else {
            val type = parseType()
            val default = if (match(ASSIGN) != null) parseExpr() else null
            ConstructorParam(vis, "value", type, default, spanFrom(start), annos)
        }
    }

    // ── Types ──────────────────────────────────────────────────────────────

    private fun parseType(): TypeNode {
        return parseNullableType()
    }

    private fun parseNullableType(): TypeNode {
        val start = peek().span
        val inner = parseBaseType()
        var depth = 0
        while (at(QUEST)) {
            advance()
            depth++
        }
        return if (depth > 0) NullableTypeNode(spanFrom(start), inner, depth) else inner
    }

    private fun parseBaseType(): TypeNode {
        val start = peek().span
        return when {
            at(FN) -> parseFnType()
            at(LPAREN) -> parseTupleOrFunctionType()
            at(LBRACKET) -> parseArrayOrMapType()
            at(IDENT) && peek().text == "ptr" -> parsePtrType()
            at(IDENT) || at(SELF) || at(SUPER) -> parseNamedType()
            else -> {
                errors += ParseError.UnexpectedToken(peek().kind, peek().text, "type", peek().span)
                NamedTypeNode(spanFrom(start), QualifiedName(spanFrom(start), listOf("_error_")), emptyList())
            }
        }
    }

    private fun parseFnType(): TypeNode {
        val start = peek().span
        expect(FN)
        expect(LPAREN)
        val paramTypes = mutableListOf<TypeNode>()
        if (!at(RPAREN)) {
            paramTypes += parseType()
            while (match(COMMA) != null) {
                if (at(RPAREN)) break
                paramTypes += parseType()
            }
        }
        expect(RPAREN)
        expect(ARROW)
        val returnType = parseType()
        return FnTypeNode(spanFrom(start), paramTypes, returnType)
    }

    // Parses either a tuple type `(T, U)` or a function type `(T) → U`.
    // The decision is made after the closing `)`: if `→` follows, it's a function type.
    private fun parseTupleOrFunctionType(): TypeNode {
        val start = peek().span
        expect(LPAREN)
        val fields = mutableListOf<TupleTypeField>()
        if (!at(RPAREN)) {
            fields += parseTupleTypeField()
            while (match(COMMA) != null) {
                if (at(RPAREN)) break
                fields += parseTupleTypeField()
            }
        }
        expect(RPAREN)
        return if (at(ARROW)) {
            advance()
            val returnType = parseType()
            FnTypeNode(spanFrom(start), fields.map { it.type }, returnType)
        } else {
            TupleTypeNode(spanFrom(start), fields)
        }
    }

    private fun parseTupleTypeField(): TupleTypeField {
        // Named: ident : type
        if (at(IDENT) && at(COLON, 1)) {
            val name = advance().text
            advance() // colon
            val type = parseType()
            return TupleTypeField(name, type)
        }
        return TupleTypeField(null, parseType())
    }

    private fun parseArrayOrMapType(): TypeNode {
        val start = peek().span
        // [[T]] - matrix
        if (at(LBRACKET) && at(LBRACKET, 1)) {
            advance() // [
            advance() // [
            val elem = parseType()
            if (at(COLON)) {                       // [[K: V]]: an array of maps
                advance()
                val value = parseType()
                expect(RBRACKET)
                val inner = MapTypeNode(spanFrom(start), elem, value)
                if (at(COLON)) { advance(); val v = parseType(); expect(RBRACKET); return MapTypeNode(spanFrom(start), inner, v) }
                expect(RBRACKET)
                return ArrayTypeNode(spanFrom(start), inner)
            }
            expect(RBRACKET)
            if (at(COLON)) {                       // [[T]: V]: a map with arrays as keys
                advance()
                val v = parseType()
                expect(RBRACKET)
                return MapTypeNode(spanFrom(start), ArrayTypeNode(spanFrom(start), elem), v)
            }
            expect(RBRACKET)
            return MatrixTypeNode(spanFrom(start), elem)
        }
        expect(LBRACKET)
        // [K: V] map or [T] array
        // peek ahead: if next is type then COLON, it's a map
        // Actually we parse as: first type, then check for colon
        val firstType = parseType()
        return if (at(COLON)) {
            advance() // :
            val valueType = parseType()
            expect(RBRACKET)
            MapTypeNode(spanFrom(start), firstType, valueType)
        } else {
            expect(RBRACKET)
            ArrayTypeNode(spanFrom(start), firstType)
        }
    }

    private fun parsePtrType(): TypeNode {
        val start = peek().span
        advance() // ptr
        expect(LT)
        val inner = parseType()
        expect(GT)
        return PtrTypeNode(spanFrom(start), inner)
    }

    private fun parseNamedType(): NamedTypeNode {
        val start = peek().span
        val name = parseQualifiedName()
        mark(name.span, MarkKind.TYPE)
        val typeArgs = if (at(LT)) {
            advance()
            val args = mutableListOf<TypeNode>()
            args += parseType()
            while (match(COMMA) != null) {
                if (at(GT)) break
                args += parseType()
            }
            expect(GT)
            args
        } else emptyList()
        return NamedTypeNode(spanFrom(start), name, typeArgs)
    }

    private fun parseTypeList(): List<TypeNode> {
        val types = mutableListOf<TypeNode>()
        types += parseType()
        while (match(COMMA) != null) {
            types += parseType()
        }
        return types
    }

    // ── Qualified names ────────────────────────────────────────────────────

    private fun parseQualifiedName(): QualifiedName {
        val start = peek().span
        val parts = mutableListOf<String>()
        parts += expect(IDENT).text
        while (at(DOT) && at(IDENT, 1)) {
            advance() // dot
            parts += advance().text
        }
        return QualifiedName(spanFrom(start), parts)
    }

    // ── Statements ─────────────────────────────────────────────────────────

    private fun parseStmtList(): List<Stmt> {
        val stmts = mutableListOf<Stmt>()
        if (pos == noBlockAt) return stmts
        while (!at(DEDENT) && !at(EOF)) {
            while (at(NEWLINE)) advance()
            if (at(DEDENT) || at(EOF)) break
            val before = errors.size
            val stmt = tryParseStmt()
            if (errors.size > before) skipDamage()
            stmts += stmt ?: break
        }
        return stmts
    }

    /**
     * After a statement that did not parse: leave the rest of its line and any indented block
     * under it unread, so that one mistake is reported once and the next statement starts clean.
     */
    private fun skipDamage() {
        val last = if (pos > 0) tokens[pos - 1].kind else NEWLINE
        if (last != NEWLINE && last != DEDENT && last != INDENT) {
            while (!at(NEWLINE) && !at(DEDENT) && !at(EOF) && !at(INDENT)) advance()
            if (at(NEWLINE)) advance()
        }
        if (at(INDENT)) {
            var depth = 0
            do {
                if (at(INDENT)) depth++ else if (at(DEDENT)) depth--
                advance()
            } while (depth > 0 && !at(EOF))
        }
    }

    private fun tryParseStmt(): Stmt? {
        return when {
            at(LET) -> parseLetStmt()
            at(VAR) -> parseVarStmt()
            at(ARROW) || at(RETURN) -> parseReturnStmt()
            at(IF) -> parseIfOrGuardStmt()
            at(GUARD) -> parseGuardLetStmt()
            at(FOR) || (at(AT) && at(IDENT, 1) && at(FOR, 2)) -> parseForStmt()
            at(WHILE) || (at(AT) && at(IDENT, 1) && at(WHILE, 2)) -> parseWhileStmt()
            at(MATCH) -> parseMatchStmt()
            at(DEFER) -> parseDeferStmt()
            at(TRY) || at(CATCH) || at(FINALLY) -> parseTryCatchStmt()
            at(THROW) -> parseThrowStmt()
            at(SPAWN) -> parseSpawnStmt()
            at(IDENT) && peek().text == "parallel" && at(NEWLINE, 1) && at(INDENT, 2) -> parseParallelStmt()
            at(SELECT) -> parseSelectStmt()
            at(BREAK) -> parseBreakStmt()
            at(CONTINUE) -> parseContinueStmt()
            at(UNSAFE) -> parseUnsafeBlock()
            at(YIELD) -> parseYieldStmt()
            atAssert() -> {
                val start = peek().span
                word()
                val condition = parseExpr()
                expectNewline()
                AssertStmt(spanFrom(start), condition)
            }
            at(AT) && at(IDENT, 1) && peek(1).text == "asm"   -> parseAsmStmt()
            at(AT) && at(IDENT, 1) && peek(1).text == "bytes" -> parseBytesStmt()
            at(AT) && at(IDENT, 1) && at(C_SOURCE, 2) -> parseCBlockStmt()
            at(NEWLINE) -> { advance(); null }
            at(DEDENT) || at(EOF) -> null
            else -> parseAssignOrExprStmt()
        }
    }

    private fun parseLetStmt(): Stmt {
        val start = peek().span
        val isWeak = match(WEAK) != null
        expect(LET)
        val binding = parseBinding()
        val typeAnnotation = if (at(COLON)) {
            advance()
            parseType()
        } else null
        val initializer = if (match(ASSIGN) != null) parseExpr() else null
        expectNewlineAfter(initializer)
        return LetStmt(spanFrom(start), isWeak, binding, typeAnnotation, initializer)
    }

    private fun parseVarStmt(): Stmt {
        val start = peek().span
        val isWeak = match(WEAK) != null
        expect(VAR)
        val binding = parseBinding()
        val typeAnnotation = if (at(COLON)) {
            advance()
            parseType()
        } else null
        val initializer = if (match(ASSIGN) != null) parseExpr() else null
        expectNewlineAfter(initializer)
        return VarStmt(spanFrom(start), isWeak, binding, typeAnnotation, initializer)
    }

    private fun parseReturnStmt(): Stmt {
        val start = peek().span
        if (at(ARROW)) {
            advance()
            // `→` alone: the habit of a bare `return`, which is the word to write.
            if (at(NEWLINE) || at(EOF) || at(DEDENT)) {
                errors += ParseError.Idiom("arrow-without-value", "`→` gives a value back, and none follows it; to leave a function that returns nothing, write `return`",
                    start, nv.compiler.Suggestion("write `return`", start, "return"))
                expectNewline()
                return ReturnStmt(spanFrom(start), null)
            }
            val expr = parseExpr()
            expectNewline()
            return ReturnStmt(spanFrom(start), expr)
        }
        expect(RETURN)
        val expr = if (!at(NEWLINE) && !at(EOF) && !at(DEDENT)) parseExpr() else null
        expectNewline()
        return ReturnStmt(spanFrom(start), expr)
    }

    private fun parseIfOrGuardStmt(): Stmt {
        val start = peek().span
        expect(IF)
        // if let x = expr
        val letBinding = if (at(LET)) {
            advance() // let
            val name = expect(IDENT).text
            val typeAnn = if (at(COLON)) {
                advance()
                parseType()
            } else null
            expect(ASSIGN)
            IfLetBinding(name, typeAnn, spanFrom(start))
        } else null

        val condition = parseExpr()

        // Inline if? (has 'then')
        if (at(THEN)) {
            // The one-line form has no block for the name to live in.
            if (letBinding != null) errors += ParseError.Idiom("syntax", "`if let` takes its branches as indented blocks on the lines below, not `then` on the same line", letBinding.span)
            return parseInlineIfAsStmt(start, condition)
        }

        expectNewline()
        expectIndent("if")
        val thenBody = parseStmtList()
        expectDedent()

        val elseIfClauses = mutableListOf<ElseIfClause>()
        var elseBody: List<Stmt>? = null

        while (at(ELSE)) {
            val elseStart = peek().span
            advance() // else
            if (at(IF)) {
                advance() // if
                val elseLetBinding = if (at(LET)) {
                    advance()
                    val nm = expect(IDENT).text
                    val ta = if (at(COLON)) { advance(); parseType() } else null
                    expect(ASSIGN)
                    IfLetBinding(nm, ta, spanFrom(elseStart))
                } else null
                val elseIfCond = parseExpr()
                expectNewline()
                expectIndent("else if")
                val elseIfBody = parseStmtList()
                expectDedent()
                elseIfClauses += ElseIfClause(elseLetBinding, elseIfCond, elseIfBody, spanFrom(elseStart))
            } else {
                expectNewline()
                expectIndent("else")
                elseBody = parseStmtList()
                expectDedent()
                break
            }
        }

        return IfStmt(spanFrom(start), letBinding, condition, thenBody, elseIfClauses, elseBody)
    }

    private fun parseInlineIfAsStmt(start: SourceSpan, condition: Expr): Stmt {
        // This is an inline if expr used as a statement
        advance() // then
        val thenExpr = parseExpr()
        val elseIfClauses = mutableListOf<InlineElseIfClause>()
        while (at(ELSE) && at(IF, 1)) {
            val cs = peek().span
            advance(); advance()
            val c = parseExpr()
            expect(THEN)
            val e = parseExpr()
            elseIfClauses += InlineElseIfClause(c, e, spanFrom(cs))
        }
        expect(ELSE)
        val elseExpr = parseExpr()
        expectNewline()
        val ifExpr = InlineIfExpr(spanFrom(start), condition, thenExpr, elseIfClauses, elseExpr)
        return ExprStmt(spanFrom(start), ifExpr)
    }

    private fun parseGuardLetStmt(): Stmt {
        val start = peek().span
        expect(GUARD)
        // `guard cond else`, as Swift has it: here `guard` is for a value that may be missing.
        if (!at(LET)) errors += ParseError.Idiom("syntax", "`guard` takes a value that may be missing, as in `guard let x = e else`; to leave early on a condition, write `if` with the `return` below it", peek().span)
        expect(LET)
        val name = expect(IDENT).text
        val typeAnn = if (at(COLON)) {
            advance()
            parseType()
        } else null
        expect(ASSIGN)
        val value = parseExpr()
        expect(ELSE)
        expectNewline()
        expectIndent("guard let else")
        val elseBody = parseStmtList()
        expectDedent()
        return GuardLetStmt(spanFrom(start), name, typeAnn, value, elseBody)
    }

    private fun parseForStmt(): Stmt {
        val start = peek().span
        val label = if (at(AT)) {
            advance()
            val lbl = expect(IDENT).text
            lbl
        } else null
        expect(FOR)
        val binding = parseBinding()
        if (match(IN) == null) {
            match(ELEM_OF)
        }
        val iterable = parseIterable()
        val guard = if (match(IF) != null) parseExpr() else null
        expectNewline()
        expectIndent("for")
        val (invariants, decreases) = parseLoopClauses()
        if (decreases != null) errors += ParseError.Idiom("syntax", "a `for` loop always ends and takes no `decreases`", decreases.span)
        val body = parseStmtList()
        expectDedent()
        return ForStmt(spanFrom(start), label, binding, iterable, body, invariants, guard)
    }

    private fun parseWhileStmt(): Stmt {
        val start = peek().span
        val label = if (at(AT)) {
            advance()
            val lbl = expect(IDENT).text
            lbl
        } else null
        expect(WHILE)
        val condition = parseExpr()
        expectNewline()
        expectIndent("while")
        val (invariants, decreases) = parseLoopClauses()
        val body = parseStmtList()
        expectDedent()
        return WhileStmt(spanFrom(start), label, condition, body, invariants, decreases)
    }

    private fun parseMatchStmt(): MatchStmt {
        val start = peek().span
        val matchExpr = parseMatchExpr()
        return MatchStmt(spanFrom(start), matchExpr)
    }

    private fun parseDeferStmt(): Stmt {
        val start = peek().span
        expect(DEFER)
        return if (at(NEWLINE)) {
            expectNewline()
            expectIndent("defer")
            val stmts = parseStmtList()
            expectDedent()
            DeferStmt(spanFrom(start), BlockDefer(spanFrom(start), stmts))
        } else {
            val stmt = tryParseStmt() ?: run {
                errors += ParseError.UnexpectedToken(peek().kind, peek().text, "statement", peek().span)
                ExprStmt(peek().span, NilExpr(peek().span))
            }
            DeferStmt(spanFrom(start), SingleStmtDefer(spanFrom(start), stmt))
        }
    }

    /**
     * `try`, `catch` and `finally` are reserved and mean nothing (ADR-012). The whole construct is
     * read, so that it is one error, and none of it reaches the tree.
     */
    private fun parseTryCatchStmt(): Stmt {
        val start = peek().span
        errors += ParseError.Idiom("no-try-catch", NO_TRY_CATCH, start)
        advance()
        fun block() {
            while (!at(NEWLINE) && !at(INDENT) && !at(DEDENT) && !at(EOF)) advance()
            if (at(NEWLINE)) advance()
            if (!at(INDENT)) return
            var depth = 0
            do {
                if (at(INDENT)) depth++ else if (at(DEDENT)) depth--
                advance()
            } while (depth > 0 && !at(EOF))
        }
        block()
        while (at(CATCH) || at(FINALLY)) { advance(); block() }
        return ExprStmt(start, NilExpr(start))
    }

    private fun parseThrowStmt(): Stmt {
        val start = peek().span
        expect(THROW)
        val expr = parseExpr()
        expectNewline()
        return ThrowStmt(spanFrom(start), expr)
    }

    private fun parseCaptureList(): List<CaptureItem> {
        val items = mutableListOf<CaptureItem>()
        items += parseCaptureItem()
        while (match(COMMA) != null) {
            if (at(RBRACKET)) break
            items += parseCaptureItem()
        }
        return items
    }

    private fun parseCaptureItem(): CaptureItem {
        val start = peek().span
        val isCopy = at(IDENT) && peek().text == "copy" && at(IDENT, 1)
        if (isCopy) word() // copy
        val name = expect(IDENT).text
        return CaptureItem(isCopy, name, spanFrom(start))
    }

    /** After the collection of a for loop, comprehension or quantifier: `par` asks for all cores, `gpu` for the graphics processor. */
    /** `{a, b, c}` after `∈` or `in`: exactly those values, however many, where `[a, b]` is an interval. */
    private fun parseTheseValues(): Expr {
        val start = peek().span
        expect(LBRACE)
        val elements = mutableListOf<Expr>()
        if (at(RBRACE)) errors += ParseError.Idiom("syntax", "`{}` after `∈` holds the values that are meant: `x ∈ {a, b}`", peek().span)
        while (!at(RBRACE) && !at(EOF)) {
            elements += parseExpr()
            if (match(COMMA) == null) break
        }
        expect(RBRACE)
        return ArrayLiteralExpr(spanFrom(start), elements, these = true)
    }

    private fun parseIterable(): Expr {
        val start = peek().span
        val e = if (at(LBRACE)) parseTheseValues() else parseExpr()
        if (at(IDENT) && peek().text == "par") { word(); return ParExpr(spanFrom(start), e) }
        if (at(IDENT) && peek().text == "gpu") { word(); return ParExpr(spanFrom(start), e, gpu = true) }
        return e
    }

    private fun parseParallelStmt(): Stmt {
        val start = peek().span
        word() // parallel
        expectNewline()
        expectIndent("parallel")
        val body = parseStmtList()
        expectDedent()
        return ParallelStmt(spanFrom(start), body)
    }

    /** After `spawn`: nothing, or a capture list, and then an indented body on the next line. */
    private fun spawnBlockAhead(): Boolean {
        var i = 0
        if (at(LBRACKET)) {
            i = 1
            while (!at(RBRACKET, i) && !at(NEWLINE, i) && !at(EOF, i)) i++
            if (!at(RBRACKET, i)) return false
            i++
        }
        return at(NEWLINE, i) && at(INDENT, i + 1)
    }

    private fun parseSpawnStmt(): Stmt {
        val start = peek().span
        expect(SPAWN)
        if (spawnBlockAhead()) {
            val captureList = if (at(LBRACKET)) { advance(); val items = parseCaptureList(); expect(RBRACKET); items } else emptyList()
            expectNewline()
            expectIndent("spawn")
            val stmts = parseStmtList()
            expectDedent()
            return SpawnBlockStmt(spanFrom(start), captureList, stmts)
        }
        val expr = parseExpr()
        expectNewline()
        return SpawnStmt(spanFrom(start), expr)
    }

    private fun parseSelectStmt(): Stmt {
        val start = peek().span
        expect(SELECT)
        expectNewline()
        expectIndent("select")
        val arms = mutableListOf<SelectArm>()
        while (!at(DEDENT) && !at(EOF)) {
            while (at(NEWLINE)) advance()
            if (at(DEDENT) || at(EOF)) break
            arms += parseSelectArm()
        }
        expectDedent()
        return SelectStmt(spanFrom(start), arms)
    }

    private fun parseSelectArm(): SelectArm {
        val start = peek().span
        return when {
            // `after`, `default` and `from` are words only here: anywhere else they are names.
            at(IDENT) && peek().text == "after" && !(at(IDENT, 1) && peek(1).text == "from") -> {
                word() // after
                val duration = parseDurationLit()
                expect(COLON)
                expectNewline()
                expectIndent("after arm")
                val body = parseStmtList()
                expectDedent()
                AfterSelectArm(spanFrom(start), duration, body)
            }
            at(IDENT) && peek().text == "default" && at(COLON, 1) -> {
                word() // default
                expect(COLON)
                expectNewline()
                expectIndent("default arm")
                val body = parseStmtList()
                expectDedent()
                DefaultSelectArm(spanFrom(start), body)
            }
            at(IDENT) || at(UNDERSCORE) -> {
                val binding = if (at(UNDERSCORE)) { advance(); null } else advance().text
                if (at(IDENT) && peek().text == "from") word()
                else { errors += ParseError.UnexpectedToken(peek().kind, peek().text, "`from` and a channel: `value from channel:`", peek().span) }
                val channel = parseExpr()
                expect(COLON)
                expectNewline()
                expectIndent("select arm")
                val body = parseStmtList()
                expectDedent()
                ReceiveSelectArm(spanFrom(start), binding, channel, body)
            }
            else -> {
                errors += ParseError.UnexpectedToken(peek().kind, peek().text, "select arm", peek().span)
                syncToStmtBoundary()
                DefaultSelectArm(spanFrom(start), emptyList())
            }
        }
    }

    private fun parseDurationLit(): DurationLit {
        val start = peek().span
        val amount = expect(INT_LIT).text.toLongOrNull() ?: 0L
        val unit = when {
            at(IDENT) && peek().text == "ms" -> { advance(); DurationUnit.MS }
            at(IDENT) && peek().text == "s" -> { advance(); DurationUnit.S }
            at(IDENT) && peek().text == "m" -> { advance(); DurationUnit.M }
            at(IDENT) && peek().text == "h" -> { advance(); DurationUnit.H }
            else -> {
                errors += ParseError.UnexpectedToken(peek().kind, peek().text, "duration unit (ms/s/m/h)", peek().span)
                DurationUnit.S
            }
        }
        return DurationLit(amount, unit, spanFrom(start))
    }

    private fun parseBreakStmt(): Stmt {
        val start = peek().span
        expect(BREAK)
        val label = if (at(AT)) {
            advance()
            expect(IDENT).text
        } else null
        expectNewline()
        return BreakStmt(spanFrom(start), label)
    }

    private fun parseContinueStmt(): Stmt {
        val start = peek().span
        expect(CONTINUE)
        val label = if (at(AT)) {
            advance()
            expect(IDENT).text
        } else null
        expectNewline()
        return ContinueStmt(spanFrom(start), label)
    }

    private fun parseUnsafeBlock(): Stmt {
        val start = peek().span
        expect(UNSAFE)
        // The body is an indented block; braces around it are accepted too.
        val braced = match(LBRACE) != null
        expectNewline()
        expectIndent("unsafe")
        val stmts = parseStmtList()
        expectDedent()
        if (braced) { expect(RBRACE); if (at(NEWLINE)) advance() }
        return UnsafeBlock(spanFrom(start), stmts)
    }

    private fun parseYieldStmt(): Stmt {
        val start = peek().span
        expect(YIELD)
        val expr = parseExpr()
        expectNewline()
        return YieldStmt(spanFrom(start), expr)
    }

    // ── Inline assembly / raw bytes ────────────────────────────────────────

    /*
     * Parses:
     *   @asm[arch]
     *     "instruction1"
     *     "instruction2"
     *     clobbers: ["reg1", "reg2"]    // optional
     *
     *   @asm[arch, feature1, feature2]
     *     "instruction"
     */
    private fun parseAsmStmt(): Stmt {
        val start = peek().span
        expect(AT)
        expect(IDENT)  // "asm"
        expect(LBRACKET)
        val arch = expect(IDENT).text
        val features = mutableListOf<String>()
        while (match(COMMA) != null) {
            if (at(RBRACKET)) break
            features += expect(IDENT).text
        }
        expect(RBRACKET)
        expectNewline()
        expectIndent("asm block")

        val instructions = mutableListOf<String>()
        val clobbers = mutableListOf<String>()

        while (!at(DEDENT) && !at(EOF)) {
            while (at(NEWLINE)) advance()
            if (at(DEDENT) || at(EOF)) break
            when {
                // clobbers: ["reg1", "reg2"]
                at(IDENT) && peek().text == "clobbers" -> {
                    advance() // clobbers
                    expect(COLON)
                    expect(LBRACKET)
                    while (!at(RBRACKET) && !at(EOF)) {
                        if (at(STR_START)) clobbers += parseStringLiteralText()
                        else if (!at(COMMA) && !at(RBRACKET)) break
                        if (match(COMMA) == null) break
                    }
                    expect(RBRACKET)
                    expectNewline()
                }
                at(STR_START) -> {
                    instructions += parseAsmInstruction()
                    expectNewline()
                }
                at(RAW_STRING_LIT) -> {
                    instructions += advance().text.removePrefix("r").trim('"')
                    expectNewline()
                }
                else -> {
                    // An instruction is a string. Anything else used to be dropped without a word,
                    // which left the block empty and ran the fallback code instead.
                    errors += ParseError.UnexpectedToken(peek().kind, peek().text, "an instruction in quotes, such as \"add {ret}, {a}, {b}\"", peek().span)
                    while (!at(NEWLINE) && !at(DEDENT) && !at(EOF)) advance()
                    if (at(NEWLINE)) advance()
                }
            }
        }

        expectDedent()
        return AsmStmt(spanFrom(start), arch, features, instructions, clobbers)
    }

    /**
     * One instruction: a string in which `{name}` is an operand (a local variable, or `ret` for
     * the result) and `{name:m}` adds a register modifier. The text is kept as written.
     */
    private fun parseAsmInstruction(): String {
        expect(STR_START)
        val sb = StringBuilder()
        while (!at(STR_END) && !at(EOF) && !at(NEWLINE)) {
            when {
                at(STR_TEXT) -> sb.append(advance().text)
                at(INTERP_START) -> {
                    advance()
                    sb.append('{').append(expect(IDENT).text)
                    if (match(COLON) != null) { sb.append(':'); if (at(STR_TEXT)) sb.append(advance().text) }
                    sb.append('}')
                    expect(INTERP_END)
                }
                else -> { errors += ParseError.UnexpectedToken(peek().kind, peek().text, "instruction text", peek().span); advance() }
            }
        }
        expect(STR_END)
        return sb.toString()
    }

    /*
     * Parses:
     *   @bytes[arch]
     *     0x90, 0x90, 0x90
     *
     * Bytes may be on one or multiple lines, comma-separated or space-separated.
     */
    private fun parseBytesStmt(): Stmt {
        val start = peek().span
        expect(AT)
        expect(IDENT)  // "bytes"
        expect(LBRACKET)
        val arch = expect(IDENT).text
        expect(RBRACKET)
        expectNewline()
        expectIndent("bytes block")

        val bytes = mutableListOf<Int>()
        while (!at(DEDENT) && !at(EOF)) {
            while (at(NEWLINE)) advance()
            if (at(DEDENT) || at(EOF)) break
            while (!at(NEWLINE) && !at(DEDENT) && !at(EOF)) {
                when {
                    at(INT_LIT) -> {
                        val tok = advance()
                        val v = tok.text.removePrefix("0x").removePrefix("0X")
                            .let { if (tok.text.startsWith("0x") || tok.text.startsWith("0X")) it.toInt(16) else it.toInt() }
                        bytes += v.coerceIn(0, 255)
                    }
                    at(COMMA) -> advance()
                    else -> advance()
                }
            }
            if (at(NEWLINE)) advance()
        }

        expectDedent()
        return BytesStmt(spanFrom(start), arch, bytes)
    }

    /** `@c` or `@cpp` and the block under it, which the lexer hands over as one raw token. */
    private fun parseCBlockStmt(): Stmt {
        val start = peek().span
        expect(AT)
        val cpp = expect(IDENT).text == "cpp"
        val source = expect(C_SOURCE)
        if (at(NEWLINE)) advance()
        val lines = if (source.text.isEmpty()) emptyList() else source.text.split('\n')
        return if (cpp) CppBlockStmt(spanFrom(start), lines) else CBlockStmt(spanFrom(start), lines)
    }

    private fun parseAssignOrExprStmt(): Stmt {
        val start = peek().span
        val expr = parseExpr()
        val assignOp = tryParseAssignOp()
        return if (assignOp != null) {
            val value = parseExpr()
            expectNewlineAfter(value)
            AssignStmt(spanFrom(start), expr, assignOp, value)
        } else {
            expectNewlineAfter(expr)
            ExprStmt(spanFrom(start), expr)
        }
    }

    private fun tryParseAssignOp(): AssignOp? {
        if (atDivAssign()) { word(); advance(); return AssignOp.INT_DIV_ASSIGN }
        return when (peek().kind) {
            ASSIGN -> { advance(); AssignOp.ASSIGN }
            PLUS_ASSIGN -> { advance(); AssignOp.PLUS_ASSIGN }
            MINUS_ASSIGN -> { advance(); AssignOp.MINUS_ASSIGN }
            STAR_ASSIGN -> { advance(); AssignOp.STAR_ASSIGN }
            SLASH_ASSIGN -> { advance(); AssignOp.SLASH_ASSIGN }
            INT_DIV_ASSIGN -> { advance(); AssignOp.INT_DIV_ASSIGN }
            MOD_ASSIGN -> { advance(); AssignOp.MOD_ASSIGN }
            AMP_ASSIGN -> { advance(); AssignOp.AMP_ASSIGN }
            PIPE_ASSIGN -> { advance(); AssignOp.PIPE_ASSIGN }
            XOR_ASSIGN -> { advance(); AssignOp.XOR_ASSIGN }
            LSHIFT_ASSIGN -> { advance(); AssignOp.LSHIFT_ASSIGN }
            RSHIFT_ASSIGN -> { advance(); AssignOp.RSHIFT_ASSIGN }
            else -> null
        }
    }

    // ── Binding ────────────────────────────────────────────────────────────

    private fun parseBinding(): Binding {
        val start = peek().span
        if (at(LPAREN)) {
            advance()
            val names = mutableListOf<String>()
            names += expect(IDENT).text
            while (match(COMMA) != null) {
                if (at(RPAREN)) break
                names += expect(IDENT).text
            }
            expect(RPAREN)
            return TupleBinding(spanFrom(start), names)
        }
        if (at(UNDERSCORE)) {
            advance()
            return IdentBinding(spanFrom(start), "_")
        }
        val name = expect(IDENT).text
        return IdentBinding(spanFrom(start), name)
    }

    // ── Expressions ────────────────────────────────────────────────────────

    fun parseExpr(): Expr = parseLambdaExpr()

    private fun parseLambdaExpr(): Expr {
        if (isLambdaStart()) {
            return parseLambda(captureList = emptyList())
        }
        // Check for capture list: [copy? name, ...] params -> body
        if (at(LBRACKET)) {
            val savedPos = pos
            val savedErrorCount = errors.size
            try {
                val captureList = tryParseCaptureList()
                if (captureList != null && isLambdaStart()) {
                    return parseLambda(captureList)
                }
            } catch (_: Exception) {}
            // Speculative parse failed — restore position and roll back any errors added
            pos = savedPos
            while (errors.size > savedErrorCount) errors.removeAt(errors.size - 1)
        }
        return parsePipelineExpr()
    }

    private fun tryParseCaptureList(): List<CaptureItem>? {
        if (!at(LBRACKET)) return null
        advance()
        val items = mutableListOf<CaptureItem>()
        if (!at(RBRACKET)) {
            items += parseCaptureItem()
            while (match(COMMA) != null) {
                if (at(RBRACKET)) break
                items += parseCaptureItem()
            }
        }
        if (!at(RBRACKET)) return null
        advance()
        return items
    }

    private fun parseLambda(captureList: List<CaptureItem>): LambdaExpr {
        val lambdaStart = peek().span
        val params: List<LambdaParam>
        if (at(IDENT) && at(ARROW, 1)) {
            // Single param
            val pStart = peek().span
            val name = advance().text
            params = listOf(LambdaParam(name, null, pStart))
        } else {
            // Multi-param: ( params ) ->
            expect(LPAREN)
            val pList = mutableListOf<LambdaParam>()
            if (!at(RPAREN)) {
                pList += parseLambdaParam()
                while (match(COMMA) != null) {
                    if (at(RPAREN)) break
                    pList += parseLambdaParam()
                }
            }
            expect(RPAREN)
            params = pList
        }
        expect(ARROW)
        val body = if (at(NEWLINE)) {
            // Block lambda - can't happen in this grammar at top level but handle defensively
            ExprLambdaBody(peek().span, parsePipelineExpr())
        } else {
            val expr = parseExpr()
            ExprLambdaBody(spanFrom(lambdaStart), expr)
        }
        return LambdaExpr(spanFrom(lambdaStart), captureList, params, body)
    }

    private fun parseLambdaParam(): LambdaParam {
        val start = peek().span
        val name = expect(IDENT).text
        val type = if (at(COLON)) {
            advance()
            parseType()
        } else null
        return LambdaParam(name, type, spanFrom(start))
    }

    private fun parsePipelineExpr(): Expr {
        val start = peek().span
        var left = parseImpliesExpr()
        while (at(PIPELINE)) {
            advance()
            val right = parseImpliesExpr()
            left = BinaryExpr(spanFrom(start), BinaryOp.PIPELINE, left, right)
        }
        return left
    }

    /** `p ⇒ q ⇒ r` is `p ⇒ (q ⇒ r)`, and binds looser than `∨`. */
    private fun parseImpliesExpr(): Expr {
        val start = peek().span
        val left = parseOrExpr()
        if (!at(IMPLIES)) return left
        advance()
        val right = parseImpliesExpr()
        return BinaryExpr(spanFrom(start), BinaryOp.IMPLIES, left, right)
    }

    private fun parseOrExpr(): Expr {
        val start = peek().span
        var left = parseAndExpr()
        while (at(OR)) {
            advance()
            val right = parseAndExpr()
            left = BinaryExpr(spanFrom(start), BinaryOp.OR, left, right)
        }
        return left
    }

    private fun parseAndExpr(): Expr {
        val start = peek().span
        var left = parseNotExpr()
        while (at(AND)) {
            advance()
            val right = parseNotExpr()
            left = BinaryExpr(spanFrom(start), BinaryOp.AND, left, right)
        }
        return left
    }

    private fun parseNotExpr(): Expr {
        val start = peek().span
        if (at(NOT) || at(BANG)) {
            advance()
            val operand = parseNotExpr()
            return UnaryExpr(spanFrom(start), UnaryOp.NOT, operand)
        }
        return parseCompareExpr()
    }

    /**
     * `??` and `?▷` bind tighter than a comparison and looser than arithmetic, so that `a ?? 0 > 5` and
     * `a ?▷ f(_) == b` compare what the left side comes to, as they read. `?▷` stands with `??`, so that
     * `a ?▷ f(_) ?? d` is what f gives, or d.
     */
    private fun parseNullCoalesceExpr(): Expr {
        val start = peek().span
        var left = parseBitOrExpr()
        while (at(NULL_COALESCE) || at(NIL_PIPELINE)) {
            if (advance().kind == NIL_PIPELINE) { left = BinaryExpr(spanFrom(start), BinaryOp.NIL_PIPELINE, left, parseBitOrExpr()); continue }
            // `r ?? e → …`: the error of a Result by name, for the value or the way out that stands in its place.
            val right = if (at(IDENT) && peek(1).kind == ARROW) {
                val from = peek().span
                val name = advance(); advance()
                val body = parseJump() ?: parseExpr()
                NamedErrorExpr(spanFrom(from), name.text, name.span, body)
            } else parseJump() ?: parseBitOrExpr()
            left = BinaryExpr(spanFrom(start), BinaryOp.NULL_COALESCE, left, right)
        }
        return left
    }

    /** What may stand on the right of `??` in place of a value: a way out, for when there is none. */
    private fun parseJump(): Expr? {
        val start = peek().span
        fun ends() = at(NEWLINE) || at(EOF) || at(DEDENT) || at(RPAREN) || at(RBRACKET) || at(COMMA)
        fun label() = if (at(AT)) { advance(); expect(IDENT).text } else null
        // `x ?? → break`: the arrow gives a value back, and a way out is none.
        if (at(ARROW) && peek(1).kind in setOf(BREAK, CONTINUE, RETURN, THROW)) {
            val word = peek(1).text
            errors += ParseError.Idiom("arrow-before-jump", "`→` gives a value back, and `$word` is none: write `?? $word`, without the arrow",
                start, nv.compiler.Suggestion("remove `→`", SourceSpan(start.start, peek(1).span.start), ""))
            advance()
        }
        val stmt: Stmt = when {
            at(ARROW) -> { advance(); ReturnStmt(spanFrom(start), parseExpr()) }
            at(RETURN) -> { advance(); ReturnStmt(spanFrom(start), if (ends()) null else parseExpr()) }
            at(BREAK) -> { advance(); BreakStmt(spanFrom(start), label()) }
            at(CONTINUE) -> { advance(); ContinueStmt(spanFrom(start), label()) }
            at(THROW) -> { advance(); ThrowStmt(spanFrom(start), parseExpr()) }
            else -> return null
        }
        return JumpExpr(spanFrom(start), stmt)
    }

    private fun chainOp(): BinaryOp? = when {
        at(EQ) -> BinaryOp.EQ; at(LT) -> BinaryOp.LT; at(GT) -> BinaryOp.GT; at(LEQ) -> BinaryOp.LEQ; at(GEQ) -> BinaryOp.GEQ
        else -> null
    }

    private fun parseCompareExpr(): Expr {
        val start = peek().span
        val left = parseNullCoalesceExpr()
        val op = when {
            at(EQ) -> BinaryOp.EQ
            at(NEQ) -> BinaryOp.NEQ
            at(LT) -> BinaryOp.LT
            at(GT) -> BinaryOp.GT
            at(LEQ) -> BinaryOp.LEQ
            at(GEQ) -> BinaryOp.GEQ
            at(ELEM_OF) || at(IN) -> BinaryOp.ELEM_OF
            at(NOT_ELEM_OF) -> BinaryOp.NOT_ELEM_OF
            else -> return left
        }
        advance()
        val right = if (op in MEMBERSHIP && at(LBRACE)) parseTheseValues() else parseNullCoalesceExpr()
        // `0 ≤ i < n`, as it is written on paper: a chain, which runs one way.
        if (op in CHAINED && chainOp() != null) {
            val operands = mutableListOf(left, right)
            val ops = mutableListOf(op)
            while (true) {
                val next = chainOp() ?: break
                val at = advance()
                ops += next
                operands += parseNullCoalesceExpr()
                if (!(ops.all { it in RISING } || ops.all { it in FALLING }))
                    errors += ParseError.Idiom("chained-comparison", "a chain of comparisons runs one way, up (`a ≤ b < c`) or down (`a ≥ b > c`), with `==` anywhere in it: " +
                        "this one turns, so write its parts with `∧` between them", at.span)
            }
            return ChainedCompareExpr(spanFrom(start), operands, ops)
        }
        return BinaryExpr(spanFrom(start), op, left, right)
    }

    private fun parseBitOrExpr(): Expr {
        val start = peek().span
        var left = parseBitXorExpr()
        while (at(PIPE)) {
            advance()
            val right = parseBitXorExpr()
            left = BinaryExpr(spanFrom(start), BinaryOp.BIT_OR, left, right)
        }
        return left
    }

    private fun parseBitXorExpr(): Expr {
        val start = peek().span
        var left = parseBitAndExpr()
        while (at(XOR_OP) || at(XOR)) {
            advance()
            val right = parseBitAndExpr()
            left = BinaryExpr(spanFrom(start), BinaryOp.BIT_XOR, left, right)
        }
        return left
    }

    private fun parseBitAndExpr(): Expr {
        val start = peek().span
        var left = parseShiftExpr()
        while (at(AMP)) {
            advance()
            val right = parseShiftExpr()
            left = BinaryExpr(spanFrom(start), BinaryOp.BIT_AND, left, right)
        }
        return left
    }

    private fun parseShiftExpr(): Expr {
        val start = peek().span
        var left = parseBitNotExpr()
        while (at(LSHIFT) || at(RSHIFT)) {
            val op = if (at(LSHIFT)) BinaryOp.LSHIFT else BinaryOp.RSHIFT
            advance()
            val right = parseBitNotExpr()
            left = BinaryExpr(spanFrom(start), op, left, right)
        }
        return left
    }

    private fun parseBitNotExpr(): Expr {
        val start = peek().span
        if (at(TILDE)) {
            advance()
            val operand = parseBitNotExpr()
            return UnaryExpr(spanFrom(start), UnaryOp.BIT_NOT, operand)
        }
        return parseAddExpr()
    }

    private fun parseAddExpr(): Expr {
        val start = peek().span
        var left = parseMulExpr()
        while (at(PLUS) || at(MINUS)) {
            val op = if (at(PLUS)) BinaryOp.PLUS else BinaryOp.MINUS
            advance()
            val right = parseMulExpr()
            left = BinaryExpr(spanFrom(start), op, left, right)
        }
        return left
    }

    /** `div`, the ASCII spelling of `÷`: a word only here, where an operator is due after an operand. */
    private fun atDivWord(): Boolean = at(IDENT) && peek().text == "div"

    /** `div=` written without a space, the ASCII spelling of `÷=`. */
    private fun atDivAssign(): Boolean =
        atDivWord() && at(ASSIGN, 1) && peek(1).span.start.offset == peek().span.end.offset

    private fun parseMulExpr(): Expr {
        val start = peek().span
        var left = parseUnaryExpr()
        while (at(STAR) || at(SLASH) || at(INT_DIV) || at(MOD) || (atDivWord() && !atDivAssign())) {
            val op = when {
                at(STAR) -> BinaryOp.STAR
                at(SLASH) -> BinaryOp.SLASH
                at(INT_DIV) || atDivWord() -> BinaryOp.INT_DIV
                else -> BinaryOp.MOD
            }
            if (atDivWord()) word() else advance()
            val right = parseUnaryExpr()
            left = BinaryExpr(spanFrom(start), op, left, right)
        }
        return left
    }

    /**
     * Unary minus binds looser than `^`, as in mathematics: `-x^2` is `-(x^2)`, and `(-x)^2` needs its
     * parentheses. It still binds tighter than `*` and `+`.
     */
    private fun parseUnaryExpr(): Expr {
        val start = peek().span
        if (at(MINUS)) {
            advance()
            val operand = parseUnaryExpr()
            return UnaryExpr(spanFrom(start), UnaryOp.NEGATE, operand)
        }
        return parsePowerExpr()
    }

    /** `base ^ exponent`. The exponent may carry a sign (`2^-1`) and another power: `a^b^c` is `a^(b^c)`. */
    private fun parsePowerExpr(): Expr {
        val start = peek().span
        val base = parsePostfixExpr()
        if (at(POWER)) {
            advance()
            val exp = parseUnaryExpr()
            return BinaryExpr(spanFrom(start), BinaryOp.POWER, base, exp)
        }
        return base
    }

    private fun parsePostfixExpr(): Expr {
        val start = peek().span
        var expr = parsePrimary()
        while (true) {
            expr = when {
                at(QUEST) -> {
                    advance()
                    ResultPropagateExpr(spanFrom(start), expr)
                }
                at(BANG) -> {
                    advance()
                    ForceUnwrapExpr(spanFrom(start), expr)
                }
                at(DOT) && (at(IDENT, 1) || wordNames(1)) -> {
                    advance() // .
                    val member = memberName()
                    // @builder DSL: TypeName.build followed by an indented assignment block
                    if (member == "build" && expr is IdentExpr && at(NEWLINE) && at(INDENT, 1)) {
                        advance() // NEWLINE
                        advance() // INDENT
                        val assignments = mutableListOf<Pair<String, Expr>>()
                        while (!at(DEDENT) && !at(EOF)) {
                            while (at(NEWLINE)) advance()
                            if (at(DEDENT) || at(EOF)) break
                            val fieldName = expect(IDENT).text
                            expect(ASSIGN)
                            val value = parseExpr()
                            if (at(NEWLINE)) advance()
                            assignments += fieldName to value
                        }
                        if (at(DEDENT)) advance()
                        BuilderCallExpr(spanFrom(start), expr.name, assignments)
                    } else {
                        MemberAccessExpr(spanFrom(start), expr, member)
                    }
                }
                at(DOT_QUEST) -> {
                    advance() // ?.
                    val member = memberName()
                    SafeNavExpr(spanFrom(start), expr, member)
                }
                at(LBRACKET) && !isRangeClosingBracket() -> {
                    advance()
                    val indices = parseIndexArgs()
                    if (at(LBRACKET) && isRangeClosingBracket() && indices.size == 2 && indices.all { it.expr != null }) {
                        // Slice with a half-open interval: a[i, j[
                        advance()
                        val range = RangeExpr(spanFrom(start), RangeKind.HALF_OPEN_RIGHT, indices[0].expr!!, indices[1].expr!!)
                        IndexExpr(spanFrom(start), expr, listOf(IndexArg(false, range, range.span)))
                    } else {
                        expect(RBRACKET)
                        IndexExpr(spanFrom(start), expr, indices)
                    }
                }
                at(LT) && (expr is IdentExpr || expr is MemberAccessExpr) && looksLikeTypeArgs() -> {
                    advance()
                    val typeArgs = parseTypeList()
                    expect(GT)
                    expect(LPAREN)
                    val args = if (!at(RPAREN)) parseCallArgs() else emptyList()
                    expect(RPAREN)
                    val trailingLambda = if (at(LBRACE)) parseTrailingLambda() else null
                    CallExpr(spanFrom(start), expr, args, trailingLambda, typeArgs)
                }
                at(LPAREN) -> {
                    advance()
                    val args = if (!at(RPAREN)) parseCallArgs() else emptyList()
                    expect(RPAREN)
                    val trailingLambda = if (at(LBRACE)) parseTrailingLambda() else null
                    CallExpr(spanFrom(start), expr, args, trailingLambda)
                }
                at(LBRACE) -> {
                    // Trailing lambda without parens
                    val lambda = parseTrailingLambda()
                    CallExpr(spanFrom(start), expr, emptyList(), lambda)
                }
                at(IS) -> {
                    advance()
                    val type = parseType()
                    TypeTestExpr(spanFrom(start), expr, type)
                }
                at(AS) && at(QUEST, 1) -> {
                    advance(); advance() // as?
                    val type = parseType()
                    SafeCastExpr(spanFrom(start), expr, type)
                }
                at(AS) && at(BANG, 1) -> {
                    advance(); advance() // as!
                    val type = parseType()
                    ForceCastExpr(spanFrom(start), expr, type)
                }
                else -> break
            }
        }
        return expr
    }

    private fun parseIndexArgs(): List<IndexArg> {
        val args = mutableListOf<IndexArg>()
        args += parseIndexArg()
        while (match(COMMA) != null) {
            if (at(RBRACKET)) break
            args += parseIndexArg()
        }
        return args
    }

    private fun parseIndexArg(): IndexArg {
        val start = peek().span
        if (at(STAR)) {
            advance()
            return IndexArg(true, null, spanFrom(start))
        }
        val expr = parseExpr()
        return IndexArg(false, expr, spanFrom(start))
    }

    private fun parseCallArgs(): List<CallArg> {
        val args = mutableListOf<CallArg>()
        args += parseCallArg()
        while (match(COMMA) != null) {
            if (at(RPAREN)) break
            args += parseCallArg()
        }
        return args
    }

    private fun parseCallArg(): CallArg {
        val start = peek().span
        // Named: ident: expr
        if (at(IDENT) && at(COLON, 1)) {
            val name = advance().text
            advance() // colon
            val expr = parseExpr()
            return CallArg(name, expr, spanFrom(start))
        }
        val expr = parseExpr()
        return CallArg(null, expr, spanFrom(start))
    }

    private fun parseTrailingLambda(): LambdaExpr {
        val start = peek().span
        expect(LBRACE)
        val captureList = emptyList<CaptureItem>()
        // Optional params ->
        val params = mutableListOf<LambdaParam>()
        val savedPos = pos
        if (!at(RBRACE) && !at(NEWLINE)) {
            // Try to parse params ->
            val tempParams = tryParseLambdaParamsForTrailing()
            if (tempParams != null) {
                params += tempParams
            } else {
                pos = savedPos
            }
        }
        val body = if (at(NEWLINE)) {
            expectNewline()
            expectIndent("trailing lambda")
            val stmts = parseStmtList()
            expectDedent()
            BlockLambdaBody(spanFrom(start), stmts)
        } else {
            val expr = parseExpr()
            ExprLambdaBody(spanFrom(start), expr)
        }
        expect(RBRACE)
        return LambdaExpr(spanFrom(start), captureList, params, body)
    }

    private fun tryParseLambdaParamsForTrailing(): List<LambdaParam>? {
        val savedPos = pos
        val params = mutableListOf<LambdaParam>()
        // Try: IDENT -> or ( params ) ->
        if (at(IDENT) && at(ARROW, 1)) {
            val p = advance().text
            params += LambdaParam(p, null, peek().span)
            advance() // arrow
            return params
        }
        if (at(LPAREN)) {
            val closeIdx = findMatchingParen(pos)
            if (closeIdx != -1 && closeIdx + 1 < tokens.size && tokens[closeIdx + 1].kind == ARROW) {
                advance() // (
                if (!at(RPAREN)) {
                    params += parseLambdaParam()
                    while (match(COMMA) != null) {
                        if (at(RPAREN)) break
                        params += parseLambdaParam()
                    }
                }
                expect(RPAREN)
                advance() // arrow
                return params
            }
        }
        pos = savedPos
        return null
    }

    // ── Primary expressions ────────────────────────────────────────────────

    private fun parsePrimary(): Expr {
        val start = peek().span
        return when {
            // Literals
            at(INT_LIT) -> IntLitExpr(start, advance().text)
            at(FLOAT_LIT) -> FloatLitExpr(start, advance().text)
            at(TRUE) -> { advance(); BoolLitExpr(spanFrom(start), true) }
            at(FALSE) -> { advance(); BoolLitExpr(spanFrom(start), false) }
            at(NIL) -> { advance(); NilExpr(spanFrom(start)) }
            at(CHAR_LIT) -> CharLitExpr(start, advance().text)
            at(RAW_STRING_LIT) -> RawStringExpr(start, advance().text)
            at(CONST_PI) -> { advance(); ConstPiExpr(spanFrom(start)) }
            at(CONST_INF) -> { advance(); ConstInfExpr(spanFrom(start)) }
            at(CONST_E) -> { advance(); ConstEExpr(spanFrom(start)) }
            at(STR_START) -> parseInterpolatedString()

            // Quantifiers
            quantifierWord() != null -> parseQuantifierExpr(quantifierWord()!!)
            at(FORALL) -> parseQuantifierExpr(QuantifierOp.FORALL)
            at(EXISTS) -> parseQuantifierExpr(QuantifierOp.EXISTS)
            at(SUM) -> parseQuantifierExpr(QuantifierOp.SUM)
            at(PRODUCT) -> parseQuantifierExpr(QuantifierOp.PRODUCT)

            // Match expression
            at(MATCH) -> parseMatchExpr()

            // If expression (inline)
            at(IF) && hasInlineIfThen() -> parseInlineIfExpr()

            // List comprehension: [expr for ...]
            at(LBRACKET) && isListComprehension() -> parseListComprehension()

            // Range: ] starts a range
            at(RBRACKET) -> parseOpenRange(start)

            // Array/map literals or range (if [ ... , ... ] with range context)
            at(LBRACKET) -> parseArrayOrMapLiteral()

            // (e) is e in parentheses; (), (e,) and (e1, e2, ...) are tuples
            at(LPAREN) -> parseParenOrTuple()

            // Wildcard / positional hole
            at(UNDERSCORE) -> { advance(); WildcardExpr(spanFrom(start)) }

            // The ASCII spellings of the three constants, which `nv fmt` writes as π, ℯ and ∞.
            at(IDENT) && peek().text == "math" && peek(1).kind == DOT && peek(2).kind == IDENT && peek(2).text in setOf("pi", "e", "inf") &&
                peek(3).kind != LPAREN -> {
                advance(); advance()
                when (advance().text) { "pi" -> ConstPiExpr(spanFrom(start)); "e" -> ConstEExpr(spanFrom(start)); else -> ConstInfExpr(spanFrom(start)) }
            }

            at(IDENT) -> {
                val text = peek().text
                advance()
                IdentExpr(spanFrom(start), text)
            }

            at(SELF) -> { val t = advance(); IdentExpr(spanFrom(start), t.text) }
            at(SUPER) -> { val t = advance(); IdentExpr(spanFrom(start), t.text) }
            at(SPAWN) -> {
                advance()
                if (spawnBlockAhead()) {
                    val captureList = if (at(LBRACKET)) { advance(); val items = parseCaptureList(); expect(RBRACKET); items } else emptyList()
                    expectNewline()
                    expectIndent("spawn")
                    val stmts = parseStmtList()
                    expectDedent()
                    SpawnExpr(spanFrom(start), LambdaExpr(spanFrom(start), captureList, emptyList(), BlockLambdaBody(spanFrom(start), stmts)))
                } else SpawnExpr(spanFrom(start), parsePostfixExpr())
            }

            else -> {
                errors += ParseError.UnexpectedToken(peek().kind, peek().text, "expression", peek().span)
                syncToStmtBoundary()
                NilExpr(spanFrom(start))
            }
        }
    }

    private fun isListComprehension(): Boolean {
        // [ expr for ...
        var i = pos + 1
        var depth = 1
        while (i < tokens.size) {
            when (tokens[i].kind) {
                // The last bracket of `[a, b[` closes, although it is written as an opening one.
                LBRACKET -> if (tokens[i].rangeClose) { depth--; if (depth == 0) return false } else depth++
                RBRACKET -> if (tokens[i].rangeOpen) depth++ else {
                    depth--
                    if (depth == 0) return false
                }
                FOR -> if (depth == 1) return true
                EOF -> return false
                else -> {}
            }
            i++
        }
        return false
    }

    /**
     * Returns true if the LBRACKET at [pos] is a range-closing bracket (as in `[a, b[`)
     * rather than an opening bracket for an index access.
     *
     * A range-closing `[` has no matching `]` before the next DEDENT or EOF.
     * An index-access `[` always has a matching `]`.
     */
    private fun isRangeClosingBracket(): Boolean = peek().rangeClose

    /** `<` here starts type arguments of a call, as in `Box<int>(7)`: a bracketed list of types followed by `(`. */
    private fun looksLikeTypeArgs(): Boolean {
        var i = pos + 1
        var depth = 1
        while (i < tokens.size) {
            when (tokens[i].kind) {
                LT -> depth++
                GT -> { depth--; if (depth == 0) return tokens.getOrNull(i + 1)?.kind == LPAREN }
                RSHIFT -> { depth -= 2; if (depth <= 0) return depth == 0 && tokens.getOrNull(i + 1)?.kind == LPAREN }
                IDENT, COMMA, DOT, QUEST, LBRACKET, RBRACKET, COLON, LPAREN, RPAREN, ARROW -> {}
                else -> return false
            }
            i++
        }
        return false
    }

    private fun parseInterpolatedString(): Expr {
        val start = peek().span
        expect(STR_START)
        val parts = mutableListOf<StringPart>()
        while (!at(STR_END) && !at(EOF)) {
            when {
                at(STR_TEXT) -> {
                    val t = advance()
                    parts += StringTextPart(t.span, t.text)
                }
                at(INTERP_START) -> {
                    val isSpan = peek().span
                    advance() // {
                    if (at(INTERP_END)) {
                        errors += ParseError.Idiom("empty-interpolation", "`{` in a string starts an interpolation, and this one is empty; for the characters themselves write `\\{}`, or use a raw string `r\"…\"`",
                            peek().span, nv.compiler.Suggestion("write `\\{}`", SourceSpan(isSpan.start, peek().span.end), "\\{}"))
                        advance()
                        continue
                    }
                    val expr = parseExpr()
                    val formatSpec = if (at(COLON)) {
                        advance()
                        if (at(STR_TEXT)) advance().text else null
                    } else null
                    expect(INTERP_END)
                    parts += StringInterpolationPart(spanFrom(isSpan), expr, formatSpec)
                }
                else -> {
                    errors += ParseError.UnexpectedToken(peek().kind, peek().text, "string part", peek().span)
                    advance()
                }
            }
        }
        expect(STR_END)
        return InterpolatedStringExpr(spanFrom(start), parts)
    }

    /**
     * The quantifier that the word at the cursor stands for, in the ASCII spelling: `forall`, `exists`, `sum`
     * and `product` are words only in front of a binding and `in`, and names anywhere else. With a binding in
     * parentheses, `sum (a, b) in ps: a * b`, the colon tells it from a call: `sum(a, b) in xs` is a condition.
     */
    private fun quantifierWord(): QuantifierOp? {
        if (!at(IDENT)) return null
        val op = QUANTIFIER_WORDS[peek().text] ?: return null
        fun isIn(offset: Int) = at(IN, offset) || at(ELEM_OF, offset)
        if ((at(IDENT, 1) || at(UNDERSCORE, 1)) && isIn(2)) return op
        if (!at(LPAREN, 1)) return null
        var i = 2
        while (at(IDENT, i) || at(COMMA, i)) i++
        if (!at(RPAREN, i) || !isIn(i + 1)) return null
        var depth = 0
        i += 2
        while (true) {
            when (peek(i).kind) {
                LPAREN, LBRACKET, LBRACE -> depth++
                RPAREN, RBRACKET, RBRACE -> if (--depth < 0) return null
                COLON -> if (depth == 0) return op
                NEWLINE, EOF, INDENT, DEDENT -> return null
                else -> {}
            }
            i++
        }
    }

    private fun parseQuantifierExpr(op: QuantifierOp): Expr {
        val start = peek().span
        if (at(IDENT)) word() else advance() // ∀/∃/∑/∏, or the word

        // Sum/product of iterable: ∑ expr or ∏ expr (no binding/in)
        if ((op == QuantifierOp.SUM || op == QuantifierOp.PRODUCT) && !at(IDENT) && !at(LPAREN)) {
            val body = parseExpr()
            return QuantifierExpr(spanFrom(start), op, null, null, BareIterableBody(spanFrom(start), body))
        }

        val binding = parseBinding()
        if (match(ELEM_OF) == null) match(IN)

        val iterable = parseIterable()
        // A filter, as a `for` and a comprehension have: `∑ x ∈ xs if p(x): f(x)`.
        val guard = if (match(IF) != null) parseExpr() else null
        if (guard != null && !at(COLON) && !at(ARROW)) expect(COLON)

        return if (at(COLON)) {
            advance()
            val bodyExpr = parseExpr()
            QuantifierExpr(spanFrom(start), op, binding, iterable, InlineQuantifierBody(spanFrom(start), bodyExpr), guard)
        } else if (at(ARROW)) {
            advance()
            expectNewline()
            expectIndent("quantifier block")
            val stmts = parseStmtList()
            expectDedent()
            QuantifierExpr(spanFrom(start), op, binding, iterable, BlockQuantifierBody(spanFrom(start), stmts), guard)
        } else {
            QuantifierExpr(spanFrom(start), op, binding, iterable, BareIterableBody(spanFrom(start), iterable))
        }
    }

    private fun parseMatchExpr(): MatchExpr {
        val start = peek().span
        expect(MATCH)
        val subject = parseExpr()
        // Inside brackets the lines are not a block, so the arms below have nowhere to stand.
        if (!at(NEWLINE) && !at(EOF) && pos > 0 && peek().span.start.line > tokens[pos - 1].span.end.line)
            errors += ParseError.Idiom("syntax", "a `match` with its arms on the lines below cannot stand inside brackets, where lines are not a block: " +
                "give its value a name first (`let v = match …`), or make it the body of a function", peek().span)
        expectNewline()
        expectIndent("match")
        val arms = mutableListOf<MatchArm>()
        while (!at(DEDENT) && !at(EOF)) {
            while (at(NEWLINE)) advance()
            if (at(DEDENT) || at(EOF)) break
            arms += parseMatchArm()
        }
        expectDedent()
        return MatchExpr(spanFrom(start), subject, arms)
    }

    private fun parseMatchArm(): MatchArm {
        val start = peek().span
        val pattern = parsePattern()
        // `1, 2:` as other languages write an arm for several values: here the values are joined by `|`.
        while (at(COMMA)) {
            val comma = peek().span
            errors += ParseError.Idiom("match-arm-comma", "the values of one match arm are separated by `|`, not by a comma: `\"a\" | \"b\":`",
                comma, nv.compiler.Suggestion("write `|`", comma, " |"))
            advance()
            parsePattern()
        }
        val guard = if (at(IF)) {
            advance()
            parseExpr()
        } else null

        // Block arm: pattern: NEWLINE INDENT stmts DEDENT
        if (at(COLON) && (at(NEWLINE, 1) || at(INDENT, 1))) {
            advance() // consume COLON
            expectNewline()
            expectIndent("match arm")
            val stmts = parseStmtList()
            expectDedent()
            return MatchArm(spanFrom(start), pattern, guard, BlockMatchArmBody(spanFrom(start), stmts))
        }

        // Single-line arm: pattern: → expr  or  pattern, → expr  or  pattern: statement
        if (at(COMMA) || at(COLON)) {
            advance()
            if (!at(ARROW)) {
                val before = pos
                val stmts = listOfNotNull(tryParseStmt())
                if (pos == before) { syncToStmtBoundary() }
                return MatchArm(spanFrom(start), pattern, guard, BlockMatchArmBody(spanFrom(start), stmts))
            }
            expect(ARROW)
            val expr = parseExpr()
            expectNewline()
            return MatchArm(spanFrom(start), pattern, guard, ExprMatchArmBody(spanFrom(start), expr))
        }

        // Try arrow directly (some forms)
        if (at(ARROW)) {
            advance()
            val expr = parseExpr()
            expectNewline()
            return MatchArm(spanFrom(start), pattern, guard, ExprMatchArmBody(spanFrom(start), expr))
        }

        errors += ParseError.UnexpectedToken(peek().kind, peek().text, "match arm body (: or ,)", peek().span)
        syncToStmtBoundary()
        return MatchArm(spanFrom(start), pattern, guard, ExprMatchArmBody(spanFrom(start), NilExpr(spanFrom(start))))
    }

    private fun parseInlineIfExpr(): Expr {
        val start = peek().span
        expect(IF)
        // `if let x = e then a else b`: the binding form is a statement. Say what gives a value, and read on past the binding.
        if (at(LET) && at(IDENT, 1) && at(ASSIGN, 2)) {
            errors += ParseError.Idiom("syntax", "`if let` is a statement and gives no value: write `e ?? b` for the value or another, `e ?▷ f(_) ?? b` to pass it through a function first, " +
                "or `if let` with its branches as indented blocks", peek().span)
            advance(); advance(); advance()
        }
        val condition = parseExpr()
        expect(THEN)
        val thenExpr = parseExpr()
        val elseIfClauses = mutableListOf<InlineElseIfClause>()
        while (at(ELSE) && at(IF, 1)) {
            val cs = peek().span
            advance() // else
            advance() // if
            val c = parseExpr()
            expect(THEN)
            val e = parseExpr()
            elseIfClauses += InlineElseIfClause(c, e, spanFrom(cs))
        }
        expect(ELSE)
        val elseExpr = parseExpr()
        return InlineIfExpr(spanFrom(start), condition, thenExpr, elseIfClauses, elseExpr)
    }

    private fun parseOpenRange(start: SourceSpan): Expr {
        // ] expr , expr ] or ] expr , expr [
        expect(RBRACKET)
        val s = parseExpr()
        expect(COMMA)
        val e = parseExpr()
        val kind = if (at(RBRACKET)) {
            advance()
            RangeKind.HALF_OPEN_LEFT
        } else {
            expect(LBRACKET)
            RangeKind.OPEN
        }
        return RangeExpr(spanFrom(start), kind, s, e)
    }

    private fun parseArrayOrMapLiteral(): Expr {
        val start = peek().span
        expect(LBRACKET)

        // Empty map: [:]
        if (at(COLON) && at(RBRACKET, 1)) {
            advance() // :
            advance() // ]
            return EmptyMapExpr(spanFrom(start))
        }

        // Empty array: []
        if (at(RBRACKET)) {
            advance()
            return ArrayLiteralExpr(spanFrom(start), emptyList())
        }

        // Parse first expression
        val first = parseExpr()

        // Map literal: [expr: expr, ...]
        if (at(COLON)) {
            advance()
            val value = parseExpr()
            val entries = mutableListOf(MapEntry(first, value, spanFrom(start)))
            while (match(COMMA) != null) {
                if (at(RBRACKET)) break
                val k = parseExpr()
                expect(COLON)
                val v = parseExpr()
                entries += MapEntry(k, v, spanFrom(start))
            }
            expect(RBRACKET)
            return MapLiteralExpr(spanFrom(start), entries)
        }

        // Array literal: [expr, expr, ...]
        // Also handles [a, b[ (HALF_OPEN_RIGHT range) and [a, b] (CLOSED range)
        // by checking the closing token after the second element.
        val elements = mutableListOf(first)
        while (match(COMMA) != null) {
            if (at(RBRACKET) || (at(LBRACKET) && isRangeClosingBracket())) break
            elements += parseExpr()
        }
        // If exactly two elements and the closing token is [ → half-open-right range
        if (elements.size == 2 && at(LBRACKET) && isRangeClosingBracket()) {
            advance() // consume closing [
            return RangeExpr(spanFrom(start), RangeKind.HALF_OPEN_RIGHT, elements[0], elements[1])
        }
        // If exactly two elements and closing ] → closed range (only in for/match-like context
        // where it can't be a 2-element array — detect by lookahead context elsewhere).
        // For now: treat [a, b] as an array (closed range is ]a, b] or in match patterns).
        expect(RBRACKET)
        return ArrayLiteralExpr(spanFrom(start), elements)
    }

    /**
     * `(e)`, or a tuple: `()`, `(e,)`, `(e1, e2)`. Which one is known only after the first expression: a comma
     * follows it in a tuple. Looking ahead for a comma instead would find the one inside an interval such as
     * `(∃ d ∈ [2, n[: p)`, whose brackets do not pair up.
     */
    private fun parseParenOrTuple(): Expr {
        val start = peek().span
        expect(LPAREN)
        if (match(RPAREN) != null) return TupleLiteralExpr(spanFrom(start), emptyList())
        val first = parseExpr()
        if (!at(COMMA)) {
            expect(RPAREN)
            return ParenExpr(spanFrom(start), first)
        }
        val elements = mutableListOf(first)
        while (match(COMMA) != null) {
            if (at(RPAREN)) break
            elements += parseExpr()
        }
        expect(RPAREN)
        return TupleLiteralExpr(spanFrom(start), elements)
    }

    private fun parseListComprehension(): Expr {
        val start = peek().span
        expect(LBRACKET)
        var body = parseExpr()
        // `[key: value for …]` builds a map, in the shape of the map literal.
        val key = if (match(COLON) != null) body.also { body = parseExpr() } else null
        val generators = mutableListOf<ComprehensionGenerator>()
        var guard: Expr? = null
        while (at(FOR)) {
            val gs = peek().span
            advance() // for
            val binding = parseBinding()
            if (match(IN) == null) match(ELEM_OF)
            val iterable = parseIterable()
            val filter = if (match(IF) != null) parseExpr() else null
            // A filter belongs to the `for` it follows; the last one is the comprehension's.
            if (at(FOR)) generators += ComprehensionGenerator(binding, iterable, spanFrom(gs), filter)
            else { generators += ComprehensionGenerator(binding, iterable, spanFrom(gs)); guard = filter }
        }
        expect(RBRACKET)
        return ListComprehensionExpr(spanFrom(start), body, generators, guard, key)
    }

    // ── Patterns ────────────────────────────────────────────────────────────

    private fun parsePattern(): Pattern {
        return parseOrPattern()
    }

    private fun parseOrPattern(): Pattern {
        val start = peek().span
        val first = parseSinglePattern()
        if (!at(PIPE)) return first
        val alternatives = mutableListOf(first)
        while (at(PIPE)) {
            advance()
            alternatives += parseSinglePattern()
        }
        return OrPattern(spanFrom(start), alternatives)
    }

    private fun parseSinglePattern(): Pattern {
        val start = peek().span
        return when {
            at(NIL) -> { advance(); NilPattern(spanFrom(start)) }
            at(UNDERSCORE) -> { advance(); WildcardPattern(spanFrom(start)) }
            at(LPAREN) -> parseTuplePattern()
            at(LBRACKET) -> parseRangePatternClosed(start)
            at(RBRACKET) -> parseRangePatternOpen(start)
            // A number below zero: the sign and then the number, since a primary expression has no sign.
            at(MINUS) -> {
                advance()
                val number = parsePrimary()
                LiteralPattern(spanFrom(start), UnaryExpr(spanFrom(start), UnaryOp.NEGATE, number))
            }
            at(INT_LIT) || at(FLOAT_LIT) || at(TRUE) || at(FALSE) || at(STR_START) || at(CHAR_LIT) -> {
                LiteralPattern(spanFrom(start), parsePrimary())
            }
            at(IDENT) -> parseIdentOrTypePattern(start)
            else -> {
                errors += ParseError.UnexpectedToken(peek().kind, peek().text, "pattern", peek().span)
                WildcardPattern(spanFrom(start))
            }
        }
    }

    private fun parseIdentOrTypePattern(start: SourceSpan): Pattern {
        val name = parseQualifiedName()
        return when {
            at(LPAREN) -> {
                advance()
                val patArgs = if (!at(RPAREN)) {
                    val pats = mutableListOf<Pattern>()
                    pats += parsePattern()
                    while (match(COMMA) != null) {
                        if (at(RPAREN)) break
                        pats += parsePattern()
                    }
                    PositionalTypePatternArgs(spanFrom(start), pats)
                } else NoTypePatternArgs(spanFrom(start))
                expect(RPAREN)
                TypePattern(spanFrom(start), name, patArgs)
            }
            at(LBRACE) -> {
                advance()
                val fields = mutableListOf<PatternField>()
                if (!at(RBRACE)) {
                    fields += parsePatternField()
                    while (match(COMMA) != null) {
                        if (at(RBRACE)) break
                        fields += parsePatternField()
                    }
                }
                expect(RBRACE)
                TypePattern(spanFrom(start), name, NamedTypePatternArgs(spanFrom(start), fields))
            }
            name.parts.size == 1 && name.parts[0][0].isLowerCase() -> {
                // lowercase ident = binding pattern
                BindingPattern(spanFrom(start), name.parts[0])
            }
            else -> {
                // Could be type pattern with no args or binding
                TypePattern(spanFrom(start), name, NoTypePatternArgs(spanFrom(start)))
            }
        }
    }

    private fun parsePatternField(): PatternField {
        val start = peek().span
        val name = expect(IDENT).text
        expect(COLON)
        val pattern = parsePattern()
        return PatternField(name, pattern, spanFrom(start))
    }

    private fun parseTuplePattern(): Pattern {
        val start = peek().span
        expect(LPAREN)
        val elements = mutableListOf<Pattern>()
        elements += parsePattern()
        while (match(COMMA) != null) {
            if (at(RPAREN)) break
            elements += parsePattern()
        }
        expect(RPAREN)
        return TuplePattern(spanFrom(start), elements)
    }

    private fun parseRangePatternClosed(start: SourceSpan): Pattern {
        // [ expr , expr ] or [ expr , expr [
        expect(LBRACKET)
        val s = parseExpr()
        expect(COMMA)
        val e = parseExpr()
        val kind = if (at(RBRACKET)) {
            advance()
            RangeKind.CLOSED
        } else {
            expect(LBRACKET)
            RangeKind.HALF_OPEN_RIGHT
        }
        val range = RangeExpr(spanFrom(start), kind, s, e)
        return RangePattern(spanFrom(start), range)
    }

    private fun parseRangePatternOpen(start: SourceSpan): Pattern {
        // ] expr , expr [ or ] expr , expr ]
        expect(RBRACKET)
        val s = parseExpr()
        expect(COMMA)
        val e = parseExpr()
        val kind = if (at(LBRACKET)) {
            advance()
            RangeKind.OPEN
        } else {
            expect(RBRACKET)
            RangeKind.HALF_OPEN_LEFT
        }
        val range = RangeExpr(spanFrom(start), kind, s, e)
        return RangePattern(spanFrom(start), range)
    }
}
