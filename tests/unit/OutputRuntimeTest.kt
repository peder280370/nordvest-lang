package nv.tests

import nv.compiler.backend.Toolchain
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * What a program prints where standard output is no terminal: a pipe here. It leaves the process
 * while the program runs, and not when some kilobytes have gathered or the program ends.
 */
class OutputRuntimeTest : NvCompilerTestBase() {
    @Test fun `both platforms define what printing calls`() {
        for (file in listOf("nv_platform_posix.c", "nv_platform_win32.c")) {
            val source = Toolchain::class.java.getResourceAsStream("/nv/runtime/$file")!!.readBytes().decodeToString()
            assertTrue(Regex("""\bnv_plat_out_written\s*\(""").containsMatchIn(source), "nv_plat_out_written is not in $file")
        }
    }

    /** Runs [source] with its output in a pipe; `GO` in it is a file that [during] may make. */
    private fun piped(source: String, during: (read: () -> String?, go: File, running: Process) -> Unit): String {
        assumeTrue(clangAvailable(), "clang not available")
        val dir = Files.createTempDirectory("nv_output_").toFile()
        try {
            val go = File(dir, "go")
            val ll = File(dir, "out.ll").also { it.writeText(compileOk(source.replace("GO", go.absolutePath))) }
            val bin = File(dir, "out")
            val linked = Toolchain.link(ll, bin)
            assertTrue(linked.ok, "clang failed:\n${linked.output}")
            val run = ProcessBuilder(bin.absolutePath).redirectErrorStream(true).start()
            val lines = run.inputStream.bufferedReader()
            try {
                // A line, or nil when none has come in five seconds: the program is then still holding it.
                during({
                    val line = CompletableFuture.supplyAsync { lines.readLine() }
                    try { line.get(5, TimeUnit.SECONDS) } catch (_: java.util.concurrent.TimeoutException) { null }
                }, go, run)
                go.writeText("")
                val rest = CompletableFuture.supplyAsync { lines.readText() }     // read, or a full pipe holds the program
                assertTrue(run.waitFor(20, TimeUnit.SECONDS), "the program did not end")
                return rest.get(20, TimeUnit.SECONDS).trimEnd()
            } finally {
                run.destroyForcibly()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    private val waits = """
        import std.fs
        import std.time
        fn main()
            PRINTED
            while !exists("GO")
                sleepMs(10)
            println("last")
    """

    @Test fun `lines printed before a long silence arrive while the program is silent`() {
        val rest = piped(waits.replace("PRINTED", """println("first")
            println("second")""")) { read, go, running ->
            assertEquals("first", read())
            assertEquals("second", read())
            assertFalse(go.exists())
            assertTrue(running.isAlive)
        }
        assertEquals("last", rest)
    }

    @Test fun `a line printed just after a flush arrives too`() {
        val rest = piped(waits.replace("PRINTED", """println("first")
            sleepMs(150)
            println("second")
            sleepMs(150)
            println("third")""")) { read, _, running ->
            assertEquals("first", read())
            assertEquals("second", read())
            assertEquals("third", read())
            assertTrue(running.isAlive)
        }
        assertEquals("last", rest)
    }

    @Test fun `many lines all arrive, in order`() {
        val rest = piped("""
            fn main()
                for i in [0, 200000[
                    println("line {i}")
        """) { _, _, _ -> }
        val lines = rest.lines()
        assertEquals(200000, lines.size)
        assertTrue(lines.withIndex().all { (i, line) -> line == "line $i" })
    }
}
