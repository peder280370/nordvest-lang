package nv.tests

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/**
 * Tests for std.net: TCP connections and listeners (nv_net_*), on this machine.
 */
class NetRuntimeTest : NvCompilerTestBase() {

    @Test fun `the network functions are defined in the C runtime`() {
        for (name in listOf("nv_net_connect", "nv_net_listen", "nv_net_accept", "nv_net_read", "nv_net_read_line", "nv_net_read_text",
                "nv_net_write", "nv_net_write_bytes", "nv_net_finish", "nv_net_close", "nv_net_error", "nv_net_port"))
            assertTrue(runtimeDefines(name), "$name missing")
    }

    private val echo = """
        import std.net
        import std.bytes
        import std.time

        fn echo(c: Connection) → Result<int, NetError>
            defer c.close()
            var total = 0
            while true
                let piece = c.read(5000)? ?? break
                total += c.writeBytes(piece)?
            → Ok(total)

        fn serve(listener: Listener, count: int) → int
            let tasks = [spawn echo(c) for c in listener.connections().take(count)]
            → ∑ t ∈ tasks: t.wait() ?? 0
    """.trimIndent()

    @Test fun `more than the buffers hold goes there and back whole`() {
        val out = runProgramOrSkip(compileOk(echo + "\n" + """
            fn sum(b: Bytes) → int
                → ∑ v ∈ b.toArray(): v

            fn send(port: int, size: int) → Result<int, NetError>
                let c = Connection.connect("127.0.0.1", port, Duration.seconds(5.0))?
                defer c.close()
                let data = Bytes.of([(i * 7) % 256 for i in [0, size[])
                let writer = spawn c.writeBytes(data)
                let back = c.readExactly(size)?
                _ = writer.wait()
                c.finish()
                println(back.length, sum(back) == sum(data), (c.read(1)?) == nil)
                → Ok(back.length)

            fn main()
                let listener = Listener.bind("127.0.0.1", 0) ?? → println("cannot listen")
                let server = spawn serve(listener, 1)
                println(send(listener.port, 300000).isOk())
                println(server.wait())
                listener.close()
        """.trimIndent()))
        assertEquals("300000 true true\ntrue\n300000", out.trim())
    }

    @Test fun `many clients at once are each answered`() {
        val out = runProgramOrSkip(compileOk(echo + "\n" + """
            fn ask(port: int, i: int) → Result<bool, NetError>
                let c = Connection.connect("127.0.0.1", port, Duration.seconds(5.0))?
                defer c.close()
                let text = "client {i} says hello\n"
                c.write(text)?
                c.finish()
                let answer = c.readLine()? ?? ""
                → Ok("{answer}\n" == text)

            fn main()
                let listener = Listener.bind("127.0.0.1", 0) ?? → println("cannot listen")
                let port = listener.port
                let server = spawn serve(listener, 40)
                let clients = [spawn ask(port, i) for i in [0, 40[]
                println(∑ t ∈ clients: if t.wait() ?? false then 1 else 0)
                println(server.wait())
                listener.close()
        """.trimIndent()), env = mapOf("NV_GC" to "stress"))
        val bytes = (0 until 40).sumOf { "client $it says hello\n".length }
        assertEquals("40\n$bytes", out.trim())
    }

    @Test fun `a line longer than its limit is an error and not memory`() {
        val out = runProgramOrSkip(compileOk("""
            import std.net
            import std.time

            fn flood(port: int) → Result<int, NetError>
                let c = Connection.connect("127.0.0.1", port)?
                defer c.close()
                → c.write("x".repeat(5000))

            fn main()
                let listener = Listener.bind("127.0.0.1", 0) ?? → println("cannot listen")
                let client = spawn flood(listener.port)
                let c = listener.accept(Duration.seconds(5.0)) ?? → println("nobody came")
                match c.readLine(1000)
                    Err(Other(what, reason)): println(reason)
                    Err(e): println(e.message())
                    Ok(line): println("read a line")
                _ = client.wait()
                c.close()
                println(c.write("after closing").error() ?▷ _.message().endsWith("closed") ?? false)
                listener.close()
        """.trimIndent()))
        assertEquals("a line longer than the limit\ntrue", out.trim())
    }

    @Test fun `a pure function may not use the network`() {
        val errors = compileErrors("""
            import std.net
            pure fn f(c: Connection) → str
                → c.remote + c.local
            fn main()
                print(1)
        """.trimIndent())
        assertTrue(errors.isNotEmpty(), "a pure function read a socket's address")
    }
}
