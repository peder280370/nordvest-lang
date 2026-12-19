package nv.intellij.lexer

import com.intellij.lexer.LexerBase
import com.intellij.psi.tree.IElementType
import nv.compiler.editor.Piece
import nv.compiler.editor.PieceScanner

/**
 * The compiler's lexer, as IntelliJ wants one: every character belongs to a token, and nothing
 * is ever thrown. The work is `PieceScanner`'s, in the compiler; this only hands its pieces on.
 *
 * The state is 0 at a piece from which the rest of the text can be scanned afresh (the start of
 * a line outside any string, bracket or `@c` block) and 1 anywhere else, so that the editor
 * restarts only where that gives the same tokens.
 */
class NordvestLexer : LexerBase() {
    private var buffer: CharSequence = ""
    private var base = 0
    private var bufEnd = 0
    private var scanner: PieceScanner? = null
    private var piece: Piece? = null

    override fun start(buffer: CharSequence, startOffset: Int, endOffset: Int, initialState: Int) {
        this.buffer = buffer
        base = startOffset
        bufEnd = endOffset
        scanner = PieceScanner(buffer.subSequence(startOffset, endOffset))
        piece = scanner!!.next()
    }

    override fun getState(): Int = if (piece?.restartable != false) 0 else 1
    override fun getTokenType(): IElementType? = piece?.let { NordvestTokenTypes.of(it.kind) }
    override fun getTokenStart(): Int = piece?.let { base + it.start } ?: bufEnd
    override fun getTokenEnd(): Int = piece?.let { base + it.end } ?: bufEnd
    override fun advance() { piece = scanner?.next() }
    override fun getBufferSequence(): CharSequence = buffer
    override fun getBufferEnd(): Int = bufEnd
}
