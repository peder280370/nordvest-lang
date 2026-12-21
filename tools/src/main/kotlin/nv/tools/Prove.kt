package nv.tools

import nv.compiler.Compiler
import nv.compiler.LeanResult
import nv.compiler.backend.Toolchain
import nv.compiler.lean.LeanItem
import nv.compiler.lean.LeanModule
import java.io.File
import kotlin.system.exitProcess

/**
 * `nv prove`: writes the pure functions of a file as Lean, with their contracts, and has Lean
 * check them. Lean is found on `PATH` (it comes from `elan`); the compiler brings the prelude.
 *
 * What a proof says: if the function returns, and no `int` overflowed on the way, its contract
 * holds. A panic, a loop that never ends and overflow are outside it (ADR-005, decision 3).
 */
class ProveReport(
    val file: String,
    val module: LeanModule,
    /** What Lean said about each item that failed, by the item. Empty when Lean was not run. */
    val failures: Map<LeanItem, String>,
    /** Errors of Lean that belong to no item: the translation produced something Lean does not accept. */
    val stray: List<String>,
    /** The axioms each proved theorem rests on, when they were asked for. */
    val axioms: Map<String, List<String>>,
    val checked: Boolean,
) {
    val proved get() = if (checked) module.items.filter { it !in failures } else emptyList()
    val unproved get() = module.items.filter { it in failures }
    val ok get() = checked && failures.isEmpty() && stray.isEmpty()
    /** The contracts that proofs relied on and that were not themselves proved in this run: a class of the file is, method by method. */
    val trusted get() = module.trusted.filter { t -> proved.none { it.name == t.name && it.file == t.file } }

    fun toText(assumptions: Boolean): String {
        val sb = StringBuilder()
        val width = (module.items.map { it.name.length } + module.skipped.map { it.name.length } + 8).max() + 2
        for (item in module.items) {
            val why = failures[item]
            if (why == null) {
                sb.append("proved    ".takeIf { checked } ?: "written   ").append(item.name.padEnd(width)).append(item.clauses.joinToString("; ")).append('\n')
            } else {
                sb.append("unproved  ").append(item.name.padEnd(width)).append("${item.file}:${item.proves?.start?.line ?: item.line}\n")
                item.clauses.forEach { sb.append("            ").append(it).append('\n') }
                why.trimEnd().lines().take(24).forEach { sb.append("          | ").append(it).append('\n') }
            }
        }
        for (s in module.skipped) sb.append("skipped   ").append(s.name.padEnd(width)).append("line ${s.line}: ${s.reason}\n")
        stray.forEach { sb.append("lean      ").append(it.trimEnd().lines().take(12).joinToString("\n          | ")).append('\n') }
        if (assumptions) {
            sb.append("\nAssumptions\n")
            sb.append("  Every proof: if the function returns, and no int overflowed, its contract holds.\n")
            for (t in trusted) sb.append("  trusted   ${t.name} (${t.file.removePrefix("<std>/")}): ${t.equation}; taken from its contract, not proved here\n")
            if (trusted.isEmpty()) sb.append("  trusted   no library contract was relied on\n")
            for ((name, ax) in axioms) sb.append("  axioms    $name: ${if (ax.isEmpty()) "none" else ax.joinToString(", ")}${if ("sorryAx" in ax) "   <-- not a proof: `sorry` was used" else ""}\n")
        }
        val n = module.items.size
        sb.append("nv prove: ")
        if (!checked) sb.append("$n written, not checked")
        else sb.append("${proved.size} proved, ${unproved.size} unproved")
        sb.append(", ${module.skipped.size} skipped\n")
        return sb.toString()
    }

    /** The report in the shape of `nv check --json`: what is unproved or skipped is a diagnostic. */
    fun toJson(): String {
        fun str(s: String): String {
            val sb = StringBuilder("\"")
            for (c in s) when {
                c == '"' -> sb.append("\\\""); c == '\\' -> sb.append("\\\\"); c == '\n' -> sb.append("\\n"); c == '\r' -> sb.append("\\r")
                c == '\t' -> sb.append("\\t"); c < ' ' -> sb.append("\\u%04x".format(c.code)); else -> sb.append(c)
            }
            return sb.append('"').toString()
        }
        val ds = ArrayList<String>()
        for (item in unproved) ds += "{\"code\":\"unproved\",\"severity\":\"error\",\"message\":${str("the contract of '${item.name}' is not proved: " + item.clauses.joinToString("; "))}," +
            "\"file\":${str(item.file)},\"line\":${item.proves?.start?.line ?: item.line},\"column\":${item.proves?.start?.col ?: 1}," +
            "\"endLine\":${item.proves?.end?.line ?: item.line},\"endColumn\":${item.proves?.end?.col ?: 1},\"lean\":${str(failures[item] ?: "")},\"fixes\":[]}"
        for (s in module.skipped) ds += "{\"code\":\"not-provable\",\"severity\":\"note\",\"message\":${str("'${s.name}': ${s.reason}")}," +
            "\"file\":${str(s.file)},\"line\":${s.line},\"column\":1,\"endLine\":${s.line},\"endColumn\":1,\"fixes\":[]}"
        return "{\"version\":1,\"files\":1,\"checked\":$checked,\"proved\":[${proved.joinToString(",") { str(it.name) }}],\"errors\":${unproved.size + stray.size}," +
            "\"trusted\":[${trusted.joinToString(",") { str(it.name) }}],\"diagnostics\":[" + ds.joinToString(",") { "\n  $it" } + (if (ds.isEmpty()) "" else "\n") + "]}"
    }
}

