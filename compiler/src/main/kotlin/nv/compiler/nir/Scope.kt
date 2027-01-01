package nv.compiler.nir

import nv.compiler.lexer.SourceSpan
import nv.compiler.parser.Visibility

/**
 * The top-level names of a program as each file sees them (ADR-012, names by file). A name asked for is
 * looked up from [file]: in what that file declares, then in what the files it imports declare,
 * then in the library. A name that two imported files both give is an error where it is used,
 * as in Swift, Kotlin and Haskell, and what a file neither declares nor imports it does not see,
 * whatever else the program holds.
 *
 * It knows nothing of elaboration. It is told what each file declares ([tables]) and imports
 * ([imports]), and asks only where a declaration is from ([home]), what visibility it was declared
 * with ([visibility]) and what a file's module is called ([module], for a message).
 */
class Scope(
    private val home: (Any) -> String?,
    private val visibility: (Any) -> Visibility?,
    private val module: (file: String) -> String,
) {
    /** The file that names are looked up from: the one being elaborated. */
    var file = ""
    /** What each file declares at its top level, by name. */
    val tables = HashMap<String, HashMap<String, Any>>()
    /** The files that each file imports, the library's left out: those are found by name wherever they are. */
    val imports = HashMap<String, LinkedHashSet<String>>()
    /**
     * The library files that each file imports, in the order it names them. The library is otherwise one
     * space of names, in which the declaration made last has the name; so a module that imports another means that
     * module's `Text` and not the one some third module, loaded since, keeps to itself.
     */
    val libraryImports = HashMap<String, LinkedHashSet<String>>()

    /** Runs [block] with names looked up from [from], and puts back the file they were looked up from before. */
    inline fun <T> seenFrom(from: String, block: () -> T): T {
        val saved = file
        file = from
        try { return block() } finally { file = saved }
    }

    /** The declarations of one kind, by name, as [file] sees them. */
    inner class Names<T : Any>(private val kind: Class<T>) {
        private val last = LinkedHashMap<String, T>()         // the one declared last, whatever file it is in
        private val library = HashMap<String, T>()
        private val all = LinkedHashSet<T>()

        operator fun get(name: String): T? {
            find(name)?.let { if (kind.isInstance(it)) return kind.cast(it) }
            // The library's own code means the library's declaration, whatever a program has named the same.
            if (file.startsWith("<std>")) {
                libraryImports[file]?.forEach { p -> tables[p]?.get(name)?.let { if (kind.isInstance(it) && !kept(it)) return kind.cast(it) } }
                library[name]?.let { return it }
                // Nor does it mean a program's: a function `fail` of the program is not what a library class calls
                // when it says `fail(…)` and means its own method. What has no file is the compiler's own.
                return last[name]?.takeIf { x -> home(x).let { it == null || it.isEmpty() || it.startsWith("<std>") } }
            }
            // A program that imports a module of the library means that module's declaration, where two modules
            // have a public one of the name (`writeText` of std.io and of std.fs); the first it names, of several.
            libraryImports[file]?.forEach { p -> tables[p]?.get(name)?.let { if (kind.isInstance(it) && !kept(it)) return kind.cast(it) } }
            last[name]?.let { if (reachable(it)) return shown(name, it) }
            return library[name]?.let { shown(name, it) }
        }

        /** True for a declaration that its file keeps to itself. */
        private fun kept(x: Any) = visibility(x).let { it != null && it != Visibility.PUBLIC }

        /** For a name that the library gave: a public declaration of it, where the one made last is a module's own; and none if every one is. */
        private fun shown(name: String, x: T): T? {
            if (home(x)?.startsWith("<std>") != true || !kept(x)) return x
            return tables.keys.filter { it.startsWith("<std>") }.sorted()
                .firstNotNullOfOrNull { p -> tables[p]?.get(name)?.takeIf { kind.isInstance(it) && !kept(it) } }
                ?.let { kind.cast(it) }
        }
        operator fun set(name: String, value: T) {
            last[name] = value; all += value
            if (file.startsWith("<std>")) library[name] = value
        }
        /** For a declaration of the library that a program's own of the same name stands in front of. */
        fun behind(name: String, value: T) { library[name] = value; all += value }
        fun getValue(name: String): T = get(name) ?: throw NoSuchElementException(name)
        fun putIfAbsent(name: String, value: T) { if (name !in last) set(name, value) }
        operator fun contains(name: String) = get(name) != null
        val keys: Set<String> get() = last.keys
        val values: Collection<T> get() = all
        /** Of the whole program, whoever sees it: `main`. */
        fun anywhere(name: String): T? = last[name]

        private fun reachable(x: Any): Boolean {
            val from = home(x) ?: return true
            return from.startsWith("<") || from == file || file.isEmpty() || file.startsWith("<") ||
                imports[file]?.contains(from) == true || tables[file] == null
        }
    }

    /** What [name] is in [file]: its own declaration, or the one that a file it imports gives. */
    fun find(name: String): Any? {
        tables[file]?.get(name)?.let { return it }
        val imported = imports[file] ?: return null
        val found = LinkedHashSet<Any>()
        for (p in imported) tables[p]?.get(name)?.let { found += it }
        if (found.size < 2) return found.firstOrNull()
        val seen = found.filter { x -> visible(x) }
        if (seen.size > 1) {
            val homes = seen.map { x -> home(x)?.let { module(it) } ?: "?" }
            throw ElabError("'$name' is declared in ${homes.dropLast(1).joinToString(", ")} and ${homes.last()}, and this file imports them all; say which: `${homes[0].substringAfterLast('.')}.$name`", null, code = "ambiguous-name")
        }
        return seen.firstOrNull() ?: found.first()
    }

    /** Whether [file] may use a top-level declaration of another file. */
    private fun visible(x: Any): Boolean {
        val vis = visibility(x) ?: return true
        val from = home(x) ?: return true
        return when (vis) {
            Visibility.PUBLIC -> true
            Visibility.PACKAGE -> samePackage(from, file) ?: sameDirectory(from, file)
            else -> false
        }
    }

    /** Whether two files are of one package: null when neither is in a package, and the directory decides. */
    private fun samePackage(a: String, b: String): Boolean? {
        val there = nv.compiler.Packages.rootOf(a); val here = nv.compiler.Packages.rootOf(b)
        return if (there == null && here == null) null else there == here
    }
    private fun sameDirectory(a: String, b: String) = java.io.File(a).absoluteFile.parent == java.io.File(b).absoluteFile.parent

    /**
     * Reports a use, from [file], of something that another file keeps to itself (no `pub`) or to
     * its package (`pub(pkg)`: the files under one nv.pkg, or of one directory). The library's own
     * files are not checked: their helpers are reached only through the public names that use them.
     */
    fun checkVisible(name: String, from: String?, vis: Visibility?, span: SourceSpan?) {
        if (from == null || vis == null || vis == Visibility.PUBLIC || from == file) return
        // The program's own file, reached again through an import that names it by another path, is still that file.
        if (!from.startsWith("<") && !file.startsWith("<") && sameFile(from, file)) return
        if (from.startsWith("<") || file.startsWith("<") || from.isEmpty() || file.isEmpty()) return
        if (vis == Visibility.PACKAGE) {
            // A package is the files under an nv.pkg; where there is none, the files of one directory.
            when (samePackage(from, file)) {
                true -> return
                false -> throw ElabError("'$name' is visible only inside its package${nv.compiler.Packages.rootOf(from)?.let { ", " + java.io.File(it).name } ?: ""}; declare it `pub` to use it from here", span)
                null -> {}
            }
            if (sameDirectory(from, file)) return
            throw ElabError("'$name' is visible only inside its package, the directory of ${java.io.File(from).name}; declare it `pub` to use it from here", span)
        }
        throw ElabError("'$name' is private to ${java.io.File(from).name}; declare it `pub` to use it from another file", span)
    }

    private val canonicalPaths = HashMap<String, String>()
    private fun sameFile(a: String, b: String): Boolean {
        fun canonical(p: String) = canonicalPaths.getOrPut(p) { runCatching { java.io.File(p).canonicalPath }.getOrDefault(p) }
        return canonical(a) == canonical(b)
    }
}
