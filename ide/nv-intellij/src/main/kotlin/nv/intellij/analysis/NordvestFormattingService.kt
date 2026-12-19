package nv.intellij.analysis

import com.intellij.formatting.service.AsyncDocumentFormattingService
import com.intellij.formatting.service.AsyncFormattingRequest
import com.intellij.formatting.service.FormattingService
import com.intellij.psi.PsiFile
import nv.intellij.lang.NordvestFile

/** Reformat Code is `nv fmt`: the compiler's formatter, which keeps comments and writes the symbols. */
class NordvestFormattingService : AsyncDocumentFormattingService() {
    override fun getFeatures(): Set<FormattingService.Feature> = emptySet()
    override fun canFormat(file: PsiFile): Boolean = file is NordvestFile
    override fun getNotificationGroupId(): String = "Nordvest"
    override fun getName(): String = "nv fmt"

    override fun createFormattingTask(request: AsyncFormattingRequest): FormattingTask {
        val text = request.documentText
        val path = Nordvest.path(request.context.containingFile)
        return object : FormattingTask {
            override fun run() {
                val formatted = Nordvest.service.format(text, path)
                if (formatted == null) request.onError("nv fmt", "The file has syntax errors, so it was left as it is.")
                else request.onTextReady(formatted)
            }
            override fun cancel(): Boolean = true
            override fun isRunUnderProgress(): Boolean = true
        }
    }
}
