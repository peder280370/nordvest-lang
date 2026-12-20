package nv.intellij.inspections

import com.intellij.codeInspection.InspectionManager
import com.intellij.codeInspection.LocalInspectionTool
import com.intellij.codeInspection.LocalQuickFix
import com.intellij.codeInspection.ProblemDescriptor
import com.intellij.codeInspection.ProblemHighlightType
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import nv.intellij.analysis.Nordvest
import nv.intellij.lang.NordvestFile

/**
 * An ASCII spelling where the language has a symbol: `->` for `→`, `<=` for `≤`, `forall` for `∀`.
 * Both spellings mean the same; `nv fmt` writes the symbol, and this offers it one at a time.
 * Which stretches of the file are such spellings is the compiler's to say (`LanguageService.spellings`):
 * a word such as `div` is one only where the parser read it as the operator. The language server
 * gives the same list to other editors.
 */
class AsciiToUnicodeInspection : LocalInspectionTool() {

    override fun getDisplayName(): String = "ASCII spelling instead of the symbol"
    override fun getGroupDisplayName(): String = "Nordvest"
    override fun getShortName(): String = "NordvestAsciiOperator"
    override fun isEnabledByDefault(): Boolean = true

    override fun checkFile(file: PsiFile, manager: InspectionManager, isOnTheFly: Boolean): Array<ProblemDescriptor>? {
        if (file !is NordvestFile) return null
        val document = file.viewProvider.document ?: return null
        return Nordvest.service.spellings(file.text, Nordvest.path(file)).mapNotNull { s ->
            val start = Nordvest.offset(document, s.line, s.column) ?: return@mapNotNull null
            manager.createProblemDescriptor(file, TextRange(start, start + s.length), "'${s.ascii}' can be written '${s.symbol}'",
                ProblemHighlightType.WEAK_WARNING, isOnTheFly, Replace(s.symbol))
        }.toTypedArray()
    }

    private class Replace(private val symbol: String) : LocalQuickFix {
        override fun getName(): String = "Replace with '$symbol'"
        override fun getFamilyName(): String = "Replace an ASCII spelling with its symbol"

        override fun applyFix(project: Project, descriptor: ProblemDescriptor) {
            val file = descriptor.psiElement?.containingFile ?: return
            val document = file.viewProvider.document ?: return
            val range = descriptor.textRangeInElement.shiftRight(descriptor.psiElement.textRange.startOffset)
            document.replaceString(range.startOffset, range.endOffset, symbol)
            PsiDocumentManager.getInstance(project).commitDocument(document)
        }
    }
}
