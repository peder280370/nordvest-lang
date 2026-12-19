package nv.tools

import nv.compiler.Compiler
import nv.compiler.CompileResult
import nv.compiler.format.Formatter
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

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
            System.exit(1)
        }
    }
}

private fun printUsage() {
    println("""
        nv — the Nordvest language toolchain  (${Compiler.VERSION})

        Usage:
          nv run   <file.nv>              compile and run a Nordvest program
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
          nv pkg   <cmd>                  package management (init, add, install, list, new)
          nv lsp                          start Language Server Protocol server (stdio)
          nv clean                        remove the .nv-cache directory
          nv version                      print version information
          nv help                         show this message
    """.trimIndent())
}

// ── nv run ────────────────────────────────────────────────────────────────────

private fun cmdRun(args: List<String>) {
    if (args.isEmpty()) {
        System.err.println("nv run: expected <file.nv>")
        System.exit(1)
    }
    val sourceFile = File(args[0])
    if (!sourceFile.exists()) {
        System.err.println("nv run: file not found: ${args[0]}")
        System.exit(1)
    }

    val llvmIr = compileToIr(sourceFile) ?: System.exit(1).let { return }

    val tmpDir = Files.createTempDirectory("nv_run_").toFile()
    try {
        val irFile  = File(tmpDir, "out.ll")
        val binFile = File(tmpDir, "out")
        irFile.writeText(llvmIr)

        compileIr(irFile, binFile, optimize = false) ?: System.exit(1).let { return }

        val runArgs = listOf(binFile.absolutePath) + args.drop(1)
        val proc = ProcessBuilder(runArgs)
            .inheritIO()
            .start()
        val exitCode = proc.waitFor()
        System.exit(exitCode)
    } finally {
        tmpDir.deleteRecursively()
    }
}

// ── nv build ──────────────────────────────────────────────────────────────────