object Prover {
    private const val OPTIONS = "-Dexperimental.intrinsic=true"
    private const val OPTIONS2 = "-Dexperimental.vcgen=true"

    /** `lake`, from `PATH` or from where `elan` puts it. */
    fun lake(): String? {
        val exe = if (System.getProperty("os.name").lowercase().contains("win")) "lake.exe" else "lake"
        (System.getenv("PATH") ?: "").split(File.pathSeparator).map { File(it, exe) }.firstOrNull { it.canExecute() }?.let { return it.path }
        return File(System.getProperty("user.home"), ".elan/bin/$exe").takeIf { it.canExecute() }?.path
    }

    /** The Lean text for [file], or the compile errors. */
    fun translate(file: File): LeanResult {
        val hints = File(file.path.removeSuffix(".nv") + ".hints.lean").takeIf { it.isFile }?.readText()
        return Compiler.lean(file.readText(), file.path, hints)
    }

    /** The directory Lean runs in: the prelude, built once for each build of the compiler. */
    private fun workspace(lake: String): File? {
        val dir = Toolchain.cacheDir("lean-" + Compiler.fingerprint.take(16))
        for ((name, text) in Compiler.leanSupport()) File(dir, name).let { if (!it.exists() || it.readText() != text) it.writeText(text) }
        File(dir, "proofs").mkdirs()
        val p = ProcessBuilder(lake, "build", "Nordvest").directory(dir).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        if (p.waitFor() != 0) { System.err.println("nv prove: the Lean prelude did not build:\n$out"); return null }
        return dir
    }

    fun check(file: File, module: LeanModule, lake: String, axioms: Boolean): ProveReport? {
        val dir = workspace(lake) ?: return null
        val name = "Proof_" + Integer.toHexString(file.absolutePath.hashCode()) + "_" + ProcessHandle.current().pid()
        val lean = File(dir, "proofs/$name.lean")
        val theorems = module.items.flatMap { it.theorems }
        // The axioms are always asked for: a theorem that rests on `sorry` was not proved, whatever else Lean said.
        lean.writeText(module.text + theorems.joinToString("") { "#print axioms $it\n" })
        try {
            val p = ProcessBuilder(lake, "env", "lean", OPTIONS, OPTIONS2, "proofs/$name.lean").directory(dir).redirectErrorStream(true).start()
            val output = p.inputStream.bufferedReader().readText()
            p.waitFor()
            return read(file.path, module, output, axioms)
        } finally { lean.delete() }
    }

