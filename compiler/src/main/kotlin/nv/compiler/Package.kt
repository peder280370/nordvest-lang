package nv.compiler

import java.io.File

/**
 * A line of `[dependencies]`: another package by where it is ([path], as written), or by the
 * repository it is fetched from ([git]), the least [version] that will do, and the directory
 * of the repository it is in ([dir], for a repository that holds several packages).
 */
data class Dependency(val name: String, val path: String?, val git: String?, val version: String?, val dir: String?, val line: Int,
                      /** [git] is not a repository but the address of a zip of packages, as `nv pkg dist` writes one. */
                      val url: Boolean = false,
                      /** For a zip: the public key (Ed25519, Base64) that must have signed it. */
                      val key: String? = null,
                      /** For a zip: where its signature is, when that is not the zip's address with `.sig`. */
                      val sig: String? = null) {
    /** The tag that holds [version]: `v1.2.0`, or `pdf/v1.2.0` for a package in the directory `pdf`. */
    val tag: String get() = Versions.tag(dir, version ?: "")
}

/** Version numbers: `major.minor.patch`, compared as numbers (Semantic Versioning without its additions). */
object Versions {
    private val FORM = Regex("""\d+\.\d+\.\d+""")
    fun valid(v: String): Boolean = FORM.matches(v)
    fun compare(a: String, b: String): Int {
        val x = a.split('.').map { it.toIntOrNull() ?: 0 }; val y = b.split('.').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(x.size, y.size)) { val c = (x.getOrElse(i) { 0 }).compareTo(y.getOrElse(i) { 0 }); if (c != 0) return c }
        return 0
    }
    fun tag(dir: String?, version: String): String = (dir?.trim('/')?.takeIf { it.isNotEmpty() }?.let { "$it/" } ?: "") + "v" + version
}

/** Something wrong in an nv.pkg, at one of its lines. */
data class PackageProblem(val file: String, val line: Int, val message: String)

/**
 * A package: a directory with an `nv.pkg` in it, and the files under it (PLAN.txt D21). The file
 * holds keys and values and nothing else:
 *
 *     name = "pdftext"
 *     version = "0.1.0"
 *     description = "the text of a PDF"
 *     license = "MIT"                    an SPDX identifier
 *     entry = "main.nv"                  an executable; a package without it is a library
 *
 *     [dependencies]
 *     pdf = { path = "../pdf" }
 *     flate = { git = "https://example.com/flate", version = "1.2.0" }
 *     img = { url = "https://example.com/img-2.0.0.zip", version = "2.0.0", key = "<public key>" }
 *
 * A dependency from git is fetched by `nv pkg install`, which writes what it chose into
 * `nv.lock` beside the file ([Lock]); reading a package never touches the network. `nv.local`
 * beside the file names checkouts to build from in place of what these lines say ([Local]).
 *
 * The name is the one in the file, never the directory's. The sources are in `src/` beside the
 * file, and the entry is a file there. A module is named `<package>.<path from src>`:
 * `pdf.objects` is `src/objects.nv` of `pdf` (or `src/objects/mod.nv`), and `pdf` alone is
 * `src/pdf.nv` or `src/mod.nv`. Inside the package the package's name may be left out. What is
 * beside `src/` (`tests/`, later `examples/`) uses the package and is no module of it.
 */
