package nv.tests

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.io.*
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Collections
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread

/**
 * std.sql.postgres against a server of this test's own, which speaks as much of PostgreSQL's protocol
 * as a program that signs in and asks needs: SCRAM-SHA-256 as the JDK computes it, statements that are
 * made ready and run with their values, an error, and a script. What a real server says is
 * tests/postgres/run.sh, which needs Docker and is no part of the build.
 */
class PostgresRuntimeTest : NvCompilerTestBase() {

    /**
     * The stand-in: `honest` is whether what it says last in signing in shows that it knows the password,
     * and `encrypts` is what it answers a request to encrypt with (it never does: "S" and more is what
     * someone between could have written). A `mute` one takes a connection and says nothing.
     */
    private class Server(val password: String, val honest: Boolean = true, val encrypts: String = "N", val mute: Boolean = false) : AutoCloseable {
        /** True once a statement was told that it no longer fits its table. */
        private var told = false
        private val socket = ServerSocket(0, 5, InetAddress.getLoopbackAddress())
        val port: Int get() = socket.localPort
        /** The SQL it was given, the values that were bound, and what the first message said. */
        val asked: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val bound: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val greeted: MutableList<String> = Collections.synchronizedList(mutableListOf())
        init { thread(isDaemon = true) { try { while (true) socket.accept().use { serve(it) } } catch (_: IOException) {} } }
        override fun close() = socket.close()

        private fun body(build: DataOutputStream.() -> Unit): ByteArray = ByteArrayOutputStream().also { DataOutputStream(it).build() }.toByteArray()
        private fun DataOutputStream.message(kind: Char, body: ByteArray = ByteArray(0)) { writeByte(kind.code); writeInt(body.size + 4); write(body) }
        private fun DataOutputStream.text(s: String) { write(s.toByteArray()); writeByte(0) }
        private fun DataInputStream.text(): String { val b = ByteArrayOutputStream(); while (true) { val c = read(); if (c <= 0) break; b.write(c) }; return b.toString(Charsets.UTF_8) }
        private fun DataInputStream.message(): Pair<Char, ByteArray>? {
            val kind = read(); if (kind < 0) return null
            return kind.toChar() to ByteArray(readInt() - 4).also { readFully(it) }
        }
        private fun hmac(key: ByteArray, text: String) = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(text.toByteArray())
        private fun b64(b: ByteArray) = Base64.getEncoder().encodeToString(b)

        private fun DataOutputStream.failure(state: String, message: String, constraint: String = "", severity: String = "ERROR") = message('E', body {
            writeByte('S'.code); text(severity); writeByte('C'.code); text(state); writeByte('M'.code); text(message)
            writeByte('D'.code); text("Key (name)=(a value that no error may hold) already exists.")
            if (constraint != "") { writeByte('n'.code); text(constraint) }
            writeByte(0)
        })

        /** SCRAM-SHA-256 as the side that keeps the password (RFC 5802), with the JDK's hashes. */
        private fun signIn(input: DataInputStream, out: DataOutputStream): Boolean {
            out.message('R', body { writeInt(10); text("SCRAM-SHA-256"); writeByte(0) }); out.flush()
            val first = DataInputStream(ByteArrayInputStream(input.message()!!.second))
            first.text()
            val bare = String(ByteArray(first.readInt()).also { first.readFully(it) }).removePrefix("n,,")
            val nonce = bare.substringAfter("r=") + "AndTheServers"
            val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
            val serverFirst = "r=$nonce,s=${b64(salt)},i=4096"
            out.message('R', body { writeInt(11); write(serverFirst.toByteArray()) }); out.flush()
            val last = String(input.message()!!.second)
            val without = last.substringBeforeLast(",p=")
            val salted = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(PBEKeySpec(password.toCharArray(), salt, 4096, 256)).encoded
            val clientKey = hmac(salted, "Client Key")
            val signed = "$bare,$serverFirst,$without"
            val signature = hmac(MessageDigest.getInstance("SHA-256").digest(clientKey), signed)
            val proof = ByteArray(32) { (clientKey[it].toInt() xor signature[it].toInt()).toByte() }
            if (without != "c=biws,r=$nonce" || b64(proof) != last.substringAfterLast(",p=")) {
                out.failure("28P01", "password authentication failed for user \"ada\"", severity = "FATAL"); out.flush()
                return false
            }
            val shown = hmac(hmac(salted, if (honest) "Server Key" else "Another Key"), signed)
            out.message('R', body { writeInt(12); write("v=${b64(shown)}".toByteArray()) })
            out.message('R', body { writeInt(0) })
            out.message('S', body { text("server_version"); text("18.0") })
            return true
        }

