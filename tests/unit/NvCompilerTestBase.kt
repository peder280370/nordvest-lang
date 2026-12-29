package nv.tests

import nv.compiler.Compiler
import nv.compiler.CompileResult
import nv.compiler.lexer.Lexer
import nv.compiler.parser.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/**
 * Shared test helpers for compiler integration tests that compile Nordvest source to LLVM IR
 * and optionally run the output through clang.
 */
open class NvCompilerTestBase {

    fun parse(src: String): SourceFile {
        val tokens = Lexer(src.trimIndent()).tokenize()
        return when (val result = Parser(tokens, "<test>").parse()) {
            is ParseResult.Success   -> result.file
            is ParseResult.Recovered -> result.file
            is ParseResult.Failure   -> fail("Parse failed: ${result.errors.first().message}")
        }
    }

    fun compileOk(src: String): String {
        val result = Compiler.compile(src.trimIndent(), "<test>")
        val ir = when (result) {
            is CompileResult.IrSuccess -> result.llvmIr
            else -> null
        }
        assertNotNull(ir, "Expected IR success but got: ${(result as? CompileResult.Failure)?.errors?.map { it.message }}")
        return ir!!
    }

    fun compileErrors(src: String): List<String> {
        val result = Compiler.compile(src.trimIndent(), "<test>")
        return when (result) {
            is CompileResult.Failure -> result.errors.map { it.message }
            else -> emptyList()
        }
    }

    /** The C runtime's sources, as shipped inside the compiler. */
    private val runtimeSource: String by lazy {
        listOf("nv_gc.c", "nv_core.c", "nv_std.c", "nv_lib.c", "nv_regex.c", "nv_conc.c", "nv_gpu.c", "nv_bignum.c", "nv_deflate.c", "nv_unicode.c", "nv_platform_posix.c", "nv_platform_win32.c")
            .mapNotNull { nv.compiler.backend.Toolchain::class.java.getResourceAsStream("/nv/runtime/$it")?.readBytes()?.decodeToString() }
            .joinToString("\n")
    }

    /** True when the C runtime defines a function called [name]. */
    fun runtimeDefines(name: String): Boolean =
        Regex("(?m)^[A-Za-z_][^;\\n]*\\b" + Regex.escape(name) + "\\s*\\([^;\\n]*\\{").containsMatchIn(runtimeSource)

    fun clangAvailable(): Boolean = try {
        val p = ProcessBuilder("clang", "--version").redirectErrorStream(true).start()
        p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0
    } catch (_: Exception) { false }

    /**
     * Compile [ir] with clang, run the resulting binary, and return its stdout (trimmed).
     * [env] is merged into the process environment; [tmpPrefix] names the temp directory.
     * Fails the test if clang exits non-zero, or if the program runs for more than 30 seconds.
     */
    fun runProgram(
        ir: String,
        env: Map<String, String> = emptyMap(),
        tmpPrefix: String = "nv_test_"
    ): String {
        val tmp = Files.createTempDirectory(tmpPrefix).toFile()
        return try {
            val ll  = File(tmp, "out.ll"); ll.writeText(ir)
            val bin = File(tmp, "out")
            val linked = nv.compiler.backend.Toolchain.link(ll, bin)
            assertTrue(linked.ok, "clang failed:\n${linked.output}")
            val pb = ProcessBuilder(bin.absolutePath).redirectErrorStream(true)
            pb.environment().putAll(env)
            val run = pb.start()
            // Read while it runs, so that a full pipe cannot block the program and a program that
            // does not end can be stopped.
            val output = java.util.concurrent.CompletableFuture.supplyAsync { run.inputStream.bufferedReader().readText() }
            if (!run.waitFor(30, TimeUnit.SECONDS)) {
                run.destroyForcibly()
                throw AssertionError("the program was still running after 30 seconds and was stopped")
            }
            output.get().trimEnd()
        } finally {
            tmp.deleteRecursively()
        }
    }

    /** Resolve the repo root regardless of whether tests run from the repo root or the `tests/` subproject. */
    fun projectDir(): File =
        File(System.getProperty("projectDir", System.getProperty("user.dir", ".")))
            .let { if (it.name == "tests") it.parentFile else it }

    /** Convenience: skip the test if clang is not available, then run the program. */
    fun runProgramOrSkip(
        ir: String,
        env: Map<String, String> = emptyMap(),
        tmpPrefix: String = "nv_test_"
    ): String {
        assumeTrue(clangAvailable(), "clang not available")
        return runProgram(ir, env, tmpPrefix)
    }
}