    /** Sorts what Lean printed by the item each message is about. */
    fun read(file: String, module: LeanModule, output: String, axioms: Boolean): ProveReport {
        val head = Regex("""^(.+?):(\d+):(\d+): (error|warning|info): (.*)$""")
        class Msg(val line: Int, val severity: String, val text: StringBuilder)
        val msgs = ArrayList<Msg>()
        val loose = ArrayList<String>()
        val aside = Regex("""^'.+' (depends on axioms|does not depend on any axioms)""")
        var open = true
        for (l in output.lines()) {
            val m = head.find(l)
            if (aside.containsMatchIn(l)) { open = false; continue }
            if (m != null) open = true
            if (!open) continue
            if (m != null) msgs += Msg(m.groupValues[2].toInt(), m.groupValues[4], StringBuilder(m.groupValues[5]))
            else if (msgs.isNotEmpty()) msgs.last().text.append('\n').append(l)
            else loose += l
        }
        val failures = LinkedHashMap<LeanItem, String>()
        val stray = ArrayList<String>()
        for (m in msgs) {
            if (m.severity != "error") continue
            val item = module.items.firstOrNull { m.line in it.leanFrom..it.leanTo }
            if (item != null) failures[item] = (failures[item]?.let { it + "\n" } ?: "") + m.text
            else stray += "line ${m.line} of the Lean text: ${m.text}"
        }
        val ax = LinkedHashMap<String, List<String>>()
        run {
            val depends = Regex("""'(.+?)' depends on axioms: \[([^]]*)]""")
            val none = Regex("""'(.+?)' does not depend on any axioms""")
            val all = output.replace("\n ", " ")
            depends.findAll(all).forEach { ax[it.groupValues[1]] = it.groupValues[2].split(',').map { a -> a.trim() }.filter { a -> a.isNotEmpty() } }
            none.findAll(all).forEach { ax[it.groupValues[1]] = emptyList() }
            for (item in module.items) if (item !in failures && item.theorems.any { "sorryAx" in (ax[it] ?: emptyList()) })
                failures[item] = "Lean could not read the definition, so nothing was proved" + (stray.firstOrNull()?.let { ":\n$it" } ?: "")
            val bad = failures.keys.flatMap { it.theorems }.toSet()
            ax.keys.removeAll(bad)
        }
        return ProveReport(file, module, failures, stray, if (axioms) ax else emptyMap(), checked = true)
    }
}

internal fun cmdProve(args: List<String>) {
    val emit = "--emit" in args; val json = "--json" in args; val assumptions = "--assumptions" in args
    val paths = args.filter { !it.startsWith("--") }
    if (paths.size > 1) { System.err.println("nv prove: expected one file, or none in a package"); exitProcess(2) }
    // With no file, every file of the package of the working directory.
    val files = if (paths.size == 1) listOf(File(paths[0])) else {
        val p = nv.compiler.Packages.of(File(".").absoluteFile)
            ?: run { System.err.println("nv prove: expected a file, or a package to work in: there is no nv.pkg here or in a directory above"); exitProcess(2) }
        val here = File(".").canonicalFile
        p.sources.walkTopDown().filter { it.isFile && it.extension == "nv" }.sortedBy { it.path }
            .map { f -> runCatching { f.canonicalFile.relativeTo(here) }.getOrDefault(f) }.toList()
            .ifEmpty { System.err.println("nv prove: the package '${p.name}' has no source files in ${p.sources.path}"); exitProcess(2) }
    }
    val status = files.maxOf { file ->
        if (files.size > 1 && !json && !emit) println("── ${file.path}")
        proveFile(file, emit, json, assumptions)
    }
    if (status != 0) exitProcess(status)
}

/** Proves one file and prints what came of it: 0, 1 where something is unproved or does not compile, 2 where nothing could be checked. */
private fun proveFile(file: File, emit: Boolean, json: Boolean, assumptions: Boolean): Int {
    if (!file.isFile) { System.err.println("nv prove: not found: ${file.path}"); return 2 }
    val module = when (val r = Prover.translate(file)) {
        is LeanResult.Failure -> {
            val sources = HashMap<String, List<String>>()
            r.errors.distinct().forEach { e -> System.err.print(CheckReport.describe(e, sources.getOrPut(e.sourcePath) { try { File(e.sourcePath).readLines() } catch (_: Exception) { emptyList() } })) }
            return 1
        }
        is LeanResult.Module -> r.module
    }
    if (emit) { print(module.text); module.skipped.forEach { System.err.println("skipped   ${it.name}: line ${it.line}: ${it.reason}") }; return 0 }
    val lake = Prover.lake()
    if (lake == null) {
        val report = ProveReport(file.path, module, emptyMap(), emptyList(), emptyMap(), checked = false)
        if (json) println(report.toJson()) else print(report.toText(assumptions))
        System.err.println("nv prove: Lean is not installed, so nothing was checked. Install elan (https://lean-lang.org/install), or see the Lean text with --emit.")
        return 2
    }
    val report = Prover.check(file, module, lake, assumptions) ?: return 2
    if (json) println(report.toJson()) else print(report.toText(assumptions))
    return if (report.ok) 0 else 1
}
