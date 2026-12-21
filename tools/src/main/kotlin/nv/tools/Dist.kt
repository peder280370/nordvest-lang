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
 * The packages it depends on by path are written beside it, compiled the same way, so that the
 * directory given to `-o` holds all of them and each finds the others as `../<name>`.
 */
object Dist {
    /** What marks a source file as compiled differently for different machines. */
    private val PER_TARGET = Regex("""(^|\s)@(asm|c|cpp|include|if)\b""")

    fun run(pkg: Package, out: File, contracts: String): Int {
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
            val dir = File(out, p.name)
            val r = Compiler.packageModule(p, contracts)
            if (r is Compiler.PackageResult.Failure) {
                for (e in r.errors) System.err.print(CheckReport.describe(e, try { File(e.sourcePath).readLines() } catch (_: Exception) { emptyList() }))
                return 1
            }
            r as Compiler.PackageResult.Compiled
            if (dir.exists() && !File(dir, Package.INTERFACE).isDirectory && dir.list()?.isNotEmpty() == true) {
                System.err.println("nv pkg dist: ${dir.path} exists and is not a compiled package; it is left as it is")
                return 1
            }
            dir.deleteRecursively()
            File(dir, Package.CODE).mkdirs()
            for ((rel, text) in r.interfaces) File(dir, "${Package.INTERFACE}/$rel").also { it.parentFile.mkdirs() }.writeText(text)
            File(dir, "${Package.CODE}/any.ll").writeText(r.llvmIr)
            p.root.listFiles { f -> f.isFile && Regex("(?i)^(LICEN[CS]E|NOTICE|COPYING).*").matches(f.name) }?.forEach { it.copyTo(File(dir, it.name), overwrite = true) }
            val perTarget = p.sources.walkTopDown().any { it.isFile && it.name.endsWith(".nv") && it.useLines { ls -> ls.any { l -> PER_TARGET.containsMatchIn(l) } } }
            File(dir, Package.FILE).writeText(manifest(p, contracts, if (perTarget) Package.host() else "any", Packages.treeHash(File(dir, Package.INTERFACE))))
            println("nv pkg dist: ${p.name} ${p.version} → ${dir.path}  (${r.interfaces.size} module${if (r.interfaces.size == 1) "" else "s"}, " +
                "${if (contracts == "none") "contracts not checked" else "contracts checked"}${if (perTarget) ", for ${Package.host()} only" else ""})")
        }
        // An interface must stand without the source it was written from: a public declaration that
        // needs what the package does not export is found here, by the vendor, and not by a customer.
        for (p in wanted.values) {
            val made = Packages.load(File(out, p.name).absoluteFile)
            val modules = made.sources.walkTopDown().filter { it.isFile && it.name.endsWith(".nvi") }.sortedBy { it.path }.mapNotNull { made.moduleOf(it) }.toList()
            val r = Compiler.compile(modules.joinToString("") { "import $it\n" }, File(made.sources, ".check.nv").path)
            if (r is nv.compiler.CompileResult.Failure) {
                System.err.println("nv pkg dist: the interface of ${p.name} cannot be used by itself:")
                for (e in r.errors) System.err.print(CheckReport.describe(e, try { File(e.sourcePath).readLines() } catch (_: Exception) { emptyList() }))
                return 1
            }
        }
        return 0
    }

    private fun manifest(p: Package, contracts: String, target: String, hash: String): String = buildString {
        fun q(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        // What the package says of itself, as it says it; a compiled package is a library, so it has no entry.
        p.file.readLines().takeWhile { !it.trim().startsWith("[") }.filter { it.isNotBlank() && !it.trim().startsWith("#") && !it.trim().startsWith("entry") }.forEach { appendLine(it.trim()) }
        if (p.dependencies.isNotEmpty()) {
            appendLine().appendLine("[dependencies]")
            for (d in p.dependencies) {
                if (d.path != null) appendLine("${d.name} = { path = ${q("../${d.name}")} }")
                else appendLine("${d.name} = { " + listOfNotNull(d.git?.let { "git = ${q(it)}" }, d.version?.let { "version = ${q(it)}" }, d.dir?.let { "dir = ${q(it)}" }).joinToString(", ") + " }")
            }
        }
        appendLine().appendLine("# Written by `nv pkg dist`: the package without its source.")
        appendLine("[compiled]")
        appendLine("abi = ${q(Package.ABI.toString())}")
        appendLine("nv = ${q(Compiler.VERSION)}")
        appendLine("contracts = ${q(if (contracts == "none") "none" else "checked")}")
        appendLine("target = ${q(target)}")
        appendLine("interface = ${q(hash)}")
    }
}
