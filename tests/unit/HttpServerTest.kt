package nv.tests

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/**
 * Tests for std.http that a conformance program cannot hold: many clients at once, and what the server's limits do.
 */
class HttpServerTest : NvCompilerTestBase() {

    @Test fun `many clients at once are each given their own answer, with the collector at every allocation`() {
        val out = runProgramOrSkip(compileOk("""
            import std.http

            fn ask(site: str, i: int) → bool
                let r = Http.post(site + "/double/{i}", "n={i}", "application/x-www-form-urlencoded") ?? → false
                → r.status == 200 ∧ r.text == "{i} {2 * i} {i}"

            fn double(req: Request) → Response
                let n = req.param("n") ?▷ _.toInt() ?? → Response.error(400)
                → Response.text("{n} {2 * n} {req.form()["n"] ?? "?"}")

            fn main()
                let app = Router()
                app.post("/double/:n", double)
                let server = Server(app.handle)
                let port = server.start("127.0.0.1", 0) ?? → println("cannot listen")
                let tasks = [spawn ask("http://127.0.0.1:{port}", i) for i in [0, 6[]
                println(∑ t ∈ tasks: if t.wait() then 1 else 0)
                server.stop()
                server.wait()
                println(server.port == nil)
        """.trimIndent()), env = mapOf("NV_GC" to "stress"))
        assertEquals("6\ntrue", out.trim())
    }

    @Test fun `a silent connection is closed, and connections beyond the limit are turned away`() {
        val out = runProgramOrSkip(compileOk("""
            import std.http
            import std.net
            import std.time

            fn main()
                let app = Router()
                app.get("/", req → Response.text("here"))
                let server = Server(app.handle)
                server.idle = Duration.millis(150)
                server.maxConnections = 2
                let port = server.start("127.0.0.1", 0) ?? → println("cannot listen")
                let a = Connection.connect("127.0.0.1", port) ?? → println("no a")
                let b = Connection.connect("127.0.0.1", port) ?? → println("no b")
                pause(Duration.millis(50))
                let c = Connection.connect("127.0.0.1", port) ?? → println("no c")
                println(c.readLine() ?? nil ?? "nothing")
                // a and b said nothing: after `idle` the server closes them, and reading gives the end.
                println((a.read(10) ?? nil) == nil, (b.read(10) ?? nil) == nil)
                let answer = Http.get("http://127.0.0.1:{port}/") ?? → println("refused")
                println(answer.text)
                server.stop()
                server.wait()
        """.trimIndent()))
        assertEquals("HTTP/1.1 503 Service Unavailable\ntrue true\nhere", out.trim())
    }

    @Test fun `a handler stops the server it is part of`() {
        val out = runProgramOrSkip(compileOk("""
            import std.http
            import std.net

            class Site
                var server: Server? = nil
                fn quit(req: Request) → Response
                    server?.stop()
                    → Response.text("stopping")

            fn main()
                let site = Site()
                let app = Router()
                app.get("/quit", site.quit)
                let server = Server(app.handle)
                site.server = server
                let port = server.bind("127.0.0.1", 0) ?? → println("cannot listen")
                let client = spawn Http.get("http://127.0.0.1:{port}/quit")
                let served = server.serve() ?? → println("serving failed")
                let answer = client.wait() ?? → println("no answer")
                println(served, answer.text)
        """.trimIndent()))
        assertEquals("1 stopping", out.trim())
    }
}
