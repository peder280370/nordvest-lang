package nv.intellij.analysis

import com.intellij.codeInsight.highlighting.HighlightUsagesHandlerBase
import com.intellij.codeInsight.highlighting.HighlightUsagesHandlerFactoryBase
import com.intellij.codeInsight.navigation.actions.GotoDeclarationHandler
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.testFramework.LightVirtualFile
import com.intellij.util.Consumer
import nv.intellij.lang.NordvestFile
import nv.intellij.lang.NordvestFileType
import nv.intellij.lexer.NordvestTokenTypes

/** Go to declaration: where the compiler says the name under the caret is declared, in this file, another, or the library. */
class NordvestGotoDeclarationHandler : GotoDeclarationHandler {
    override fun getGotoDeclarationTargets(sourceElement: PsiElement?, offset: Int, editor: Editor): Array<PsiElement>? {
        val file = sourceElement?.containingFile as? NordvestFile ?: return null
        val document = editor.document
        val (line, column) = Nordvest.place(document, offset)
        val path = Nordvest.path(file)
        val def = Nordvest.service.definition(document.text, path, line, column) ?: return null
        val target: PsiFile = when {
            def.file == path -> file
            def.file.startsWith("<std>/") -> libraryFile(file.project, def.file.removePrefix("<std>/"))
            else -> LocalFileSystem.getInstance().findFileByPath(def.file)?.let { PsiManager.getInstance(file.project).findFile(it) }
        } ?: return null
        val targetDocument = target.viewProvider.document ?: return null
        val at = Nordvest.offset(targetDocument, def.line, def.column) ?: return null
        return target.findElementAt(at)?.let { arrayOf(it) }
    }

    /**
     * A module of the standard library, which lives inside the compiler: shown from there, and not to
     * be edited. It is a file in memory that the editor can open, one for each module, so that going
     * there twice is going to one tab.
     */
    private fun libraryFile(project: Project, name: String): PsiFile? {
        val file = synchronized(LIBRARY) {
            LIBRARY[name] ?: run {
                val text = Nordvest.service.sourceOf("<std>/$name") ?: return null
                LightVirtualFile("std." + name.replace('/', '.'), NordvestFileType, text).also { it.isWritable = false; LIBRARY[name] = it }
            }
        }
        return PsiManager.getInstance(project).findFile(file)
    }

    private companion object {
        val LIBRARY = HashMap<String, LightVirtualFile>()
    }
}

/**
 * The uses, in this file, of the name under the caret, as the compiler resolved them: two
 * variables of the same name in different functions are told apart.
 */
class NordvestHighlightUsagesHandlerFactory : HighlightUsagesHandlerFactoryBase() {
    override fun createHighlightUsagesHandler(editor: Editor, file: PsiFile, target: PsiElement): HighlightUsagesHandlerBase<PsiElement>? {
        if (file !is NordvestFile || target.node?.elementType != NordvestTokenTypes.NAME) return null
        return object : HighlightUsagesHandlerBase<PsiElement>(editor, file) {
            override fun getTargets(): List<PsiElement> = listOf(target)
            override fun selectTargets(targets: List<PsiElement>, selectionConsumer: Consumer<in List<PsiElement>>) = selectionConsumer.consume(targets)

            override fun computeUsages(targets: List<PsiElement>) {
                val document = editor.document
                val (line, column) = Nordvest.place(document, target.textRange.startOffset)
                for (r in Nordvest.service.references(document.text, Nordvest.path(file), line, column)) {
                    val at = Nordvest.offset(document, r.line, r.column) ?: continue
                    myReadUsages.add(TextRange(at, (at + r.length).coerceAtMost(document.textLength)))
                }
            }
        }
    }
}
