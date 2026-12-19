package nv.intellij.editor

import com.intellij.codeInsight.editorActions.enter.EnterHandlerDelegate
import com.intellij.codeInsight.editorActions.enter.EnterHandlerDelegate.Result
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.actionSystem.EditorActionHandler
import com.intellij.openapi.util.Ref
import com.intellij.psi.PsiFile
import nv.compiler.editor.Indentation
import nv.intellij.lang.NordvestFileType

/**
 * Enter in a Nordvest file: the new line keeps the indentation of the line it was typed on, one
 * level deeper after a line that opens a block (`fn …`, `for …`, `if …` without `then`, a match
 * arm ending in `:`) and one level out after a line that leaves it (`→ value`, `break`). Which
 * lines those are is the compiler's rule ([Indentation]).
 *
 * The indentation is worked out before the line is split and applied after.
 */
class NordvestEnterHandler : EnterHandlerDelegate {

    override fun preprocessEnter(
        file: PsiFile,
        editor: Editor,
        caretOffset: Ref<Int>,
        caretAdvance: Ref<Int>,
        dataContext: DataContext,
        originalHandler: EditorActionHandler?,
    ): Result {
        if (file.fileType != NordvestFileType) return Result.Continue

        val document  = editor.document
        val offset    = caretOffset.get()
        val lineNum   = document.getLineNumber(offset)
        if (lineNum < 0) return Result.Continue

        val lineStart = document.getLineStartOffset(lineNum)
        val lineEnd   = document.getLineEndOffset(lineNum)
        val lineText  = document.charsSequence.substring(lineStart, lineEnd)

        val baseIndent = leadingWhitespace(lineText)
        // Only what is before the caret decides: Enter in the middle of a line splits it.
        val newIndent = when (Indentation.after(document.charsSequence.substring(lineStart, offset))) {
            1 -> baseIndent + UNIT
            -1 -> baseIndent.dropLast(UNIT.length.coerceAtMost(baseIndent.length))
            else -> baseIndent
        }
        pendingIndent.set(newIndent)

        return Result.Continue
    }

    override fun postProcessEnter(
        file: PsiFile,
        editor: Editor,
        dataContext: DataContext,
    ): Result {
        if (file.fileType != NordvestFileType) return Result.Continue

        val indent = pendingIndent.get() ?: return Result.Continue
        pendingIndent.remove()

        val document = editor.document
        val offset   = editor.caretModel.offset

        // Find the start of the new (current) line.
        val lineNum   = document.getLineNumber(offset)
        val lineStart = document.getLineStartOffset(lineNum)
        val lineEnd   = document.getLineEndOffset(lineNum)

        // Measure how much whitespace IntelliJ already placed on this line.
        val existingText = document.charsSequence.substring(lineStart, lineEnd)
        val existingWS   = leadingWhitespace(existingText)

        if (existingWS == indent) return Result.Continue   // already correct

        // Replace existing leading whitespace with the computed indent.
        com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(
            editor.project, "Nordvest Indent", null,
            {
                val wsEnd = lineStart + existingWS.length
                document.replaceString(lineStart, wsEnd, indent)
                editor.caretModel.moveToOffset(lineStart + indent.length)
            },
            file,
        )

        return Result.Continue
    }

    private fun leadingWhitespace(text: String): String = Companion.leadingWhitespace(text)

    companion object {
        /** Carries the desired new-line indent across [preprocessEnter] → [postProcessEnter]. */
        private val pendingIndent = ThreadLocal<String?>()

        /** Returns the leading whitespace (spaces/tabs) of [text]. */
        internal fun leadingWhitespace(text: String): String =
            text.takeWhile { it == ' ' || it == '\t' }

        private const val UNIT = "    "
    }
}
