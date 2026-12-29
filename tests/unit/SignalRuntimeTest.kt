package nv.tests

import nv.compiler.backend.Toolchain
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/**
 * std.signal with signals that come from outside the program, as Ctrl-C does.
 * What a program does with its own is the conformance program `lib_signal`.
 */
class SignalRuntimeTest : NvCompilerTestBase() {
    @Test fun `the runtime and both platforms define what the module calls`() {
        for (name in listOf("nv_signal_set", "nv_signal_count", "nv_signal_next", "nv_signal_send")) assertTrue(runtimeDefines(name), name)
        for (file in listOf("nv_platform_posix.c", "nv_platform_win32.c")) {
            val source = Toolchain::class.java.getResourceAsStream("/nv/runtime/$file")!!.readBytes().decodeToString()
            for (name in listOf("nv_plat_signal_set", "nv_plat_signal_count", "nv_plat_signal_wait", "nv_plat_signal_send"))
                assertTrue(Regex("""\b$name\s*\(""").containsMatchIn(source), "$name is not in $file")
        }
    }

    /**
     * Runs [source], which writes the file `ready` once it listens, sends it each of [signals]
     * (`INT`, `TERM`) with a pause between, and gives what it printed and how it ended.
     */
    private fun told(source: String, vararg signals: String): Pair<String, Int> {
        assumeTrue(clangAvailable(), "clang not available")
        assumeTrue(!System.getProperty("os.name").lowercase().contains("windows"), "signals are sent with kill")
        val dir = Files.createTempDirectory("nv_signal_").toFile()
        try {
            val ready = File(dir, "ready")
            val ll = File(dir, "out.ll").also { it.writeText(compileOk(source.replace("READY", ready.absolutePath))) }
            val bin = File(dir, "out")
            val linked = Toolchain.link(ll, bin)
            assertTrue(linked.ok, "clang failed:\n${linked.output}")
            val run = ProcessBuilder(bin.absolutePath).redirectErrorStream(true).start()
            val output = java.util.concurrent.CompletableFuture.supplyAsync { run.inputStream.bufferedReader().readText() }
            val until = System.currentTimeMillis() + 20_000
            while (!ready.exists() && run.isAlive && System.currentTimeMillis() < until) Thread.sleep(10)
            assertTrue(ready.exists(), "the program never listened: ${if (run.isAlive) "still starting" else output.get()}")
            for (signal in signals) {
                ProcessBuilder("kill", "-$signal", run.pid().toString()).start().waitFor()
                Thread.sleep(100)
            }
            if (!run.waitFor(20, TimeUnit.SECONDS)) {
                run.destroyForcibly()
                throw AssertionError("the program was still running after it was told ${signals.toList()}")
            }
            return output.get().trimEnd() to run.exitValue()
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun `a program that listens is told of an interrupt and ends as it chooses`() {
        val (out, code) = told("""
            import std.signal
            import std.fs
            fn main()
                let told = Signals.listen([Signal.Interrupt, Signal.Terminate])
                _ = writeText("READY", "")
                println("first {told.wait()}")
                println("then {told.wait()}")
                println("cleaned up")
        """, "INT", "TERM")
        assertEquals("first Interrupt\nthen Terminate\ncleaned up", out)
        assertEquals(0, code)
    }

    @Test fun `a program that does not listen is ended by an interrupt`() {
        val (out, code) = told("""
            import std.fs
            import std.time
            fn main()
                _ = writeText("READY", "")
                sleepMs(15000)
                println("not reached")
        """, "INT")
        assertEquals("", out)
        assertEquals(130, code)          // 128 and the number of the signal, as a shell says it
    }

    @Test fun `a server stops on an interrupt, and what follows serve runs`() {
        val (out, code) = told("""
            import std.http
            import std.fs
            fn hello(req: Request) → Response
                → Response.text("hello")

            fn main()
                let server = Server(hello)
                server.stopOn()
                let port = server.start("127.0.0.1", 0) ?? → println("could not listen")
                println(Http.get("http://127.0.0.1:{port}/") ?▷ _.text)
                _ = writeText("READY", "")
                server.wait()
                println("stopped, and the files are closed")
        """, "INT")
        assertEquals("Ok(\"hello\")\nstopped, and the files are closed", out)
        assertEquals(0, code)
    }

    @Test fun `listening survives a collection at every allocation`() {
        val ir = compileOk("""
            import std.signal
            fn main()
                let told = Signals.listen([Signal.Hangup])
                var seen: [Signal] = []
                for i in [0, 5[
                    _ = Signals.raise(Signal.Hangup)
                    seen.push(told.wait())
                    _ = [j for j in [0, 200[]
                println("{seen.length} {told.poll(10) == nil}")
        """)
        assertEquals("5 true", runProgramOrSkip(ir, env = mapOf("NV_GC" to "stress")))
    }
}
