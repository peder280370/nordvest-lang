package nv.compiler.parser

import nv.compiler.lexer.SourceSpan
import nv.compiler.lexer.TokenKind

sealed class ParseError(
    message: String,
    val span: SourceSpan,
) : Exception(message) {

    class UnexpectedToken(
        val got: TokenKind,
        val gotText: String,
        val expected: String,
        span: SourceSpan,
    ) : ParseError("unexpected ${describe(got, gotText)}; expected ${expectedPhrase(expected)}", span)

    class UnexpectedEof(
        val expected: String,
        span: SourceSpan,
    ) : ParseError("the file ends here; expected ${expectedPhrase(expected)}", span)

    class InvalidIndent(
        val context: String,
        span: SourceSpan,
    ) : ParseError("expected an indented block after `$context`", span)

    /**
     * Something written the way another language writes it; the message gives the Nordvest form,
     * [code] names the habit, and [fix] rewrites it where that takes no judgement.
     */
    class Idiom(val code: String, message: String, span: SourceSpan, val fix: nv.compiler.Suggestion? = null) : ParseError(message, span)

    companion object {
        /** A token as a reader of the source would name it, never by the name of its kind. */
        fun describe(kind: TokenKind, text: String): String = when (kind) {
            TokenKind.NEWLINE -> "end of line"
            TokenKind.INDENT -> "indented block"
            TokenKind.DEDENT -> "end of the block"
            TokenKind.EOF -> "end of file"
            TokenKind.STR_START, TokenKind.STR_END -> "string"
            TokenKind.STR_TEXT -> "text of a string"
            TokenKind.C_SOURCE -> "C block"
            TokenKind.DOC_COMMENT -> "doc comment"
            else -> if (text.isEmpty()) kind.name.lowercase().replace('_', ' ') else "`${text.take(30)}`"
        }

        private val SYMBOLS = mapOf(
            "rparen" to "`)`", "lparen" to "`(`", "rbracket" to "`]`", "lbracket" to "`[`", "rbrace" to "`}`", "lbrace" to "`{`",
            "colon" to "`:`", "comma" to "`,`", "dot" to "`.`", "assign" to "`=`", "arrow" to "`→`", "at" to "`@`",
            "newline" to "the end of the line", "ident" to "a name", "interp end" to "`}` closing the interpolation",
            "str end" to "the closing `\"`", "str start" to "a string", "string part" to "the rest of the string",
            "int lit" to "an integer", "gt" to "`>`", "lt" to "`<`", "in" to "`in` or `∈`", "elem of" to "`∈`",
            "expression" to "an expression", "statement" to "a statement", "declaration" to "a declaration",
            "type" to "a type", "pattern" to "a pattern", "class member" to "a field or method",
        )

        fun expectedPhrase(expected: String): String = SYMBOLS[expected] ?: expected.let { e ->
            // A keyword kind, lowercased by the parser: show it as the word.
            if (e.matches(Regex("[a-z]+")) && TokenKind.entries.any { it.name.lowercase() == e }) "`$e`" else e
        }
    }
}

fun ParseError.toCompileError(sourcePath: String): nv.compiler.CompileError {
    val code = when (this) {
        is ParseError.Idiom -> code
        is ParseError.InvalidIndent -> "expected-block"
        is ParseError.UnexpectedEof -> "unexpected-end"
        is ParseError.UnexpectedToken -> nv.compiler.ErrorCodes.SYNTAX
    }
    val endLine = span.end.line.takeIf { it > 0 } ?: span.start.line
    val endCol = span.end.col.takeIf { it > 0 && (endLine > span.start.line || it > span.start.col) } ?: span.start.col
    return nv.compiler.CompileError(message ?: "Parse error", sourcePath, span.start.line, span.start.col, endLine, endCol, code,
        fixes = listOfNotNull((this as? ParseError.Idiom)?.fix?.toFix(sourcePath)))
}
