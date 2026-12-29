package nv.compiler.lexer

/** Base class for all errors produced by the [Lexer]. */
sealed class LexerError(
    message: String,
    val location: SourceLocation,
) : Exception(message) {

    /** A character that does not begin any valid token. */
    class UnexpectedChar(
        val char: Char,
        location: SourceLocation,
    ) : LexerError(
        "Unexpected character '${char.toPrintable()}' (U+${char.code.toString(16).uppercase().padStart(4, '0')})",
        location,
    )

    /** A backslash in the expression of an interpolation: the writer meant the brace before it as text. */
    class EscapeInInterpolation(location: SourceLocation) : LexerError(
        "`\\` stands inside `{…}`, and `{` in a string starts an interpolation, which holds an expression; " +
            "for the brace itself write `\\{`, or use a raw string `r\"…\"`",
        location,
    )

    /**
     * A DEDENT did not match any level on the indent stack.
     * (e.g., the file indents by 4 then 6, then dedents to 5 — which is not a known level.)
     */
    class IndentMismatch(
        val got: Int,
        val expected: List<Int>,
        location: SourceLocation,
    ) : LexerError(
        "Indentation mismatch: got $got spaces, " +
            "which does not match any enclosing level $expected",
        location,
    )

    /** Tabs and spaces mixed on the same indentation line. */
    class MixedIndentation(
        location: SourceLocation,
    ) : LexerError(
        "Mixed tabs and spaces in indentation",
        location,
    )

    /** A string literal was opened but never closed before EOF or unescaped newline. */
    class UnterminatedString(
        location: SourceLocation,
    ) : LexerError(
        "Unterminated string literal: a string ends on the line it starts on. Write a line break as `\\n`, or put text of several lines in a raw string, `r\"\"\"…\"\"\"`",
        location,
    )

    /** A block comment `/* ... */` was opened but never closed before EOF. */
    class UnterminatedBlockComment(
        location: SourceLocation,
    ) : LexerError(
        "Unterminated block comment",
        location,
    )

    /** An unrecognised escape sequence inside a string or char literal. */
    class InvalidEscape(
        val char: Char,
        location: SourceLocation,
    ) : LexerError(
        if (char == 'u') "Invalid escape sequence '\\u': a character by its number is `\\u{…}` with one to six hexadecimal digits, at most 10FFFF and no half of a surrogate pair (`\\u{E9}`, `\\u{1F600}`), or `\\u` with exactly four digits"
        else "Invalid escape sequence '\\${char.toPrintable()}': the escapes are \\n \\t \\r \\0 \\\\ \\\" \\' \\{ and \\u{…}",
        location,
    )

    /** A character literal contained zero or more than one character (after escape). */
    class InvalidCharLiteral(
        location: SourceLocation,
    ) : LexerError(
        "Invalid character literal",
        location,
    )
}

private fun Char.toPrintable(): String = if (this.isISOControl()) "\\u${code.toString(16).uppercase().padStart(4, '0')}" else toString()
