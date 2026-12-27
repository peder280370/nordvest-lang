package nv.tests

import nv.compiler.backend.Toolchain
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * TLS in std.net: Mbed TLS as it travels with the compiler, the certificate authorities a program
 * carries, and the closing of a connection that another task waits on. What a connection does over
 * TLS is the conformance program `lib_tls`.
 */
class TlsRuntimeTest : NvCompilerTestBase() {
    private val runtime = generateSequence(File("").absoluteFile) { it.parentFile }
        .map { File(it, "compiler/src/main/resources/nv/runtime") }.first { it.isDirectory }

    @Test fun `the list of Mbed TLS files is the files`() {
        val there = File(runtime, "mbedtls").walkTopDown().filter { it.isFile }.map { it.relativeTo(runtime).invariantSeparatorsPath }.toList().sorted()
        assertEquals(there, Toolchain.tlsFiles.sorted(), "run: (cd compiler/src/main/resources/nv/runtime && find mbedtls -type f | LC_ALL=C sort > mbedtls.files)")
        assertTrue(there.any { it == "mbedtls/LICENSE" }, "the licence travels with the library")
    }

    @Test fun `the layer over it defines what std_net calls`() {
        val source = File(runtime, "nv_tls.c").readText()
        val net = generateSequence(runtime) { it.parentFile }.map { File(it, "stdlib/std/net.nv") }.first { it.isFile }.readText()
        val called = Regex("""@extern\(fn: "(nv_tls_\w+)"\)""").findAll(net).map { it.groupValues[1] }.toList()
        assertTrue(called.size >= 5, "std.net declares the TLS functions: $called")
        for (name in called) assertTrue(Regex("""\b$name\(""").containsMatchIn(source), "$name is not defined in nv_tls.c")
    }

    @Test fun `the compiler's JDK gives certificate authorities for a program to carry`() {
        val roots = Toolchain.tlsRoots
        assertTrue(Regex("-----BEGIN CERTIFICATE-----").findAll(roots).count() > 50, "few authorities: ${roots.length} characters")
        assertTrue(roots.endsWith("-----END CERTIFICATE-----\n"))
    }

    @Test fun `a listener closed under a task that waits on it takes no connection of the next`() {
        assumeTrue(clangAvailable())
        // The socket of the first listener is free once it is closed, and the second is likely given its number:
        // a task still waiting on the first must not answer what was sent to the second.
        val out = runProgramOrSkip(compileOk("""
            module test
            import std.net
            import std.time
            fn first(l: Listener)
                for c in l.connections()
                    _ = c.write("first\n")
                    c.close()
            fn second(l: Listener)
                for c in l.connections()
                    _ = c.write("second\n")
                    c.close()
            fn asked(port: int) → str
                let c = Connection.connect("127.0.0.1", port, Duration.seconds(5.0)) ?? → "no connection"
                defer c.close()
                match c.readLine()
                    Ok(line): → line ?? "nothing"
                    Err(e): → "failed"
            fn main()
                var answers: [str] = []
                for round in [0, 30[
                    let a = Listener.bind("127.0.0.1", 0) ?? → println("no port")
                    spawn first(a)
                    answers.push(asked(a.port))
                    a.close()
                    let b = Listener.bind("127.0.0.1", 0) ?? → println("no port")
                    spawn second(b)
                    answers.push(asked(b.port))
                    b.close()
                println(answers.unique().sorted().join(" "), answers.length)
        """.trimIndent()))
        assertEquals("first second 60", out.trim())
    }
}
