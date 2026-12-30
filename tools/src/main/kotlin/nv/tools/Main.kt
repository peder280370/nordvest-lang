package nv.tools

import nv.compiler.Compiler
import java.io.File
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    val code = run(args.toList())
    if (code != 0) exitProcess(code)
}

/**
 * Runs one command and gives its exit code. Each command is a function of its arguments that
 * returns that code, in a file of its own; one that cannot go on throws [Stop], which is caught
 * here and nowhere else. So this is also how a test runs a command, in its own process.
 */
fun run(args: List<String>): Int {
    val rest = args.drop(1)
    return try {
        when (args.firstOrNull()) {
            null      -> { printUsage(); 0 }
            "run"     -> cmdRun(rest)
            "build"   -> cmdBuild(rest)
            "debug"   -> cmdDebug(rest)
            "fmt"     -> cmdFmt(rest)
            "test"    -> cmdTest(rest)
            "doc"     -> cmdDoc(rest)
            "pkg"     -> cmdPkg(rest)
            "lsp"     -> LspServer().run()
            "clean"   -> cmdClean(rest)
            "check"   -> cmdCheck(rest)
            "prove"   -> cmdProve(rest)
            "explain" -> cmdExplain(rest)
            "guide"   -> { print(Compiler.guide); 0 }
            "outline" -> cmdOutline(rest)
            "api"     -> cmdApi(rest)
            "example" -> cmdExample(rest)
            "version", "--version", "-v" -> { println("nv ${Compiler.VERSION}"); 0 }
            "help", "--help", "-h" -> { printUsage(); 0 }
            else -> { System.err.println("nv: unknown command '${args[0]}'"); printUsage(); 1 }
        }
    } catch (s: Stop) {
        s.message?.let { System.err.println(it) }
        s.code
    } finally {
        nv.compiler.Packages.released = false      // `--released` is for the one command
    }
}

private fun printUsage() {
    println("""
        nv — the Nordvest language toolchain  (${Compiler.VERSION})

        Usage:
          nv run   <file.nv>              compile and run a Nordvest program
          In a package (a directory with nv.pkg, or one below it) run and build need no file: they take
          the entry file that nv.pkg names; test and check take the whole package
          nv build <file.nv> [-o <output>] [--release] [-g] [--emit-llvm]  compile to a native binary
                   --contracts own|all|none (also run, test): which requires/ensures/invariant clauses run.
                   own, the default: all in your files, only `requires` in the library and packages
                   --checked: keep in a --release build the check that + - * ^ and negation on int fit (there they wrap)
                   --released (also run, test, debug, check): build with the packages that nv.pkg names, and not
                   with the checkouts that nv.local puts in their place
          nv debug <file.nv> [args]       build with debug information and open it in lldb
          nv debug --script               print the path of the lldb script that shows Nordvest values
          nv check <path>… [--json] [--released]  report errors without building; a directory means every .nv file in it
          nv prove <file.nv> [--emit] [--assumptions] [--json]  prove the contracts of the pure functions with Lean
          nv explain [code]               describe an error code, or list them all
          nv guide                        print a short reference to the language as it runs
          nv outline <path>… [--pub] [--json]  the declarations of a file or directory without their bodies
          nv api [module | symbol] [--search word] [--json]  the library: a module's declarations, or one in full
          nv example [program | words]    a small program that is known to run, for a feature
          nv fmt   <file.nv> [--check] [--stdout] [--ascii]  format source
          nv test  [path]                 run @test functions, example clauses and laws; TAP output
          nv test  --std [module…]        run the example clauses of the library
          nv doc   [path] [--html]        generate documentation
          nv doc --check <path>… | --std [module…]  what the doc comments of public declarations lack
          nv pkg   <cmd>                  packages: init, new, add <name> --path <dir> | --git <url>, install, dist, key, sign, verify, list, licenses
          nv lsp                          start Language Server Protocol server (stdio)
          nv clean                        remove the .nv-cache directory (of the package, or here)
          nv version                      print version information
          nv help                         show this message
    """.trimIndent())
}

// ── nv check, nv explain ──────────────────────────────────────────────────────

private fun cmdCheck(given: List<String>): Int {
    val args = Args("check", given, flags = setOf("--json", "--released"))
    if (args.has("--released")) nv.compiler.Packages.released = true
    // With no path, the package of the working directory.
    val paths = args.rest.ifEmpty { listOfNotNull(project()?.let { fromHere(it.root).path }) }
    if (paths.isEmpty()) stop("nv check: expected a file or a directory, or a package to work in (there is no nv.pkg here or above)", 2)
    paths.firstOrNull { !File(it).exists() }?.let { stop("nv check: not found: $it", 2) }
    val report = CheckReport.of(paths)
    if (args.has("--json")) println(report.toJson()) else print(report.toText())
    return if (report.errors.isNotEmpty()) 1 else 0
}

private fun cmdExplain(given: List<String>): Int {
    val code = Args("explain", given).rest.firstOrNull()
    if (code == null) {
        val width = nv.compiler.ErrorCodes.explanations.maxOf { it.code.length }
        for (e in nv.compiler.ErrorCodes.explanations) println(e.code.padEnd(width + 2) + e.text.substringBefore(". ").removeSuffix(".") + ".")
        return 0
    }
    val e = nv.compiler.ErrorCodes.explain(code.removePrefix("error[").removeSuffix("]"))
        ?: stop("nv explain: there is no error code '$code'; `nv explain` lists them")
    println("${e.code}\n")
    println(e.text)
    e.wrong?.let { println("\nWrong:\n\n" + it.trimEnd().prependIndent("    ")) }
    e.right?.let { println("\nRight:\n\n" + it.trimEnd().prependIndent("    ")) }
    return 0
}

// ── nv clean ──────────────────────────────────────────────────────────────────

private fun cmdClean(given: List<String>): Int {
    Args("clean", given)
    val cacheDir = Build.cacheDir()
    if (cacheDir.exists()) {
        cacheDir.deleteRecursively()
        println("nv clean: removed .nv-cache/")
    } else {
        println("nv clean: nothing to clean")
    }
    return 0
}
