package nv.intellij.lexer

import com.intellij.psi.TokenType
import com.intellij.psi.tree.IElementType
import com.intellij.psi.tree.TokenSet
import nv.compiler.editor.PieceKind
import nv.intellij.lang.NordvestLanguage

/** One IntelliJ token type for each kind of piece the compiler's scanner gives (`PieceKind`). */
object NordvestTokenTypes {
    private val byKind: Map<PieceKind, IElementType> = PieceKind.entries.associateWith { kind ->
        when (kind) {
            PieceKind.WHITESPACE -> TokenType.WHITE_SPACE
            PieceKind.BAD -> TokenType.BAD_CHARACTER
            else -> IElementType(kind.name, NordvestLanguage)
        }
    }

    fun of(kind: PieceKind): IElementType = byKind.getValue(kind)

    @JvmField val NAME = of(PieceKind.NAME)
    @JvmField val COMMENT = of(PieceKind.COMMENT)
    @JvmField val KEYWORD = of(PieceKind.KEYWORD)
    @JvmField val SYMBOL = of(PieceKind.SYMBOL)
    @JvmField val ANNOTATION = of(PieceKind.ANNOTATION)
    @JvmField val LPAREN = of(PieceKind.LPAREN)
    @JvmField val RPAREN = of(PieceKind.RPAREN)
    @JvmField val LBRACKET = of(PieceKind.LBRACKET)
    @JvmField val RBRACKET = of(PieceKind.RBRACKET)
    @JvmField val LBRACE = of(PieceKind.LBRACE)
    @JvmField val RBRACE = of(PieceKind.RBRACE)

    @JvmField val COMMENTS = TokenSet.create(of(PieceKind.COMMENT), of(PieceKind.DOC_COMMENT))
    @JvmField val STRINGS = TokenSet.create(of(PieceKind.STRING), of(PieceKind.CHAR))
    @JvmField val WHITESPACE_SET = TokenSet.create(TokenType.WHITE_SPACE)

    /** Where text is not code: an operator typed here is left as typed. */
    @JvmField val TEXT = TokenSet.create(of(PieceKind.STRING), of(PieceKind.CHAR), of(PieceKind.COMMENT), of(PieceKind.DOC_COMMENT), of(PieceKind.C_SOURCE))
}
