package nv.intellij.inspections

import com.intellij.codeInspection.LocalInspectionTool
import com.intellij.codeInspection.LocalQuickFix
import com.intellij.codeInspection.ProblemDescriptor
import com.intellij.codeInspection.ProblemHighlightType
import com.intellij.codeInspection.ProblemsHolder
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiElementVisitor
import nv.compiler.lexer.Symbols
import nv.intellij.lang.NordvestFile
import nv.intellij.lexer.NordvestTokenTypes

/**
 * An ASCII operator where the language has a symbol: `->` for `→`, `<=` for `≤`, `&&` for `∧`.
 * Both spellings mean the same; `nv fmt` writes the symbol, and this offers it one at a time.
 * The pairs are the compiler's (`Symbols.operators`).
 */
class AsciiToUnicodeInspection : LocalInspectionTool() {

    override fun getDisplayName(): String = "ASCII operator instead of Unicode equivalent"
    override fun getGroupDisplayName(): String = "Nordvest"
    override fun getShortName(): String = "NordvestAsciiOperator"
    override fun isEnabledByDefault(): Boolean = true

    override fun buildVisitor(holder: ProblemsHolder, isOnTheFly: Boolean): PsiElementVisitor = object : PsiElementVisitor() {
        override fun visitElement(element: PsiElement) {
            if (element.containingFile !is NordvestFile || element.node?.elementType != NordvestTokenTypes.SYMBOL) return
            val symbol = Symbols.operators[element.text] ?: return
            holder.registerProblem(element, "Operator '${element.text}' can be written '$symbol'", ProblemHighlightType.WEAK_WARNING, Replace(symbol))
        }
    }

    private class Replace(private val symbol: String) : LocalQuickFix {
        override fun getName(): String = "Replace with '$symbol'"
        override fun getFamilyName(): String = "Replace ASCII operator with its symbol"

        override fun applyFix(project: Project, descriptor: ProblemDescriptor) {
            val element = descriptor.psiElement ?: return
            val document = element.containingFile.viewProvider.document ?: return
            val range = element.textRange
            document.replaceString(range.startOffset, range.endOffset, symbol)
            PsiDocumentManager.getInstance(project).commitDocument(document)
        }
    }
}
