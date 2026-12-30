package nv.compiler.lexer

import java.text.Normalizer

/**
 * Hand-written lexer for the Nordvest language.
 *
 * Produces a flat stream of [Token]s from a source string.  Call [tokenize] to
 * get all tokens at once, or call [nextToken] repeatedly until EOF.
 *
 * Key properties:
 *  - Source is NFC-normalised before scanning (per ADR-002).
 *  - INDENT / DEDENT tokens are injected based on column offsets (Python-style).
 *    Tabs count as 4 spaces; mixing tabs and spaces on the same line is an error.
 *  - NEWLINE tokens are suppressed inside open `(` `)` `[` `]` `{` `}` groups.
 *  - Interpolated strings `"hello {name}"` produce:
 *      STR_START  STR_TEXT  INTERP_START  <inner tokens>  INTERP_END  STR_TEXT  STR_END
 *  - `//` is ALWAYS a line comment — there is no `//` operator.
 *  - `÷` (U+00F7) is the only integer-division operator.
 *  - `^` is exponentiation (not XOR). XOR is `⊕` or keyword `xor`.
 *  - `|>` (pipeline) is lexed by maximal munch before `|` (bitwise-OR).
 *
 * With [tolerant], for an editor, where the text is half-typed most of the time: nothing is thrown.
 * What is wrong is noted in [errors], a string or comment that does not end is a token as far as
 * it goes, and a character that begins no token is left out. The text is not normalised then, so
 * that every offset is an offset into the text that was given.
 */
class Lexer(source: String, private val tolerant: Boolean = false) {

    // ── Source ───────────────────────────────────────────────────────────────

    private val src: String = if (tolerant) source else Normalizer.normalize(source, Normalizer.Form.NFC)
    private val len: Int = src.length

    /** With [tolerant], what would have been thrown. */
    val errors = ArrayList<LexerError>()

    /** Throws [e], or notes it when [tolerant]: the caller then carries on as best it can. */
    private fun problem(e: LexerError) { if (!tolerant) throw e; errors += e }

    /**
     * No string, interpolation, bracket or `@c` block is open and nothing is queued: lexing the
     * rest of the text afresh from here gives the tokens that carrying on gives, but for
     * INDENT and DEDENT. An editor restarts at such places.
     */
    val atRest: Boolean get() = modeStack.size == 1 && brackets.isEmpty() && !cBlockHeader && pending.isEmpty()

    /** Leaves a string that does not end on its line: back to ordinary code, with the brackets of its interpolations closed. */
    private fun abandonString() {
        while (modeStack.size > 1) modeStack.removeLast()
        interpBraceDepth.clear()
        val i = brackets.indexOfFirst { it.kind == 'I' }
        if (i >= 0) while (brackets.size > i) close()
    }

    // ── Position ─────────────────────────────────────────────────────────────

    private var pos: Int = 0
    private var line: Int = 1
    private var col: Int = 1

    // ── Indentation ──────────────────────────────────────────────────────────

    /** Stack of indent levels (column counts). The base level is 0. */
    private val indentStack = ArrayDeque<Int>().also { it.addLast(0) }

    /**
     * True when the previous non-whitespace token was a NEWLINE and we must
     * process the indentation of the next logical line before emitting it.
     */
    private var pendingIndent = false
    /** True when the last token given was the end of a line or a change of indentation. */
    private var atLineStart = true

    // ── Bracket depth ────────────────────────────────────────────────────────

    /**
     * Count of open `(`, `[`, `{` that have not yet been closed.
     * When > 0, NEWLINE / INDENT / DEDENT are suppressed (implicit line continuation).
     */
    private var bracketDepth: Int = 0

    /**
     * The kind of the last meaningful token emitted (non-whitespace, non-comment).
     * Used to detect range-closing `[` in `[a, b[` notation, where the final `[`
     * follows an expression terminator and should NOT inflate [bracketDepth].
     */
    private var lastTokenKind: TokenKind? = null

    /**
     * Open brackets, innermost last. Kinds: `(`, `[`, `{`, `I` (string interpolation) and
     * `]` for an interval opened on the left, as in `]a, b]`. Each entry counts the commas
     * seen directly inside it, which is how the closing `[` of `[a, b[` is recognised.
     */
    private class Bracket(val kind: Char) {
        var commas = 0; var colons = 0
        /**
         * For a `{` whose line ends after `→` or after the brace itself, the body of a lambda on the lines
         * below: how many brackets were open outside it, or -1 for any other bracket. Inside such a
         * brace lines and their indentation count again, as in any block.
         */
        var outside = -1
        /** How deep the indentation was when the block began, and whether the line of the brace was made a level of it. */
        var floor = 0; var own = false
    }

    /**
     * How many times `∈` or the word `in` stands directly inside the interpolation before the `:` at [colon].
     * Each is the range of a quantifier, whose `:` is then its own and does not start a format specifier:
     * `"{∑ x ∈ xs: x}"`, and with a format after it `"{∑ x ∈ xs: x:5}"`.
     */
    private fun rangesBefore(colon: Int): Int {
        var depth = 0
        var found = 0
        var i = colon - 1
        while (i >= 0) {
            when (src[i]) {
                ')', ']', '}' -> depth++
                '(', '[' -> depth--                 // an interval may close with `[`, so the count can only say "not inside"
                '{' -> if (depth <= 0) return found else depth--
                '\n', '"' -> return found
                '∈' -> if (depth <= 0) found++
                'n' -> if (depth <= 0 && i >= 2 && src[i - 1] == 'i' && src[i - 2] == ' ' && i + 1 < len && src[i + 1] == ' ') found++
            }
            i--
        }
        return found
    }
    private val brackets = ArrayDeque<Bracket>()
    private fun open(kind: Char) { bracketDepth++; brackets.addLast(Bracket(kind)) }
    private fun close() { bracketDepth--; if (brackets.isNotEmpty()) brackets.removeLast() }