private fun cmdBuild(args: List<String>) {
    if (args.isEmpty()) {
        System.err.println("nv build: expected <file.nv>")
        System.exit(1)
    }
    val sourceFile = File(args[0])
    if (!sourceFile.exists()) {
        System.err.println("nv build: file not found: ${args[0]}")
        System.exit(1)
    }

    val outputIdx = args.indexOf("-o")
    val outputPath = if (outputIdx >= 0 && outputIdx + 1 < args.size) {
        args[outputIdx + 1]
    } else {
        sourceFile.nameWithoutExtension
    }
    val release = "--release" in args
    if (release) println("nv: building in release mode (-O2)")
    val debug = "-g" in args

    val llvmIr = compileToIr(sourceFile, debug, release) ?: System.exit(1).let { return }

    val tmpDir = Files.createTempDirectory("nv_build_").toFile()
    try {
        val irFile  = File(tmpDir, "out.ll")
        val binFile = File(outputPath)
        irFile.writeText(llvmIr)

        if ("--emit-llvm" in args) {
            val llFile = File("${outputPath}.ll")
            llFile.writeText(llvmIr)
            println("nv: LLVM IR written to ${llFile.path}")
            return
        }

        compileIr(irFile, binFile, optimize = release, debug = debug) ?: System.exit(1).let { return }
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
    if (args.isEmpty()) {
        System.err.println("nv debug: expected <file.nv>")
        System.exit(1)
    }
    val sourceFile = File(args[0])
    if (!sourceFile.exists()) {
        System.err.println("nv debug: file not found: ${args[0]}")
        System.exit(1)
    }
    val llvmIr = compileToIr(sourceFile, debugInfo = true) ?: System.exit(1).let { return }
    val tmpDir = Files.createTempDirectory("nv_debug_").toFile()
    try {
        val irFile = File(tmpDir, "out.ll")
        val binFile = File(tmpDir, sourceFile.nameWithoutExtension)
        irFile.writeText(llvmIr)
        compileIr(irFile, binFile, optimize = false, debug = true) ?: System.exit(1).let { return }
        val cmd = listOf("lldb", "-o", "command script import \"${script.absolutePath}\"", "--", binFile.absolutePath) + args.drop(1)
        val exitCode = try {
            ProcessBuilder(cmd).inheritIO().start().waitFor()
        } catch (_: java.io.IOException) {
            System.err.println("nv debug: lldb was not found on PATH")
            1
        }
        System.exit(exitCode)
    } finally {
        tmpDir.deleteRecursively()
    }
}

// ── nv fmt ────────────────────────────────────────────────────────────────────

private fun cmdFmt(args: List<String>) {
    if (args.isEmpty()) {
        System.err.println("nv fmt: expected <file.nv>")
        System.exit(1)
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
            System.exit(1)
        }
        val source = file.readText()
        val lexer = nv.compiler.lexer.Lexer(source)
        val tokens = try {
            lexer.tokenize()
        } catch (e: Exception) {
            System.err.println("nv fmt: lex error in $path: ${e.message}")
            System.exit(1)
            return
        }
        val parseResult = nv.compiler.parser.Parser(tokens, path).parse()
        val parsedFile = when (parseResult) {
            is nv.compiler.parser.ParseResult.Success   -> parseResult.file
            // A file with syntax errors is left alone: formatting what was recovered would drop the rest.
            is nv.compiler.parser.ParseResult.Recovered -> {
                System.err.println("nv fmt: parse error in $path: ${parseResult.errors.firstOrNull()?.message}")
                System.exit(1)
                return
            }
            is nv.compiler.parser.ParseResult.Failure   -> {
                System.err.println("nv fmt: parse error in $path: ${parseResult.errors.firstOrNull()?.message}")
                System.exit(1)
                return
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

    if (check && anyChanged) System.exit(1)
}

// ── nv test ───────────────────────────────────────────────────────────────────

/** The library modules named (all of them when none is), written out as files so that they are tested as a program's own. */
private fun libraryModulesIn(dir: File, names: List<String>): File {
    val wanted = names.map { it.removePrefix("std.") }
    wanted.firstOrNull { it !in nv.compiler.nir.Elaborator.STD_MODULES }?.let { System.err.println("nv test: the library has no module '$it'"); System.exit(2) }
    val std = File(dir, "std").also { it.mkdirs() }
    for (m in nv.compiler.nir.Elaborator.STD_MODULES) if (wanted.isEmpty() || m in wanted)
        Compiler::class.java.getResourceAsStream("/std/$m.nv")?.use { File(std, "$m.nv").writeBytes(it.readBytes()) }
    return std
}

private fun cmdTest(allArgs: List<String>) {
    // `--std [module…]`: the `example` clauses and laws of the library, each module tested as a file of its own.
    val stdDir = if ("--std" in allArgs) Files.createTempDirectory("nv_std_").toFile() else null
    val args = allArgs.filter { it != "--std" }
    val searchPath = if (stdDir != null) libraryModulesIn(stdDir, args) else if (args.isNotEmpty()) File(args[0]) else File(".")
    fun shown(f: File): String = if (stdDir != null) "std.${f.nameWithoutExtension}" else f.path
    if (!searchPath.exists()) {
        System.err.println("nv test: path not found: ${searchPath.path}")
        System.exit(1)
    }

    val nvFiles = searchPath.walkTopDown()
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
        val source = try { file.readText() } catch (e: Exception) { "" }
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
                        val firstErr = result.errors.firstOrNull()?.message ?: "unknown error"
                        println("not ok $testNum - ${shown(file)}")
                        println("  # $firstErr")
                        failed++
                    }
                    else -> { println("ok $testNum - ${shown(file)}"); passed++ }
                }
            } else {
                // No @test functions (or no compiler available): compile-check only
                when (val result = Compiler.compile(source, file.path)) {
                    is CompileResult.IrSuccess -> { println("ok $testNum - ${shown(file)}"); passed++ }
                    is CompileResult.Failure -> {
                        val firstErr = result.errors.firstOrNull()?.message ?: "unknown error"
                        println("not ok $testNum - ${shown(file)}")
                        println("  # $firstErr")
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
    if (failed > 0) System.exit(1)
}

// ── nv check, nv explain, nv guide ────────────────────────────────────────────

private fun cmdCheck(args: List<String>) {
    val json = "--json" in args
    val paths = args.filter { !it.startsWith("--") }
    if (paths.isEmpty()) {
        System.err.println("nv check: expected a file or a directory")
        System.exit(2)
    }
    paths.firstOrNull { !File(it).exists() }?.let {
        System.err.println("nv check: not found: $it")
        System.exit(2)
    }
    val report = CheckReport.of(paths)
    if (json) println(report.toJson()) else print(report.toText())
    if (report.errors.isNotEmpty()) System.exit(1)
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
        System.exit(1)
        return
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
        System.exit(1)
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

private fun cmdPkg(args: List<String>) {
    val sub = args.firstOrNull()
    when (sub) {
        null, "help" -> {
            println("""
                nv pkg — package management

                Usage:
                  nv pkg init              create nv.pkg in current directory
                  nv pkg new <name>        scaffold a new project directory
                  nv pkg add <pkg[@ver]>   add a dependency to nv.pkg
                  nv pkg install           install all declared dependencies
                  nv pkg list              list declared and installed packages
            """.trimIndent())
        }
        "init" -> {
            val pkgFile = File("nv.pkg")
            if (pkgFile.exists()) {
                System.err.println("nv pkg init: nv.pkg already exists")
                System.exit(1)
            }
            val dirName = File(".").canonicalFile.name
            pkgFile.writeText("""
                name = "$dirName"
                version = "0.1.0"
                description = ""

                [dependencies]
            """.trimIndent() + "\n")
            println("nv pkg init: created nv.pkg")
        }
        "new" -> {
            val name = args.drop(1).firstOrNull()
            if (name == null) {
                System.err.println("nv pkg new: expected <name>")
                System.exit(1); return
            }
            val dir = File(name)
            if (dir.exists()) {
                System.err.println("nv pkg new: directory '$name' already exists")
                System.exit(1); return
            }
            dir.mkdirs()
            File(dir, "nv.pkg").writeText("""
                name = "$name"
                version = "0.1.0"
                description = ""

                [dependencies]
            """.trimIndent() + "\n")
            File(dir, "main.nv").writeText("""
                fn main()
                    println("Hello from $name!")
            """.trimIndent() + "\n")
            File(dir, "tests").mkdirs()
            println("nv pkg new: created project '$name/'")
        }
        "add" -> {
            val spec = args.drop(1).firstOrNull()
            if (spec == null) {
                System.err.println("nv pkg add: expected <package[@version]>")
                System.exit(1); return
            }
            val (pkgName, pkgVersion) = if ("@" in spec) {
                spec.substringBefore("@") to spec.substringAfter("@")
            } else {
                spec to "latest"
            }
            val pkgFile = File("nv.pkg")
            if (!pkgFile.exists()) {
                System.err.println("nv pkg add: no nv.pkg found; run 'nv pkg init' first")
                System.exit(1); return
            }
            val lines = pkgFile.readLines().toMutableList()
            val depIdx = lines.indexOfFirst { it.trim() == "[dependencies]" }
            if (depIdx < 0) {
                lines += "\n[dependencies]"
                lines += "$pkgName = \"$pkgVersion\""
            } else {
                // Check if already present
                val existingIdx = lines.drop(depIdx + 1).indexOfFirst { it.startsWith("$pkgName ") || it.startsWith("$pkgName=") }
                if (existingIdx >= 0) {
                    lines[depIdx + 1 + existingIdx] = "$pkgName = \"$pkgVersion\""
                    println("nv pkg add: updated $pkgName to $pkgVersion")
                } else {
                    lines.add(depIdx + 1, "$pkgName = \"$pkgVersion\"")
                    println("nv pkg add: added $pkgName@$pkgVersion")
                }
            }
            pkgFile.writeText(lines.joinToString("\n") + "\n")
        }
        "install" -> {
            val pkgFile = File("nv.pkg")
            if (!pkgFile.exists()) {
                System.err.println("nv pkg install: no nv.pkg found; run 'nv pkg init' first")
                System.exit(1); return
            }
            val deps = parsePkgDependencies(pkgFile)
            if (deps.isEmpty()) {
                println("nv pkg install: no dependencies declared")
                return
            }
            val pkgDir = File(".nv-packages")
            pkgDir.mkdirs()
            var installed = 0
            for ((name, version) in deps) {
                val resolvedVersion = if (version == "latest") "0.1.0" else version
                val depDir = File(pkgDir, "$name-$resolvedVersion")
                if (!depDir.exists()) {
                    depDir.mkdirs()
                    File(depDir, "mod.nv").writeText("""
                        module $name

                        // Package $name@$resolvedVersion — stub installed by nv pkg install
                    """.trimIndent() + "\n")
                    println("nv pkg install: installed $name@$resolvedVersion → .nv-packages/$name-$resolvedVersion/")
                    installed++
                } else {
                    println("nv pkg install: $name@$resolvedVersion already installed")
                }
            }
            println("nv pkg install: $installed package(s) installed")
        }
        "list" -> {
            val pkgFile = File("nv.pkg")
            if (!pkgFile.exists()) {
                println("nv pkg list: no nv.pkg found")
                return
            }
            val deps = parsePkgDependencies(pkgFile)
            val pkgDir = File(".nv-packages")
            if (deps.isEmpty()) {
                println("No dependencies declared in nv.pkg")
                return
            }
            println("Declared dependencies:")
            for ((name, version) in deps) {
                val resolvedVersion = if (version == "latest") "0.1.0" else version
                val installed = File(pkgDir, "$name-$resolvedVersion").exists()
                val status = if (installed) "✓ installed" else "✗ not installed (run nv pkg install)"
                println("  $name@$version  $status")
            }
        }
        else -> {
            System.err.println("nv pkg: unknown subcommand '$sub'")
            System.exit(1)
        }
    }
}

/** Parse `[dependencies]` section from a nv.pkg TOML-lite file. */
private fun parsePkgDependencies(pkgFile: File): Map<String, String> {
    val result = mutableMapOf<String, String>()
    var inDeps = false
    for (line in pkgFile.readLines()) {
        val trimmed = line.trim()
        when {
            trimmed.startsWith("[") -> inDeps = trimmed == "[dependencies]"
            inDeps && trimmed.contains("=") && !trimmed.startsWith("#") -> {
                val key   = trimmed.substringBefore("=").trim()
                val value = trimmed.substringAfter("=").trim().removeSurrounding("\"")
                if (key.isNotBlank()) result[key] = value
            }
        }
    }
    return result
}

// ── nv lsp ────────────────────────────────────────────────────────────────────

private fun cmdLsp(@Suppress("UNUSED_PARAMETER") args: List<String>) {
    val code = LspServer().run()
    if (code != 0) System.exit(code)
}

// ── nv clean ──────────────────────────────────────────────────────────────────

private fun cmdClean(@Suppress("UNUSED_PARAMETER") args: List<String>) {
    val cacheDir = File(".nv-cache")
    if (cacheDir.exists()) {
        cacheDir.deleteRecursively()
        println("nv clean: removed .nv-cache/")
    } else {
        println("nv clean: nothing to clean")
    }
}

// ── Internal helpers ──────────────────────────────────────────────────────────

/**
 * Compile [sourceFile] to LLVM IR.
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
        else { System.err.println("nv: --contracts takes own, all or none, not '$level'"); System.exit(2) }
        i++
    }
    return out
}

private fun compileToIr(sourceFile: File, debugInfo: Boolean = false, release: Boolean = false): String? {
    val source = sourceFile.readText()
    // The key covers the compiler build, so a new compiler never reuses old IR.
    val cacheKey = sha256Hex(Compiler.fingerprint + "\u0000" + sourceFile.path + "\u0000" + (if (debugInfo) "g" else "") + (if (release) "r" else "") + contractLevel + (if (checkedBuild) "c" else "") + "\u0000" + source)
    val cacheFile = File(".nv-cache", "$cacheKey.ll")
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
            for (err in result.errors)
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