class Package(val root: File, val name: String, val version: String, val entry: String?,
              val dependencies: List<Dependency>, val problems: List<PackageProblem>, val license: String? = null,
              /** The keys of `[compiled]`, which `nv pkg dist` writes into the nv.pkg of a package without its source. */
              val built: Map<String, String> = emptyMap(),
              /** `nv = "0.3.0"`: the oldest compiler, and so the oldest library, that the package builds with. */
              val nv: String? = null,
              /** `[built-against]` of a compiled package: for each package it depends on, the version it was compiled against and the hash of that one's interface. */
              val against: Map<String, String> = emptyMap()) {
    val file: File get() = File(root, FILE)

    /**
     * A package that came without its source (PLAN.txt M13): `interface/` holds its public
     * declarations without bodies, a `.nvi` file for each module, and `code/` what they were
     * compiled to. Everywhere else it is a package like any other.
     */
    val compiled: Boolean get() = !File(root, SOURCES).isDirectory && File(root, INTERFACE).isDirectory

    /** Where the package's modules are: the sources, or the interface of a compiled package. */
    val sources: File get() = File(root, if (compiled) INTERFACE else SOURCES)
    private val ext: String get() = if (compiled) ".nvi" else ".nv"

    /** The code of a compiled package: LLVM IR as the compiler wrote it, for the program's own Clang. */
    val code: File get() = code(false)

    /**
     * The code file for this machine: the one named after it where the package has one for each
     * (`macos-arm64.ll`: it holds assembly, or code under `@if`), `any.ll` otherwise. A [release]
     * build takes the file without the package's checks, `….unchecked.ll`, where the vendor gave both.
     */
    fun code(release: Boolean): File {
        val dir = File(root, CODE)
        val names = listOf(host(), "any").flatMap { t -> if (release) listOf("$t.unchecked.ll", "$t.ll") else listOf("$t.ll") }
        return names.map { File(dir, it) }.firstOrNull { it.isFile } ?: File(dir, "any.ll")
    }

    /** The file with `main`, for a program. */
    val entryFile: File? get() = entry?.let { File(sources, it) }

    /** The file of the module [parts] (the name after the package's own), if the package has it. */
    fun module(parts: List<String>): File? = candidates(sources, parts).firstOrNull { it.isFile }

    /** The same file where it would be had the sources been put beside nv.pkg: a layout to name in an error. */
    fun misplaced(parts: List<String>): File? =
        if (parts.firstOrNull() in BESIDE) null else candidates(root, parts).firstOrNull { it.isFile }

    private fun candidates(dir: File, parts: List<String>): List<File> =
        if (parts.isEmpty()) listOf(File(dir, "$name$ext"), File(dir, "mod$ext"))
        else parts.joinToString("/").let { listOf(File(dir, "$it$ext"), File(dir, "$it/mod$ext")) }

    /** The name of the module that [file] is, if it is one of this package's: the path from `src/` gives it. */
    fun moduleOf(file: File): String? {
        val rel = runCatching { file.canonicalFile.relativeTo(sources.canonicalFile).path.replace('\\', '/') }.getOrNull() ?: return null
        if (rel.startsWith("..") || !rel.endsWith(ext)) return null
        val parts = rel.removeSuffix(ext).split('/').let { if (it.last() == "mod") it.dropLast(1) else it }
        return if (parts.isEmpty() || parts == listOf(name)) name else "$name.${parts.joinToString(".")}"
    }

    /**
     * Every package this one can import, by name: itself, what it depends on, and what those
     * depend on. A name stands for one package in a build. A dependency from git is the one
     * that this package's `nv.lock` names, where `nv pkg install` put it; what is missing or
     * does not agree with the lock is a problem that says to run it.
     */
    val graph: Graph get() {
        val released = Packages.released
        // Good for as long as the lock, nv.local and the nv.pkg of every package in it are what they were when it was resolved.
        fun stamp(files: List<File>) = files.map { Triple(it.path, it.lastModified(), it.length()) }
        graphs?.let { (was, seen, g) -> if (was == released && seen == stamp(seen.map { File(it.first) })) return g }
        return resolve(released).also { g ->
            // Kept only when nothing is wrong: a problem may be mended in a file that is not watched here.
            // A checkout that nv.local names and that is not there yet is watched too: it may arrive.
            val seen = stamp(listOf(File(root, Lock.FILE), File(root, Local.FILE)) + g.packages.values.map { it.file } +
                (if (released) emptyList() else Local.read(root).lines.map { File(it.dir(root), FILE) }))
            if (g.problems.isEmpty() && g.packages.values.all { it.problems.isEmpty() } && seen.none { Packages.fresh(it.second) }) graphs = Triple(released, seen, g)
        }
    }
    @Volatile private var graphs: Triple<Boolean, List<Triple<String, Long, Long>>, Graph>? = null

    private fun resolve(released: Boolean): Graph {
        val byName = LinkedHashMap<String, Package>(); val problems = ArrayList<PackageProblem>(this.problems)
        val fetched = HashMap<String, File>()                 // a package's root -> the checkout it is in
        val locked = Lock.read(root)
        // The checkouts of nv.local that are there: each stands for its package wherever the build asks for it.
        val local = if (released) Local.Read(emptyList(), emptyList()) else Local.read(root)
        problems += local.problems
        val here = local.lines.filter { File(it.dir(root), FILE).isFile }.associateBy { it.name }
        val replaced = LinkedHashMap<String, Replaced>()
        val refused = HashSet<String>()                       // the lines of nv.local that a problem was said of
        byName[name] = this
        val queue = ArrayDeque(listOf(this))
        while (queue.isNotEmpty()) {
            val p = queue.removeFirst()
            val checkout = fetched[p.root.path]
            for (d in p.dependencies) {
                fun problem(text: String) { problems += PackageProblem(p.file.path, d.line, "nv.pkg: $text") }
                val install = "run `nv pkg install` in ${root.path}"
                val row = locked[d.name]
                val over = here[d.name]
                val dir: File = when {
                    over != null -> over.dir(root)
                    d.path != null -> (if (File(d.path).isAbsolute) File(d.path) else File(p.root, d.path)).let { runCatching { it.canonicalFile }.getOrDefault(it) }.also {
                        if (checkout != null && !it.path.startsWith(checkout.path + File.separator)) {
                            problem("the dependency '${d.name}' of the fetched package '${p.name}' is at ${d.path}, outside its repository; a path in a fetched package must stay inside what was fetched")
                            continue
                        }
                    }
                    row == null || row.git == null -> { problem("the dependency '${d.name}' has not been fetched: nv.lock has no line for it; $install"); continue }
                    // In a zip the package is found by its name, so its directory is the lock's to say.
                    row.git != d.git || row.url != d.url || (!d.url || d.dir != null) && (row.dir ?: "") != (d.dir ?: "") -> { problem("nv.lock has '${d.name}' from ${row.where}, and nv.pkg asks for it from ${Locked.where(d.git, d.dir)}; $install"); continue }
                    Versions.compare(row.version, d.version ?: "") < 0 -> { problem("nv.lock has '${d.name}' ${row.version}, and nv.pkg asks for ${d.version} or later; $install"); continue }
                    else -> File(Packages.checkout(row.git, row.commit ?: ""), row.dir ?: "").also {
                        if (!File(it, FILE).isFile) { problem("the dependency '${d.name}' ${row.version} is not in the cache (${it.path}); $install"); continue }
                    }
                }
                val q = if (File(dir, FILE).isFile) Packages.load(dir) else null
                val had = byName[d.name]
                when {
                    q == null -> problem("the dependency '${d.name}' has no package at ${d.path}: there is no ${File(dir, FILE).path}")
                    over != null && q.name != d.name -> if (refused.add(d.name))
                        problems += PackageProblem(local.path, over.line, "nv.local: the package at ${over.path} is named '${q.name}', not '${d.name}'; a line of nv.local goes by the name the package's own nv.pkg gives it")
                    // A checkout older than what is asked for is one that was not brought up to date, and would fail further on, less clearly.
                    over != null && d.version != null && Versions.compare(q.version, d.version) < 0 -> if (refused.add(d.name))
                        problems += PackageProblem(local.path, over.line, "nv.local: '${d.name}' at ${over.path} is ${q.version}, and '${p.name}' asks for ${d.version} or later; bring the checkout up to date, or take the line out to build with what nv.pkg names")
                    q.name != d.name -> problem("the package at ${d.path ?: Locked.where(d.git, d.dir)} is named '${q.name}', not '${d.name}'; a dependency goes by the name its own nv.pkg gives it")
                    q.compiled && q.built["abi"] != ABI.toString() ->
                        problem("the compiled package '${d.name}' was built for the binary interface ${q.built["abi"] ?: "?"} (nv ${q.built["nv"] ?: "?"}), and this nv has $ABI; it needs a build made with this compiler")
                    q.compiled && !q.code.isFile -> problem(
                        if ((q.built["target"] ?: "any") == "any") "the compiled package '${d.name}' has no ${q.code.path}"
                        else "the compiled package '${d.name}' has code for ${q.built["target"]}, and this is ${host()}")
                    had == null -> {
                        byName[d.name] = q; problems += q.problems; queue += q
                        if (over != null) replaced[d.name] = Replaced(d.name, over.path, d.version)
                        else (if (d.path != null) checkout else Packages.checkout(row!!.git!!, row.commit ?: ""))?.let { fetched[q.root.path] = it }
                    }
                    // The same files in two places are one package: a tag of its own and a path beside another package, say.
                    had.root != q.root && Packages.treeHash(had.root) != Packages.treeHash(q.root) ->
                        problem("two packages are named '${d.name}': ${had.root.path} and ${q.root.path}")
                }
            }
        }
        // A compiled package fits the packages it was compiled against and no others: their layouts are in its code.
        for (p in byName.values) if (p.compiled) {
            val line = { dep: String -> (if (p === this) dependencies else emptyList()).firstOrNull { it.name == dep }?.line ?: 1 }
            p.built["nv"]?.let { by ->
                if (Versions.compare(by.substringBefore('-'), Compiler.VERSION.substringBefore('-')) > 0)
                    problems += PackageProblem(p.file.path, 1, "nv.pkg: the compiled package '${p.name}' was built by nv $by, and this is nv ${Compiler.VERSION}: its interface may use what this compiler does not know; it needs that nv or a later one")
            }
            for ((dep, was) in p.against) {
                val q = byName[dep] ?: continue
                val version = was.substringBefore(' '); val hash = was.substringAfter(' ', "")
                val rebuilt = "it needs a build of '${p.name}' made against this '$dep', or the '$dep' it was built against"
                if (q.version != version)
                    problems += PackageProblem(p.file.path, line(dep), "nv.pkg: the compiled package '${p.name}' was built against '$dep' $version, and this build has '$dep' ${q.version}; $rebuilt")
                else if (hash.isNotEmpty() && q.compiled && q.built["interface"] != hash)
                    problems += PackageProblem(p.file.path, line(dep), "nv.pkg: the compiled package '${p.name}' was built against another '$dep' $version than the one here: the interface of '$dep' is not the one it saw; $rebuilt")
            }
        }
        // A line for a package the build does not have replaces nothing: a name that was mistyped, most likely.
        for (l in local.lines) if (l.name !in byName && l.name !in refused) problems += PackageProblem(local.path, l.line,
            "nv.local: no package of this build is named '${l.name}'; a line of nv.local names a package that '$name' depends on, directly or through another" +
                (byName.keys.drop(1).takeIf { it.isNotEmpty() }?.let { " (${it.joinToString(", ")})" } ?: ""))
        return Graph(byName, fetched, problems, replaced.values.toList())
    }

    /** A package that is built from a checkout that nv.local names: the [path] as written there, and the least [version] asked for where nv.pkg names one. */
    class Replaced(val name: String, val path: String, val version: String?)

    /** The packages of a build by name, the checkout of each one that came from git, what is wrong, and which are built from a checkout of nv.local. */
    class Graph(val packages: Map<String, Package>, val fetched: Map<String, File>, val problems: List<PackageProblem>, val local: List<Replaced> = emptyList()) {
        /** Every package of the build, each after the ones it depends on: the order in which their globals are set. */
        val order: List<Package> get() {
            val out = LinkedHashSet<Package>()
            fun visit(p: Package, path: Set<String>) {
                if (p.name in path) return
                for (d in p.dependencies) packages[d.name]?.let { visit(it, path + p.name) }
                out += p
            }
            packages.values.firstOrNull()?.let { visit(it, emptySet()) }
            return out.toList()
        }

        /** The compiled packages of the build, each after the ones it depends on: the order in which they are set up. */
        val compiled: List<Package> get() {
            val out = LinkedHashSet<Package>()
            fun visit(p: Package, path: Set<String>) {
                if (p.name in path) return
                for (d in p.dependencies) packages[d.name]?.let { visit(it, path + p.name) }
                if (p.compiled) out += p
            }
            packages.values.firstOrNull()?.let { visit(it, emptySet()) }
            return out.toList()
        }
    }

    companion object {
        const val FILE = "nv.pkg"
        const val SOURCES = "src"
        const val INTERFACE = "interface"
        const val CODE = "code"
        /**
         * What a compiled package assumes of the compiler that links it: the layout of objects,
         * arrays and `T?`, the runtime's functions, how symbols are named. A package says the
         * number it was built with and `nv` refuses another. Raise it with any such change.
         */
        const val ABI = 2
        /** The machine this compiler runs on, as a compiled package names the one it is for: `macos-arm64`. */
        /** The machines a package with code of its own for each is written for. */
        val TARGETS = listOf("macos-arm64", "macos-x86_64", "linux-arm64", "linux-x86_64", "windows-arm64", "windows-x86_64")
        fun host(): String {
            val os = System.getProperty("os.name").lowercase().let { if ("mac" in it) "macos" else if ("win" in it) "windows" else "linux" }
            return "$os-${nv.compiler.backend.detectHostArch()}"
        }
        /** The function that sets the globals of the compiled package [name] up. */
        fun init(name: String) = "nv.init." + name.replace(Regex("[^A-Za-z0-9_.]"), "_")
        /** The directories beside `src/` whose files use the package and are no part of it. */
        val BESIDE = setOf("tests", "examples")
    }
}

