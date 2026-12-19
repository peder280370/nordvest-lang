package nv.intellij.analysis

import com.intellij.lang.documentation.DocumentationMarkup
import com.intellij.model.Pointer
import com.intellij.openapi.util.text.StringUtil
import com.intellij.platform.backend.documentation.DocumentationResult
import com.intellij.platform.backend.documentation.DocumentationTarget
import com.intellij.platform.backend.documentation.DocumentationTargetProvider
import com.intellij.platform.backend.presentation.TargetPresentation
import com.intellij.psi.PsiFile
import nv.compiler.editor.Hover
import nv.intellij.lang.NordvestFile

/**
 * Quick documentation and the hover popup: the declaration of the name under the caret with its
 * contract clauses and doc comment, or the type of the expression there.
 */
class NordvestDocumentationTargetProvider : DocumentationTargetProvider {
    override fun documentationTargets(file: PsiFile, offset: Int): List<DocumentationTarget> {
        if (file !is NordvestFile) return emptyList()
        val document = file.viewProvider.document ?: return emptyList()
        val (line, column) = Nordvest.place(document, offset)
        val hover = Nordvest.service.hover(document.text, Nordvest.path(file), line, column) ?: return emptyList()
        return listOf(NordvestDocumentationTarget(hover))
    }
}

class NordvestDocumentationTarget(private val hover: Hover) : DocumentationTarget {
    override fun createPointer(): Pointer<out DocumentationTarget> = Pointer.hardPointer(this)
    override fun computePresentation(): TargetPresentation = TargetPresentation.builder(hover.signature).presentation()
    override fun computeDocumentationHint(): String = html(hover)
    override fun computeDocumentation(): DocumentationResult = DocumentationResult.documentation(html(hover))

    companion object {
        private val FIELD = Regex("^(nil|Err|panics|aka|see):(.*)$")

        /** The declaration as code, its clauses under it, then the doc comment: paragraphs, and its fields as a table. */
        fun html(hover: Hover): String = buildString {
            fun esc(s: String) = StringUtil.escapeXmlEntities(s)
            append(DocumentationMarkup.DEFINITION_START)
            append("<code>").append(esc(hover.signature)).append("</code>")
            for (c in hover.clauses) append("<br><code>&nbsp;&nbsp;&nbsp;&nbsp;").append(esc(c).replace("\n", "<br>&nbsp;&nbsp;&nbsp;&nbsp;")).append("</code>")
            append(DocumentationMarkup.DEFINITION_END)
            val prose = hover.doc.filter { FIELD.find(it) == null }
            val fields = hover.doc.mapNotNull { FIELD.find(it) }
            if (prose.any { it.isNotBlank() }) {
                append(DocumentationMarkup.CONTENT_START)
                append(prose.joinToString("\n").trim().split(Regex("\n\\s*\n")).joinToString("") { "<p>" + esc(it).replace("\n", " ") + "</p>" })
                append(DocumentationMarkup.CONTENT_END)
            }
            if (fields.isNotEmpty()) {
                append(DocumentationMarkup.SECTIONS_START)
                for (f in fields) {
                    append(DocumentationMarkup.SECTION_HEADER_START).append(esc(f.groupValues[1])).append(":").append(DocumentationMarkup.SECTION_SEPARATOR)
                    append(esc(f.groupValues[2].trim())).append(DocumentationMarkup.SECTION_END)
                }
                append(DocumentationMarkup.SECTIONS_END)
            }
        }
    }
}
