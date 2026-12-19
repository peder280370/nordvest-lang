package nv.intellij.lexer

import com.intellij.lexer.Lexer
import com.intellij.openapi.editor.DefaultLanguageHighlighterColors as Default
import com.intellij.openapi.editor.HighlighterColors
import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.openapi.editor.colors.TextAttributesKey.createTextAttributesKey
import com.intellij.openapi.fileTypes.SyntaxHighlighterBase
import com.intellij.psi.tree.IElementType
import nv.compiler.editor.Meaning
import nv.compiler.editor.PieceKind

/** The colour of each kind of piece, and of each meaning the annotator adds once the compiler has read the file. */
class NordvestSyntaxHighlighter : SyntaxHighlighterBase() {

    companion object {
        @JvmField val KEYWORD      = createTextAttributesKey("NV_KEYWORD",      Default.KEYWORD)
        @JvmField val ANNOTATION   = createTextAttributesKey("NV_ANNOTATION",   Default.METADATA)
        @JvmField val NAME         = createTextAttributesKey("NV_IDENT",        Default.IDENTIFIER)
        @JvmField val NUMBER       = createTextAttributesKey("NV_NUMBER",       Default.NUMBER)
        @JvmField val STRING       = createTextAttributesKey("NV_STRING",       Default.STRING)
        @JvmField val INTERPOLATION = createTextAttributesKey("NV_INTERPOLATION", Default.VALID_STRING_ESCAPE)
        @JvmField val COMMENT      = createTextAttributesKey("NV_COMMENT",      Default.LINE_COMMENT)
        @JvmField val DOC_COMMENT  = createTextAttributesKey("NV_DOC_COMMENT",  Default.DOC_COMMENT)
        /** The symbols of the language in either spelling: ∀ ∃ ∑ ∏ ∈ ∧ ∨ ¬ → ≤ ≥ ≠ ÷ ⊕ π ∞, and `->`, `<=` and the rest. */
        @JvmField val SYMBOL       = createTextAttributesKey("NV_MATH_OP",      Default.KEYWORD)
        @JvmField val OPERATOR     = createTextAttributesKey("NV_OPERATOR",     Default.OPERATION_SIGN)
        @JvmField val PUNCTUATION  = createTextAttributesKey("NV_PUNCTUATION",  Default.DOT)
        @JvmField val PARENTHESES  = createTextAttributesKey("NV_PARENTHESES",  Default.PARENTHESES)
        @JvmField val BRACKETS     = createTextAttributesKey("NV_BRACKETS",     Default.BRACKETS)
        @JvmField val BRACES       = createTextAttributesKey("NV_BRACES",       Default.BRACES)
        @JvmField val C_SOURCE     = createTextAttributesKey("NV_C_SOURCE",     Default.TEMPLATE_LANGUAGE_COLOR)
        @JvmField val BAD_CHAR     = createTextAttributesKey("NV_BAD_CHAR",     HighlighterColors.BAD_CHARACTER)

        // By meaning: what the characters alone do not show.
        @JvmField val TYPE         = createTextAttributesKey("NV_TYPE",         Default.CLASS_NAME)
        @JvmField val FUNCTION     = createTextAttributesKey("NV_FUNCTION",     Default.FUNCTION_DECLARATION)
        /** A contextual word where it is a word: `requires`, `ensures`, `pure`, `forall`, … */
        @JvmField val WORD         = createTextAttributesKey("NV_WORD",         KEYWORD)

        fun of(meaning: Meaning): TextAttributesKey = when (meaning) {
            Meaning.WORD -> WORD
            Meaning.TYPE -> TYPE
            Meaning.FUNCTION -> FUNCTION
        }

        private fun key(kind: PieceKind): TextAttributesKey? = when (kind) {
            PieceKind.WHITESPACE -> null
            PieceKind.COMMENT -> COMMENT
            PieceKind.DOC_COMMENT -> DOC_COMMENT
            PieceKind.KEYWORD -> KEYWORD
            PieceKind.NAME -> NAME
            PieceKind.NUMBER -> NUMBER
            PieceKind.STRING, PieceKind.CHAR -> STRING
            PieceKind.INTERPOLATION -> INTERPOLATION
            PieceKind.SYMBOL -> SYMBOL
            PieceKind.OPERATOR -> OPERATOR
            PieceKind.PUNCTUATION -> PUNCTUATION
            PieceKind.LPAREN, PieceKind.RPAREN -> PARENTHESES
            PieceKind.LBRACKET, PieceKind.RBRACKET -> BRACKETS
            PieceKind.LBRACE, PieceKind.RBRACE -> BRACES
            PieceKind.ANNOTATION -> ANNOTATION
            PieceKind.C_SOURCE -> C_SOURCE
            PieceKind.BAD -> BAD_CHAR
        }

        private val KEYS: Map<IElementType, Array<TextAttributesKey>> =
            PieceKind.entries.mapNotNull { kind -> key(kind)?.let { NordvestTokenTypes.of(kind) to arrayOf(it) } }.toMap()
        private val NONE = emptyArray<TextAttributesKey>()
    }

    override fun getHighlightingLexer(): Lexer = NordvestLexer()

    override fun getTokenHighlights(tokenType: IElementType): Array<TextAttributesKey> = KEYS[tokenType] ?: NONE
}
