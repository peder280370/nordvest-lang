package nv.tests

import nv.compiler.Dependency
import nv.compiler.Packages
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.file.Files

/** The commands of `nv`, run in this process: `nv.tools.run` gives the exit code and never ends the process. */
class CommandLineTest : NvCompilerTestBase() {

    private class Ran(val code: Int, val out: String, val err: String)

    private fun nv(vararg args: String): Ran {
        val out = ByteArrayOutputStream(); val err = ByteArrayOutputStream()
        val savedOut = System.out; val savedErr = System.err
        System.setOut(PrintStream(out, true)); System.setErr(PrintStream(err, true))
        val code = try { nv.tools.run(args.toList()) } finally { System.setOut(savedOut); System.setErr(savedErr) }
        return Ran(code, out.toString(), err.toString())
    }

    private fun program(text: String = "fn main()\n    print(1 + 1)\n"): File =
        File(Files.createTempDirectory("nv_cli_").toFile(), "p.nv").also { it.writeText(text) }

    @Test
    fun `a command that succeeds gives 0 and one that is not known gives 1`() {
        assertEquals(0, nv("version").code)
        assertTrue(nv("version").out.startsWith("nv "))
        val r = nv("frobnicate")
        assertEquals(1, r.code)
        assertTrue("unknown command 'frobnicate'" in r.err)
    }

    @Test
    fun `an option that a command does not take is refused, with what it does take`() {
        val p = program()
        val r = nv("fmt", p.path, "--chekc")
        assertEquals(2, r.code)
        assertTrue("nv fmt: unknown option '--chekc'" in r.err && "--check" in r.err, r.err)
        assertEquals(2, nv("build", p.path, "--relase").code)
        assertEquals(2, nv("check", p.path, "--jsn").code)
        assertEquals(2, nv("test", p.path, "--contract", "all").code)
    }

    @Test
    fun `an option's value may follow it or be joined to it, and a missing one is said`() {
        val p = program()
        assertEquals(0, nv("check", p.path).code)
        assertEquals(2, nv("build", p.path, "--contracts=sometimes").code)
        val r = nv("build", p.path, "-o")
        assertEquals(2, r.code)
        assertTrue("-o needs a value" in r.err, r.err)
    }

    @Test
    fun `fmt with check says 1 for a file that is not in form, and leaves it as it was`() {
        val p = program("fn main()\n    print( 1+1 )\n")
        val before = p.readText()
        val r = nv("fmt", "--check", p.path)
        assertEquals(1, r.code)
        assertTrue("would be reformatted" in r.err)
        assertEquals(before, p.readText())
        assertEquals(0, nv("fmt", p.path).code)
        assertEquals(0, nv("fmt", "--check", p.path).code)
    }

    @Test
    fun `check gives 1 for a program with an error and 2 for a path that is not there`() {
        assertEquals(1, nv("check", program("fn main()\n    print(nope)\n").path).code)
        assertEquals(2, nv("check", "/no/such/file.nv").code)
    }

    @Test
    fun `run gives the program's own exit code, and what follows the file is the program's`() {
        org.junit.jupiter.api.Assumptions.assumeTrue(clangAvailable(), "clang not available")
        val p = program("import std.process\nfn main()\n    exit(if args().contains(\"--release\") then 7 else 3)\n")
        // `--release` after the file is the program's argument, not an option of `nv run`.
        assertEquals(7, nv("run", p.path, "--release").code)
        assertEquals(3, nv("run", "--checked", p.path).code)
    }

    @Test
    fun `explain describes a code and refuses one that does not exist`() {
        assertEquals(0, nv("explain", "type-mismatch").code)
        val r = nv("explain", "no-such-code")
        assertEquals(1, r.code)
        assertTrue("there is no error code" in r.err)
    }

    // ── nv.pkg, written by the reader's own file ──────────────────────────────

    @Test
    fun `a new manifest is read back as what it was written from`() {
        val root = Files.createTempDirectory("nv_pkg_").toFile()
        File(root, "src").mkdirs(); File(root, "src/main.nv").writeText("fn main()\n    print(1)\n")
        val p = Packages.parse(root, Packages.manifest("shapes", "0.1.0", entry = "main.nv"))
        assertEquals(emptyList<Any>(), p.problems)
        assertEquals("shapes", p.name); assertEquals("0.1.0", p.version); assertEquals("main.nv", p.entry); assertEquals("0.1.0", p.nv)
        assertNull(Packages.parse(root, Packages.manifest("shapes", "0.1.0")).entry)
    }

    @Test
    fun `a dependency is added as a line that the reader takes back, and a second of the name replaces the first`() {
        val root = File("/tmp/shapes")
        var text = Packages.manifest("shapes", "0.1.0")
        text = Packages.withDependency(text, Dependency("flate", "../flate", null, null, null, 0))
        text = Packages.withDependency(text, Dependency("pdf", null, "https://example.org/kit.git", "1.2.0", "pdf", 0))
        var p = Packages.parse(root, text)
        assertEquals(emptyList<Any>(), p.problems)
        assertEquals(listOf("flate", "pdf"), p.dependencies.map { it.name })
        assertEquals("../flate", p.dependencies[0].path)
        assertEquals(listOf("https://example.org/kit.git", "1.2.0", "pdf"), p.dependencies[1].let { listOf(it.git, it.version, it.dir) })

        text = Packages.withDependency(text, Dependency("flate", null, "https://example.org/z.zip", "2.0.0", null, 0, url = true, key = "abc="))
        p = Packages.parse(root, text)
        assertEquals(emptyList<Any>(), p.problems)
        assertEquals(2, p.dependencies.size)
        val flate = p.dependencies.first { it.name == "flate" }
        assertTrue(flate.url && flate.path == null && flate.version == "2.0.0" && flate.key == "abc=")
        // Each dependency says itself the same way wherever it is written from.
        assertEquals(p.dependencies.map { Packages.line(it) }, text.lines().filter { " = { " in it })
    }

    @Test
    fun `a file with no dependencies section gets one`() {
        val text = Packages.withDependency("name = \"a\"\nversion = \"0.1.0\"\n", Dependency("b", "../b", null, null, null, 0))
        assertEquals("name = \"a\"\nversion = \"0.1.0\"\n\n[dependencies]\nb = { path = \"../b\" }\n", text)
    }
}
