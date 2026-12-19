package nv.intellij.editor

import com.intellij.codeInsight.editorActions.TypedHandlerDelegate
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiFile
import nv.compiler.lexer.Symbols
import nv.intellij.lang.NordvestFileType
import nv.intellij.lexer.NordvestTokenTypes
import nv.intellij.settings.NordvestSettings

/**
 * Typing the symbols of the language on an ordinary keyboard, two ways:
 *
 *  - A name after a backslash, then Space or Tab: `\forall` becomes `∀`, `\pi` becomes `π`.
 *    The names are those of [MathSymbolTable].
 *  - An ASCII operator that can only be one symbol becomes that symbol as its last character is
 *    typed: `->` becomes `→`, `<=` becomes `≤`, `!=` becomes `≠`, `&&` becomes `∧`. Not inside a
 *    string or a comment, and only while the setting is on.
 *
 * Does nothing in files that are not Nordvest.
 */
class MathSymbolTypedHandler : TypedHandlerDelegate() {

    override fun charTyped(c: Char, project: Project, editor: Editor, file: PsiFile): Result {
        if (file.fileType != NordvestFileType) return Result.CONTINUE
        if (c == ' ' || c == '\t') return afterName(c, project, editor, file)
        if (NordvestSettings.getInstance().state.replaceAsciiOperators) operator(project, editor, file)
        return Result.CONTINUE
    }

    /** `\name` followed by the Space or Tab just typed: the symbol, and the Space or Tab after it. */
    private fun afterName(c: Char, project: Project, editor: Editor, file: PsiFile): Result {
        val document = editor.document
        val caret = editor.caretModel.offset
        val trigger = caret - 1
        if (trigger <= 0) return Result.CONTINUE
        val text = document.charsSequence
        var i = trigger - 1
        while (i >= 0 && MathSymbolTable.isNameChar(text[i])) i--
        if (i < 0 || text[i] != '\\') return Result.CONTINUE
        val entry = MathSymbolTable.lookup(text.substring(i + 1, trigger)) ?: return Result.CONTINUE
        val backslash = i
        WriteCommandAction.runWriteCommandAction(project, "Insert Math Symbol", null, {
            val replacement = entry.symbol + c
            document.replaceString(backslash, caret, replacement)
            editor.caretModel.moveToOffset(backslash + replacement.length)
        }, file)
        return Result.STOP
    }

    /** The ASCII operator that now ends at the caret, if it is one, becomes its symbol. */
    private fun operator(project: Project, editor: Editor, file: PsiFile) {
        val document = editor.document
        val caret = editor.caretModel.offset
        val text = document.charsSequence
        val (ascii, symbol) = OPERATORS.firstOrNull { (a, _) -> caret >= a.length && text.subSequence(caret - a.length, caret).toString() == a } ?: return
        val start = caret - ascii.length
        // `<<=` and `>>=` are operators of their own, and `-->` is nothing.
        if (start > 0 && text[start - 1] in OPERATOR_CHARS) return
        // Not in a string or a comment: what the text was before this character says which.
        val highlighter = (editor as? EditorEx)?.highlighter ?: return
        if (start > 0) {
            val before = highlighter.createIterator(start - 1)
            if (!before.atEnd() && before.tokenType in NordvestTokenTypes.TEXT.types && before.end > start) return
            val at = highlighter.createIterator(start)
            if (!at.atEnd() && at.tokenType in NordvestTokenTypes.TEXT.types && at.start < start) return
        }
        WriteCommandAction.runWriteCommandAction(project, "Insert Math Symbol", null, {
            document.replaceString(start, caret, symbol)
            editor.caretModel.moveToOffset(start + symbol.length)
        }, file)
    }

    private companion object {
        /** Longest first: `==>` before anything shorter that ends the same way. */
        val OPERATORS = Symbols.operators.entries.map { it.key to it.value }.sortedByDescending { it.first.length }
        const val OPERATOR_CHARS = "<>=!-&|"
    }
}
