package nv.intellij.analysis

import com.intellij.codeInsight.completion.CompletionContributor
import com.intellij.codeInsight.completion.CompletionParameters
import com.intellij.codeInsight.completion.CompletionResultSet
import com.intellij.codeInsight.lookup.LookupElementBuilder
import com.intellij.icons.AllIcons
import nv.compiler.editor.CompletionKind
import nv.intellij.lang.NordvestFile

/**
 * After a dot: the members of the receiver's type, as the compiler knows it. Elsewhere: the
 * keywords, the clause words and the names written in the file. Symbols are not offered here, since a name such as `sum` must stay typable; they
 * come after a backslash (`MathSymbolCompletionContributor`).
 */
class NordvestCompletionContributor : CompletionContributor() {
    override fun fillCompletionVariants(parameters: CompletionParameters, result: CompletionResultSet) {
        val file = parameters.originalFile as? NordvestFile ?: return
        val document = parameters.editor.document
        val text = document.charsSequence
        // The compiler is asked about the place where the name being typed starts: after the dot, if there is one.
        var start = parameters.offset.coerceAtMost(text.length)
        while (start > 0 && (text[start - 1].isLetterOrDigit() || text[start - 1] == '_')) start--
        if (start > 0 && text[start - 1] == '\\') return
        val (line, column) = Nordvest.place(document, start)
        val items = Nordvest.service.completions(document.text, Nordvest.path(file), line, column)
        val out = result.withPrefixMatcher(text.subSequence(start, parameters.offset.coerceAtMost(text.length)).toString())
        for (c in items) {
            out.addElement(when (c.kind) {
                CompletionKind.METHOD -> LookupElementBuilder.create(c.label).withIcon(AllIcons.Nodes.Method).withTailText(c.detail?.substringBefore(" → "), true)
                    .withTypeText(c.detail?.substringAfter(" → ", "")).withInsertHandler { ctx, _ ->
                        val takes = c.detail?.startsWith("()") == false
                        ctx.document.insertString(ctx.tailOffset, "()")
                        ctx.editor.caretModel.moveToOffset(if (takes) ctx.tailOffset - 1 else ctx.tailOffset)
                    }
                CompletionKind.FIELD -> LookupElementBuilder.create(c.label).withIcon(AllIcons.Nodes.Field).withTypeText(c.detail)
                CompletionKind.KEYWORD -> LookupElementBuilder.create(c.label).bold().withInsertHandler { ctx, _ ->
                    // A word that something always follows on its line takes its space with it.
                    if (c.label in ALONE) return@withInsertHandler
                    val at = ctx.tailOffset
                    if (at >= ctx.document.textLength || ctx.document.charsSequence[at] != ' ') ctx.document.insertString(at, " ")
                    ctx.editor.caretModel.moveToOffset(at + 1)
                }
                CompletionKind.NAME -> LookupElementBuilder.create(c.label)
                CompletionKind.SYMBOL -> continue
            })
        }
    }

    private companion object {
        /** Words that can end a line or stand before something other than a space: `else`, `break`, `self.x`, `init(…)`. */
        val ALONE = setOf("else", "break", "continue", "return", "init", "self", "super", "true", "false", "nil", "defer",
            "select", "unsafe", "parallel", "get", "set", "default", "yield", "copy", "old", "result")
    }
}
