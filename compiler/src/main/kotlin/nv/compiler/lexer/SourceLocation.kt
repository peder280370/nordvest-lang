package nv.compiler.lexer

/** Byte offset + 1-based line/column position in source text. */
data class SourceLocation(
    val offset: Int,
    val line: Int,
    val col: Int,
)

/** Half-open byte range [start, end) in source text. */
data class SourceSpan(
    val start: SourceLocation,
    val end: SourceLocation,
) {
    companion object {
        val SYNTHETIC = SourceSpan(
            SourceLocation(0, 0, 0),
            SourceLocation(0, 0, 0),
        )
    }
}

/**
 * A `//` or `/* */` comment: where it starts, its text with the delimiters, and whether
 * it has a line to itself (as opposed to following code on the same line).
 */
data class Comment(val line: Int, val col: Int, val text: String, val ownLine: Boolean)
