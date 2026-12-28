package nv.tools

import nv.compiler.CompileResult
import nv.compiler.Compiler
import java.io.File
import java.nio.file.Files

// ── nv test ───────────────────────────────────────────────────────────────────

/** The library modules named (all of them when none is), written out as files so that they are tested as a program's own. */
private fun libraryModulesIn(dir: File, names: List<String>): File {
    val wanted = names.map { it.removePrefix("std.") }
    wanted.firstOrNull { it !in nv.compiler.nir.Elaborator.STD_MODULES }?.let { stop("nv test: the library has no module '$it'", 2) }
    val std = File(dir, "std").also { it.mkdirs() }
    for (m in nv.compiler.nir.Elaborator.STD_MODULES) if (wanted.isEmpty() || m in wanted)
        Compiler::class.java.getResourceAsStream("/std/${m.replace('.', '/')}.nv")?.use { File(std, "${m.replace('.', '/')}.nv").apply { parentFile.mkdirs() }.writeBytes(it.readBytes()) }
    return std
}

/** The errors of a file that did not compile, as the comment lines of its test. */
private fun inTap(errors: List<nv.compiler.CompileError>): String =
    Build.describe(errors).flatMap { it.trimEnd().lines() }.ifEmpty { listOf("unknown error") }.joinToString("\n") { "  # $it" }

/**
 * `nv test [path]`: every .nv file under the path, or of the package: a file with `@test` functions,
 * `example` clauses or laws is built and run, any other is compiled. TAP on standard output; 1 if any failed.
 */
internal fun cmdTest(given: List<String>): Int {
    val all = Args("test", given, BuildOptions.FLAGS + "--std", BuildOptions.OPTIONS)
    val options = BuildOptions.of(all)
    // `--std [module…]`: the `example` clauses and laws of the library, each module tested as a file of its own.
    val stdDir = if (all.has("--std")) Files.createTempDirectory("nv_std_").toFile() else null
    val args = all.rest
    val searchPath = if (stdDir != null) libraryModulesIn(stdDir, args) else if (args.isNotEmpty()) File(args[0]) else (project()?.let { fromHere(it.root) } ?: File("."))
    fun shown(f: File): String = if (stdDir != null) "std." + f.relativeTo(searchPath).path.removeSuffix(".nv").replace(File.separatorChar, '.') else f.path
    if (!searchPath.exists()) stop("nv test: path not found: ${searchPath.path}")
    if (stdDir == null) Build.local(searchPath)

    val nvFiles = searchPath.walkTopDown()
        .onEnter { it == searchPath || !it.name.startsWith(".") }      // not .nv-cache, .nv-packages, .git
        .filter { it.isFile && it.extension == "nv" }
        .toList()
        .sortedBy { it.path }

    if (nvFiles.isEmpty()) {
        println("nv test: no .nv files found in ${searchPath.path}")
        return 0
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
                when (val result = Compiler.compile(source, file.path, testMode = true, contracts = options.contracts, checked = options.checked)) {
                    is CompileResult.IrSuccess -> {
                        val irFile  = File(tmpDir, "test_$testNum.ll")
                        val binFile = File(tmpDir, "test_$testNum")
                        irFile.writeText(result.llvmIr)
                        if (!Build.link(irFile, binFile)) {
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
    return if (failed > 0) 1 else 0
}
