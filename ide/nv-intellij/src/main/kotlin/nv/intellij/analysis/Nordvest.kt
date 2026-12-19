package nv.intellij.analysis

import com.intellij.openapi.editor.Document
import com.intellij.psi.PsiFile
import nv.compiler.doc.FileOutline
import nv.compiler.editor.LanguageService

/**
 * The compiler, as this plugin asks it. Everything the plugin knows about a program beyond its
 * tokens comes through [service]: the same `LanguageService` that `nv lsp` answers from.
 */
object Nordvest {
    val service = LanguageService()

    /** The path the compiler knows a file by: imports are resolved from its directory. */
    fun path(file: PsiFile): String = (file.originalFile.virtualFile ?: file.virtualFile)?.path ?: file.name

    /** The compiler's line and column, both from 1, of an offset. */
    fun place(document: Document, offset: Int): Pair<Int, Int> {
        val at = offset.coerceIn(0, document.textLength)
        val line = document.getLineNumber(at)
        return line + 1 to at - document.getLineStartOffset(line) + 1
    }

    /** The offset of a line and column of the compiler's, or null when the document has no such line. */
    fun offset(document: Document, line: Int, column: Int): Int? {
        if (line < 1 || line > document.lineCount) return null
        val start = document.getLineStartOffset(line - 1)
        return (start + column - 1).coerceIn(start, document.getLineEndOffset(line - 1))
    }

    private val outlines = HashMap<String, FileOutline>()

    /** The outline of the text; while it does not parse, the outline of the last text of the file that did. */
    fun outline(text: String, path: String): FileOutline? = synchronized(outlines) {
        service.outline(text, path)?.also { outlines[path] = it } ?: outlines[path]
    }
}
