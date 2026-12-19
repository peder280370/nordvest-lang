package nv.intellij.structure

import com.intellij.icons.AllIcons
import com.intellij.ide.structureView.StructureViewBuilder
import com.intellij.ide.structureView.StructureViewModel
import com.intellij.ide.structureView.StructureViewModelBase
import com.intellij.ide.structureView.StructureViewTreeElement
import com.intellij.ide.structureView.TreeBasedStructureViewBuilder
import com.intellij.ide.util.treeView.smartTree.Sorter
import com.intellij.ide.util.treeView.smartTree.TreeElement
import com.intellij.lang.PsiStructureViewFactory
import com.intellij.navigation.ItemPresentation
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.psi.PsiFile
import nv.compiler.doc.OutlineEntry
import nv.intellij.analysis.Nordvest
import nv.intellij.lang.NordvestFile
import javax.swing.Icon

/**
 * The Structure tool window: the declarations of the file with their members, as the compiler's
 * outline has them (what `nv outline` prints).
 */
class NordvestStructureViewFactory : PsiStructureViewFactory {
    override fun getStructureViewBuilder(psiFile: PsiFile): StructureViewBuilder? {
        if (psiFile !is NordvestFile) return null
        return object : TreeBasedStructureViewBuilder() {
            override fun createStructureViewModel(editor: Editor?): StructureViewModel =
                object : StructureViewModelBase(psiFile, editor, OutlineElement(psiFile, null, "")), StructureViewModel.ElementInfoProvider {
                    override fun getSorters(): Array<Sorter> = arrayOf(Sorter.ALPHA_SORTER)
                    override fun isAlwaysShowsPlus(element: StructureViewTreeElement): Boolean = false
                    override fun isAlwaysLeaf(element: StructureViewTreeElement): Boolean = (element as? OutlineElement)?.entry?.members?.isEmpty() == true
                }
        }
    }
}

/** The file ([entry] null), or one declaration in it. [within] names what the declaration is inside. */
class OutlineElement(private val file: NordvestFile, val entry: OutlineEntry?, private val within: String) : StructureViewTreeElement, ItemPresentation {

    /** What tells one element from another across refreshes: the file, or the names down to this declaration. */
    override fun getValue(): Any = if (entry == null) file else "$within/${entry.kind} ${entry.name}"

    override fun getPresentation(): ItemPresentation = this

    override fun getPresentableText(): String? = when {
        entry == null -> file.name
        entry.kind in setOf("invariant", "requires", "law") -> entry.signature
        else -> entry.signature.removePrefix("pub ").removePrefix("pub(pkg) ").take(120)
    }

    override fun getLocationString(): String? = null
    override fun getIcon(unused: Boolean): Icon? = if (entry == null) file.fileType.icon else icon(entry.kind)

    override fun getChildren(): Array<TreeElement> {
        val entries = if (entry != null) entry.members else {
            val text = file.viewProvider.document?.text ?: file.text
            Nordvest.outline(text, Nordvest.path(file))?.entries ?: emptyList()
        }
        val q = if (entry == null) "" else "$within/${entry.name}"
        return entries.map { OutlineElement(file, it, q) }.toTypedArray()
    }

    override fun navigate(requestFocus: Boolean) {
        val vf = file.virtualFile ?: return
        OpenFileDescriptor(file.project, vf, ((entry?.line ?: 1) - 1).coerceAtLeast(0), 0).navigate(requestFocus)
    }

    override fun canNavigate(): Boolean = file.virtualFile != null
    override fun canNavigateToSource(): Boolean = canNavigate()

    companion object {
        /** The icon for a kind of outline entry (`OutlineEntry.kind`). */
        fun icon(kind: String): Icon = when (kind) {
            "fn", "subscript" -> AllIcons.Nodes.Method
            "class", "sealed", "case" -> AllIcons.Nodes.Class
            "struct", "record" -> AllIcons.Nodes.Record
            "interface" -> AllIcons.Nodes.Interface
            "enum" -> AllIcons.Nodes.Enum
            "type" -> AllIcons.Nodes.Type
            "extend" -> AllIcons.Nodes.Plugin
            "field" -> AllIcons.Nodes.Field
            "property", "model" -> AllIcons.Nodes.Property
            "let" -> AllIcons.Nodes.Constant
            "var" -> AllIcons.Nodes.Variable
            else -> AllIcons.Nodes.Annotationtype
        }
    }
}