/** Finds and reads packages. What was read is kept until the file changes, so an editor can ask on every keystroke. */
object Packages {
    private class Read(val stamp: Long, val size: Long, val pkg: Package)
    private val cache = java.util.concurrent.ConcurrentHashMap<String, Read>()

    /**
     * Build with what each nv.pkg names and nv.lock records, as a machine without the checkouts
     * of nv.local would: `--released`, and always `nv pkg install` and `nv pkg dist`.
     */
    @Volatile var released: Boolean = false

    /** Runs [block] as a released build ([released]), and puts back what was. */
    fun <T> asReleased(block: () -> T): T {
        val was = released
        released = true
        try { return block() } finally { released = was }
    }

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
        // A problem may be about another file (an entry that is not there yet): one with problems is read again each time.
        if (pkg.problems.isEmpty() && !fresh(stamp)) cache[key] = Read(stamp, size, pkg) else cache.remove(key)
        return pkg
    }

    /**
     * A file written this recently may be written again before its time moves on, to the same
     * length, and would then look unchanged: what is read from it is not kept.
     */
    internal fun fresh(modified: Long) = System.currentTimeMillis() - modified < 2000

    /** Where the repository [git] at [commit] is kept, in the per-user cache: the whole repository, as it was fetched. */
    fun checkout(git: String, commit: String): File =
        File(File(nv.compiler.backend.Toolchain.cacheDir("packages"), key(git)), commit.ifEmpty { "none" })

    private fun key(git: String): String {
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(git.toByteArray()).joinToString("") { "%02x".format(it) }.take(8)
        return git.substringAfter("://").replace(Regex("[^A-Za-z0-9.-]+"), "_").trim('_').takeLast(60) + "-" + hash
    }

    /**
     * What identifies the files of a package: the SHA-256 of a line for each file under [dir],
     * `<SHA-256 of its bytes>  <its path>`, in the order of the paths. A checkout and an archive
     * of the same files agree. What `nv` and git write there themselves is left out.
     */
    fun treeHash(dir: File): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
        val files = dir.walkTopDown().onEnter { it == dir || it.name !in NOT_HASHED }.filter { it.isFile && it.name !in NOT_HASHED }
            .map { it.relativeTo(dir).path.replace('\\', '/') to it }.sortedBy { it.first }.toList()
        for ((path, f) in files) md.update("${hex(java.security.MessageDigest.getInstance("SHA-256").digest(f.readBytes()))}  $path\n".toByteArray())
        return "sha256:" + hex(md.digest())
    }
    private val NOT_HASHED = setOf(".git", ".nv-cache", ".nv-packages", Lock.FILE, ".DS_Store")

    internal val KEY = Regex("""^([A-Za-z_][A-Za-z0-9_-]*)\s*=\s*(.*)$""")
    private val STRING = Regex("""^"((?:[^"\\]|\\.)*)"$""")
    private val PAIR = Regex("""\s*([A-Za-z_][A-Za-z0-9_]*)\s*=\s*"((?:[^"\\]|\\.)*)"\s*""")

    /** The keys and values of `{ a = "x", b = "y" }`; null if the text is not that. */
    internal fun table(value: String): Map<String, String>? {
        if (!value.startsWith("{") || !value.endsWith("}")) return null
        val out = LinkedHashMap<String, String>()
        var rest = value.substring(1, value.length - 1)
        while (rest.isNotBlank()) {
            val m = PAIR.matchAt(rest, 0) ?: return null
            if (out.put(m.groupValues[1], m.groupValues[2]) != null) return null
            rest = rest.substring(m.range.last + 1)
            if (rest.startsWith(",")) rest = rest.substring(1) else if (rest.isNotBlank()) return null
        }
        return out
    }
    private val NAME = Regex("[a-z][a-z0-9_]*")

    // ── writing an nv.pkg: the same format as [parse] reads, stated here and nowhere else ──

    /** A value between its quotes. */
    fun quoted(s: String): String = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    /** The nv.pkg of a new package: a program when it has an [entry], else a library. [nv] is the compiler it is written with. */
    fun manifest(name: String, nv: String, entry: String? = null): String =
        "name = ${quoted(name)}\nversion = \"0.1.0\"\ndescription = \"\"\nnv = ${quoted(nv)}\n" +
            (entry?.let { "entry = ${quoted(it)}\n" } ?: "") + "\n[dependencies]\n"

    /** The line of `[dependencies]` that says [d]. */
    fun line(d: Dependency): String =
        if (d.path != null) "${d.name} = { path = ${quoted(d.path)} }"
        else "${d.name} = { " + listOfNotNull(d.git?.let { "${if (d.url) "url" else "git"} = ${quoted(it)}" }, d.version?.let { "version = ${quoted(it)}" },
            d.dir?.let { "dir = ${quoted(it)}" }, d.key?.let { "key = ${quoted(it)}" }, d.sig?.let { "sig = ${quoted(it)}" }).joinToString(", ") + " }"

    /**
     * The [text] of an nv.pkg with [d] among its dependencies: in place of the line that names it
     * now, whatever its form (a line that could not be read is replaced too), or else as the last
     * of `[dependencies]`, a section that is added if the file has none.
     */
    fun withDependency(text: String, d: Dependency): String {
        val lines = text.lines().dropLastWhile { it.isEmpty() }.toMutableList()
        val entry = line(d)
        val section = lines.indexOfFirst { it.trim() == "[dependencies]" }
        val old = if (section < 0) -1 else (section + 1 until lines.size).takeWhile { !lines[it].trim().startsWith("[") }
            .firstOrNull { Regex("^\\s*" + Regex.escape(d.name) + "\\s*=").containsMatchIn(lines[it]) } ?: -1
        when {
            old >= 0 -> lines[old] = entry
            section < 0 -> { if (lines.lastOrNull()?.isNotBlank() == true) lines += ""; lines += "[dependencies]"; lines += entry }
            else -> lines.add(section + 1 + lines.drop(section + 1).takeWhile { it.isNotBlank() && !it.trim().startsWith("[") }.size, entry)
        }
        return lines.joinToString("\n") + "\n"
    }

    /** Reads the text of an nv.pkg. Never fails: what is wrong is in [Package.problems]. */
    fun parse(root: File, text: String): Package {
        val path = File(root, Package.FILE).path
        val problems = ArrayList<PackageProblem>()
        val keys = LinkedHashMap<String, Pair<String, Int>>()
        val deps = ArrayList<Dependency>()
        val built = LinkedHashMap<String, String>()
        val against = LinkedHashMap<String, String>()
        var section = ""
        text.lineSequence().forEachIndexed { i, raw ->
            val n = i + 1
            fun problem(message: String) { problems += PackageProblem(path, n, "nv.pkg: $message") }
            val line = uncommented(raw).trim()
            if (line.isEmpty()) return@forEachIndexed
            if (line.startsWith("[")) {
                section = line
                if (line != "[dependencies]" && line != "[compiled]" && line != "[built-against]") problem("there is no section $line; the only one is [dependencies]")
                return@forEachIndexed
            }
            val m = KEY.find(line) ?: return@forEachIndexed problem("expected `key = \"value\"`, found `$line`")
            val key = m.groupValues[1]; val value = m.groupValues[2].trim()
            val string = STRING.find(value)?.groupValues?.get(1)
            if (section == "[dependencies]") {
                val table = table(value)
                val form = "a dependency is `$key = { path = \"../$key\" }`, or `$key = { git = \"<url>\", version = \"1.0.0\" }` (with `dir = \"…\"` for a package in a directory of the repository), or `$key = { url = \"<zip>\", version = \"1.0.0\" }` for a compiled one"
                if (deps.any { it.name == key }) problem("the dependency '$key' is given twice")
                else if (string != null) problem("`$key = \"$string\"` names no place to fetch '$key' from; write `$key = { git = \"<url>\", version = \"$string\" }`")
                else if (table != null && table.keys == setOf("path")) deps += Dependency(key, table["path"], null, null, null, n)
                else if (table != null && "git" in table && "version" in table && (table.keys - setOf("git", "version", "dir")).isEmpty()) {
                    if (!Versions.valid(table["version"]!!)) problem("the version of '$key' is three numbers, as in \"1.0.0\"; found \"${table["version"]}\"")
                    else deps += Dependency(key, null, table["git"], table["version"], table["dir"]?.trim('/')?.takeIf { it.isNotEmpty() }, n)
                }
                else if (table != null && "url" in table && (table.keys - setOf("url", "version", "dir", "key", "sig")).isEmpty()) {
                    if (table["version"]?.let { Versions.valid(it) } != true) problem("the dependency '$key' needs its version, three numbers: `version = \"1.0.0\"`")
                    else deps += Dependency(key, null, table["url"], table["version"], table["dir"]?.trim('/')?.takeIf { it.isNotEmpty() }, n, url = true, key = table["key"], sig = table["sig"])
                }
                else if (table != null && "git" in table && "version" !in table && (table.keys - setOf("git", "dir")).isEmpty())
                    problem("the dependency '$key' needs the least version that will do: `version = \"1.0.0\"`, fetched from the tag `${Versions.tag(table["dir"], "1.0.0")}`")
                else problem("$form; found `$value`")
            } else if (section == "[compiled]") {
                if (string != null) built[key] = string
            } else if (section == "[built-against]") {
                if (string != null) against[key] = string
            } else if (section.isEmpty()) {
                if (key !in setOf("name", "version", "description", "license", "entry", "nv")) problem("there is no key '$key'; the keys are name, version, description, license, entry and nv")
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
        keys["nv"]?.let { (wanted, n) ->
            if (!Regex("""\d+\.\d+(\.\d+)?""").matches(wanted)) problems += PackageProblem(path, n, "nv.pkg: `nv` is the oldest nv that the package builds with, two or three numbers as in \"0.3\"; found \"$wanted\"")
            else if (Versions.compare(wanted, Compiler.VERSION.substringBefore('-')) > 0) problems += PackageProblem(path, n,
                "nv.pkg: the package '$name' needs nv $wanted or later, and this is nv ${Compiler.VERSION}")
        }
        val entry = keys["entry"]?.first
        val sources = File(root, Package.SOURCES)
        if (entry != null && !File(sources, entry).isFile) problems += PackageProblem(path, keys["entry"]!!.second,
            "nv.pkg: the entry file '$entry' does not exist in ${sources.path}" +
                (if (File(root, entry).isFile) "; the sources of a package are in `src/`, so move ${File(root, entry).path} there" else ""))
        return Package(root, name, keys["version"]?.first ?: "0.0.0", entry, deps, problems, keys["license"]?.first?.takeIf { it.isNotBlank() }, built,
            keys["nv"]?.first, against)
    }

    /** A line without its `#` comment; a `#` inside a string stays. */
    internal fun uncommented(line: String): String {
        var inString = false
        for ((i, c) in line.withIndex()) {
            if (c == '"' && (i == 0 || line[i - 1] != '\\')) inString = !inString
            if (c == '#' && !inString) return line.substring(0, i)
        }
        return line
    }
}

/** A line of nv.lock: one package of a build, as `nv pkg install` chose and found it. */
data class Locked(val name: String, val version: String, val path: String? = null, val git: String? = null, val dir: String? = null,
                  val commit: String? = null, val hash: String? = null, val license: String? = null,
                  /** [git] is the address of a zip, and [commit] the SHA-256 of its bytes. */
                  val url: Boolean = false) {
    /** Where it is from, for a message. */
    val where: String get() = path ?: where(git, dir)

    fun line(): String = listOfNotNull("version" to version, path?.let { "path" to it }, git?.let { (if (url) "url" else "git") to it }, dir?.let { "dir" to it },
        commit?.let { (if (url) "sha256" else "commit") to it }, hash?.let { "hash" to it }, license?.let { "license" to it })
        .joinToString(", ", "$name = { ", " }") { (k, v) -> "$k = \"$v\"" }

    companion object {
        fun where(git: String?, dir: String?): String = (git ?: "?") + (dir?.let { " ($it)" } ?: "")
    }
}

/**
 * `nv.lock`, beside the nv.pkg of the package that is built: a line for every package of the
 * build (PLAN.txt D21). Minimal version selection chooses the versions; the file records what
 * was chosen, with the commit and the hash of the files, so that a tag that moves is noticed
 * and the whole list can be read in one place. Written by `nv pkg install`, never by hand.
 */
object Lock {
    const val FILE = "nv.lock"
    private val LINE = Regex("""^([A-Za-z_][A-Za-z0-9_-]*)\s*=\s*(\{.*})$""")

    fun read(root: File): Map<String, Locked> = parse(runCatching { File(root, FILE).readText() }.getOrDefault(""))

    fun parse(text: String): Map<String, Locked> {
        val out = LinkedHashMap<String, Locked>()
        for (raw in text.lineSequence()) {
            val m = LINE.find(raw.trim()) ?: continue
            val t = Packages.table(m.groupValues[2]) ?: continue
            out[m.groupValues[1]] = Locked(m.groupValues[1], t["version"] ?: "0.0.0", t["path"], t["git"] ?: t["url"], t["dir"], t["commit"] ?: t["sha256"], t["hash"], t["license"], url = "url" in t)
        }
        return out
    }

    fun text(rows: Collection<Locked>): String =
        "# The packages of this build, written by `nv pkg install`. Not to be edited; kept with the sources.\n" +
            rows.sortedBy { it.name }.joinToString("") { it.line() + "\n" }
}

/**
 * `nv.local`, beside the nv.pkg of the package that is built: checkouts to build from in place
 * of what the nv.pkg files of the build name (PLAN.txt D31).
 *
 *     flate = { path = "../flate" }
 *
 * A line stands for its package wherever the build asks for it, in the package's own nv.pkg or
 * in that of a dependency, and whatever is asked for there: a tag, a zip, another path. A line
 * whose directory holds no package is passed over, so the file can be kept with the sources: a
 * machine without the checkout builds with what nv.pkg names. Only the file of the package
 * being built is read, never that of a dependency, and nv.lock knows nothing of it: the lock is
 * of what nv.pkg names, and a build with `--released`, `nv pkg install` and `nv pkg dist` do
 * not read this file.
 */
object Local {
    const val FILE = "nv.local"

    class Line(val name: String, val path: String, val line: Int) {
        /** The directory the line names, from the root of the package the file is in. */
        fun dir(root: File): File = (if (File(path).isAbsolute) File(path) else File(root, path)).let { runCatching { it.canonicalFile }.getOrDefault(it) }
    }

    class Read(val lines: List<Line>, val problems: List<PackageProblem>, val path: String = FILE)

    fun read(root: File): Read {
        val file = File(root, FILE)
        return parse(file.path, if (file.isFile) runCatching { file.readText() }.getOrDefault("") else "")
    }

    /** Reads the text of an nv.local. Never fails: what is wrong is in [Read.problems]. */
    fun parse(path: String, text: String): Read {
        val lines = ArrayList<Line>(); val problems = ArrayList<PackageProblem>()
        text.lineSequence().forEachIndexed { i, raw ->
            val line = Packages.uncommented(raw).trim()
            if (line.isEmpty()) return@forEachIndexed
            val m = Packages.KEY.find(line)
            val table = m?.let { Packages.table(it.groupValues[2].trim()) }
            val name = m?.groupValues?.get(1) ?: ""
            if (table == null || table.keys != setOf("path")) problems += PackageProblem(path, i + 1,
                "nv.local: a line is a package and the directory of its checkout, `${name.ifEmpty { "name" }} = { path = \"../${name.ifEmpty { "name" }}\" }`; found `$line`")
            else if (lines.any { it.name == name }) problems += PackageProblem(path, i + 1, "nv.local: '$name' is given twice")
            else lines += Line(name, table["path"]!!, i + 1)
        }
        return Read(lines, problems, path)
    }
}