    private fun lastEndsExpression(): Boolean = lastTokenKind in setOf(
        TokenKind.IDENT, TokenKind.INT_LIT, TokenKind.FLOAT_LIT, TokenKind.CHAR_LIT, TokenKind.STR_END,
        TokenKind.RAW_STRING_LIT, TokenKind.RPAREN, TokenKind.RBRACKET, TokenKind.RBRACE, TokenKind.CONST_PI, TokenKind.CONST_E,
        TokenKind.CONST_INF, TokenKind.TRUE, TokenKind.FALSE, TokenKind.NIL, TokenKind.SELF, TokenKind.QUEST, TokenKind.BANG,
        TokenKind.UNDERSCORE,           // the hole of a pipeline: `xs[_]`
    )

    /**
     * Decides whether the `[` at [pos] closes an interval or opens an index.
     * It closes one when we are inside a bracket that has seen exactly one comma, the
     * previous token ends an expression, and the rest of the line has no `]` that
     * could pair with it (an index always closes on its own line, and is never empty).
     */
    private fun isRangeClosingBracket(): Boolean {
        val top = brackets.lastOrNull() ?: return false
        if ((top.kind != '[' && top.kind != ']') || top.commas != 1 || !lastEndsExpression()) return false
        if (lastTokenKind == TokenKind.INT_LIT || lastTokenKind == TokenKind.FLOAT_LIT) return true
        if (filterFollows() || executorFollows()) return true
        // `∃ j ∈ [0, n[: ¬(∃ m ∈ ]j, n[: …)`: what follows is the `:` of a quantifier, which begins no index
        // (the empty map `[:]` aside), whatever brackets the rest of the line has.
        var next = pos + 1
        while (next < len && (src[next] == ' ' || src[next] == '\t')) next++
        if (next < len && src[next] == ':' && !(next + 1 < len && src[next + 1] == ']')) return true
        var i = pos + 1
        var depth = 0
        var parens = 0
        var first = true
        while (i < len) {
            val ch = src[i]
            if (ch == '\n') return true
            if (ch == ' ' || ch == '\t') { i++; continue }
            when (ch) {
                '[' -> depth++
                ']' -> { if (depth == 0) return first; depth-- }
                '(', '{' -> parens++
                ')', '}' -> { if (parens == 0) return true; parens-- }
                '"' -> { i++; while (i < len && src[i] != '"' && src[i] != '\n') { if (src[i] == '\\') i++; i++ } }
            }
            first = false
            i++
        }
        return true
    }

    /**
     * True when the filter of a comprehension follows the `[` at [pos]: `[x for i in [0, n[ if p(i)]`.
     * An `if` there could also begin an index, `xs[if c then 1 else 2]`, which has a `then`.
     */
    private fun filterFollows(): Boolean {
        var i = pos + 1
        while (i < len && (src[i] == ' ' || src[i] == '\t')) i++
        if (!src.startsWith("if", i) || i + 2 >= len || !(src[i + 2] == ' ' || src[i + 2] == '(')) return false
        val line = src.substring(i, src.indexOf('\n', i).let { if (it < 0) len else it })
        return !Regex("(?<![\\p{L}\\p{N}_])then(?![\\p{L}\\p{N}_])").containsMatchIn(line)
    }

    /**
     * True when `par` or `gpu` and then the end of a comprehension follow the `[` at [pos]: `[f(i) for i in [0, n[ gpu]`.
     * The space is what tells it from the index `n[gpu]` of a variable that has one of those names.
     */
    private fun executorFollows(): Boolean {
        var i = pos + 1
        if (i >= len || src[i] != ' ') return false
        while (i < len && src[i] == ' ') i++
        if (!src.startsWith("par", i) && !src.startsWith("gpu", i)) return false
        i += 3
        while (i < len && src[i] == ' ') i++
        return i < len && src[i] == ']'
    }

    // ── String-interpolation mode stack ──────────────────────────────────────

    private enum class LexMode { NORMAL, STRING, INTERP }

    /** Current mode stack; bottom is always NORMAL. */
    private val modeStack = ArrayDeque<LexMode>().also { it.addLast(LexMode.NORMAL) }

    private val currentMode get() = modeStack.last()

    /**
     * Depth of `{` inside an INTERP mode segment.
     * We push/pop this alongside the mode stack so nested `{}` work correctly.
     */
    private val interpBraceDepth = ArrayDeque<Int>()

    // ── Token queue ──────────────────────────────────────────────────────────

    /**
     * Tokens queued for future [nextToken] calls.
     * The lexer sometimes needs to emit multiple tokens from one logical step
     * (e.g. several DEDENTs, or STR_TEXT + INTERP_START).
     */
    private val pending = ArrayDeque<Token>()

    // ─────────────────────────────────────────────────────────────────────────
    // Public API
    // ─────────────────────────────────────────────────────────────────────────

    /** Collect all tokens up to and including EOF. */
    fun tokenize(): List<Token> {
        val tokens = mutableListOf<Token>()
        while (true) {
            val tok = nextToken()
            tokens.add(tok)
            if (tok.kind == TokenKind.EOF) break
        }
        return tokens
    }

    /** Return the next [Token], advancing the internal position. */
    fun nextToken(): Token {
        if (pending.isNotEmpty()) {
            val t = pending.removeFirst()
            updateLastTokenKind(t)
            return t
        }

        val t = when (currentMode) {
            LexMode.STRING -> lexStringContent()
            LexMode.NORMAL, LexMode.INTERP -> lexNormal()
        }
        updateLastTokenKind(t)
        return t
    }

