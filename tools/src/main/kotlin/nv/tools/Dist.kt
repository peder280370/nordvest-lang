package nv.tools

import nv.compiler.Compiler
import nv.compiler.Package
import nv.compiler.Packages
import java.io.File

/**
 * `nv pkg dist`: a package as a compiled package, which a program can depend on without the
 * package's source (PLAN.txt M13). The result is a directory:
 *
 *     nv.pkg          the package's own, with a [compiled] section
 *     LICENSE…        as the package has them
 *     interface/      a `.nvi` file for each module: the public declarations without bodies
 *     code/any.ll     the package's code as LLVM IR, which the program's own Clang compiles
 *
 * The directory is named `<name>-<version>`. The packages it depends on by path are written
 * beside it, compiled the same way, and each finds the others as `../<name>-<version>`; then
 * all of them go into `<name>-<version>.zip` with an index, signed where a key is given ([Zip]).
 */
object Dist {
    /** What marks a source file as compiled differently for different machines. */
    private val PER_TARGET = Regex("""(^|\s)@(asm|if)\b""")

    /** The directory of a compiled package among its fellows: its name and version. */
    fun dirOf(p: Package) = "${p.name}-${p.version}"

    /** A compiled package is of what its nv.pkg names, whatever nv.local has beside it: what is handed over is a released build. */
    fun run(pkg: Package, out: File, contracts: String, signWith: File? = null): Int = Packages.asReleased { write(pkg, out, contracts, signWith) }

