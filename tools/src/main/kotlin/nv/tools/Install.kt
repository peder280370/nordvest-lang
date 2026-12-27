package nv.tools

import nv.compiler.Dependency
import nv.compiler.Lock
import nv.compiler.Locked
import nv.compiler.Package
import nv.compiler.Packages
import nv.compiler.Versions
import java.io.File

/**
 * `nv pkg install`: fetches the dependencies that come from git and writes nv.lock (PLAN.txt D21).
 *
 * A dependency states the least version that will do, and the build takes, for each name, the
 * highest that any package of the graph asks for (minimal version selection): the same on every
 * machine, with nothing to solve. Version 1.2.0 is the tag `v1.2.0`, or `<dir>/v1.2.0` for a
 * package in a directory of its repository. Fetching is the `git` command's, so the hosts it
 * reaches and the credentials it uses are the user's own.
 *
 * The lock is of what the nv.pkg files name, so nv.local is not what is installed. One thing is
 * taken from it: a checkout it names may depend on a package that the release it stands for did
 * not, and that one is fetched too, or the build with the checkout would have nowhere to get it.
 */
object Install {
    class Failed(message: String) : Exception(message)

    /** A package that was chosen: where its repository was put, and what was found there. */
    private class Chosen(val need: Dependency, val checkout: File, val commit: String, val pkg: Package, val fresh: Boolean)

    class Result(val rows: List<Locked>, val fetched: Set<String>)

    /** Resolves the graph of [root], fetches what the cache lacks and writes nv.lock. */
    fun run(root: Package): Result = Packages.asReleased { resolve(root) }

    private fun resolve(root: Package): Result {
        val old = Lock.read(root.root)
        val local = nv.compiler.Local.read(root.root).lines.associate { it.name to it.dir(root.root) }.filterValues { File(it, Package.FILE).isFile }
        val best = LinkedHashMap<String, Dependency>()          // the highest version asked for, by name
        val askedBy = HashMap<String, Package>()
        val got = HashMap<String, Chosen>()                     // name@version -> what the tag holds
        val walked = HashSet<String>()

        fun fetch(d0: Dependency): Chosen {
            if (d0.url) return unzipped(d0, old[d0.name])
            val d = d0
            val row = old[d.name]?.takeIf { it.git == d.git && (it.dir ?: "") == (d.dir ?: "") && it.version == d.version && it.commit != null }
            val cached = row?.let { Packages.checkout(d.git!!, it.commit!!) }?.takeIf { File(File(it, d.dir ?: ""), Package.FILE).isFile }
            val (checkout, commit, fresh) = if (cached != null) Triple(cached, row.commit!!, false) else {
                val (dir, commit) = try { clone(d) } catch (e: Failed) {
                    throw if (d.name in local) Failed(e.message + "\n  nv.local has '${d.name}' from a checkout, so builds here go on without it; a build with --released needs the tag.") else e
                }
                if (row != null && row.commit != commit) throw Failed(
                    "nv pkg install: the tag ${d.tag} of ${d.git} is now the commit $commit, and nv.lock has ${row.commit}: the tag was moved.\n" +
                        "  If that is intended, delete the line of '${d.name}' from nv.lock and install again.")
                Triple(dir, commit, true)
            }
            val dir = File(checkout, d.dir ?: "")
            if (!File(dir, Package.FILE).isFile) throw Failed("nv pkg install: the tag ${d.tag} of ${d.git} has no nv.pkg in ${d.dir ?: "its root"}" +
                (if (d.dir == null) "; for a package in a directory of the repository add `dir = \"…\"` to the line of '${d.name}'" else ""))
            val pkg = Packages.load(dir)
            if (pkg.name != d.name) throw Failed("nv pkg install: the package at ${Locked.where(d.git, d.dir)} is named '${pkg.name}', not '${d.name}'; a dependency goes by the name its own nv.pkg gives it")
            if (pkg.version != d.version) throw Failed("nv pkg install: the tag ${d.tag} of ${d.git} holds '${d.name}' ${pkg.version}, not ${d.version}: the tag and the `version` of its nv.pkg do not agree")
            if (row?.hash != null && Packages.treeHash(dir) != row.hash) throw Failed(
                "nv pkg install: the files of '${d.name}' ${d.version} are not the ones nv.lock records (${dir.path}).\n" +
                    "  Delete that directory to fetch them again; if they then still differ, the tag ${d.tag} was moved.")
            return Chosen(d, checkout, commit, pkg, fresh)
        }

        // [beside]: p is a checkout of nv.local, or reached from one by path. What it asks for that
        // has a checkout too is not fetched, since the version it names may not be released yet.
        fun walk(p: Package, checkout: File?, beside: Boolean = false) {
            if (!walked.add(p.root.path)) return
            for (d in p.dependencies) {
                local[d.name]?.let { walk(Packages.load(it), null, true) }
                if (beside && d.name in local) continue
                if (d.path != null) {
                    val dir = (if (File(d.path!!).isAbsolute) File(d.path!!) else File(p.root, d.path!!)).let { runCatching { it.canonicalFile }.getOrDefault(it) }
                    if (File(dir, Package.FILE).isFile) walk(Packages.load(dir), checkout, beside)
                    continue
                }
                val had = best[d.name]
                if (had != null && (had.git != d.git || !d.url && (had.dir ?: "") != (d.dir ?: ""))) throw Failed(
                    "nv pkg install: two packages are named '${d.name}': ${Locked.where(had.git, had.dir)} (asked for by ${askedBy[d.name]?.name}) and " +
                        "${Locked.where(d.git, d.dir)} (asked for by ${p.name}). A name is one package in a build.")
                if (had == null || Versions.compare(d.version!!, had.version!!) > 0) { best[d.name] = d; askedBy[d.name] = p }
                val key = "${d.name}@${d.version}"
                if (key !in got) { val c = fetch(d); got[key] = c; walk(c.pkg, c.checkout) }
            }
        }
        root.problems.firstOrNull()?.let { throw Failed("${it.file}:${it.line}: error: ${it.message}") }
        walk(root, null)

        // The lines of what was chosen, so that the graph can be read; then a line for every other package in it.
        val chosen = best.values.map { got["${it.name}@${it.version}"]!! }
        fun row(c: Chosen) = File(c.checkout, c.need.dir ?: "").let { dir ->
            Locked(c.need.name, c.pkg.version, git = c.need.git, dir = c.need.dir, commit = c.commit, hash = Packages.treeHash(dir), license = c.pkg.license, url = c.need.url)
        }
        val rows = LinkedHashMap<String, Locked>()
        chosen.forEach { rows[it.need.name] = row(it) }
        val lock = File(root.root, Lock.FILE)
        fun write() { if (rows.isEmpty()) lock.delete() else Lock.text(rows.values).let { if (!lock.isFile || lock.readText() != it) lock.writeText(it) } }
        write()
        val graph = root.graph
        graph.problems.firstOrNull()?.let { throw Failed("${it.file}:${it.line}: error: ${it.message}") }
        for (p in graph.packages.values.drop(1)) if (p.name !in rows) {
            val checkout = graph.fetched[p.root.path]
            rows[p.name] = if (checkout == null) Locked(p.name, p.version, path = runCatching { p.root.relativeTo(root.root).path.replace('\\', '/') }.getOrDefault(p.root.path), license = p.license)
            else chosen.first { it.checkout == checkout }.let { c ->
                Locked(p.name, p.version, git = c.need.git, dir = p.root.relativeTo(checkout).path.replace('\\', '/'), commit = c.commit, hash = Packages.treeHash(p.root), license = p.license, url = c.need.url)
            }
        }
        write()
        return Result(rows.values.sortedBy { it.name }, chosen.filter { it.fresh }.map { it.need.name }.toSet())
    }

