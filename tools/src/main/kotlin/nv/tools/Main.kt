package nv.tools

import nv.compiler.Compiler
import nv.compiler.CompileResult
import nv.compiler.format.Formatter
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    if (args.isEmpty()) {
        printUsage()
        return
    }

    when (args[0]) {
        "run"     -> cmdRun(takeContracts(args.drop(1), beforeFile = true))
        "build"   -> cmdBuild(takeContracts(args.drop(1)))
        "debug"   -> cmdDebug(takeContracts(args.drop(1), beforeFile = true))
        "fmt"     -> cmdFmt(args.drop(1))
        "test"    -> cmdTest(takeContracts(args.drop(1)))
        "doc"     -> cmdDoc(args.drop(1))
        "pkg"     -> cmdPkg(args.drop(1))
        "lsp"     -> cmdLsp(args.drop(1))
        "clean"   -> cmdClean(args.drop(1))
        "check"   -> cmdCheck(args.drop(1))
        "prove"   -> cmdProve(args.drop(1))
        "explain" -> cmdExplain(args.drop(1))
        "guide"   -> cmdGuide()
        "outline" -> cmdOutline(args.drop(1))
        "api"     -> cmdApi(args.drop(1))
        "example" -> cmdExample(args.drop(1))
        "version", "--version", "-v" -> println("nv ${Compiler.VERSION}")
        "help", "--help", "-h" -> printUsage()
        else -> {
            System.err.println("nv: unknown command '${args[0]}'")
            printUsage()
            exitProcess(1)
        }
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
                   --checked (also run, test): + - * ^ and negation on int panic on overflow instead of wrapping
          nv debug <file.nv> [args]       build with debug information and open it in lldb
          nv debug --script               print the path of the lldb script that shows Nordvest values
          nv check <path>… [--json]       report errors without building; a directory means every .nv file in it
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

// ── nv run ────────────────────────────────────────────────────────────────────

/** The package of the working directory: the nearest nv.pkg at or above it. */
private fun project(): nv.compiler.Package? = nv.compiler.Packages.of(File(".").absoluteFile)

/** A path as the user would write it from the working directory. */
private fun fromHere(f: File): File = runCatching { f.canonicalFile.relativeTo(File(".").canonicalFile) }.getOrDefault(f).let { if (it.path.isEmpty()) File(".") else it }

/**
 * The entry file of the package of the working directory, for a command given no file. Ends the
 * process when there is no package or it is a library.
 */
private fun entryFile(command: String): File {
    val p = project()
    if (p == null) {
        System.err.println("nv $command: expected <file.nv>, or a package to work in: there is no nv.pkg here or in a directory above (`nv pkg init` writes one)")
        exitProcess(1)
    }
    if (p.entry == null) {
        System.err.println("nv $command: the package '${p.name}' is a library: ${fromHere(p.file).path} names no entry file. " +
            "`nv test` runs its tests; `entry = \"main.nv\"` makes it a program")
        exitProcess(1)
    }
    return fromHere(p.entryFile!!)
}

/** The errors of a file that did not compile, as the comment lines of its test: each with its file and line, which may be another package's. */
private fun inTap(errors: List<nv.compiler.CompileError>): String {
    val sources = HashMap<String, List<String>>()
    return errors.distinct().flatMap { e ->
        CheckReport.describe(e, sources.getOrPut(e.sourcePath) { try { File(e.sourcePath).readLines() } catch (_: Exception) { emptyList() } }).trimEnd().lines()
    }.ifEmpty { listOf("unknown error") }.joinToString("\n") { "  # $it" }
}

private fun cmdRun(allArgs: List<String>) {
    // With no file, the package's entry file runs, and everything given goes to the program (`--` may separate).
    val named = allArgs.firstOrNull()?.endsWith(".nv") == true
    val args = if (named) allArgs else listOf(entryFile("run").path) + (if (allArgs.firstOrNull() == "--") allArgs.drop(1) else allArgs)
    val sourceFile = File(args[0])
    if (!sourceFile.exists()) {
        System.err.println("nv run: file not found: ${args[0]}")
        exitProcess(1)
    }

    val llvmIr = compileToIr(sourceFile) ?: exitProcess(1)

    val tmpDir = Files.createTempDirectory("nv_run_").toFile()
    try {
        val irFile  = File(tmpDir, "out.ll")
        val binFile = File(tmpDir, "out")
        irFile.writeText(llvmIr)

        compileIr(irFile, binFile, optimize = false) ?: exitProcess(1)

        val runArgs = listOf(binFile.absolutePath) + args.drop(1)
        val proc = ProcessBuilder(runArgs)
            .inheritIO()
            .start()
        val exitCode = proc.waitFor()
        exitProcess(exitCode)
    } finally {
        tmpDir.deleteRecursively()
    }
}

// ── nv build ──────────────────────────────────────────────────────────────────

private fun cmdBuild(allArgs: List<String>) {
    // With no file, the package's entry file is built, into a binary named after the package.
    val named = allArgs.firstOrNull()?.endsWith(".nv") == true
    val args = if (named) allArgs else listOf(entryFile("build").path) + allArgs
    val sourceFile = File(args[0])
    if (!sourceFile.exists()) {
        System.err.println("nv build: file not found: ${args[0]}")
        exitProcess(1)
    }

    val outputIdx = args.indexOf("-o")
    val outputPath = if (outputIdx >= 0 && outputIdx + 1 < args.size) {
        args[outputIdx + 1]
    } else if (!named) {
        project()!!.name
    } else {
        sourceFile.nameWithoutExtension
    }
    val release = "--release" in args
    if (release) println("nv: building in release mode (-O2)")
    val debug = "-g" in args

    val llvmIr = compileToIr(sourceFile, debug, release) ?: exitProcess(1)

    val tmpDir = Files.createTempDirectory("nv_build_").toFile()
    try {
        val irFile  = File(tmpDir, "out.ll")
        val binFile = File(outputPath)
        // A program of a package carries the list of the packages it was built from (`nv pkg list --of`).
        irFile.writeText(nv.compiler.Packages.of(sourceFile)?.let { Install.embed(llvmIr, Install.record(it)) } ?: llvmIr)

        if ("--emit-llvm" in args) {
            val llFile = File("${outputPath}.ll")
            llFile.writeText(llvmIr)
            println("nv: LLVM IR written to ${llFile.path}")
            return
        }

        compileIr(irFile, binFile, optimize = release, debug = debug) ?: exitProcess(1)
        println("nv: binary written to $outputPath")
    } finally {
        tmpDir.deleteRecursively()
    }
}

// ── nv debug ──────────────────────────────────────────────────────────────────

/**
 * Builds the program with debug information and opens it in lldb with the script that shows
 * Nordvest values loaded. `--script` prints where that script is, for an editor's debugger settings.
 */
private fun cmdDebug(args: List<String>) {
    val script = nv.compiler.backend.Toolchain.debuggerScript()
    if (args.firstOrNull() == "--script") { println(script.absolutePath); return }
    // With no file, the package's entry file, and everything given goes to the program, as with `nv run`.
    val args = if (args.firstOrNull()?.endsWith(".nv") == true) args
        else listOf(entryFile("debug").path) + (if (args.firstOrNull() == "--") args.drop(1) else args)
    val sourceFile = File(args[0])
    if (!sourceFile.exists()) {
        System.err.println("nv debug: file not found: ${args[0]}")
        exitProcess(1)
    }
    val llvmIr = compileToIr(sourceFile, debugInfo = true) ?: exitProcess(1)
    val tmpDir = Files.createTempDirectory("nv_debug_").toFile()
    try {
        val irFile = File(tmpDir, "out.ll")
        val binFile = File(tmpDir, sourceFile.nameWithoutExtension)
        irFile.writeText(llvmIr)
        compileIr(irFile, binFile, optimize = false, debug = true) ?: exitProcess(1)
        val cmd = listOf("lldb", "-o", "command script import \"${script.absolutePath}\"", "--", binFile.absolutePath) + args.drop(1)
        val exitCode = try {
            ProcessBuilder(cmd).inheritIO().start().waitFor()
        } catch (_: java.io.IOException) {
            System.err.println("nv debug: lldb was not found on PATH")
            1
        }
        exitProcess(exitCode)
    } finally {
        tmpDir.deleteRecursively()
    }
}

// ── nv fmt ────────────────────────────────────────────────────────────────────

private fun cmdFmt(args: List<String>) {
    if (args.isEmpty()) {
        System.err.println("nv fmt: expected <file.nv>")
        exitProcess(1)
    }

    val ascii  = "--ascii"  in args
    val check  = "--check"  in args
    val stdout = "--stdout" in args
    val files  = args.filter { !it.startsWith("--") }

    var anyChanged = false

    for (path in files) {
        val file = File(path)
        if (!file.exists()) {
            System.err.println("nv fmt: file not found: $path")
            exitProcess(1)
        }
        val source = file.readText()
        val lexer = nv.compiler.lexer.Lexer(source)
        val tokens = try {
            lexer.tokenize()
        } catch (e: Exception) {
            System.err.println("nv fmt: lex error in $path: ${e.message}")
            exitProcess(1)
        }
        val parseResult = nv.compiler.parser.Parser(tokens, path).parse()
        val parsedFile = when (parseResult) {
            is nv.compiler.parser.ParseResult.Success   -> parseResult.file
            // A file with syntax errors is left alone: formatting what was recovered would drop the rest.
            is nv.compiler.parser.ParseResult.Recovered -> {
                System.err.println("nv fmt: parse error in $path: ${parseResult.errors.firstOrNull()?.message}")
                exitProcess(1)
            }
            is nv.compiler.parser.ParseResult.Failure   -> {
                System.err.println("nv fmt: parse error in $path: ${parseResult.errors.firstOrNull()?.message}")
                exitProcess(1)
            }
        }

        val formatted = Formatter(asciiMode = ascii).format(parsedFile, lexer.comments)

        when {
            stdout -> print(formatted)
            check  -> {
                if (source != formatted) {
                    System.err.println("nv fmt: $path would be reformatted")
                    anyChanged = true
                }
            }
            else -> {
                if (source != formatted) {
                    file.writeText(formatted)
                    println("nv fmt: formatted $path")
                } else {
                    println("nv fmt: $path already canonical")
                }
            }
        }
    }

    if (check && anyChanged) exitProcess(1)
}

// ── nv test ───────────────────────────────────────────────────────────────────

/** The library modules named (all of them when none is), written out as files so that they are tested as a program's own. */
private fun libraryModulesIn(dir: File, names: List<String>): File {
    val wanted = names.map { it.removePrefix("std.") }
    wanted.firstOrNull { it !in nv.compiler.nir.Elaborator.STD_MODULES }?.let { System.err.println("nv test: the library has no module '$it'"); exitProcess(2) }
    val std = File(dir, "std").also { it.mkdirs() }
    for (m in nv.compiler.nir.Elaborator.STD_MODULES) if (wanted.isEmpty() || m in wanted)
        Compiler::class.java.getResourceAsStream("/std/$m.nv")?.use { File(std, "$m.nv").writeBytes(it.readBytes()) }
    return std
}

private fun cmdTest(allArgs: List<String>) {
    // `--std [module…]`: the `example` clauses and laws of the library, each module tested as a file of its own.
    val stdDir = if ("--std" in allArgs) Files.createTempDirectory("nv_std_").toFile() else null
    val args = allArgs.filter { it != "--std" }
    val searchPath = if (stdDir != null) libraryModulesIn(stdDir, args) else if (args.isNotEmpty()) File(args[0]) else (project()?.let { fromHere(it.root) } ?: File("."))
    fun shown(f: File): String = if (stdDir != null) "std.${f.nameWithoutExtension}" else f.path
    if (!searchPath.exists()) {
        System.err.println("nv test: path not found: ${searchPath.path}")
        exitProcess(1)
    }

    val nvFiles = searchPath.walkTopDown()
        .onEnter { it == searchPath || !it.name.startsWith(".") }      // not .nv-cache, .nv-packages, .git
        .filter { it.isFile && it.extension == "nv" }
        .toList()
        .sortedBy { it.path }

    if (nvFiles.isEmpty()) {
        println("nv test: no .nv files found in ${searchPath.path}")
        return
    }

    // Split files into: those with @test functions (run as test suite) vs compile-only
    data class TestFile(val file: File, val source: String, val hasTests: Boolean)

    val testFiles = nvFiles.map { file ->
        val source = try { file.readText() } catch (_: Exception) { "" }
        // What `nv test` runs: @test functions, `example` clauses and laws (claims at the top level).
        val hasTests = source.contains("@test") || Regex("(?m)^[ \\t]+example\\b|^∀|^forall\\b").containsMatchIn(source)
        TestFile(file, source, hasTests)
    }

    val canRunBinary = nv.compiler.backend.Toolchain.clang != null

    var passed = 0
    var failed = 0
    var testNum = 0

    // Count total "items": compile checks for non-test files, runtime test suites for test files
    // For simplicity, report one TAP item per file (as before for non-test files, or one suite per test file)
    println("TAP version 13")
    println("1..${testFiles.size}")

    val tmpDir = Files.createTempDirectory("nv_test_").toFile()
    try {
        testFiles.forEach { (file, source, hasTests) ->
            testNum++
            if (source.isEmpty()) {
                println("not ok $testNum - ${shown(file)} # read error")
                failed++
                return@forEach
            }

            if (hasTests && canRunBinary) {
                // Compile in testMode to get a test-runner binary
                when (val result = Compiler.compile(source, file.path, testMode = true, contracts = contractLevel, checked = checkedBuild)) {
                    is CompileResult.IrSuccess -> {
                        val irFile  = File(tmpDir, "test_$testNum.ll")
                        val binFile = File(tmpDir, "test_$testNum")
                        irFile.writeText(result.llvmIr)
                        val compiled = compileIr(irFile, binFile, optimize = false)
                        if (compiled == null) {
                            println("not ok $testNum - ${shown(file)} # link failed")
                            failed++
                        } else {
                            // Run the test binary and capture its TAP output
                            val proc = ProcessBuilder(binFile.absolutePath)
                                .redirectErrorStream(false)
                                .start()
                            val tapOutput = proc.inputStream.bufferedReader().readText()
                            val exitCode = proc.waitFor()
                            // Forward the TAP output for the nested tests
                            if (tapOutput.isNotBlank()) {
                                tapOutput.lines().forEach { line ->
                                    if (line.isNotBlank()) println("    $line")
                                }
                            }
                            if (exitCode == 0) {
                                println("ok $testNum - ${shown(file)}")
                                passed++
                            } else {
                                println("not ok $testNum - ${shown(file)}")
                                failed++
                            }
                        }
                    }
                    is CompileResult.Failure -> {
                        println("not ok $testNum - ${shown(file)}")
                        println(inTap(result.errors))
                        failed++
                    }
                    else -> { println("ok $testNum - ${shown(file)}"); passed++ }
                }
            } else {
                // No @test functions (or no compiler available): compile-check only
                when (val result = Compiler.compile(source, file.path)) {
                    is CompileResult.IrSuccess -> { println("ok $testNum - ${shown(file)}"); passed++ }
                    is CompileResult.Failure -> {
                        println("not ok $testNum - ${shown(file)}")
                        println(inTap(result.errors))
                        failed++
                    }
                    else -> { println("ok $testNum - ${shown(file)}"); passed++ }
                }
            }
        }
    } finally {
        tmpDir.deleteRecursively()
        stdDir?.deleteRecursively()
    }

    println()
    println("# $passed passed, $failed failed")
    if (failed > 0) exitProcess(1)
}

// ── nv check, nv explain, nv guide ────────────────────────────────────────────

private fun cmdCheck(args: List<String>) {
    val json = "--json" in args
    // With no path, the package of the working directory.
    val paths = args.filter { !it.startsWith("--") }.ifEmpty { listOfNotNull(project()?.let { fromHere(it.root).path }) }
    if (paths.isEmpty()) {
        System.err.println("nv check: expected a file or a directory, or a package to work in (there is no nv.pkg here or above)")
        exitProcess(2)
    }
    paths.firstOrNull { !File(it).exists() }?.let {
        System.err.println("nv check: not found: $it")
        exitProcess(2)
    }
    val report = CheckReport.of(paths)
    if (json) println(report.toJson()) else print(report.toText())
    if (report.errors.isNotEmpty()) exitProcess(1)
}

private fun cmdExplain(args: List<String>) {
    val code = args.firstOrNull { !it.startsWith("--") }
    if (code == null) {
        val width = nv.compiler.ErrorCodes.explanations.maxOf { it.code.length }
        for (e in nv.compiler.ErrorCodes.explanations) println(e.code.padEnd(width + 2) + e.text.substringBefore(". ").removeSuffix(".") + ".")
        return
    }
    val e = nv.compiler.ErrorCodes.explain(code.removePrefix("error[").removeSuffix("]"))
    if (e == null) {
        System.err.println("nv explain: there is no error code '$code'; `nv explain` lists them")
        exitProcess(1)
    }
    println("${e.code}\n")
    println(e.text)
    e.wrong?.let { println("\nWrong:\n\n" + it.trimEnd().prependIndent("    ")) }
    e.right?.let { println("\nRight:\n\n" + it.trimEnd().prependIndent("    ")) }
}

private fun cmdGuide() {
    print(Compiler.guide)
}

// ── nv doc ────────────────────────────────────────────────────────────────────

private fun cmdDoc(args: List<String>) {
    if ("--check" in args) return cmdDocCheck(args.filter { it != "--check" })
    val html = "--html" in args
    val paths = args.filter { !it.startsWith("--") }
    val searchPath = if (paths.isNotEmpty()) File(paths[0]) else File(".")
    if (!searchPath.exists()) {
        System.err.println("nv doc: path not found: ${searchPath.path}")
        exitProcess(1)
    }

    val nvFiles = searchPath.walkTopDown()
        .filter { it.isFile && it.extension == "nv" }
        .toList()
        .sortedBy { it.path }

    if (nvFiles.isEmpty()) {
        println("nv doc: no .nv files found in ${searchPath.path}")
        return
    }

    val docsDir = File("docs")
    docsDir.mkdirs()

    val modules = mutableListOf<NvModuleDoc>()

    for (file in nvFiles) {
        val source = try { file.readText() } catch (e: Exception) {
            System.err.println("nv doc: could not read ${file.path}: ${e.message}")
            continue
        }
        // The outline has each declaration with the doc comment above it, members included.
        val outline = nv.compiler.doc.Outline.of(source, file.path)
        if (outline == null) {
            System.err.println("nv doc: ${file.path} could not be read as a program; `nv check` says why")
            continue
        }
        val moduleName = outline.module ?: file.nameWithoutExtension
        val items = outline.entries.flatMap { it.flat() }.mapNotNull { (qualified, e) ->
            e.rawDoc?.let { raw -> Pair(e.signature + (if (qualified == e.name) "" else "  (in ${qualified.substringBeforeLast('.')})"),
                (listOf(nv.compiler.doc.DocComment.lines(raw).joinToString("\n")) + e.clauses.map { "    $it" }).joinToString("\n\n").trim()) }
        }
        modules += NvModuleDoc(moduleName, file.path, items)
    }

    if (html) {
        generateHtmlDocs(docsDir, modules)
    } else {
        generateMarkdownDocs(docsDir, modules)
    }
}

private data class NvModuleDoc(val name: String, val sourcePath: String, val items: List<Pair<String, String>>)

private fun generateMarkdownDocs(docsDir: File, modules: List<NvModuleDoc>) {
    val outputFile = File(docsDir, "api.md")
    outputFile.bufferedWriter().use { out ->
        out.appendLine("# Nordvest API Documentation")
        out.appendLine()
        out.appendLine("Generated by `nv doc`")
        out.appendLine()
        for (mod in modules) {
            out.appendLine("## Module `${mod.name}`")
            out.appendLine()
            out.appendLine("Source: `${mod.sourcePath}`")
            out.appendLine()
            for ((sig, doc) in mod.items) {
                out.appendLine("### `$sig`")
                out.appendLine()
                out.appendLine(doc)
                out.appendLine()
            }
        }
    }
    println("nv doc: documentation written to ${outputFile.path}")
}

private fun generateHtmlDocs(docsDir: File, modules: List<NvModuleDoc>) {
    // Write per-module HTML pages
    for (mod in modules) {
        val safeId = mod.name.replace('.', '-')
        val moduleFile = File(docsDir, "$safeId.html")
        moduleFile.writeText(buildString {
            append("""<!DOCTYPE html>
<html lang="en">
<head><meta charset="UTF-8"><title>${htmlEscape(mod.name)} — Nordvest API</title>
<link rel="stylesheet" href="style.css"></head>
<body>
<nav><a href="index.html">← Index</a></nav>
<h1><code>${htmlEscape(mod.name)}</code></h1>
<p class="source">Source: <code>${htmlEscape(mod.sourcePath)}</code></p>
""")
            for ((sig, doc) in mod.items) {
                append("<section class=\"item\">\n")
                append("<h3><code>${htmlEscape(sig)}</code></h3>\n")
                append("<p>${htmlEscape(doc)}</p>\n")
                append("</section>\n")
            }
            append("</body></html>\n")
        })
    }

    // Write index.html
    val indexFile = File(docsDir, "index.html")
    indexFile.writeText(buildString {
        append("""<!DOCTYPE html>
<html lang="en">
<head><meta charset="UTF-8"><title>Nordvest API Documentation</title>
<link rel="stylesheet" href="style.css"></head>
<body>
<h1>Nordvest API Documentation</h1>
<p>Generated by <code>nv doc --html</code></p>
<ul class="module-list">
""")
        for (mod in modules) {
            val safeId = mod.name.replace('.', '-')
            append("<li><a href=\"$safeId.html\"><code>${htmlEscape(mod.name)}</code></a></li>\n")
        }
        append("</ul>\n</body></html>\n")
    })

    // Write style.css
    val cssFile = File(docsDir, "style.css")
    cssFile.writeText("""
        body { font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif;
               max-width: 860px; margin: 0 auto; padding: 2rem; color: #222; }
        h1, h2, h3 { font-weight: 600; }
        h1 { font-size: 1.8rem; border-bottom: 2px solid #e0e0e0; padding-bottom: .4rem; }
        h3 { font-size: 1rem; margin-bottom: .25rem; }
        code { font-family: "JetBrains Mono", Menlo, monospace; font-size: .9em;
               background: #f5f5f5; padding: .1em .3em; border-radius: 3px; }
        nav { margin-bottom: 1.5rem; }
        nav a { color: #0066cc; text-decoration: none; }
        nav a:hover { text-decoration: underline; }
        p.source { color: #666; font-size: .85rem; }
        section.item { border-left: 3px solid #d0d0d0; padding-left: 1rem; margin: 1.5rem 0; }
        ul.module-list { list-style: none; padding: 0; }
        ul.module-list li { padding: .3rem 0; }
        ul.module-list a { color: #0066cc; text-decoration: none; font-family: monospace; }
        ul.module-list a:hover { text-decoration: underline; }
    """.trimIndent())

    println("nv doc: HTML documentation written to ${docsDir.path}/index.html (${modules.size} modules)")
}

private fun htmlEscape(s: String): String = s
    .replace("&", "&amp;")
    .replace("<", "&lt;")
    .replace(">", "&gt;")
    .replace("\"", "&quot;")

// ── nv pkg ────────────────────────────────────────────────────────────────────

/** Fetches what [pkg] depends on from git, writes nv.lock and says what the build now holds. */
private fun install(pkg: nv.compiler.Package) {
    val result = try { Install.run(pkg) } catch (e: Install.Failed) { System.err.println(e.message); exitProcess(1) }
    if (result.rows.isEmpty()) { println("nv pkg install: '${pkg.name}' depends on nothing; there is no nv.lock to write"); return }
    for (r in result.rows) println("  ${r.name} ${r.version}  ${r.where}" + (if (r.name in result.fetched) "  (fetched)" else ""))
    println("nv pkg install: ${result.rows.size} package${if (result.rows.size == 1) "" else "s"} in nv.lock")
}

private fun cmdPkg(args: List<String>) {
    fun fail(message: String): Nothing { System.err.println(message); exitProcess(1) }
    fun manifest(name: String, entry: String?) = "name = \"$name\"\nversion = \"0.1.0\"\ndescription = \"\"\nnv = \"${Compiler.VERSION.substringBefore('-')}\"\n" +
        (entry?.let { "entry = \"$it\"\n" } ?: "") + "\n[dependencies]\n"
    fun checked(name: String, command: String) {
        val problems = nv.compiler.Packages.parse(File(name), manifest(name, null)).problems
        if (problems.isNotEmpty()) fail("nv pkg $command: ${problems.first().message.removePrefix("nv.pkg: ")}")
    }
    /** The package of the working directory, for a command that needs one. */
    fun here(command: String): nv.compiler.Package = project() ?: fail("nv pkg $command: there is no nv.pkg here or in a directory above; `nv pkg init` writes one")

    when (val sub = args.firstOrNull()) {
        null, "help" -> {
            println("""
                nv pkg — packages (a directory with an nv.pkg)

                Usage:
                  nv pkg init [--lib]               write nv.pkg in the current directory
                  nv pkg new <name> [--lib]         a new package in a directory of that name; --lib for a library
                  nv pkg add <name> --path <dir>    depend on the package in <dir>
                  nv pkg add <name> --git <url> [--version 1.2.0] [--dir <dir>]
                                                    depend on a package from git: the tag v1.2.0, or <dir>/v1.2.0 for a
                                                    package in a directory of the repository; the newest tag if no version
                  nv pkg install                    fetch the dependencies from git and write nv.lock
                  nv pkg dist [-o dir] [--contracts none|both] [--sign <key file>]
                                                    write the package without its source, and those it depends on by path:
                                                    interface files and LLVM IR in <name>-<version>/, and one zip of them
                  nv pkg key <file>                 a new key pair to sign with: the private key into the file, the public one printed
                  nv pkg sign <file>… --key <key file>
                                                    write <file>.sig for any file
                  nv pkg verify <file> --key <public key> [--sig <file>]
                                                    is the file what the holder of the key signed
                  nv pkg add <name> --url <zip> --version 1.2.0 [--key <public key>] [--sig <url>]
                                                    depend on a package in a zip that `nv pkg dist` wrote
                  nv pkg list [--of <program>]      the packages of this build and where they are; or those a built program holds
                  nv pkg licenses                   the licence each package of the build states
            """.trimIndent())
        }
        "init" -> {
            val pkgFile = File("nv.pkg")
            if (pkgFile.exists()) fail("nv pkg init: nv.pkg already exists")
            val name = File(".").canonicalFile.name.lowercase().replace('-', '_')
            checked(name, "init")
            // A program if there is a src/main.nv to be its entry, unless a library is asked for.
            pkgFile.writeText(manifest(name, "main.nv".takeIf { "--lib" !in args && File("src", it).isFile }))
            File("src").mkdirs()
            println("nv pkg init: created nv.pkg for the package '$name'; its sources go in src/")
        }
        "new" -> {
            val name = args.drop(1).firstOrNull { !it.startsWith("--") } ?: fail("nv pkg new: expected <name>")
            val library = "--lib" in args
            checked(name, "new")
            val dir = File(name)
            if (dir.exists()) fail("nv pkg new: directory '$name' already exists")
            File(dir, "tests").mkdirs()
            File(dir, "src").mkdirs()
            if (library) {
                File(dir, "nv.pkg").writeText(manifest(name, null))
                File(dir, "src/$name.nv").writeText("/** A greeting for `who`. */\npub fn greeting(who: str) → str\n    example greeting(\"you\") == \"Hello, you!\"\n    → \"Hello, {who}!\"\n")
                File(dir, "tests/${name}_test.nv").writeText("import $name\nimport std.test\n\n@test\nfn greets()\n    assertEq(greeting(\"$name\"), \"Hello, $name!\")\n")
            } else {
                File(dir, "nv.pkg").writeText(manifest(name, "main.nv"))
                File(dir, "src/main.nv").writeText("fn main()\n    println(\"Hello from $name!\")\n")
            }
            println("nv pkg new: created the ${if (library) "library" else "program"} '$name' in $name/")
        }
        "add" -> {
            val pkg = here("add")
            val rest = args.drop(1)
            val name = rest.firstOrNull { !it.startsWith("--") } ?: fail("nv pkg add: expected <name> --path <dir>")
            fun option(flag: String): String? = rest.indexOf(flag).let { if (it < 0) null else rest.getOrNull(it + 1) ?: fail("nv pkg add: $flag needs a value") }
            val git = option("--git")
            val dir = option("--path")
            val entry: String; val said: String
            val zip = option("--url")
            if (zip != null) {
                val version = option("--version") ?: fail("nv pkg add: a package from a zip needs its version: --version 1.2.0")
                if (!nv.compiler.Versions.valid(version)) fail("nv pkg add: a version is three numbers, as in 1.0.0; found $version")
                entry = "$name = { url = \"$zip\", version = \"$version\"" + (option("--key")?.let { ", key = \"$it\"" } ?: "") + (option("--sig")?.let { ", sig = \"$it\"" } ?: "") + " }"
                said = "$name $version from $zip"
            } else if (git != null) {
                val inside = option("--dir")?.trim('/')
                val version = option("--version") ?: try { Install.latest(git, inside) } catch (e: Install.Failed) { fail(e.message!!) }
                    ?: fail("nv pkg add: $git has no tag `${nv.compiler.Versions.tag(inside, "<version>")}`; a version of a package is such a tag" +
                        (if (inside == null) ", and a package in a directory of the repository needs --dir <dir>" else ""))
                if (!nv.compiler.Versions.valid(version)) fail("nv pkg add: a version is three numbers, as in 1.0.0; found $version")
                entry = "$name = { git = \"$git\", version = \"$version\"" + (inside?.let { ", dir = \"$it\"" } ?: "") + " }"
                said = "$name $version from $git"
            } else {
                if (dir == null) fail("nv pkg add: expected where the package is: nv pkg add $name --path <dir>, or nv pkg add $name --git <url> [--version 1.2.0] [--dir <dir>]")
                val target = (if (File(dir).isAbsolute) File(dir) else File(dir).absoluteFile).canonicalFile
                if (!File(target, "nv.pkg").isFile) fail("nv pkg add: there is no nv.pkg in $dir")
                val found = nv.compiler.Packages.load(target)
                if (found.name != name) fail("nv pkg add: the package in $dir is named '${found.name}', not '$name'")
                // As written in nv.pkg the path is relative to the package root, wherever the command was run.
                val written = if (File(dir).isAbsolute) dir else target.relativeTo(pkg.root).path.replace('\\', '/')
                entry = "$name = { path = \"$written\" }"
                said = "$name at $written"
            }
            val lines = pkg.file.readLines().toMutableList()
            val section = lines.indexOfFirst { it.trim() == "[dependencies]" }
            // The line that names it now, whatever its form: a line that could not be read is replaced too.
            val old = if (section < 0) -1 else (section + 1 until lines.size).takeWhile { !lines[it].trim().startsWith("[") }
                .firstOrNull { Regex("^\\s*" + Regex.escape(name) + "\\s*=").containsMatchIn(lines[it]) } ?: -1
            when {
                old >= 0 -> lines[old] = entry
                section < 0 -> { if (lines.lastOrNull()?.isNotBlank() == true) lines += ""; lines += "[dependencies]"; lines += entry }
                else -> lines.add(section + 1 + lines.drop(section + 1).takeWhile { it.isNotBlank() && !it.trim().startsWith("[") }.size, entry)
            }
            pkg.file.writeText(lines.joinToString("\n") + "\n")
            println("nv pkg add: ${pkg.name} now depends on $said")
            if (git != null || zip != null) install(nv.compiler.Packages.load(pkg.root))
        }
        "list" -> {
            val of = args.indexOf("--of")
            if (of >= 0) {
                val binary = File(args.getOrNull(of + 1) ?: fail("nv pkg list: --of needs a program built by `nv build`"))
                if (!binary.isFile) fail("nv pkg list: there is no file ${binary.path}")
                val rows = Install.recorded(binary) ?: fail("nv pkg list: ${binary.path} holds no list of packages: it was not built by `nv build` in a package")
                for (r in nv.compiler.Lock.parse(rows).values) println(listOfNotNull(r.name, r.version, r.path ?: r.git?.let { nv.compiler.Locked.where(it, r.dir) },
                    r.commit?.take(12), r.hash, r.license?.let { "($it)" }).joinToString("  "))
                return
            }
            val pkg = here("list")
            val graph = pkg.graph
            val locked = nv.compiler.Lock.read(pkg.root)
            println("${pkg.name} ${pkg.version}  ${fromHere(pkg.root).path}  (${pkg.entry?.let { "program, entry $it" } ?: "library"})")
            for (p in graph.packages.values.drop(1)) println("  ${p.name} ${p.version}  " +
                (if (p.root.path in graph.fetched) locked[p.name]?.where ?: p.root.path else fromHere(p.root).path))
            for (x in graph.problems) System.err.println("${fromHere(File(x.file)).path}:${x.line}: error: ${x.message}")
            if (graph.problems.isNotEmpty()) exitProcess(1)
        }
        "install" -> install(here("install"))
        "dist" -> {
            val pkg = here("dist")
            val o = args.indexOf("-o")
            val out = if (o >= 0) File(args.getOrNull(o + 1) ?: fail("nv pkg dist: -o needs a directory")) else File(pkg.root, "dist")
            val c = args.indexOf("--contracts")
            val contracts = if (c >= 0) args.getOrNull(c + 1)?.takeIf { it == "own" || it == "none" || it == "both" } ?: fail("nv pkg dist: --contracts takes own, none or both") else contractLevel
            val k = args.indexOf("--sign")
            val key = if (k >= 0) File(args.getOrNull(k + 1) ?: fail("nv pkg dist: --sign needs the file of a key, as `nv pkg key <file>` writes one")) else null
            if (Dist.run(pkg, out, contracts, key) != 0) exitProcess(1)
        }
        "sign" -> {
            // Any file, signed as `nv pkg dist --sign` signs a zip: what a release of anything needs.
            val rest = args.drop(1)
            fun option(flag: String): String? = rest.indexOf(flag).let { if (it < 0) null else rest.getOrNull(it + 1) ?: fail("nv pkg sign: $flag needs a value") }
            val key = File(option("--key") ?: fail("nv pkg sign: expected --key <key file>, as `nv pkg key <file>` writes one"))
            val files = rest.filterIndexed { i, a -> !a.startsWith("--") && rest.getOrNull(i - 1) != "--key" }
            if (files.isEmpty()) fail("nv pkg sign: expected the files to sign")
            val private = try { key.readText() } catch (_: Exception) { fail("nv pkg sign: cannot read the key file ${key.path}") }
            for (name in files) {
                val f = File(name)
                if (!f.isFile) fail("nv pkg sign: not found: $name")
                val sig = try { Signing.sign(private, f.readBytes()) } catch (_: Exception) { fail("nv pkg sign: ${key.path} is not a key that `nv pkg key` wrote") }
                File(f.path + ".sig").writeText(sig + "\n")
                println("nv pkg sign: ${f.path}.sig")
            }
        }
        "verify" -> {
            val rest = args.drop(1)
            fun option(flag: String): String? = rest.indexOf(flag).let { if (it < 0) null else rest.getOrNull(it + 1) ?: fail("nv pkg verify: $flag needs a value") }
            val key = option("--key") ?: fail("nv pkg verify: expected --key <public key>, the one its signer gives out")
            val f = File(rest.filterIndexed { i, a -> !a.startsWith("--") && rest.getOrNull(i - 1) !in setOf("--key", "--sig") }.firstOrNull() ?: fail("nv pkg verify: expected the file to check"))
            val sig = File(option("--sig") ?: (f.path + ".sig"))
            if (!f.isFile) fail("nv pkg verify: not found: ${f.path}")
            if (!sig.isFile) fail("nv pkg verify: there is no signature ${sig.path}")
            if (!Signing.verify(key, f.readBytes(), sig.readText())) fail("nv pkg verify: ${f.path} is NOT signed by that key: the file was changed, or signed by someone else")
            println("nv pkg verify: ${f.path} is signed by that key")
        }
        "key" -> {
            val file = File(args.drop(1).firstOrNull { !it.startsWith("--") } ?: fail("nv pkg key: expected the file to write the private key to"))
            if (file.exists()) fail("nv pkg key: ${file.path} exists; a key is not written over")
            val (private, public) = Signing.generate()
            file.writeText(private + "\n")
            runCatching { file.setReadable(false, false); file.setReadable(true, true); file.setWritable(false, false); file.setWritable(true, true) }
            println("nv pkg key: the private key is in ${file.path}: keep it, and keep it out of the repository")
            println("the public key, for the line of whoever depends on what you sign:")
            println("  key = \"$public\"")
        }
        "licenses", "licences" -> {
            val pkg = here("licenses")
            val graph = pkg.graph
            for (x in graph.problems) System.err.println("${fromHere(File(x.file)).path}:${x.line}: error: ${x.message}")
            if (graph.problems.isNotEmpty()) exitProcess(1)
            val width = graph.packages.values.maxOf { it.name.length + it.version.length + 1 }
            for (p in graph.packages.values) println("${p.name} ${p.version}".padEnd(width) + "  " + (p.license ?: "none stated"))
        }
        else -> fail("nv pkg: unknown subcommand '$sub'")
    }
}

// ── nv lsp ────────────────────────────────────────────────────────────────────

private fun cmdLsp(@Suppress("UNUSED_PARAMETER") args: List<String>) {
    val code = LspServer().run()
    if (code != 0) exitProcess(code)
}

// ── nv clean ──────────────────────────────────────────────────────────────────

private fun cmdClean(@Suppress("UNUSED_PARAMETER") args: List<String>) {
    val cacheDir = cacheDir()
    if (cacheDir.exists()) {
        cacheDir.deleteRecursively()
        println("nv clean: removed .nv-cache/")
    } else {
        println("nv clean: nothing to clean")
    }
}

// ── Internal helpers ──────────────────────────────────────────────────────────

/**
 * Compile a source file to LLVM IR.
 * Returns textual LLVM IR on success, or prints errors (with source context) and returns null.
 * Results are cached in .nv-cache, keyed on the compiler build and the source.
 */
/** Which clauses run: see `--contracts` in the usage text. */
private var contractLevel = "own"

/** `--checked`: integer overflow panics. */
private var checkedBuild = false

/**
 * Takes `--contracts own|all|none` (or `--contracts=…`) out of [args] and remembers it. For a
 * command that passes the rest on to the program, only what stands before the file is ours.
 */
private fun takeContracts(args: List<String>, beforeFile: Boolean = false): List<String> {
    val out = mutableListOf<String>()
    var i = 0
    var ours = true
    while (i < args.size) {
        val a = args[i]
        val level = when {
            ours && a == "--contracts" && i + 1 < args.size -> { i++; args[i] }
            ours && a.startsWith("--contracts=") -> a.substringAfter('=')
            else -> null
        }
        if (level == null && ours && a == "--checked") { checkedBuild = true; i++; continue }
        if (level == null) { out += a; if (beforeFile && a.endsWith(".nv")) ours = false }
        else if (level in setOf("own", "all", "none")) contractLevel = level
        else { System.err.println("nv: --contracts takes own, all or none, not '$level'"); exitProcess(2) }
        i++
    }
    return out
}

/** Where compiled IR is kept: in the root of the package, or in the working directory when there is none. */
private fun cacheDir(): File = File(project()?.root ?: File("."), ".nv-cache")

private fun compileToIr(sourceFile: File, debugInfo: Boolean = false, release: Boolean = false): String? {
    val source = sourceFile.readText()
    // The key covers the compiler build, so a new compiler never reuses old IR.
    val cacheKey = sha256Hex(Compiler.fingerprint + "\u0000" + sourceFile.path + "\u0000" + (if (debugInfo) "g" else "") + (if (release) "r" else "") + contractLevel + (if (checkedBuild) "c" else "") + "\u0000" + source)
    val cacheFile = File(cacheDir(), "$cacheKey.ll")
    if (cacheFile.exists()) {
        return cacheFile.readText()
    }

    return when (val result = Compiler.compile(source, sourceFile.path, debugInfo = debugInfo, release = release, contracts = contractLevel, checked = checkedBuild)) {
        is CompileResult.IrSuccess -> {
            if (!result.hasMain) {
                System.err.println("${sourceFile.path}: error: the program has no main() function")
                return null
            }
            // IR built from several files is not cached: the key only covers this one.
            if (result.dependencies.isEmpty()) {
                cacheFile.parentFile.mkdirs()
                cacheFile.writeText(result.llvmIr)
            }
            result.llvmIr
        }
        is CompileResult.Success -> {
            System.err.println("nv: unexpected Success result (no IR)")
            null
        }
        is CompileResult.Failure -> {
            val sources = HashMap<String, List<String>>()
            sources[sourceFile.path] = source.lines()
            for (err in result.errors.distinct())
                System.err.print(CheckReport.describe(err, sources.getOrPut(err.sourcePath) { try { File(err.sourcePath).readLines() } catch (_: Exception) { emptyList() } }))
            null
        }
    }
}

/**
 * Link [irFile] with the runtime into [binFile]. Passes -O2 when [optimize] is true.
 * Returns [binFile] on success, or null on failure.
 */
private fun compileIr(irFile: File, binFile: File, optimize: Boolean = false, debug: Boolean = false): File? {
    val r = nv.compiler.backend.Toolchain.link(irFile, binFile, optimize, debug = debug)
    if (!r.ok) {
        System.err.println("nv: linking failed:\n${r.output}")
        if (nv.compiler.backend.Toolchain.clang == null) System.err.println(
            "    On macOS:  xcode-select --install\n" +
            "    On Ubuntu: sudo apt install clang"
        )
        return null
    }
    return binFile
}

/** Compute SHA-256 hex digest of [input]. */
private fun sha256Hex(input: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val bytes  = digest.digest(input.toByteArray(Charsets.UTF_8))
    return bytes.joinToString("") { "%02x".format(it) }
}