        private fun DataOutputStream.columns(vararg named: Pair<String, Int>) = message('T', body {
            writeShort(named.size)
            for ((name, type) in named) { text(name); writeInt(0); writeShort(0); writeInt(type); writeShort(-1); writeInt(-1); writeShort(0) }
        })
        private fun DataOutputStream.row(vararg cells: String?) = message('D', body {
            writeShort(cells.size)
            for (cell in cells) if (cell == null) writeInt(-1) else { writeInt(cell.toByteArray().size); write(cell.toByteArray()) }
        })

        private fun serve(client: Socket) {
            val input = DataInputStream(BufferedInputStream(client.getInputStream()))
            val out = DataOutputStream(BufferedOutputStream(client.getOutputStream()))
            if (mute) { try { Thread.sleep(20_000) } catch (_: InterruptedException) {}; return }
            val hello = ByteArray(input.readInt() - 4).also { input.readFully(it) }
            if (hello.size == 4) { out.write(encrypts.toByteArray()); out.flush(); try { input.read() } catch (_: IOException) {}; return }
            greeted += String(hello, 4, hello.size - 4).split('\u0000').filter { it != "" }
            if (!signIn(input, out)) return
            out.message('Z', byteArrayOf('I'.code.toByte())); out.flush()
            val statements = HashMap<String, String>()
            var skipping = false; var running = ""; var values = listOf<String>()
            while (true) {
                val (kind, data) = input.message() ?: return
                val r = DataInputStream(ByteArrayInputStream(data))
                when (kind) {
                    'X' -> return
                    'S' -> { skipping = false; out.message('Z', byteArrayOf('I'.code.toByte())); out.flush() }
                    'Q' -> { val sql = r.text(); asked += sql; out.message('C', body { text(sql.substringBefore(' ').uppercase()) }); out.message('Z', byteArrayOf('T'.code.toByte())); out.flush() }
                    'P' -> if (!skipping) {
                        val name = r.text(); val sql = r.text(); asked += sql; statements[name] = sql
                        if (sql.startsWith("selekt")) { skipping = true; out.failure("42601", "syntax error at or near \"selekt\"") } else out.message('1')
                    }
                    'D' -> if (!skipping) {
                        r.readByte(); val sql = statements.getValue(r.text())
                        val places = Regex("""\$\d+""").findAll(sql).map { it.value }.distinct().count()
                        out.message('t', body { writeShort(places); repeat(places) { writeInt(0) } })
                        when {
                            sql.startsWith("select") -> out.columns("id" to 20, "tags" to 3802, "flag" to 16, "ratio" to 1700, "title" to 25)
                            sql.contains("returning") -> out.columns("id" to 20)
                            else -> out.message('n')
                        }
                    }
                    'B' -> if (!skipping) {
                        r.text(); running = statements.getValue(r.text())
                        repeat(r.readShort().toInt()) { r.readShort() }
                        values = List(r.readShort().toInt()) { val n = r.readInt(); if (n < 0) "NULL" else String(ByteArray(n).also { b -> r.readFully(b) }) }
                        bound += values
                        out.message('2')
                    }
                    'E' -> if (!skipping) when {
                        "grown" in running && !told -> { told = true; skipping = true; out.failure("0A000", "cached plan must not change result type") }
                        "sleeps" in running -> { try { Thread.sleep(20_000) } catch (_: InterruptedException) {}; return }
                        "twice" in values -> { skipping = true; out.failure("23505", "duplicate key value violates unique constraint \"docs_name_key\"", "docs_name_key") }
                        running.startsWith("select") -> { out.row("7", "[1, 2]", "t", "2.50", null); out.message('C', body { text("SELECT 1") }) }
                        running.contains("returning") -> { out.row("42"); out.message('C', body { text("INSERT 0 1") }) }
                        else -> out.message('C', body { text("UPDATE 3") })
                    }
                    'C' -> if (!skipping) out.message('3')
                }
            }
        }
    }