    /**
     * A dependency that is a zip of packages (`nv pkg dist`): fetched, checked against the key on
     * its line where there is one, and unpacked into the cache under the SHA-256 of its bytes, which
     * is what nv.lock records. The package is the one of that name in the zip's index.
     */
    private fun unzipped(d: Dependency, row: Locked?): Chosen {
        val known = row?.takeIf { it.url && it.git == d.git && it.version == d.version && it.commit != null }
        var dest = known?.let { Packages.checkout(d.git!!, it.commit!!) }?.takeIf { File(it, Zip.INDEX).isFile }
        val fresh = dest == null
        var sum = known?.commit
        if (dest == null) {
            val bytes = Zip.fetch(d.git!!) ?: throw Failed("nv pkg install: cannot fetch '${d.name}' ${d.version} from ${d.git}")
            sum = Zip.sha256(bytes)
            if (known != null && known.commit != sum) throw Failed(
                "nv pkg install: ${d.git} is no longer the file nv.lock records for '${d.name}' (${known.commit}); it is now $sum.\n" +
                    "  If that is intended, delete the line of '${d.name}' from nv.lock and install again.")
            if (d.key != null) {
                val at = d.sig ?: Zip.beside(d.git!!, ".sig")
                val sig = Zip.fetch(at) ?: throw Failed("nv pkg install: '${d.name}' is to be signed (its line has a key), and there is no $at")
                if (!Signing.verify(d.key!!, bytes, String(sig).trim())) throw Failed("nv pkg install: the signature of ${d.git} is not by the key on the line of '${d.name}': the file was changed, or signed by someone else")
            }
            dest = Packages.checkout(d.git!!, sum)
            if (!File(dest, Zip.INDEX).isFile) Zip.unpack(bytes, dest)
        }
        val index = Lock.parse(File(dest, Zip.INDEX).takeIf { it.isFile }?.readText() ?: throw Failed("nv pkg install: ${d.git} is not a zip of packages: it has no ${Zip.INDEX}"))
        val entry = index[d.name] ?: throw Failed("nv pkg install: ${d.git} holds ${index.keys.joinToString(", ")}, and no package named '${d.name}'")
        val dir = File(dest, entry.dir ?: "")
        val pkg = Packages.load(dir)
        if (pkg.name != d.name || pkg.version != d.version) throw Failed("nv pkg install: ${d.git} holds '${pkg.name}' ${pkg.version}, and nv.pkg asks for '${d.name}' ${d.version}")
        if (known?.hash != null && Packages.treeHash(dir) != known.hash) throw Failed(
            "nv pkg install: the files of '${d.name}' ${d.version} are not the ones nv.lock records (${dir.path}). Delete that directory to fetch them again.")
        return Chosen(d.copy(dir = entry.dir), dest!!, sum!!, pkg, fresh)
    }

