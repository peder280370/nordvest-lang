package nv.tests

import com.sun.net.httpserver.HttpServer
import nv.tools.Install
import nv.tools.Zip
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.Base64

/** Fetching a zip of packages over HTTP: redirects, and the login that `.netrc` has for a host. */
class PackageFetchTest {
    private val login = "Basic " + Base64.getEncoder().encodeToString("me:secret".toByteArray())

    /** A server with an open file, a private one, and a private one that answers with an address on [other]. */
    private fun server(other: Int?, seen: MutableList<String>): HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        fun answer(path: String, private: Boolean, body: (com.sun.net.httpserver.HttpExchange) -> Unit) = createContext(path) { x ->
            seen += "${x.requestURI.path} ${x.requestHeaders.getFirst("Authorization") ?: "-"}"
            if (private && x.requestHeaders.getFirst("Authorization") != login) x.sendResponseHeaders(401, -1) else body(x)
            x.close()
        }
        fun bytes(x: com.sun.net.httpserver.HttpExchange, text: String) { x.sendResponseHeaders(200, text.length.toLong()); x.responseBody.write(text.toByteArray()) }
        answer("/open.zip", false) { bytes(it, "open") }
        answer("/private.zip", true) { bytes(it, "private") }
        answer("/moved.zip", true) { it.responseHeaders.add("Location", "http://localhost:$other/open.zip"); it.sendResponseHeaders(302, -1) }
        answer("/near.zip", false) { it.responseHeaders.add("Location", "/open.zip"); it.sendResponseHeaders(301, -1) }
        start()
    }

    private fun netrc(text: String): File = Files.createTempFile("netrc", "").toFile().also { it.writeText(text); it.deleteOnExit() }

    @Test fun `netrc is read as curl reads it`() {
        val f = netrc("# mine\nmachine example.com login a password b\nmachine api.github.com\n  login me\n  password tok\ndefault login x password y\n")
        assertEquals("a" to "b", Zip.netrc("example.com", f))
        assertEquals("me" to "tok", Zip.netrc("API.github.com", f))
        assertEquals("x" to "y", Zip.netrc("elsewhere.org", f))
        assertNull(Zip.netrc("elsewhere.org", netrc("machine example.com login a password b\n")))
    }

    @Test fun `a private file needs the login of its host, and a redirect does not carry it on`() {
        val seenB = ArrayList<String>(); val b = server(null, seenB)
        val seenA = ArrayList<String>(); val a = server(b.address.port, seenA)
        try {
            val at = "http://127.0.0.1:${a.address.port}"
            val none = netrc(""); val mine = netrc("machine 127.0.0.1 login me password secret\n")
            assertEquals("open", String(Zip.fetch("$at/open.zip", none)!!))
            assertEquals("open", String(Zip.fetch("$at/near.zip", none)!!))
            assertNull(Zip.fetch("$at/nothing.zip", none))
            val refused = assertThrows(Install.Failed::class.java) { Zip.fetch("$at/private.zip", none) }
            assertTrue(refused.message!!.contains("machine 127.0.0.1 login <name> password <token>"), refused.message)
            assertEquals("private", String(Zip.fetch("$at/private.zip", mine)!!))
            // The redirect goes to another host (localhost, not 127.0.0.1), which netrc has no line for.
            assertEquals("open", String(Zip.fetch("$at/moved.zip", mine)!!))
            assertEquals(listOf("/open.zip -"), seenB)
            assertEquals("/moved.zip $login", seenA.last())
        } finally { a.stop(0); b.stop(0) }
    }
}
