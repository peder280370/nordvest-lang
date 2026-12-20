package nv.compiler

import java.io.File

/** A line of `[dependencies]`: another package by where it is ([path], as written) or by [version]. */
data class Dependency(val name: String, val path: String?, val version: String?, val line: Int)

/** Something wrong in an nv.pkg, at one of its lines. */
data class PackageProblem(val file: String, val line: Int, val message: String)

/**
 * A package: a directory with an `nv.pkg` in it, and the files under it (PLAN.txt D21). The file
 * holds keys and values and nothing else:
 *
 *     name = "pdftext"
 *     version = "0.1.0"
 *     description = "the text of a PDF"
 *     entry = "main.nv"                  an executable; a package without it is a library
 *
 *     [dependencies]
 *     pdf = { path = "../pdf" }
 *
 * The name is the one in the file, never the directory's. The sources are in `src/` beside the
 * file, and the entry is a file there. A module is named `<package>.<path from src>`:
 * `pdf.objects` is `src/objects.nv` of `pdf` (or `src/objects/mod.nv`), and `pdf` alone is
 * `src/pdf.nv` or `src/mod.nv`. Inside the package the package's name may be left out. What is
 * beside `src/` (`tests/`, later `examples/`) uses the package and is no module of it.
 */
class Package(val root: File, val name: String, val version: String, val entry: String?,
              val dependencies: List<Dependency>, val problems: List<PackageProblem>) {
    val file: File get() = File(root, FILE)

    /** Where the package's modules are. */
    val sources: File get() = File(root, SOURCES)

    /** The file with `main`, for a program. */
    val entryFile: File? get() = entry?.let { File(sources, it) }

    /** The file of the module [parts] (the name after the package's own), if the package has it. */
    fun module(parts: List<String>): File? = candidates(sources, parts).firstOrNull { it.isFile }

    /** The same file where it would be had the sources been put beside nv.pkg: a layout to name in an error. */
    fun misplaced(parts: List<String>): File? =
        if (parts.firstOrNull() in BESIDE) null else candidates(root, parts).firstOrNull { it.isFile }

    private fun candidates(dir: File, parts: List<String>): List<File> =
        if (parts.isEmpty()) listOf(File(dir, "$name.nv"), File(dir, "mod.nv"))
        else parts.joinToString("/").let { listOf(File(dir, "$it.nv"), File(dir, "$it/mod.nv")) }

    /** The name of the module that [file] is, if it is one of this package's: the path from `src/` gives it. */
    fun moduleOf(file: File): String? {
        val rel = runCatching { file.canonicalFile.relativeTo(sources.canonicalFile).path.replace('\\', '/') }.getOrNull() ?: return null
        if (rel.startsWith("..") || !rel.endsWith(".nv")) return null
        val parts = rel.removeSuffix(".nv").split('/').let { if (it.last() == "mod") it.dropLast(1) else it }
        return if (parts.isEmpty() || parts == listOf(name)) name else "$name.${parts.joinToString(".")}"
    }

    /**
     * Every package this one can import, by name: itself and what it depends on by path, and what
     * those depend on. A name stands for one package in a build.
     */
    val graph: Graph by lazy {
        val byName = LinkedHashMap<String, Package>(); val problems = ArrayList<PackageProblem>(this.problems)
        val byVersion = LinkedHashMap<String, Dependency>()
        byName[name] = this
        val queue = ArrayDeque(listOf(this))
        while (queue.isNotEmpty()) {
            val p = queue.removeFirst()
            for (d in p.dependencies) {
                if (d.path == null) { byVersion.putIfAbsent(d.name, d); continue }
                val dir = (if (File(d.path).isAbsolute) File(d.path) else File(p.root, d.path)).let { runCatching { it.canonicalFile }.getOrDefault(it) }
                fun problem(text: String) { problems += PackageProblem(p.file.path, d.line, "nv.pkg: $text") }
                val q = if (File(dir, FILE).isFile) Packages.load(dir) else null
                when {
                    q == null -> problem("the dependency '${d.name}' has no package at ${d.path}: there is no ${File(dir, FILE).path}")
                    q.name != d.name -> problem("the package at ${d.path} is named '${q.name}', not '${d.name}'; a dependency goes by the name its own nv.pkg gives it")
                    byName[d.name] == null -> { byName[d.name] = q; problems += q.problems; queue += q }
                    byName[d.name]!!.root != q.root -> problem("two packages are named '${d.name}': ${byName[d.name]!!.root.path} and ${q.root.path}")
                }
            }
        }
        Graph(byName, byVersion, problems)
    }

    class Graph(val packages: Map<String, Package>, val byVersion: Map<String, Dependency>, val problems: List<PackageProblem>)

    companion object {
        const val FILE = "nv.pkg"
        const val SOURCES = "src"
        /** The directories beside `src/` whose files use the package and are no part of it. */
        val BESIDE = setOf("tests", "examples")
    }
}

/** Finds and reads packages. What was read is kept until the file changes, so an editor can ask on every keystroke. */
object Packages {
    private class Read(val stamp: Long, val size: Long, val pkg: Package)
    private val cache = java.util.concurrent.ConcurrentHashMap<String, Read>()