    private fun write(pkg: Package, out: File, contracts: String, signWith: File?): Int {
        val graph = pkg.graph
        if (graph.problems.isNotEmpty()) {
            for (x in graph.problems) System.err.println("${x.file}:${x.line}: error: ${x.message}")
            return 1
        }
        // The package, and the ones it reaches by path that are source: those from git a program fetches itself.
        val wanted = LinkedHashMap<String, Package>()
        fun visit(p: Package) {
            if (p.compiled || wanted.put(p.name, p) != null) return
            for (d in p.dependencies) if (d.path != null) graph.packages[d.name]?.let { visit(it) }
        }
        visit(pkg)
        for (p in wanted.values) {
            val dir = File(out, dirOf(p))
            // Assembly and `@if` make the code differ from machine to machine: then there is a file for each.
            // C does not: it travels as source inside the code file, and the program's Clang compiles it.
            val perTarget = p.sources.walkTopDown().any { it.isFile && it.name.endsWith(".nv") && it.useLines { ls -> ls.any { l -> PER_TARGET.containsMatchIn(l) } } }
            val targets = if (perTarget) Package.TARGETS else listOf("any")
            val kinds = when (contracts) { "none" -> listOf("none" to ""); "both" -> listOf("own" to "", "none" to ".unchecked"); else -> listOf("own" to "") }
            val code = LinkedHashMap<String, String>()
            var interfaces: Map<String, String> = emptyMap()
            var unspecified: List<String> = emptyList()
            for (t in targets) for ((level, suffix) in kinds) {
                val r = Compiler.packageModule(p, level, if (t == "any") null else t)
                if (r is Compiler.PackageResult.Failure) {
                    if (t != "any") System.err.println("nv pkg dist: ${p.name} does not compile for $t:")
                    for (e in r.errors) System.err.print(CheckReport.describe(e, try { File(e.sourcePath).readLines() } catch (_: Exception) { emptyList() }))
                    return 1
                }
                r as Compiler.PackageResult.Compiled
                code["$t$suffix.ll"] = r.llvmIr
                unspecified = r.unspecified
                // The interface is the one of this machine: what a package exports should not depend on where it runs.
                if (interfaces.isEmpty() || t == Package.host()) interfaces = r.interfaces
            }
            if (dir.exists() && !File(dir, Package.INTERFACE).isDirectory && dir.list()?.isNotEmpty() == true) {
                System.err.println("nv pkg dist: ${dir.path} exists and is not a compiled package; it is left as it is")
                return 1
            }
            dir.deleteRecursively()
            File(dir, Package.CODE).mkdirs()
            for ((rel, text) in interfaces) File(dir, "${Package.INTERFACE}/$rel").also { it.parentFile.mkdirs() }.writeText(text)
            for ((name, text) in code) File(dir, "${Package.CODE}/$name").writeText(text)
            p.root.listFiles { f -> f.isFile && Regex("(?i)^(LICEN[CS]E|NOTICE|COPYING).*").matches(f.name) }?.forEach { it.copyTo(File(dir, it.name), overwrite = true) }
            File(dir, Package.FILE).writeText(manifest(p, graph, contracts, targets.joinToString(", "), Packages.treeHash(File(dir, Package.INTERFACE))))
            println("nv pkg dist: ${p.name} ${p.version} → ${dir.path}  (${interfaces.size} module${if (interfaces.size == 1) "" else "s"}, " +
                when (contracts) { "none" -> "contracts not checked"; "both" -> "with and without its checks"; else -> "contracts checked" } +
                (if (perTarget) ", code for ${targets.size} machines" else "") + ")")
            if (unspecified.isNotEmpty()) println("  note: ${unspecified.size} public pure function${if (unspecified.size == 1) "" else "s"} without `ensures result == …`; " +
                "`nv prove` on a program cannot reason about a call of ${unspecified.take(6).joinToString(", ")}${if (unspecified.size > 6) ", …" else ""}")
        }
        // An interface must stand without the source it was written from: a public declaration that
        // needs what the package does not export is found here, by the vendor, and not by a customer.
        for (p in wanted.values) {
            val made = Packages.load(File(out, dirOf(p)).canonicalFile)
            val modules = made.sources.walkTopDown().filter { it.isFile && it.name.endsWith(".nvi") }.sortedBy { it.path }.mapNotNull { made.moduleOf(it) }.toList()
            if (modules.isEmpty()) { System.err.println("nv pkg dist: no interface was written for ${p.name}"); return 1 }
            val r = Compiler.compile(modules.joinToString("") { "import $it\n" }, File(made.sources, ".check.nv").path)
            if (r is nv.compiler.CompileResult.Failure) {
                System.err.println("nv pkg dist: the interface of ${p.name} cannot be used by itself:")
                for (e in r.errors) System.err.print(CheckReport.describe(e, try { File(e.sourcePath).readLines() } catch (_: Exception) { emptyList() }))
                return 1
            }
        }
        // What each was compiled against, once the interface of every one is written: the version and that interface's hash.
        for (p in wanted.values) {
            val lines = p.dependencies.mapNotNull { d ->
                val q = graph.packages[d.name] ?: return@mapNotNull null
                val hash = if (q.name in wanted) Packages.treeHash(File(File(out, dirOf(q)), Package.INTERFACE)) else q.built["interface"]
                "${d.name} = \"${q.version}${hash?.let { " $it" } ?: ""}\""
            }
            if (lines.isNotEmpty()) File(File(out, dirOf(p)), Package.FILE).appendText("\n[built-against]\n" + lines.joinToString("\n") + "\n")
        }
        // One file to hand over: a directory for each package and the index that says which is which.
        val index = nv.compiler.Lock.text(wanted.values.map { p ->
            nv.compiler.Locked(p.name, p.version, dir = dirOf(p), hash = Packages.treeHash(File(out, dirOf(p))), license = p.license)
        })
        val zip = File(out, dirOf(pkg) + ".zip")
        val bytes = Zip.pack(out, wanted.values.map { dirOf(it) }, index)
        zip.writeBytes(bytes)
        val sig = File(out, zip.name + ".sig")
        if (signWith != null) {
            val key = try { signWith.readText() } catch (_: Exception) { System.err.println("nv pkg dist: cannot read the key file ${signWith.path}"); return 1 }
            sig.writeText(try { Signing.sign(key, bytes) } catch (_: Exception) { System.err.println("nv pkg dist: ${signWith.path} is not a key that `nv pkg key` wrote"); return 1 } + "\n")
        } else sig.delete()
        println("nv pkg dist: ${zip.path}  (${wanted.size} package${if (wanted.size == 1) "" else "s"}, sha256 ${Zip.sha256(bytes).take(16)}…${if (signWith != null) ", signed" else ""})")
        return 0
    }

    private fun manifest(p: Package, graph: Package.Graph, contracts: String, target: String, hash: String): String = buildString {
        fun q(s: String) = nv.compiler.Packages.quoted(s)
        // What the package says of itself, as it says it; a compiled package is a library, so it has no entry.
        p.file.readLines().takeWhile { !it.trim().startsWith("[") }.filter { it.isNotBlank() && !it.trim().startsWith("#") && !it.trim().startsWith("entry") }.forEach { appendLine(it.trim()) }
        if (p.dependencies.isNotEmpty()) {
            appendLine().appendLine("[dependencies]")
            // A dependency by path is beside this package in what is written, under the name of its directory there.
            for (d in p.dependencies) appendLine(nv.compiler.Packages.line(if (d.path != null) d.copy(path = "../" + (graph.packages[d.name]?.let { dirOf(it) } ?: d.name)) else d))
        }
        appendLine().appendLine("# Written by `nv pkg dist`: the package without its source.")
        appendLine("[compiled]")
        appendLine("abi = ${q(Package.ABI.toString())}")
        appendLine("nv = ${q(Compiler.VERSION)}")
        appendLine("contracts = ${q(when (contracts) { "none" -> "none"; "both" -> "both"; else -> "checked" })}")
        appendLine("target = ${q(target)}")
        appendLine("interface = ${q(hash)}")
    }
}
