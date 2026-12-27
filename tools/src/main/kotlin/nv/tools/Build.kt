package nv.tools

import nv.compiler.CompileError
import nv.compiler.CompileResult
import nv.compiler.Compiler
import java.io.File
import java.security.MessageDigest

/** From a source file to LLVM IR, with the cache in front, and from IR to a binary. What `run`, `build`, `debug` and `test` share. */
internal object Build {
    /** Where compiled IR is kept: in the root of the package, or in the working directory when there is none. */
    fun cacheDir(): File = File(project()?.root ?: File("."), ".nv-cache")

    /**
     * Says, on standard error, which packages of the build of [file] come from a checkout that
     * nv.local names: a build that is not the one nv.pkg describes says so each time.
     */
    fun local(file: File) {
        val pkg = nv.compiler.Packages.of(file) ?: return
        for (r in pkg.graph.local) System.err.println("nv: ${r.name} is built from ${r.path} (nv.local)" + (r.version?.let { ", not from the release $it that nv.pkg names" } ?: ""))
    }

    /** The errors as `nv check` prints them, each with the line of its file, which may be another package's. */
    fun describe(errors: List<CompileError>, known: Map<String, List<String>> = emptyMap()): List<String> {
        val sources = HashMap(known)
        return errors.distinct().map { e -> CheckReport.describe(e, sources.getOrPut(e.sourcePath) { try { File(e.sourcePath).readLines() } catch (_: Exception) { emptyList() } }) }
    }

    /**
     * The LLVM IR of a program, or null when it does not compile: the errors are then on standard
     * error, with their source lines. IR is kept in .nv-cache under a key that covers the compiler
     * build, the options and the source, so a new compiler never reuses old IR.
     */
    fun toIr(sourceFile: File, options: BuildOptions, debugInfo: Boolean = false, release: Boolean = false): String? {
        val source = sourceFile.readText()
        val cacheKey = sha256Hex(Compiler.fingerprint + "\u0000" + sourceFile.path + "\u0000" + (if (debugInfo) "g" else "") + (if (release) "r" else "") + options.contracts + (if (options.checked) "c" else "") + "\u0000" + source)
        val cacheFile = File(cacheDir(), "$cacheKey.ll")
        if (cacheFile.exists()) return cacheFile.readText()

        return when (val result = Compiler.compile(source, sourceFile.path, debugInfo = debugInfo, release = release, contracts = options.contracts, checked = options.checked)) {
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
            is CompileResult.Success -> { System.err.println("nv: unexpected Success result (no IR)"); null }
            is CompileResult.Failure -> { describe(result.errors, mapOf(sourceFile.path to source.lines())).forEach { System.err.print(it) }; null }
        }
    }

    /** Links [irFile] with the runtime into [binFile], with -O2 when [optimize]. False when that failed, and why is on standard error. */
    fun link(irFile: File, binFile: File, optimize: Boolean = false, debug: Boolean = false): Boolean {
        val r = nv.compiler.backend.Toolchain.link(irFile, binFile, optimize, debug = debug)
        if (r.ok) return true
        System.err.println("nv: linking failed:\n${r.output}")
        if (nv.compiler.backend.Toolchain.clang == null) System.err.println(
            "    On macOS:  xcode-select --install\n" +
            "    On Ubuntu: sudo apt install clang"
        )
        return false
    }

    /** Runs [block] with a directory for what a build writes on the way, and removes it afterwards. */
    inline fun <T> inTemp(prefix: String, block: (File) -> T): T {
        val dir = java.nio.file.Files.createTempDirectory(prefix).toFile()
        try { return block(dir) } finally { dir.deleteRecursively() }
    }

    private fun sha256Hex(input: String): String =
        MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
}
