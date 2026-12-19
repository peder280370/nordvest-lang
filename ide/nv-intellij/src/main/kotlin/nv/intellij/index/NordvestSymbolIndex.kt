package nv.intellij.index

import com.intellij.navigation.ChooseByNameContributor
import com.intellij.navigation.GotoClassContributor
import com.intellij.navigation.ItemPresentation
import com.intellij.navigation.NavigationItem
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.fileTypes.FileType
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.util.indexing.DataIndexer
import com.intellij.util.indexing.DefaultFileTypeSpecificInputFilter
import com.intellij.util.indexing.FileBasedIndex
import com.intellij.util.indexing.FileBasedIndexExtension
import com.intellij.util.indexing.FileContent
import com.intellij.util.indexing.ID
import com.intellij.util.io.EnumeratorStringDescriptor
import com.intellij.util.io.KeyDescriptor
import nv.compiler.doc.Outline
import nv.intellij.lang.NordvestFileType
import nv.intellij.structure.OutlineElement
import javax.swing.Icon

/** A declaration as the index keeps it: its kind, the names it is inside, and its line. */
data class Declared(val kind: String, val within: String, val line: Int)

/**
 * The declarations of every Nordvest file of the project by name, for Go to Symbol and Go to
 * Class. What a file declares is read from the compiler's outline of it, members included.
 * A value is the declarations of that name in one file, as `kind|within|line` joined by `;`.
 */
class NordvestSymbolIndex : FileBasedIndexExtension<String, String>() {

    override fun getName(): ID<String, String> = NAME
    override fun getVersion(): Int = 4
    override fun dependsOnFileContent(): Boolean = true
    override fun getKeyDescriptor(): KeyDescriptor<String> = EnumeratorStringDescriptor.INSTANCE
    override fun getValueExternalizer() = EnumeratorStringDescriptor.INSTANCE
    override fun getInputFilter(): FileBasedIndex.InputFilter = DefaultFileTypeSpecificInputFilter(NordvestFileType as FileType)
    override fun getIndexer(): DataIndexer<String, String, FileContent> = DataIndexer { input -> declarations(input.contentAsText.toString(), input.file.path) }

    companion object {
        @JvmField
        val NAME: ID<String, String> = ID.create("nv.intellij.symbols")

        private val UNNAMED = setOf("invariant", "requires", "law", "extend")

        /** Name to encoded declarations, for one file. A file that cannot be read as a program declares nothing. */
        fun declarations(text: String, path: String): Map<String, String> {
            val outline = try { Outline.of(text, path) } catch (_: Throwable) { null } ?: return emptyMap()
            val out = HashMap<String, MutableList<String>>()
            for ((qualified, e) in outline.entries.flatMap { it.flat() }) {
                if (e.kind in UNNAMED || e.name.isEmpty()) continue
                out.getOrPut(e.name) { ArrayList() } += "${e.kind}|${qualified.substringBeforeLast('.', "")}|${e.line}"
            }
            return out.mapValues { it.value.joinToString(";") }
        }

        fun decode(value: String): List<Declared> = value.split(';').mapNotNull { v ->
            val parts = v.split('|')
            if (parts.size != 3) null else Declared(parts[0], parts[1], parts[2].toIntOrNull() ?: 1)
        }
    }
}

/** One result in the Go to Symbol or Go to Class list. */
class DeclaredItem(private val project: Project, private val file: VirtualFile, private val itemName: String, val declared: Declared) : NavigationItem, ItemPresentation {
    override fun getName(): String = itemName
    override fun getPresentation(): ItemPresentation = this
    override fun getPresentableText(): String = if (declared.within.isEmpty()) itemName else "${declared.within}.$itemName"
    override fun getLocationString(): String = file.name
    override fun getIcon(unused: Boolean): Icon = OutlineElement.icon(declared.kind)
    override fun navigate(requestFocus: Boolean) = OpenFileDescriptor(project, file, (declared.line - 1).coerceAtLeast(0), 0).navigate(requestFocus)
    override fun canNavigate(): Boolean = true
    override fun canNavigateToSource(): Boolean = true
}

/** Go to Symbol: every named declaration, members included. */
open class NordvestGotoSymbolContributor : ChooseByNameContributor {
    protected open fun wanted(d: Declared): Boolean = true

    override fun getNames(project: Project, includeNonProjectItems: Boolean): Array<String> =
        FileBasedIndex.getInstance().getAllKeys(NordvestSymbolIndex.NAME, project).toTypedArray()

    override fun getItemsByName(name: String, pattern: String, project: Project, includeNonProjectItems: Boolean): Array<NavigationItem> {
        val scope = if (includeNonProjectItems) GlobalSearchScope.allScope(project) else GlobalSearchScope.projectScope(project)
        val out = ArrayList<NavigationItem>()
        FileBasedIndex.getInstance().processValues(NordvestSymbolIndex.NAME, name, null, { file, value ->
            for (d in NordvestSymbolIndex.decode(value)) if (wanted(d)) out += DeclaredItem(project, file, name, d)
            true
        }, scope)
        return out.toTypedArray()
    }
}

/** Go to Class: the types only. */
class NordvestGotoClassContributor : NordvestGotoSymbolContributor(), GotoClassContributor {
    override fun wanted(d: Declared): Boolean = d.kind in TYPES
    override fun getQualifiedName(item: NavigationItem): String? = (item as? DeclaredItem)?.presentableText
    override fun getQualifiedNameSeparator(): String = "."

    private companion object {
        val TYPES = setOf("class", "struct", "record", "interface", "sealed", "enum", "type", "case")
    }
}