    /** The package a file or directory belongs to: the nearest directory at or above it that holds an nv.pkg. */
    fun of(path: File): Package? = rootOf(path)?.let(::load)

    /** The root of the package [path] belongs to, without reading its nv.pkg. */
    fun rootOf(path: File): File? {
        val abs = path.absoluteFile
        var dir: File? = if (abs.isDirectory) abs else abs.parentFile
        while (dir != null) {
            if (File(dir, Package.FILE).isFile) return runCatching { dir.canonicalFile }.getOrDefault(dir)
            dir = dir.parentFile
        }
        return null
    }

    /** The root of the package the source file named [path] belongs to; null for the library and for a file in no package. */
    fun rootOf(path: String): String? = if (path.isEmpty() || path.startsWith("<")) null else rootOf(File(path))?.path

    /** The package whose nv.pkg is in [root]. */
    fun load(root: File): Package {
        val file = File(root, Package.FILE)
        val key = file.path
        cache[key]?.let { if (it.stamp == file.lastModified() && it.size == file.length()) return it.pkg }
        val stamp = file.lastModified(); val size = file.length()
        val pkg = parse(root, runCatching { file.readText() }.getOrDefault(""))
        cache[key] = Read(stamp, size, pkg)
        return pkg
    }

    private val KEY = Regex("""^([A-Za-z_][A-Za-z0-9_-]*)\s*=\s*(.*)$""")
    private val STRING = Regex("""^"((?:[^"\\]|\\.)*)"$""")
    private val TABLE = Regex("""^\{\s*([A-Za-z_]+)\s*=\s*"((?:[^"\\]|\\.)*)"\s*}$""")
    private val NAME = Regex("[a-z][a-z0-9_]*")

    /** Reads the text of an nv.pkg. Never fails: what is wrong is in [Package.problems]. */
    fun parse(root: File, text: String): Package {
        val path = File(root, Package.FILE).path
        val problems = ArrayList<PackageProblem>()
        val keys = LinkedHashMap<String, Pair<String, Int>>()
        val deps = ArrayList<Dependency>()
        var section = ""
        text.lineSequence().forEachIndexed { i, raw ->
            val n = i + 1
            fun problem(message: String) { problems += PackageProblem(path, n, "nv.pkg: $message") }
            val line = uncommented(raw).trim()
            if (line.isEmpty()) return@forEachIndexed
            if (line.startsWith("[")) {
                section = line
                if (line != "[dependencies]") problem("there is no section $line; the only one is [dependencies]")
                return@forEachIndexed
            }
            val m = KEY.find(line) ?: return@forEachIndexed problem("expected `key = \"value\"`, found `$line`")
            val key = m.groupValues[1]; val value = m.groupValues[2].trim()
            val string = STRING.find(value)?.groupValues?.get(1)
            if (section == "[dependencies]") {
                val table = TABLE.find(value)
                if (deps.any { it.name == key }) problem("the dependency '$key' is given twice")
                else if (string != null) deps += Dependency(key, null, string, n)
                else if (table != null && table.groupValues[1] == "path") deps += Dependency(key, table.groupValues[2], null, n)
                else problem("a dependency is `$key = { path = \"../$key\" }`, or `$key = \"1.0.0\"` for a version; found `$value`")
            } else if (section.isEmpty()) {
                if (key !in setOf("name", "version", "description", "entry")) problem("there is no key '$key'; the keys are name, version, description and entry")
                else if (string == null) problem("the value of '$key' is a string in double quotes; found `$value`")
                else if (key in keys) problem("'$key' is given twice")
                else keys[key] = string to n
            }
        }
        val name = keys["name"]?.first ?: root.name
        if ("name" !in keys) problems += PackageProblem(path, 1, "nv.pkg: there is no `name = \"…\"`; a package needs a name, which is how other packages import it")
        else if (!NAME.matches(name)) problems += PackageProblem(path, keys["name"]!!.second,
            "nv.pkg: the name '$name' cannot be imported; a package name is lower-case letters, digits and `_`, starting with a letter")
        else if (name == "std" || name in nv.compiler.nir.Elaborator.STD_MODULES) problems += PackageProblem(path, keys["name"]!!.second,
            "nv.pkg: the name '$name' is taken by the library, so `import $name` would never reach this package; choose another")
        val entry = keys["entry"]?.first
        val sources = File(root, Package.SOURCES)
        if (entry != null && !File(sources, entry).isFile) problems += PackageProblem(path, keys["entry"]!!.second,
            "nv.pkg: the entry file '$entry' does not exist in ${sources.path}" +
                (if (File(root, entry).isFile) "; the sources of a package are in `src/`, so move ${File(root, entry).path} there" else ""))
        return Package(root, name, keys["version"]?.first ?: "0.0.0", entry, deps, problems)
    }

    /** A line without its `#` comment; a `#` inside a string stays. */
    private fun uncommented(line: String): String {
        var inString = false
        for ((i, c) in line.withIndex()) {
            if (c == '"' && (i == 0 || line[i - 1] != '\\')) inString = !inString
            if (c == '#' && !inString) return line.substring(0, i)
        }
        return line
    }
}