    private fun program(port: Int, password: String) = """
        import std.sql
        import std.sql.postgres

        fn asked() → Result<bool, SqlError>
            let db = Database.open(Postgres.server("127.0.0.1", "app", user: "ada", password: "$password", port: $port).schema("mine"), connections: 1)?
            let rows = db.query("select * from docs where owner = {"o'hara"} and n > {7} and note = {nil}")?
            println(rows[0].toValue().toJson())
            println("{rows[0].int("id")?} {rows[0].bool("flag")?} {rows[0].float("ratio")?} {rows[0].optText("title")? ?? "untitled"}")
            println(db.insert("insert into docs (name) values ({"a"})", key: "id")?)
            println(db.insert("insert into docs (name) values ({"b"}) returning id")?)
            println(db.insert("insert into docs (name) values ({"c"})").error() ?▷ _.message() ?? "ran")
            println(db.run("update docs set n = n + {1.5}")?)
            println(db.run("insert into docs (name) values ({"twice"})").error() ?▷ _.message() ?? "ran")
            println(db.run("selekt 1").error() ?▷ _.message() ?? "ran")
            println(db.transaction(tx → tx.run("update docs set n = 0"))?)
            db.close()
            → Ok(true)

        fn main()
            match asked()
                Ok(done): println("done")
                Err(e): println("failed: {e.message()}")
    """

    @Test fun `a program signs in with SCRAM, asks with its values bound, and reads rows, keys and errors`() {
        Server("pencil & paper").use { server ->
            val out = runProgramOrSkip(compileOk(program(server.port, "pencil & paper")))
            assertEquals("""
                {"id":7,"tags":[1,2],"flag":1,"ratio":2.50,"title":null}
                7 true 2.5 untitled
                42
                42
                this database gives the key of a new row only to a statement that asks for it: end it with `returning id`, or name the column, `insert(…, key: "id")`, in: insert into docs (name) values (${'$'}1)
                3
                unique: duplicate key value violates unique constraint "docs_name_key"
                syntax error at or near "selekt", in: selekt 1
                3
                done
            """.trimIndent(), out)
            assertTrue(server.greeted.zipWithNext().containsAll(listOf("user" to "ada", "database" to "app", "search_path" to "mine", "client_encoding" to "UTF8")), server.greeted.toString())
            // The values were bound to places, and are in no statement; the key was asked for by name.
            assertTrue("select * from docs where owner = \$1 and n > \$2 and note = \$3" in server.asked, server.asked.toString())
            assertTrue("insert into docs (name) values (\$1) returning \"id\"" in server.asked, server.asked.toString())
            assertEquals(listOf("o'hara", "7", "NULL", "a", "b", "1.5", "twice"), server.bound.toList())
            assertFalse(server.asked.any { "o'hara" in it || "twice" in it }, server.asked.toString())
            assertTrue(server.asked.containsAll(listOf("begin", "commit")), server.asked.toString())
        }
    }

    @Test fun `a wrong password is refused by the server, and a server that does not know the password by the program`() {
        Server("pencil").use { server ->
            assertEquals("failed: PostgreSQL: the server at 127.0.0.1:${server.port} refuses: password authentication failed for user \"ada\"",
                runProgramOrSkip(compileOk(program(server.port, "pen"))))
        }
        Server("pencil", honest = false).use { server ->
            assertEquals("failed: PostgreSQL: the server at 127.0.0.1:${server.port} did not show that it knows the password: it is not the server it is taken for",
                runProgramOrSkip(compileOk(program(server.port, "pencil"))))
            assertTrue(server.asked.isEmpty(), "nothing is asked of a server that is not the one: ${server.asked}")
        }
    }

