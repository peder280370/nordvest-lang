package nv.tools

import nv.compiler.doc.Examples
import nv.compiler.doc.FileOutline
import nv.compiler.doc.Outline
import nv.compiler.doc.OutlineEntry
import nv.compiler.nir.Elaborator
import java.io.File
import kotlin.system.exitProcess

// ── nv outline ────────────────────────────────────────────────────────────────

/** `nv outline <path>… [--pub] [--json]`: the declarations of each file without their bodies. */
internal fun cmdOutline(args: List<String>) {
    val json = "--json" in args
    val pubOnly = "--pub" in args
    val paths = args.filter { !it.startsWith("--") }
    if (paths.isEmpty()) { System.err.println("nv outline: expected a file or a directory"); exitProcess(2) }
    paths.firstOrNull { !File(it).exists() }?.let { System.err.println("nv outline: not found: $it"); exitProcess(2) }
    val files = paths.flatMap { p -> File(p).let { f -> if (f.isDirectory) f.walkTopDown().filter { it.isFile && it.extension == "nv" && ".nv-packages" !in it.path }.sortedBy { it.path }.toList() else listOf(f) } }
    val outlines = ArrayList<FileOutline>()
    var unread = 0
    for (f in files) {
        val o = Outline.of(f.readText(), f.path)
        if (o == null) { System.err.println("nv outline: ${f.path} could not be read as a program; `nv check` says why"); unread++; continue }
        outlines += if (pubOnly) o.onlyPub() else o
    }
    if (json) println("{\"version\":1,\"files\":[${outlines.joinToString(",") { "\n" + Outline.json(it) }}\n]}")
    else print(outlines.joinToString("\n") { Outline.text(it) })
    if (unread > 0) exitProcess(1)
}

// ── nv api ────────────────────────────────────────────────────────────────────

private class Found(val module: String, val qualified: String, val entry: OutlineEntry)

private fun library(): List<Pair<String, FileOutline>> =
    Elaborator.STD_MODULES.mapNotNull { m -> Outline.ofModule(m)?.let { m to it.onlyPub() } }

private fun everything(lib: List<Pair<String, FileOutline>>): List<Found> =
    lib.flatMap { (m, o) -> o.entries.flatMap { it.flat() }.map { (q, e) -> Found(m, q, e) } }

/**
 * `nv api`: the modules. `nv api <module>`: a line for each public declaration. `nv api <symbol>`: its doc
 * comment, clauses and members. `nv api --search <word>`: the declarations whose name, summary or `aka:` has the word.
 */
internal fun cmdApi(args: List<String>) {
    val json = "--json" in args
    val search = args.indexOf("--search").let { if (it >= 0) args.getOrNull(it + 1) ?: run { System.err.println("nv api: --search needs a word"); exitProcess(2) } else null }
    val what = args.firstOrNull { !it.startsWith("--") && it != search }
    val lib = library()

    if (search != null) {
        val w = search.lowercase()
        val hits = everything(lib).filter { f ->
            w in f.entry.name.lowercase() || w in f.entry.doc?.summary.orEmpty().lowercase() || f.entry.doc?.names("aka").orEmpty().any { w in it.lowercase() }
        }.filter { it.entry.kind != "case" && it.entry.kind != "invariant" && it.entry.kind != "requires" }
        if (json) println("{\"version\":1,\"matches\":[${hits.joinToString(",") { "\n  {\"module\":${Outline.str("std." + it.module)},\"symbol\":${Outline.str(it.qualified)},\"entry\":${Outline.json(it.entry)}}" }}\n]}")
        else {
            val width = hits.maxOfOrNull { ("std." + it.module + "." + it.qualified).length } ?: 0
            hits.forEach { println(("std." + it.module + "." + it.qualified).padEnd(width + 2) + Outline.oneLine(it.entry)) }
            if (hits.isEmpty()) println("nv api: nothing in the library matches '$search'")
        }
        return
    }

    if (what == null) {
        val width = lib.maxOf { it.first.length } + 4
        for ((m, o) in lib) println(("std.$m").padEnd(width + 2) + o.doc?.summary.orEmpty())
        println("\nnv api <module> lists a module, nv api <symbol> describes one declaration, nv api --search <word> looks through all of them.")
        return
    }

    val name = what.removePrefix("std.")
    lib.firstOrNull { it.first == name }?.let { (m, o) ->
        if (json) println("{\"version\":1,\"module\":${Outline.str("std.$m")},\"outline\":${Outline.json(o)}}") else print(Outline.listing(m, o))
        return
    }
    // `fs.Path.readText`, `Path.readText`, `readText`
    val all = everything(lib)
    val module = name.substringBefore('.', "")
    val hits = (if (lib.any { it.first == module }) all.filter { it.module == module && it.qualified == name.substringAfter('.') } else emptyList())
        .ifEmpty { all.filter { it.qualified == name } }
        .ifEmpty { all.filter { it.entry.name == name } }
        .filter { it.entry.kind != "invariant" && it.entry.kind != "requires" }
    if (hits.isEmpty()) {
        System.err.println("nv api: the library has no module or public declaration named '$what'; try `nv api --search ${what.substringAfterLast('.')}`")
        exitProcess(1)
    }
    if (json) println("{\"version\":1,\"matches\":[${hits.joinToString(",") { "\n  {\"module\":${Outline.str("std." + it.module)},\"symbol\":${Outline.str(it.qualified)},\"entry\":${Outline.json(it.entry)}}" }}\n]}")
    else print(hits.joinToString("\n") { Outline.full(it.module, it.qualified, it.entry) })
}