    /** The repository of [d] at its tag, put in the cache; and the commit the tag is. */
    private fun clone(d: Dependency): Pair<File, String> {
        val home = Packages.checkout(d.git!!, "x").parentFile.also { it.mkdirs() }
        val tmp = File(home, "fetching-${System.nanoTime()}")
        try {
            val r = git(home, "-c", "advice.detachedHead=false", "clone", "--quiet", "--depth", "1", "--branch", d.tag, d.git!!, tmp.path)
            if (r.first != 0) throw Failed("nv pkg install: cannot fetch '${d.name}' ${d.version}: the tag ${d.tag} of ${d.git}\n" +
                r.second.trim().lines().joinToString("\n") { "  git: $it" } +
                (if (d.dir == null && "not found" in r.second) "\n  A package in a directory of its repository is `dir = \"…\"`, and its tag `<dir>/v${d.version}`." else ""))
            val commit = git(tmp, "rev-parse", "HEAD").second.trim()
            if (!Regex("[0-9a-f]{40,64}").matches(commit)) throw Failed("nv pkg install: cannot read the commit of ${d.tag} in ${d.git}")
            val dest = Packages.checkout(d.git!!, commit)
            if (!dest.isDirectory) {
                File(tmp, ".git").deleteRecursively()
                if (!tmp.renameTo(dest)) { tmp.copyRecursively(dest, overwrite = true) }
            }
            return dest to commit
        } finally { tmp.deleteRecursively() }
    }

    /** The highest version that [git] has a tag for, for the package in [dir]; null if it has none. */
    fun latest(git: String, dir: String?): String? {
        val r = git(File("."), "ls-remote", "--tags", git)
        if (r.first != 0) throw Failed("nv pkg add: cannot read the tags of $git\n" + r.second.trim().lines().joinToString("\n") { "  git: $it" })
        val prefix = "refs/tags/" + Versions.tag(dir, "")
        return r.second.lines().mapNotNull { it.substringAfter('\t', "").removeSuffix("^{}").takeIf { t -> t.startsWith(prefix) }?.removePrefix(prefix) }
            .filter { Versions.valid(it) }.maxWithOrNull { a, b -> Versions.compare(a, b) }
    }

    private fun git(dir: File, vararg args: String): Pair<Int, String> = try {
        val p = ProcessBuilder(listOf("git") + args).directory(dir).redirectErrorStream(true).also { it.environment()["GIT_TERMINAL_PROMPT"] = "0" }.start()
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor() to out
    } catch (e: java.io.IOException) {
        throw Failed("nv pkg: the `git` command is needed to fetch packages and was not found on PATH")
    }

    // ── What a built program says of itself ───────────────────────────────────────────────────

    private const val BEGIN = "nv-packages-begin\n"
    private const val END = "nv-packages-end\n"

    /** The lines of nv.lock, with one for the package itself, as text to put into the program. */
    fun record(root: Package): String {
        // A package built from a checkout of nv.local is said to be from there, and not what the lock has for it.
        val graph = root.graph
        val local = graph.local.mapNotNull { r -> graph.packages[r.name]?.let { r.name to Locked(it.name, it.version, path = r.path, license = it.license) } }.toMap()
        val rows = Lock.read(root.root).values.filter { it.name !in local } + local.values
        return (listOf(Locked(root.name, root.version, license = root.license)) + rows.sortedBy { it.name }).joinToString("") { it.line() + "\n" }
    }

    /** LLVM IR that keeps [record] in the program, where [recorded] finds it. */
    fun embed(ir: String, record: String): String {
        val bytes = (BEGIN + record + END).toByteArray()
        val text = bytes.joinToString("") { b -> val c = b.toInt() and 0xff; if (c in 0x20..0x7e && c != '"'.code && c != '\\'.code) c.toChar().toString() else "\\%02X".format(c) }
        return ir + "\n@nv.packages = constant [${bytes.size} x i8] c\"$text\"\n@llvm.used = appending global [1 x ptr] [ptr @nv.packages], section \"llvm.metadata\"\n"
    }

    /** What [embed] put into the program [binary]; null if it holds nothing of the kind. */
    fun recorded(binary: File): String? {
        val text = String(binary.readBytes(), Charsets.ISO_8859_1)
        val at = text.indexOf(BEGIN); if (at < 0) return null
        val end = text.indexOf(END, at); if (end < 0) return null
        return String(text.substring(at + BEGIN.length, end).toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8)
    }
}