    private fun updateLastTokenKind(t: Token) {
        // Only track meaningful tokens; ignore whitespace surrogates NEWLINE/INDENT/DEDENT
        // so that `[\n  0, 3[` still treats the final `[` as a range closer.
        when (t.kind) {
            TokenKind.NEWLINE, TokenKind.INDENT, TokenKind.DEDENT -> { atLineStart = true }
            else -> { atLineStart = false; cBlockHeader = lastTokenKind == TokenKind.AT && t.kind == TokenKind.IDENT && (t.text == "c" || t.text == "cpp"); lastTokenKind = t.kind }
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Normal-mode lexing
    // ─────────────────────────────────────────────────────────────────────────

    private fun lexNormal(): Token {
        // After a NEWLINE we must process indentation before the next token.
        if (pendingIndent) {
            pendingIndent = false
            val indentTok = processIndent()
            if (indentTok != null) {
                // There may be additional DEDENTs queued in `pending`.
                if (pending.isNotEmpty()) {
                    pending.addFirst(indentTok)
                    return pending.removeFirst()
                }
                return indentTok
            }
            // processIndent may have queued tokens (multiple DEDENTs) but returned null
            // when the first queued token should be the indent result.
            if (pending.isNotEmpty()) return pending.removeFirst()
        }

        skipInlineWhitespace()

        if (pos >= len) return emitEof()

        val c = src[pos]

        // Newlines
        if (c == '\n' || c == '\r') return lexNewline()

        // Comments
        if (c == '/' && peek(1) == '/') { skipLineComment(); return nextToken() }
        if (c == '/' && peek(1) == '*') {
            if (peek(2) == '*') return lexDocComment()
            skipBlockComment()
            return nextToken()
        }

        // Raw string literals — must be checked before identifiers because 'r' is a valid ident start
        if (c == 'r' && peek(1) == '"') return lexRawString()

        // Identifiers & keywords (including Unicode letters, π, ∞, math symbols)
        if (isIdentStart(c)) return lexIdentOrKeyword()

        // Numeric literals
        if (c.isDigit()) return lexNumber()
        // Negative-exponent floats starting with '.': not valid in Nordvest (must start with digit)

        // Character literals
        if (c == '\'') return lexCharLit()

        // String literals
        if (c == '"') return lexStringStart()

        // Operators and punctuation
        return lexSymbol()
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Whitespace & comments
    // ─────────────────────────────────────────────────────────────────────────

    /** Skip spaces and tabs on the current line (NOT newlines). */
    private fun skipInlineWhitespace() {
        while (pos < len && (src[pos] == ' ' || src[pos] == '\t')) advance()
    }

    /** Every `//` and `/* */` comment met so far, in source order. Doc comments are tokens instead. */
    val comments = ArrayList<Comment>()

    /** The lines that end with a bracket still open: what is written there goes on, on the next line. */
    val openLines = HashSet<Int>()

    private fun recordComment(start: SourceLocation, from: Int) {
        var i = from - 1
        while (i >= 0 && (src[i] == ' ' || src[i] == '\t')) i--
        val ownLine = i < 0 || src[i] == '\n' || src[i] == '\r'
        var j = pos; var newlines = 0
        while (j < len && (src[j] == ' ' || src[j] == '\t' || src[j] == '\r' || src[j] == '\n') && newlines < 2) { if (src[j] == '\n') newlines++; j++ }
        comments += Comment(start.line, start.col, src.substring(from, pos).trimEnd(), ownLine, blankAfter = newlines >= 2)
    }

    private fun skipLineComment() {
        val start = location(); val from = pos
        // consume '//'
        advance(); advance()
        while (pos < len && src[pos] != '\n' && src[pos] != '\r') advance()
        recordComment(start, from)
    }

    private fun skipBlockComment() {
        val start = location(); val from = pos
        advance(); advance() // consume '/*'
        while (pos < len) {
            if (src[pos] == '*' && peek(1) == '/') {
                advance(); advance()
                recordComment(start, from)
                return
            }
            if (src[pos] == '\n' || src[pos] == '\r') advanceNewline()
            else advance()
        }
        problem(LexerError.UnterminatedBlockComment(start))
        recordComment(start, from)
    }

    private fun lexDocComment(): Token {
        val start = location(); val from = pos
        val sb = StringBuilder()
        advance(); advance(); advance() // consume '/**'
        while (pos < len) {
            if (src[pos] == '*' && peek(1) == '/') {
                advance(); advance()
                break
            }
            if (src[pos] == '\n' || src[pos] == '\r') {
                sb.append('\n')
                advanceNewline()
            } else {
                sb.append(src[pos])
                advance()
            }
        }
        // Also with the comments, as every other doc comment is: the formatter writes it back from there.
        recordComment(start, from)
        return Token(TokenKind.DOC_COMMENT, sb.toString(), span(start))
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Newlines & indentation
    // ─────────────────────────────────────────────────────────────────────────

    /** The last two tokens were `@c` or `@cpp`: the indented lines that follow are C, not Nordvest. */
    private var cBlockHeader = false

    /**
     * Takes the lines indented deeper than the current block as one [TokenKind.C_SOURCE] token,
     * verbatim but for the common indentation. Blank lines inside the block are kept.
     */
    private fun lexCSource(): Token {
        val start = location()
        val outer = indentStack.last()
        val lines = ArrayList<String>()
        while (pos < len) {
            var i = pos; var spaces = 0
            while (i < len && (src[i] == ' ' || src[i] == '\t')) { spaces += if (src[i] == '\t') 4 else 1; i++ }
            val blank = i >= len || src[i] == '\n' || src[i] == '\r'
            if (!blank && spaces <= outer) break
            var e = i
            while (e < len && src[e] != '\n' && src[e] != '\r') e++
            lines += if (blank) "" else src.substring(pos, e)
            while (pos < e) advance()
            if (pos < len) advanceNewline()
        }
        while (lines.isNotEmpty() && lines.last().isEmpty()) lines.removeAt(lines.size - 1)
        val margin = lines.filter { it.isNotEmpty() }.minOfOrNull { l -> l.length - l.trimStart().length } ?: 0
        return Token(TokenKind.C_SOURCE, lines.joinToString("\n") { if (it.isEmpty()) "" else it.substring(margin).trimEnd() }, span(start))
    }

    /**
     * At the end of a line: a `{` that the line ends just after, or after the `→` of its parameters, holds
     * statements on the lines below (`xs.forEach { x →`). From here to its `}` the brackets around it do
     * not join lines. The line the brace is on becomes a level of indentation where it is deeper than the
     * block it stands in (an argument on a line of its own), so that the body is measured against it.
     */
    private fun blockBegins() {
        val top = brackets.lastOrNull() ?: return
        if (top.kind != '{' || top.outside >= 0 || modeStack.size != 1) return
        if (lastTokenKind != TokenKind.ARROW && lastTokenKind != TokenKind.LBRACE) return
        top.outside = bracketDepth - 1
        bracketDepth = 0
        var lineStart = pos
        while (lineStart > 0 && src[lineStart - 1] != '\n') lineStart--
        var spaces = 0
        var i = lineStart
        while (i < len && (src[i] == ' ' || src[i] == '\t')) { spaces += if (src[i] == ' ') 1 else 4; i++ }
        if (spaces > indentStack.last()) { indentStack.addLast(spaces); top.own = true }
        top.floor = indentStack.size
    }

    /** The `}` of a block: the lines of the block end here, whether or not the brace has a line to itself. */
    private fun blockEnds(top: Bracket, at: SourceLocation) {
        if (indentStack.size > top.floor) {
            if (!atLineStart) pending.addLast(Token(TokenKind.NEWLINE, "\n", SourceSpan(at, at)))
            while (indentStack.size > top.floor) { indentStack.removeLast(); pending.addLast(Token(TokenKind.DEDENT, "", SourceSpan(at, at))) }
        }
        if (top.own && indentStack.size > 1) indentStack.removeLast()
        bracketDepth = top.outside + 1
    }

    private fun lexNewline(): Token {
        val start = location()
        // A string ends on its line, so an interpolation still open here never closes.
        if (tolerant && modeStack.size > 1) { errors += LexerError.UnterminatedString(start); abandonString() }
        blockBegins()
        if (bracketDepth > 0) openLines += start.line
        advanceNewline()
        if (cBlockHeader && bracketDepth == 0) {
            cBlockHeader = false
            val source = lexCSource()
            pendingIndent = true
            pending.addLast(Token(TokenKind.NEWLINE, "\n", span(start)))
            return source
        }
        // Skip additional blank / comment-only lines without emitting NEWLINE for them.
        while (pos < len && isBlankOrCommentLine()) {
            skipBlankOrCommentLine()
        }
        return if (bracketDepth > 0) {
            // Inside open brackets: suppress NEWLINE, schedule indent processing.
            pendingIndent = true
            nextToken()
        } else {
            pendingIndent = true
            Token(TokenKind.NEWLINE, "\n", span(start))
        }
    }

    /** Returns true if the current position starts a blank or comment-only line. */
    private fun isBlankOrCommentLine(): Boolean {
        var i = pos
        while (i < len && (src[i] == ' ' || src[i] == '\t')) i++
        if (i >= len) return true
        if (src[i] == '\n' || src[i] == '\r') return true
        if (src[i] == '/' && i + 1 < len && src[i + 1] == '/') return true
        if (src[i] == '/' && i + 1 < len && src[i + 1] == '*') return true
        return false
    }

    private fun skipBlankOrCommentLine() {
        // Skip leading whitespace
        while (pos < len && (src[pos] == ' ' || src[pos] == '\t')) advance()
        when {
            pos >= len -> return
            src[pos] == '\n' || src[pos] == '\r' -> advanceNewline()
            src[pos] == '/' && peek(1) == '/' -> {
                skipLineComment()
                if (pos < len && (src[pos] == '\n' || src[pos] == '\r')) advanceNewline()
            }
            src[pos] == '/' && peek(1) == '*' -> {
                skipBlockComment()
                // may span multiple lines; keep going
                if (pos < len && (src[pos] == '\n' || src[pos] == '\r')) advanceNewline()
            }
        }
    }

    /**
     * Process indentation at the start of a logical line.
     * Returns the INDENT token if one should be emitted, or null.
     * Additional DEDENT tokens (when dedenting multiple levels) are pushed to [pending].
     */
    private fun processIndent(): Token? {
        if (bracketDepth > 0) return null
        if (pos >= len) {
            // EOF: emit DEDENTs back to base level
            return emitDedentsToLevel(0, location())
        }

        val (spaces, hasMixed) = countIndent()
        if (hasMixed) problem(LexerError.MixedIndentation(location()))

        val current = indentStack.last()
        // Inside the block of a lambda a line cannot end more than the block: what is further out waits for its `}`.
        val block = brackets.lastOrNull()?.takeIf { it.outside >= 0 }
        if (block != null && spaces < indentStack[block.floor - 1]) return emitDedentsToLevel(indentStack[block.floor - 1], location())
        return when {
            spaces > current -> {
                indentStack.addLast(spaces)
                Token(TokenKind.INDENT, "", location().let { SourceSpan(it, it) }.let {
                    Token(TokenKind.INDENT, "", it)
                }.span)
            }
            spaces < current -> emitDedentsToLevel(spaces, location())
            else -> null
        }
    }

    /** Count leading spaces on the current line. Returns (count, hasMixed). */
    private fun countIndent(): Pair<Int, Boolean> {
        var spaces = 0
        var seenSpace = false
        var seenTab = false
        var i = pos
        while (i < len && (src[i] == ' ' || src[i] == '\t')) {
            if (src[i] == ' ') { seenSpace = true; spaces++ }
            else { seenTab = true; spaces += 4 }
            i++
        }
        return Pair(spaces, seenSpace && seenTab)
    }

    /**
     * Pop indent levels until [target] is reached; emit DEDENTs.
     * Returns the first DEDENT (or null if already at target), queuing the rest.
     */
    private fun emitDedentsToLevel(target: Int, loc: SourceLocation): Token? {
        if (indentStack.last() == target) return null
        val dedents = mutableListOf<Token>()
        while (indentStack.last() > target) {
            indentStack.removeLast()
            dedents.add(Token(TokenKind.DEDENT, "", SourceSpan(loc, loc)))
        }
        if (indentStack.last() != target) {
            problem(LexerError.IndentMismatch(target, indentStack.toList(), loc))
            indentStack.addLast(target)
        }
        if (dedents.isEmpty()) return null
        // Queue all but the first
        for (i in 1 until dedents.size) pending.addLast(dedents[i])
        return dedents[0]
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Identifiers & keywords
    // ─────────────────────────────────────────────────────────────────────────

    private fun lexIdentOrKeyword(): Token {
        val start = location()
        val sb = StringBuilder()

        // Handle single-char Unicode symbols that map directly to operator tokens
        val c = src[pos]
        val unicodeOp = unicodeOperatorToken(c)
        if (unicodeOp != null) {
            advance()
            // Check for compound assignments: ⊕= ÷=
            if (pos < len && src[pos] == '=') {
                val compound = when (unicodeOp) {
                    TokenKind.XOR_OP -> TokenKind.XOR_ASSIGN
                    TokenKind.INT_DIV -> TokenKind.INT_DIV_ASSIGN
                    else -> null
                }
                if (compound != null) {
                    advance()
                    return Token(compound, src.substring(start.offset, pos), span(start))
                }
            }
            return Token(unicodeOp, c.toString(), span(start))
        }

        // Regular identifier
        while (pos < len && isIdentContinue(src[pos])) {
            sb.append(src[pos])
            advance()
        }
        val text = sb.toString()

        // Raw string: r"..." — 'r' followed immediately by '"'
        // This case is handled in lexNormal() before reaching here, so 'r' alone is an ident.

        // Standalone `_` is the wildcard token, not an identifier
        if (text == "_") return Token(TokenKind.UNDERSCORE, "_", span(start))

        val keyword = KEYWORDS[text]
        // `xor=`, the ASCII spelling of `⊕=`.
        if (keyword == TokenKind.XOR && pos + 1 < len && src[pos] == '=' && src[pos + 1] != '=') {
            advance()
            return Token(TokenKind.XOR_ASSIGN, "xor=", span(start))
        }
        return if (keyword != null) {
            Token(keyword, text, span(start))
        } else {
            Token(TokenKind.IDENT, text, span(start))
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Numeric literals
    // ─────────────────────────────────────────────────────────────────────────

    private fun lexNumber(): Token {
        val start = location()
        val startPos = pos

        // Check for base prefixes
        if (src[pos] == '0' && pos + 1 < len) {
            when (src[pos + 1]) {
                'x', 'X' -> return lexHexInt(start)
                'b', 'B' -> return lexBinaryInt(start)
                'o', 'O' -> return lexOctalInt(start)
            }
        }

        // Decimal integer or float
        while (pos < len && (src[pos].isDigit() || src[pos] == '_')) advance()

        val isFloat = (pos < len && src[pos] == '.' && pos + 1 < len && src[pos + 1].isDigit()) ||
                      (pos < len && (src[pos] == 'e' || src[pos] == 'E'))

        if (isFloat) {
            if (pos < len && src[pos] == '.') {
                advance() // consume '.'
                while (pos < len && (src[pos].isDigit() || src[pos] == '_')) advance()
            }
            if (pos < len && (src[pos] == 'e' || src[pos] == 'E')) {
                advance()
                if (pos < len && (src[pos] == '+' || src[pos] == '-')) advance()
                while (pos < len && src[pos].isDigit()) advance()
            }
            return Token(TokenKind.FLOAT_LIT, src.substring(startPos, pos), span(start))
        }

        return Token(TokenKind.INT_LIT, src.substring(startPos, pos), span(start))
    }

    private fun lexHexInt(start: SourceLocation): Token {
        val startPos = pos
        advance(); advance() // '0x'
        while (pos < len && (src[pos].isHexDigit() || src[pos] == '_')) advance()
        return Token(TokenKind.INT_LIT, src.substring(startPos, pos), span(start))
    }

    private fun lexBinaryInt(start: SourceLocation): Token {
        val startPos = pos
        advance(); advance() // '0b'
        while (pos < len && (src[pos] == '0' || src[pos] == '1' || src[pos] == '_')) advance()
        return Token(TokenKind.INT_LIT, src.substring(startPos, pos), span(start))
    }

    private fun lexOctalInt(start: SourceLocation): Token {
        val startPos = pos
        advance(); advance() // '0o'
        while (pos < len && (src[pos] in '0'..'7' || src[pos] == '_')) advance()
        return Token(TokenKind.INT_LIT, src.substring(startPos, pos), span(start))
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Character literals
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * What follows `\u`: four hexadecimal digits, or one to six in braces (`\u00E9`, `\u{1F600}`), which is
     * read past. Gives the code point, or null where it is not written so or is no character
     * (beyond U+10FFFF, or half of a surrogate pair), and then reads past nothing.
     */
    private fun codePointEscape(): Int? {
        val braced = pos < len && src[pos] == '{'
        var end = if (braced) pos + 1 else pos
        while (end < len && src[end].isHexDigit() && end - pos < (if (braced) 7 else 4)) end++
        val digits = src.substring(if (braced) pos + 1 else pos, end)
        if (braced && (end >= len || src[end] != '}')) return null
        if (digits.isEmpty() || (!braced && digits.length != 4)) return null
        val value = digits.toInt(16)
        if (value > 0x10FFFF || value in 0xD800..0xDFFF) return null
        repeat(end - pos + (if (braced) 1 else 0)) { advance() }
        return value
    }

    private fun lexCharLit(): Token {
        val start = location()
        val startPos = pos
        /** With [tolerant], what there is of the literal. */
        fun broken(): Token { problem(LexerError.InvalidCharLiteral(start)); return Token(TokenKind.CHAR_LIT, src.substring(startPos, pos), span(start)) }
        fun atEnd() = pos >= len || (tolerant && (src[pos] == '\n' || src[pos] == '\r'))
        advance() // consume opening '\''
        if (atEnd()) return broken()
        if (src[pos] == '\\') {
            advance() // consume '\'
            if (atEnd()) return broken()
            val esc = src[pos]
            advance()
            if (esc == 'u') {
                if (codePointEscape() == null) return broken()
            } else if (esc !in "ntr\\'\"0") {
                problem(LexerError.InvalidEscape(esc, location()))
            }
        } else {
            // One code point, which beyond U+FFFF is two units here.
            val pair = src[pos].isHighSurrogate() && pos + 1 < len && src[pos + 1].isLowSurrogate()
            advance()
            if (pair) advance()
        }
        if (pos >= len || src[pos] != '\'') return broken()
        advance() // consume closing '\''
        return Token(TokenKind.CHAR_LIT, src.substring(startPos, pos), span(start))
    }

    // ─────────────────────────────────────────────────────────────────────────
    // String literals (with interpolation)
    // ─────────────────────────────────────────────────────────────────────────

    private fun lexStringStart(): Token {
        val start = location()
        advance() // consume opening '"'
        modeStack.addLast(LexMode.STRING)
        return Token(TokenKind.STR_START, "\"", span(start))
    }

    /** Called when [currentMode] is STRING. Lex until `{`, `"`, or an escape. */
    private fun lexStringContent(): Token {
        val start = location()
        if (pos >= len) {
            problem(LexerError.UnterminatedString(start))
            abandonString()
            return lexNormal()
        }
        return when (src[pos]) {
            '"' -> {
                val s = location()
                advance() // consume closing '"'
                modeStack.removeLast()
                Token(TokenKind.STR_END, "\"", span(s))
            }
            '{' -> {
                val s = location()
                advance() // consume '{'
                modeStack.addLast(LexMode.INTERP)
                interpBraceDepth.addLast(1)
                open('I')
                Token(TokenKind.INTERP_START, "{", span(s))
            }
            else -> {
                val sb = StringBuilder()
                val startPos = pos
                loop@ while (pos < len) {
                    when (src[pos]) {
                        '"', '{' -> break@loop
                        '\\' -> {
                            // Preserve escape sequence raw (the parser/evaluator resolves it)
                            sb.append(src[pos])
                            advance()
                            if (pos >= len) { problem(LexerError.UnterminatedString(start)); break@loop }
                            val esc = src[pos]
                            if (tolerant && (esc == '\n' || esc == '\r')) continue@loop
                            if (esc !in "ntr\\'\"0{u") problem(LexerError.InvalidEscape(esc, location()))
                            sb.append(src[pos])
                            advance()
                            if (esc == 'u') {
                                val from = pos
                                if (codePointEscape() == null) problem(LexerError.InvalidEscape('u', location()))
                                sb.append(src, from, pos)
                            }
                        }
                        '\n', '\r' -> {
                            problem(LexerError.UnterminatedString(start))
                            abandonString()
                            return if (pos > startPos) Token(TokenKind.STR_TEXT, sb.toString(), span(start)) else lexNormal()
                        }
                        else -> { sb.append(src[pos]); advance() }
                    }
                }
                Token(TokenKind.STR_TEXT, sb.toString(), span(start))
            }
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Raw string literals
    // ─────────────────────────────────────────────────────────────────────────

    private fun lexRawString(): Token {
        val start = location()
        val startPos = pos
        advance() // consume 'r'

        // Multi-line: r"""..."""
        if (pos + 2 < len && src[pos] == '"' && src[pos + 1] == '"' && src[pos + 2] == '"') {
            advance(); advance(); advance() // consume '"""'
            val sb = StringBuilder()
            while (pos < len) {
                if (pos + 2 < len && src[pos] == '"' && src[pos + 1] == '"' && src[pos + 2] == '"') {
                    advance(); advance(); advance() // consume closing '"""'
                    break
                }
                if (src[pos] == '\n' || src[pos] == '\r') {
                    sb.append('\n')
                    advanceNewline()
                } else {
                    sb.append(src[pos])
                    advance()
                }
                if (pos >= len) { problem(LexerError.UnterminatedString(start)); break }
            }
            return Token(TokenKind.RAW_STRING_LIT, src.substring(startPos, pos), span(start))
        }

        // Single-line: r"..."
        advance() // consume '"'
        while (pos < len && src[pos] != '"' && src[pos] != '\n' && src[pos] != '\r') advance()
        if (pos >= len || src[pos] != '"') problem(LexerError.UnterminatedString(start))
        else advance() // consume closing '"'
        return Token(TokenKind.RAW_STRING_LIT, src.substring(startPos, pos), span(start))
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Symbols & operators
    // ─────────────────────────────────────────────────────────────────────────

    private fun lexSymbol(): Token {
        val start = location()
        val c = src[pos]

        // INTERP mode: track brace depth to close on matching '}'
        if (currentMode == LexMode.INTERP && c == '}') {
            val depth = interpBraceDepth.last() - 1
            return if (depth == 0) {
                interpBraceDepth.removeLast()
                modeStack.removeLast() // pop INTERP
                close()
                advance()
                Token(TokenKind.INTERP_END, "}", span(start))
            } else {
                interpBraceDepth[interpBraceDepth.size - 1] = depth
                advance()
                close()
                Token(TokenKind.RBRACE, "}", span(start))
            }
        }

        return when (c) {
            '(' -> { open('('); advance(); Token(TokenKind.LPAREN, "(", span(start)) }
            ')' -> { close(); advance(); Token(TokenKind.RPAREN, ")", span(start)) }
            '[' -> {
                // Interval notation: the last bracket of `[a, b[` and `]a, b[` closes.
                val rangeClose = isRangeClosingBracket()
                if (rangeClose) close() else open('[')
                advance()
                Token(TokenKind.LBRACKET, "[", span(start), rangeClose)
            }
            ']' -> {
                // Where an expression must start, `]` opens an interval: `]a, b]`.
                val top = brackets.lastOrNull()?.kind
                val closesList = (top == '[' || top == ']') &&
                    (lastTokenKind == TokenKind.COMMA || lastTokenKind == TokenKind.LBRACKET || lastTokenKind == TokenKind.COLON)
                // `[Task<int>]`: after the `>` of a generic type, `]` closes the bracket it is in.
                val closesGeneric = top == '[' && (lastTokenKind == TokenKind.GT || lastTokenKind == TokenKind.RSHIFT)
                val rangeOpen = !(lastEndsExpression() || closesList || closesGeneric)
                if (rangeOpen) open(']') else close()
                advance()
                Token(TokenKind.RBRACKET, "]", span(start), rangeOpen = rangeOpen)
            }
            '{' -> {
                open('{')
                if (currentMode == LexMode.INTERP) {
                    interpBraceDepth[interpBraceDepth.size - 1]++
                }
                advance()
                Token(TokenKind.LBRACE, "{", span(start))
            }
            '}' -> {
                val top = brackets.lastOrNull()
                if (top != null && top.kind == '{' && top.outside >= 0) blockEnds(top, start)
                close()
                advance()
                val brace = Token(TokenKind.RBRACE, "}", span(start))
                if (pending.isEmpty()) brace else { pending.addLast(brace); pending.removeFirst() }
            }

            '.' -> { advance(); Token(TokenKind.DOT, ".", span(start)) }
            ',' -> { brackets.lastOrNull()?.let { it.commas++ }; advance(); Token(TokenKind.COMMA, ",", span(start)) }
            ':' -> {
                advance()
                val colon = Token(TokenKind.COLON, ":", span(start))
                // Directly inside an interpolation, `:` starts a format specifier: raw text up to `}`.
                val quantifiers = currentMode == LexMode.INTERP && brackets.lastOrNull()?.kind == 'I' && rangesBefore(pos - 1) > brackets.last().colons
                if (quantifiers) brackets.last().colons++
                if (currentMode == LexMode.INTERP && brackets.lastOrNull()?.kind == 'I' && !quantifiers) {
                    val specStart = location()
                    val sb = StringBuilder()
                    while (pos < len && src[pos] != '}' && src[pos] != '"' && src[pos] != '\n') { sb.append(src[pos]); advance() }
                    if (sb.isNotEmpty()) pending.addLast(Token(TokenKind.STR_TEXT, sb.toString(), span(specStart)))
                }
                colon
            }
            ';' -> { advance(); Token(TokenKind.SEMICOLON, ";", span(start)) }
            '@' -> { advance(); Token(TokenKind.AT, "@", span(start)) }
            '_' -> {
                // '_' may be the start of an identifier or a standalone wildcard.
                // If followed by an ident-continue char it is part of an identifier —
                // but isIdentStart() catches the '_' case, so we should not reach here
                // with '_' as the first char unless it's standalone. Emit UNDERSCORE.
                advance()
                Token(TokenKind.UNDERSCORE, "_", span(start))
            }

            '+' -> when {
                peek(1) == '=' -> { advance(); advance(); Token(TokenKind.PLUS_ASSIGN, "+=", span(start)) }
                else -> { advance(); Token(TokenKind.PLUS, "+", span(start)) }
            }
            '-' -> when {
                peek(1) == '>' -> { advance(); advance(); Token(TokenKind.ARROW, "->", span(start)) }
                peek(1) == '=' -> { advance(); advance(); Token(TokenKind.MINUS_ASSIGN, "-=", span(start)) }
                else -> { advance(); Token(TokenKind.MINUS, "-", span(start)) }
            }
            '*' -> when {
                peek(1) == '=' -> { advance(); advance(); Token(TokenKind.STAR_ASSIGN, "*=", span(start)) }
                else -> { advance(); Token(TokenKind.STAR, "*", span(start)) }
            }
            '/' -> when {
                // '//' already handled above (line comment); '/*' already handled.
                peek(1) == '=' -> { advance(); advance(); Token(TokenKind.SLASH_ASSIGN, "/=", span(start)) }
                else -> { advance(); Token(TokenKind.SLASH, "/", span(start)) }
            }
            '%' -> when {
                peek(1) == '=' -> { advance(); advance(); Token(TokenKind.MOD_ASSIGN, "%=", span(start)) }
                else -> { advance(); Token(TokenKind.MOD, "%", span(start)) }
            }
            '^' -> { advance(); Token(TokenKind.POWER, "^", span(start)) }

            '&' -> when {
                peek(1) == '&' -> { advance(); advance(); Token(TokenKind.AND, "&&", span(start)) }
                peek(1) == '=' -> { advance(); advance(); Token(TokenKind.AMP_ASSIGN, "&=", span(start)) }
                else -> { advance(); Token(TokenKind.AMP, "&", span(start)) }
            }
            '|' -> when {
                peek(1) == '>' -> { advance(); advance(); Token(TokenKind.PIPELINE, "|>", span(start)) }
                peek(1) == '|' -> { advance(); advance(); Token(TokenKind.OR, "||", span(start)) }
                peek(1) == '=' -> { advance(); advance(); Token(TokenKind.PIPE_ASSIGN, "|=", span(start)) }
                else -> { advance(); Token(TokenKind.PIPE, "|", span(start)) }
            }
            '~' -> { advance(); Token(TokenKind.TILDE, "~", span(start)) }

            '<' -> when {
                peek(1) == '<' && peek(2) == '=' -> { advance(); advance(); advance(); Token(TokenKind.LSHIFT_ASSIGN, "<<=", span(start)) }
                peek(1) == '<' -> { advance(); advance(); Token(TokenKind.LSHIFT, "<<", span(start)) }
                peek(1) == '=' -> { advance(); advance(); Token(TokenKind.LEQ, "<=", span(start)) }
                else -> { advance(); Token(TokenKind.LT, "<", span(start)) }
            }
            '>' -> when {
                peek(1) == '>' && peek(2) == '=' -> { advance(); advance(); advance(); Token(TokenKind.RSHIFT_ASSIGN, ">>=", span(start)) }
                peek(1) == '>' -> { advance(); advance(); Token(TokenKind.RSHIFT, ">>", span(start)) }
                peek(1) == '=' -> { advance(); advance(); Token(TokenKind.GEQ, ">=", span(start)) }
                else -> { advance(); Token(TokenKind.GT, ">", span(start)) }
            }
            '=' -> when {
                peek(1) == '=' && peek(2) == '>' -> { advance(); advance(); advance(); Token(TokenKind.IMPLIES, "==>", span(start)) }
                peek(1) == '=' -> { advance(); advance(); Token(TokenKind.EQ, "==", span(start)) }
                else -> { advance(); Token(TokenKind.ASSIGN, "=", span(start)) }
            }
            '!' -> when {
                peek(1) == '=' -> { advance(); advance(); Token(TokenKind.NEQ, "!=", span(start)) }
                // `!in`, the ASCII spelling of `∉`. `in` is a keyword, so `!` cannot be negating a name here.
                peek(1) == 'i' && peek(2) == 'n' && !isIdentContinue(peek(3)) -> {
                    advance(); advance(); advance(); Token(TokenKind.NOT_ELEM_OF, "!in", span(start))
                }
                else -> { advance(); Token(TokenKind.BANG, "!", span(start)) }
            }
            '?' -> when {
                peek(1) == '.' -> { advance(); advance(); Token(TokenKind.DOT_QUEST, "?.", span(start)) }
                peek(1) == '?' -> { advance(); advance(); Token(TokenKind.NULL_COALESCE, "??", span(start)) }
                peek(1) == '|' && peek(2) == '>' -> { advance(); advance(); advance(); Token(TokenKind.NIL_PIPELINE, "?|>", span(start)) }
                peek(1) == '▷' -> { advance(); advance(); Token(TokenKind.NIL_PIPELINE, Symbols.NIL_PIPELINE, span(start)) }
                else -> { advance(); Token(TokenKind.QUEST, "?", span(start)) }
            }

            else -> {
                advance()
                problem(if (c == '\\' && currentMode == LexMode.INTERP) LexerError.EscapeInInterpolation(start) else LexerError.UnexpectedChar(c, start))
                // A run of them is left out in one step.
                while (pos < len && !isIdentStart(src[pos]) && !src[pos].isDigit() && src[pos] !in " \t\r\n\"'()[]{}.,:;@_+-*/%^&|~<>=!?") advance()
                lexNormal()
            }
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // EOF
    // ─────────────────────────────────────────────────────────────────────────

    private fun emitEof(): Token {
        // Before EOF, emit any remaining DEDENTs.
        val loc = location()
        val dedentTok = emitDedentsToLevel(0, loc)
        if (dedentTok != null) {
            pending.addLast(Token(TokenKind.EOF, "", SourceSpan(loc, loc)))
            return dedentTok
        }
        return Token(TokenKind.EOF, "", SourceSpan(loc, loc))
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Position helpers
    // ─────────────────────────────────────────────────────────────────────────

    private fun advance() {
        if (pos < len) {
            col++
            pos++
        }
    }

    /** Advance past a newline sequence (\n or \r\n or \r), updating line/col. */
    private fun advanceNewline() {
        if (pos < len && src[pos] == '\r') {
            pos++
            col = 1
            if (pos < len && src[pos] == '\n') pos++
        } else if (pos < len && src[pos] == '\n') {
            pos++
            col = 1
        }
        line++
        col = 1
    }

    private fun peek(offset: Int): Char = if (pos + offset < len) src[pos + offset] else '\u0000'

    private fun location(): SourceLocation = SourceLocation(pos, line, col)
    private fun span(start: SourceLocation): SourceSpan = SourceSpan(start, location())

    // ─────────────────────────────────────────────────────────────────────────
    // Character classification
    // ─────────────────────────────────────────────────────────────────────────

    private fun isIdentStart(c: Char): Boolean =
        Character.isUnicodeIdentifierStart(c) || c == '_' || isUnicodeMathSymbol(c)

    private fun isIdentContinue(c: Char): Boolean =
        Character.isUnicodeIdentifierPart(c) || isUnicodeMathSymbol(c)

    /**
     * Returns the [TokenKind] for a single-character Unicode math/logical symbol,
     * or null if the character should be lexed as an identifier character instead.
     */
    private fun unicodeOperatorToken(c: Char): TokenKind? = Symbols.of(c)?.kind

    /**
     * Returns true for Unicode math symbols that the lexer handles as operator tokens
     * (so they should not be treated as identifier characters despite what
     * [Character.isUnicodeIdentifierStart] may say).
     */
    private fun isUnicodeMathSymbol(c: Char): Boolean = unicodeOperatorToken(c) != null

    private fun Char.isHexDigit(): Boolean = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'
}
