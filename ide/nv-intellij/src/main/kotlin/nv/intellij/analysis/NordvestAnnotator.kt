package nv.intellij.analysis

import com.intellij.codeInsight.intention.IntentionAction
import com.intellij.lang.annotation.AnnotationHolder
import com.intellij.lang.annotation.ExternalAnnotator
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.util.text.StringUtil
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import nv.compiler.CompileError
import nv.compiler.Fix
import nv.compiler.editor.Meant
import nv.intellij.lang.NordvestFile
import nv.intellij.lexer.NordvestSyntaxHighlighter

/**
 * Runs the compiler's front end on the file in the background and shows what it found: the
 * errors, each with the fixes the compiler offers, and the colours that depend on meaning
 * (types, functions, contextual words).
 */
class NordvestAnnotator : ExternalAnnotator<NordvestAnnotator.Input, NordvestAnnotator.Output>() {

    class Input(val text: String, val path: String)
    class Output(val path: String, val errors: List<CompileError>, val meanings: List<Meant>)

    override fun collectInformation(file: PsiFile): Input? {
        if (file !is NordvestFile) return null
        val document = file.viewProvider.document ?: return null
        return Input(document.text, Nordvest.path(file))
    }

    override fun collectInformation(file: PsiFile, editor: Editor, hasErrors: Boolean): Input? = collectInformation(file)

    override fun doAnnotate(input: Input): Output =
        Output(input.path, Nordvest.service.errors(input.text, input.path), Nordvest.service.meanings(input.text, input.path))

    override fun apply(file: PsiFile, output: Output, holder: AnnotationHolder) {
        val document = file.viewProvider.document ?: return
        for (m in output.meanings) {
            val start = Nordvest.offset(document, m.line, m.column) ?: continue
            val end = (start + m.length).coerceAtMost(document.textLength)
            if (end <= start) continue
            holder.newSilentAnnotation(HighlightSeverity.INFORMATION).range(TextRange(start, end))
                .textAttributes(NordvestSyntaxHighlighter.of(m.meaning)).create()
        }
        for (e in output.errors) {
            if (e.sourcePath != output.path) {
                // An error in a file this one imports: it has no place here, so it stands above the text.
                holder.newAnnotation(HighlightSeverity.ERROR, "${e.sourcePath.substringAfterLast('/')}:${e.line}: ${e.message}").fileLevel().create()
                continue
            }
            val range = range(document, e)
            val text = if (e.code.isEmpty()) e.message else "${e.message} [${e.code}]"
            val tip = StringUtil.escapeXmlEntities(e.message) +
                (if (e.code.isEmpty()) "" else "<br><span style='color:gray'>nv explain ${StringUtil.escapeXmlEntities(e.code)}</span>")
            var a = holder.newAnnotation(HighlightSeverity.ERROR, text).tooltip(tip)
            a = if (range.isEmpty) a.range(TextRange(range.startOffset, range.startOffset)).afterEndOfLine() else a.range(range)
            for (fix in e.fixes) if (fix.edits.all { it.file == output.path }) a = a.withFix(CompilerFix(fix))
            a.create()
        }
    }

    /** The span of the error; an error with no extent covers one character, or stands after the end of its line. */
    private fun range(document: Document, e: CompileError): TextRange {
        val start = Nordvest.offset(document, e.line.coerceAtLeast(1).coerceAtMost(document.lineCount.coerceAtLeast(1)), e.column.coerceAtLeast(1)) ?: 0
        val end = Nordvest.offset(document, e.endLine, e.endColumn) ?: start
        if (end > start) return TextRange(start, end)
        val lineEnd = document.getLineEndOffset(document.getLineNumber(start))
        return TextRange(start, if (start < lineEnd) start + 1 else start)
    }

    /** A fix of the compiler's: edits that repair the error without judgement, applied as they are. */
    private class CompilerFix(private val fix: Fix) : IntentionAction {
        override fun getText(): String = fix.title.replaceFirstChar { it.uppercase() }
        override fun getFamilyName(): String = "Nordvest compiler fix"
        override fun isAvailable(project: Project, editor: Editor?, file: PsiFile?): Boolean = file is NordvestFile
        override fun startInWriteAction(): Boolean = true

        override fun invoke(project: Project, editor: Editor?, file: PsiFile?) {
            val document = file?.viewProvider?.document ?: return
            val edits = fix.edits.mapNotNull { e ->
                val start = Nordvest.offset(document, e.line, e.column) ?: return@mapNotNull null
                val end = Nordvest.offset(document, e.endLine, e.endColumn) ?: return@mapNotNull null
                Triple(start, end.coerceAtLeast(start), e.text)
            }
            // From the end of the file backwards, so that no edit moves the place of another.
            for ((start, end, text) in edits.sortedByDescending { it.first }) document.replaceString(start, end, text)
            PsiDocumentManager.getInstance(project).commitDocument(document)
        }
    }
}
