package nv.tools

import java.io.File

// ── nv run, nv build, nv debug ────────────────────────────────────────────────

/** `nv run [options] [file.nv] [args]`: builds the program and runs it; the exit code is the program's. */
internal fun cmdRun(given: List<String>): Int {
    val args = Args("run", given, BuildOptions.FLAGS, BuildOptions.OPTIONS, passOn = true)
    val source = Source("run", args.rest)
    val options = BuildOptions.of(args)
    Build.local(source.file)
    val llvmIr = Build.toIr(source.file, options) ?: return 1
    return Build.inTemp("nv_run_") { tmp ->
        val irFile = File(tmp, "out.ll"); val binFile = File(tmp, "out")
        irFile.writeText(llvmIr)
        if (!Build.link(irFile, binFile)) return 1
        ProcessBuilder(listOf(binFile.absolutePath) + source.others).inheritIO().start().waitFor()
    }
}

/** `nv build [file.nv] [-o out] [--release] [-g] [--emit-llvm]`: a native binary, named after the package when no file is given. */
internal fun cmdBuild(given: List<String>): Int {
    val args = Args("build", given, BuildOptions.FLAGS + setOf("--release", "-g", "--emit-llvm"), BuildOptions.OPTIONS + "-o")
    val source = Source("build", args.rest)
    if (source.others.isNotEmpty()) stop("nv build: expected one file; found also ${source.others.joinToString(" ")}", 2)
    val outputPath = args.value("-o") ?: if (source.named) source.file.nameWithoutExtension else project()!!.name
    val release = args.has("--release")
    if (release) println("nv: building in release mode (-O2)")
    val debug = args.has("-g")

    val options = BuildOptions.of(args)
    Build.local(source.file)
    val llvmIr = Build.toIr(source.file, options, debug, release) ?: return 1
    if (args.has("--emit-llvm")) {
        val llFile = File("$outputPath.ll")
        llFile.writeText(llvmIr)
        println("nv: LLVM IR written to ${llFile.path}")
        return 0
    }
    return Build.inTemp("nv_build_") { tmp ->
        val irFile = File(tmp, "out.ll")
        // A program of a package carries the list of the packages it was built from (`nv pkg list --of`).
        irFile.writeText(nv.compiler.Packages.of(source.file)?.let { Install.embed(llvmIr, Install.record(it)) } ?: llvmIr)
        if (!Build.link(irFile, File(outputPath), optimize = release, debug = debug)) return 1
        println("nv: binary written to $outputPath")
        0
    }
}

/**
 * `nv debug [file.nv] [args]`: builds the program with debug information and opens it in lldb with
 * the script that shows Nordvest values loaded. `--script` prints where that script is, for an
 * editor's debugger settings.
 */
internal fun cmdDebug(given: List<String>): Int {
    val script = nv.compiler.backend.Toolchain.debuggerScript()
    if (given.firstOrNull() == "--script") { println(script.absolutePath); return 0 }
    val args = Args("debug", given, BuildOptions.FLAGS, BuildOptions.OPTIONS, passOn = true)
    val source = Source("debug", args.rest)
    val options = BuildOptions.of(args)
    Build.local(source.file)
    val llvmIr = Build.toIr(source.file, options, debugInfo = true) ?: return 1
    return Build.inTemp("nv_debug_") { tmp ->
        val irFile = File(tmp, "out.ll"); val binFile = File(tmp, source.file.nameWithoutExtension)
        irFile.writeText(llvmIr)
        if (!Build.link(irFile, binFile, debug = true)) return 1
        val cmd = listOf("lldb", "-o", "command script import \"${script.absolutePath}\"", "--", binFile.absolutePath) + source.others
        try { ProcessBuilder(cmd).inheritIO().start().waitFor() } catch (_: java.io.IOException) { stop("nv debug: lldb was not found on PATH") }
    }
}