    private fun asking(driver: String, ask: String) = """
        import std.sql
        import std.sql.postgres
        import std.time

        fn asked() → Result<bool, SqlError>
            let db = Database.open($driver, connections: 1)?
            $ask
            db.close()
            → Ok(true)

        fn main()
            let began = nowMs()
            match asked()
                Ok(done): println("done")
                Err(e): println("failed: {e.message()}")
            println(if nowMs() - began < 12000 then "in time" else "late")
    """

    @Test fun `a statement that no longer fits its table is made ready anew`() {
        Server("pencil").use { server ->
            val driver = "Postgres.server(\"127.0.0.1\", \"app\", user: \"ada\", password: \"pencil\", port: ${server.port})"
            assertEquals("7\ndone\nin time", runProgramOrSkip(compileOk(asking(driver, "println((db.first(\"select * from grown\")?)!.int(\"id\")?)"))))
            assertEquals(2, server.asked.count { it == "select * from grown" }, "made ready twice: ${server.asked}")
        }
    }

    @Test fun `a server that says nothing is not waited for without end`() {
        Server("pencil", mute = true).use { server ->
            val driver = "Postgres.server(\"127.0.0.1\", \"app\", user: \"ada\", password: \"pencil\", port: ${server.port}).timeout(Duration.millis(300))"
            val said = runProgramOrSkip(compileOk(asking(driver, "")))
            assertTrue(said.startsWith("failed: PostgreSQL: the server at 127.0.0.1:${server.port} was reached and did not let the program in: ") && said.endsWith("timed out\nin time"), said)
        }
        // A statement the server never answers: the time limit, which the server was to hold it to, and a while more.
        Server("pencil").use { server ->
            val driver = "Postgres.server(\"127.0.0.1\", \"app\", user: \"ada\", password: \"pencil\", port: ${server.port})"
            val said = runProgramOrSkip(compileOk(asking(driver, "db.timeLimit = Duration.millis(200)\n            db.run(\"select sleeps\")?")))
            assertTrue(said.startsWith("failed: the connection to PostgreSQL is lost: ") && said.endsWith("in time"), said)
            assertTrue("set statement_timeout = 200" in server.asked, "${server.asked}")
        }
    }

    @Test fun `nothing that arrives before the connection is encrypted is read as the server's`() {
        val driver = { port: Int -> "Postgres.server(\"127.0.0.1\", \"app\", user: \"ada\", password: \"pencil\", port: $port).encrypted()" }
        Server("pencil", encrypts = "N").use { server ->
            assertEquals("failed: PostgreSQL: the server at 127.0.0.1:${server.port} does not encrypt: connect with plain() only over a network that is trusted\nin time",
                runProgramOrSkip(compileOk(asking(driver(server.port), ""))))
        }
        // What someone between could write after the server's answer, to be taken for the server's once the connection is encrypted.
        Server("pencil", encrypts = "SR\u0000\u0000\u0000\u0008\u0000\u0000\u0000\u0003").use { server ->
            assertEquals("failed: PostgreSQL: the server at 127.0.0.1:${server.port} sent more than its answer before the connection was encrypted\nin time",
                runProgramOrSkip(compileOk(asking(driver(server.port), ""))))
            assertTrue(server.greeted.isEmpty(), "no password is given to it: ${server.greeted}")
        }
    }

    @Test fun `an address is read into a driver, or said not to be one`() {
        val ir = compileOk("""
            import std.sql.postgres
            fn main()
                println(Postgres.url("postgres://ada@db.example.com/app").isOk())
                println(Postgres.url("mysql://ada@db.example.com/app").error() ?▷ _.message() ?? "")
        """)
        assertEquals("true\nPostgreSQL: an address begins with postgres://, and this one with mysql://", runProgramOrSkip(ir))
    }
}
