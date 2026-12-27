package nv.compiler.editor

import nv.compiler.lexer.KEYWORDS
import nv.compiler.lexer.Lexer
import nv.compiler.lexer.Symbols
import nv.compiler.lexer.Token
import nv.compiler.lexer.TokenKind

/** What a stretch of source text is, as far as the characters alone tell: what an editor colours at once. */
enum class PieceKind {
    WHITESPACE, COMMENT, DOC_COMMENT,
    KEYWORD,
    /** A name. Whether it is a type, a function or a contextual word such as `requires` only the parser and the elaborator know. */
    NAME,
    NUMBER, STRING, CHAR,
    /** The `{` and `}` of an interpolation in a string. */
    INTERPOLATION,
    /** A symbol of `Symbols`, in either spelling: `∀`, `→` and `->`, `≤` and `<=`. */
    SYMBOL,
    OPERATOR, PUNCTUATION,
    LPAREN, RPAREN, LBRACKET, RBRACKET, LBRACE, RBRACE,
    /** `@` and the name after it. */
    ANNOTATION,
    /** The C of an `@c` or `@cpp` block. */
    C_SOURCE,
    /** Characters that begin no token. */
    BAD,
}

/**
 * The text from [start] up to but not including [end]. [token] is the compiler's token for it, where it is one.
 * At a [restartable] piece the text can be scanned afresh and gives the same pieces from there on.
 */
class Piece(val kind: PieceKind, val start: Int, val end: Int, val token: TokenKind?, val restartable: Boolean) {
    override fun toString() = "$kind[$start,$end)"
}

/**
 * Cuts a text into [Piece]s that cover all of it, in order and without gaps, whatever the text is.
 * The tokens are the compiler's own lexer's, in its tolerant mode; this adds the white space and
 * the comments between them, which the compiler leaves out, and says what each token is to look at.
 */
class PieceScanner(text: CharSequence) {
    private val src = text.toString()
    private val lexer = Lexer(src, tolerant = true)
    private val queue = ArrayDeque<Piece>()
    private var at = 0
    private var done = false
    private var afterAt = false

    /** The next piece, or null at the end of the text. */
    fun next(): Piece? {
        while (queue.isEmpty() && !done) fill()
        return queue.removeFirstOrNull()
    }

    /** Queues what lies before the next token that has an extent, and that token. */
    private fun fill() {
        val restBefore = lexer.atRest
        var rest: Boolean
        var t: Token
        while (true) {
            rest = lexer.atRest
            t = lexer.nextToken()
            if (t.kind == TokenKind.EOF) break
            // NEWLINE is white space here, and INDENT and DEDENT have no extent.
            if (t.kind != TokenKind.NEWLINE && t.span.end.offset > t.span.start.offset && t.span.start.offset >= at) break
        }
        val start = if (t.kind == TokenKind.EOF) src.length else t.span.start.offset
        between(start, restBefore)
        if (t.kind == TokenKind.EOF) { done = true; return }
        val end = t.span.end.offset.coerceAtMost(src.length)
        val kind = kindOf(t)
        afterAt = t.kind == TokenKind.AT
        queue += Piece(kind, start, end, t.kind, rest && lineStart(start))
        at = end
    }

    private fun lineStart(offset: Int) = offset == 0 || src[offset - 1] == '\n'

    /** What the lexer skipped from [at] to [end]: white space, comments, and characters it could make nothing of. */
    private fun between(end: Int, rest: Boolean) {
        var i = at
        while (i < end) {
            val from = i
            val c = src[i]
            val kind = when {
                c == ' ' || c == '\t' || c == '\n' || c == '\r' -> {
                    while (i < end && (src[i] == ' ' || src[i] == '\t' || src[i] == '\n' || src[i] == '\r')) i++
                    PieceKind.WHITESPACE
                }
                c == '/' && i + 1 < end && src[i + 1] == '/' -> {
                    while (i < end && src[i] != '\n' && src[i] != '\r') i++
                    PieceKind.COMMENT
                }
                c == '/' && i + 1 < end && src[i + 1] == '*' -> {
                    // A doc comment is a token only where the lexer met it in code; on a line of its own it is here.
                    val doc = i + 2 < end && src[i + 2] == '*' && !(i + 3 < end && src[i + 3] == '/')
                    val close = src.indexOf("*/", i + 2)
                    i = if (close < 0 || close + 2 > end) end else close + 2
                    if (doc) PieceKind.DOC_COMMENT else PieceKind.COMMENT
                }
                else -> {
                    while (i < end && src[i] !in " \t\r\n" && !(src[i] == '/' && i + 1 < end && (src[i + 1] == '/' || src[i + 1] == '*'))) i++
                    if (i == from) i++
                    PieceKind.BAD
                }
            }
            queue += Piece(kind, from, i, null, rest && lineStart(from))
        }
        at = end
    }

    private fun kindOf(t: Token): PieceKind = when (t.kind) {
        TokenKind.IDENT -> if (afterAt) PieceKind.ANNOTATION else PieceKind.NAME
        TokenKind.AT -> PieceKind.ANNOTATION
        TokenKind.DOC_COMMENT -> PieceKind.DOC_COMMENT
        TokenKind.C_SOURCE -> PieceKind.C_SOURCE
        TokenKind.INT_LIT, TokenKind.FLOAT_LIT -> PieceKind.NUMBER
        TokenKind.CHAR_LIT -> PieceKind.CHAR
        TokenKind.RAW_STRING_LIT, TokenKind.STR_START, TokenKind.STR_TEXT, TokenKind.STR_END -> PieceKind.STRING
        TokenKind.INTERP_START, TokenKind.INTERP_END -> PieceKind.INTERPOLATION
        TokenKind.LPAREN -> PieceKind.LPAREN
        TokenKind.RPAREN -> PieceKind.RPAREN
        TokenKind.LBRACKET -> PieceKind.LBRACKET
        TokenKind.RBRACKET -> PieceKind.RBRACKET
        TokenKind.LBRACE -> PieceKind.LBRACE
        TokenKind.RBRACE -> PieceKind.RBRACE
        TokenKind.DOT, TokenKind.COMMA, TokenKind.COLON, TokenKind.SEMICOLON, TokenKind.UNDERSCORE -> PieceKind.PUNCTUATION
        else -> when {
            t.kind in KEYWORD_KINDS -> PieceKind.KEYWORD
            Symbols.of(t.kind) != null || t.kind == TokenKind.NIL_PIPELINE -> PieceKind.SYMBOL
            else -> PieceKind.OPERATOR
        }
    }

    companion object {
        private val KEYWORD_KINDS = KEYWORDS.values.toSet()

        /** All the pieces of [text]. */
        fun all(text: CharSequence): List<Piece> {
            val s = PieceScanner(text)
            val out = ArrayList<Piece>()
            while (true) out += s.next() ?: break
            return out
        }
    }
}