// ── nv example ────────────────────────────────────────────────────────────────

/** `nv example`: the features that have a program. `nv example <program | words>`: the program and what it prints. */
internal fun cmdExample(args: List<String>) {
    val words = args.filter { !it.startsWith("--") }.joinToString(" ")
    if (words.isEmpty()) {
        var section = ""
        val width = Examples.rows.maxOf { it.programs.joinToString(", ").length }.coerceAtMost(40)
        for (r in Examples.rows) {
            if (r.section != section) { section = r.section; println("\n$section") }
            println("  " + r.programs.joinToString(", ").padEnd(width + 2) + r.feature + (if (r.status == "ok") "" else "  [${r.status}]"))
        }
        println("\nnv example <program> prints a program and its output; nv example <words> finds the features that mention them.")
        return
    }
    val rows = Examples.find(words)
    val programs = rows.flatMap { it.programs }.distinct()
    when {
        programs.isEmpty() -> { System.err.println("nv example: no feature mentions '$words'; `nv example` lists them"); exitProcess(1) }
        programs.size > 3 -> {
            for (r in rows) println("  " + r.programs.joinToString(", ").padEnd(34) + r.feature)
            println("\n${programs.size} programs; name one to see it.")
        }
        else -> for ((i, p) in programs.withIndex()) {
            if (i > 0) println()
            val row = rows.first { p in it.programs }
            println("// $p: ${row.feature}" + (if (row.status == "ok") "" else "  [${row.status}]"))
            if (row.note.isNotEmpty()) println("// " + row.note)
            print(Examples.source(p)!!.trimEnd() + "\n")
            Examples.expected(p)?.let { println("\n// prints:\n" + it.trimEnd().lines().joinToString("\n") { l -> "//   $l" }) }
        }
    }
}

// ── nv doc --check ────────────────────────────────────────────────────────────

/**
 * `nv doc --check <path>…`, or `--std [module…]` for the library: what the doc comments of the public
 * declarations lack. Prints one line for each and ends with 1 when there are any.
 */
internal fun cmdDocCheck(args: List<String>) {
    val std = "--std" in args
    val names = args.filter { !it.startsWith("--") }
    val lib = library()
    val inLibrary = everything(lib).flatMap { listOf(it.qualified, it.entry.name) }.toSet()
    val outlines: List<FileOutline> = if (std) {
        names.firstOrNull { n -> lib.none { it.first == n.removePrefix("std.") } }?.let { System.err.println("nv doc: the library has no module '$it'"); exitProcess(2) }
        Elaborator.STD_MODULES.filter { names.isEmpty() || it in names.map { n -> n.removePrefix("std.") } }.mapNotNull { Outline.ofModule(it) }
    } else {
        if (names.isEmpty()) { System.err.println("nv doc --check: expected a file or a directory, or --std for the library"); exitProcess(2) }
        names.firstOrNull { !File(it).exists() }?.let { System.err.println("nv doc: not found: $it"); exitProcess(2) }
        names.flatMap { p -> File(p).let { f -> if (f.isDirectory) f.walkTopDown().filter { it.isFile && it.extension == "nv" && ".nv-packages" !in it.path }.sortedBy { it.path }.toList() else listOf(f) } }
            .mapNotNull { f -> Outline.of(f.readText(), f.path) }
    }
    val findings = outlines.flatMap { Outline.lint(it) { n -> n in inLibrary } }
    findings.forEach { println(it) }
    val n = outlines.size
    println("nv doc: $n file${if (n == 1) "" else "s"}, " + if (findings.isEmpty()) "every public declaration is documented" else "${findings.size} to fix")
    if (findings.isNotEmpty()) exitProcess(1)
}
