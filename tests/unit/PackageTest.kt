package nv.tests

import nv.compiler.CompileError
import nv.compiler.CompileResult
import nv.compiler.Compiler
import nv.compiler.Packages
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files

/** Packages: a directory with an nv.pkg, what its files can import, and what they can see (PLAN.txt M12). */
class PackageTest : NvCompilerTestBase() {

    private fun inDir(files: Map<String, String>, test: (File) -> Unit) {
        val dir = Files.createTempDirectory("nv_pkg_").toFile().canonicalFile
        try { files.forEach { (n, s) -> File(dir, n).also { it.parentFile.mkdirs() }.writeText(s) }; test(dir) } finally { dir.deleteRecursively() }
    }

    private fun pkg(name: String, vararg more: String) = "name = \"$name\"\nversion = \"0.1.0\"\n" + more.joinToString("") { "$it\n" }

    private fun compile(dir: File, file: String, contracts: String = "own"): CompileResult =
        File(dir, file).let { Compiler.compile(it.readText(), it.path, contracts = contracts) }

    private fun errors(dir: File, file: String): List<CompileError> =
        (compile(dir, file) as? CompileResult.Failure)?.errors ?: emptyList()

    private fun output(dir: File, file: String, contracts: String = "own"): String {
        val r = compile(dir, file, contracts)
        assertTrue(r is CompileResult.IrSuccess) { (r as CompileResult.Failure).errors.joinToString("\n") { "${it.sourcePath}:${it.line}: ${it.message}" } }
        return runProgram((r as CompileResult.IrSuccess).llvmIr)
    }

    /** A program `app` that depends on the library `geo`, which depends on `nums`. */
    private val chain = mapOf(
        "app/nv.pkg" to pkg("app", "entry = \"main.nv\"", "[dependencies]", "geo = { path = \"../geo\" }"),
        "app/src/main.nv" to "import geo\nimport geo.shapes.circle\nimport util\n\nfn main()\n    println(describe(2.0))\n    println(Circle(1.0).radius)\n    println(twice(4))\n",
        "app/src/util.nv" to "pub fn twice(n: int) → int\n    → n * 2\n",
        "geo/nv.pkg" to pkg("geo", "[dependencies]", "nums = { path = \"../nums\" }   # the numbers"),
        "geo/src/geo.nv" to "import shapes.circle\nimport nums\n\npub fn describe(r: float) → str\n    → \"area {Circle(r).area().round()}, half square {halfSquare(r)}\"\n",
        "geo/src/shapes/circle.nv" to "import nums.squares\nimport std.math\n\npub class Circle(pub radius: float)\n    pub fn area() → float\n        → π * square(radius)\n",
        "geo/tests/circle_test.nv" to "import geo.shapes.circle\nimport std.test\n\n@test\nfn unit()\n    assertEq(Circle(1.0).area().round(), 3.0)\n",
        "nums/nv.pkg" to pkg("nums"),
        "nums/src/nums.nv" to "import squares\n\npub fn halfSquare(x: float) → float\n    → half(square(x))\n",
        "nums/src/squares.nv" to "pub fn square(x: float) → float\n    → x * x\n\npub(pkg) fn half(x: float) → float\n    → x / 2.0\n",
    )

    // ── nv.pkg ────────────────────────────────────────────────────────────

    @Test fun `a package is found from any file below its root`() = inDir(chain) { dir ->
        val p = Packages.of(File(dir, "geo/src/shapes/circle.nv"))!!
        assertEquals("geo", p.name); assertEquals(File(dir, "geo"), p.root); assertNull(p.entry)
        assertEquals("main.nv", Packages.of(File(dir, "app"))!!.entry)
        assertEquals(listOf("app", "geo", "nums"), Packages.of(File(dir, "app/src/main.nv"))!!.graph.packages.keys.toList())
        assertNull(Packages.of(dir))
    }

    @Test fun `what is wrong in nv_pkg is said with its line`() {
        fun problems(text: String) = Packages.parse(File("/nowhere/thing"), text).problems.map { "${it.line}: ${it.message}" }
        assertEquals(emptyList<String>(), problems("# a comment\nname = \"thing\"  # the name\nversion = \"1.0.0\"\ndescription = \"a # b\"\n\n[dependencies]\nother = \"1.2.0\"\n"))
        assertEquals(listOf("2: nv.pkg: there is no key 'main'; the keys are name, version, description and entry"), problems("name = \"thing\"\nmain = \"x.nv\"\n"))
        assertEquals(listOf("2: nv.pkg: the value of 'version' is a string in double quotes; found `1`"), problems("name = \"thing\"\nversion = 1\n"))
        assertEquals(listOf("2: nv.pkg: there is no section [build]; the only one is [dependencies]"), problems("name = \"thing\"\n[build]\n"))
        assertEquals(listOf("3: nv.pkg: a dependency is `a = { path = \"../a\" }`, or `a = \"1.0.0\"` for a version; found `{ git = \"x\" }`"), problems("name = \"thing\"\n[dependencies]\na = { git = \"x\" }\n"))
        assertEquals(listOf("1: nv.pkg: there is no `name = \"…\"`; a package needs a name, which is how other packages import it"), problems("version = \"1.0.0\"\n"))
        assertTrue(problems("name = \"My-Thing\"\n").single().contains("cannot be imported"))
        assertTrue(problems("name = \"math\"\n").single().contains("taken by the library"))
        assertTrue(problems("name = \"thing\"\nentry = \"main.nv\"\n").single().startsWith("2: nv.pkg: the entry file 'main.nv' does not exist"))
    }

    @Test fun `a broken nv_pkg is an error of the program, in that file`() = inDir(chain + ("app/nv.pkg" to pkg("app", "colour = \"red\""))) { dir ->
        val e = errors(dir, "app/src/main.nv").first { it.code == "package-file" }
        assertEquals(listOf("package-file", File(dir, "app/nv.pkg").path, 3), listOf(e.code, e.sourcePath, e.line))
    }

    @Test fun `a dependency must be where nv_pkg says, under the name it gives itself`() {
        inDir(chain + ("app/nv.pkg" to pkg("app", "[dependencies]", "geo = { path = \"../nowhere\" }"))) { dir ->
            val e = errors(dir, "app/src/main.nv").first { it.code == "package-file" }
            assertEquals(4, e.line)
            assertTrue(e.message.startsWith("nv.pkg: the dependency 'geo' has no package at ../nowhere"), e.message)
        }
        inDir(chain + ("app/nv.pkg" to pkg("app", "[dependencies]", "geometry = { path = \"../geo\" }"))) { dir ->
            assertEquals("nv.pkg: the package at ../geo is named 'geo', not 'geometry'; a dependency goes by the name its own nv.pkg gives it", errors(dir, "app/src/main.nv").first { it.code == "package-file" }.message)
        }
    }

    // ── imports ───────────────────────────────────────────────────────────

    @Test fun `a program imports a dependency, and that one its own`() = inDir(chain) { dir ->
        assumeTrue(clangAvailable())
        assertEquals("area 13.0, half square 2.0\n1.0\n8", output(dir, "app/src/main.nv"))
    }

    @Test fun `imports resolve from the package root, whichever file is compiled`() = inDir(chain) { dir ->
        assertEquals(emptyList<String>(), errors(dir, "geo/tests/circle_test.nv").map { it.message })
        assertEquals(emptyList<String>(), errors(dir, "geo/src/shapes/circle.nv").map { it.message })
        assertEquals(emptyList<String>(), errors(dir, "nums/src/nums.nv").map { it.message })
    }

    @Test fun `an editor sees the same package`() = inDir(chain) { dir ->
        val f = File(dir, "geo/tests/circle_test.nv")
        val a = Compiler.analyze(f.readText(), f.path)
        assertEquals(emptyList<String>(), a.errors.map { it.message })
        assertTrue(a.uses.any { it.name == "Circle" && it.definition?.file == File(dir, "geo/src/shapes/circle.nv").path })
    }

    @Test fun `a module that is not there is said with where it was looked for`() = inDir(chain + mapOf(
        "app/src/a.nv" to "import geo.nosuch\nfn main()\n    print(1)\n",
        "app/src/b.nv" to "import nosuch.thing\nfn main()\n    print(1)\n",
        "app/c/nv.pkg" to pkg("c", "[dependencies]", "far = \"1.2.0\""),
        "app/c/src/c.nv" to "import far.away\nfn main()\n    print(1)\n",
    )) { dir ->
        assertEquals(listOf("unknown-module" to "cannot find module 'geo.nosuch': the package 'geo' has no nosuch.nv in ${File(dir, "geo/src").path}"),
            errors(dir, "app/src/a.nv").map { it.code to it.message })
        assertEquals("cannot find module 'nosuch.thing': it is not a library module (`std.…`), not a dependency in ${File(dir, "app/nv.pkg").path}, and there is no nosuch/thing.nv in ${File(dir, "app/src").path} or beside this file",
            errors(dir, "app/src/b.nv").single().message)
        assertTrue(errors(dir, "app/c/src/c.nv").single().message.startsWith("cannot find module 'far.away': nv.pkg gives the dependency 'far' by version"))
    }

    @Test fun `nv check says an error once, however many files import the one it is in`() = inDir(chain + mapOf(
        "nums/src/squares.nv" to "pub fn square(x: float) → float\n    → nope\n\npub(pkg) fn half(x: float) → float\n    → x / 2.0\n")) { dir ->
        val r = nv.tools.CheckReport.of(listOf(File(dir, "nums").path))
        assertEquals(listOf("undefined-name"), r.errors.map { it.code })
    }

    @Test fun `a file that imports a file that imports it back still sees its own private names`() = inDir(mapOf(
        "p/nv.pkg" to pkg("p"),
        "p/src/a.nv" to "import p.b\n\nfn secret() → int\n    → 1\n\npub fn fromA() → int\n    → secret() + fromB()\n",
        "p/src/b.nv" to "import p.a\n\npub fn fromB() → int\n    → 2\n",
    )) { dir ->
        assertEquals(emptyList<String>(), errors(dir, "p/src/a.nv").map { it.message })
        assertEquals(emptyList<String>(), errors(dir, "p/src/b.nv").map { it.message })
    }

    @Test fun `an imported file with a syntax error is not said to be missing`() = inDir(mapOf(
        "p/nv.pkg" to pkg("p"),
        "p/src/main.nv" to "import p.broken\nfn main()\n    print(1)\n",
        "p/src/broken.nv" to "pub fn f() → int\n    → (\n",
    )) { dir ->
        val found = errors(dir, "p/src/main.nv")
        assertTrue(found.any { it.code == "syntax" && it.sourcePath.endsWith("broken.nv") }, found.joinToString { it.message })
        assertTrue(found.none { "has no broken.nv" in it.message }, found.joinToString { it.message })
    }

    @Test fun `the name of a package is the one in nv_pkg, whatever its directory is called`() = inDir(mapOf(
        "my-fat-test/nv.pkg" to pkg("slim", "entry = \"main.nv\""),
        "my-fat-test/src/main.nv" to "import slim.parts.one\nfn main()\n    println(one())\n",
        "my-fat-test/src/parts/one.nv" to "module slim.parts.one\n\npub fn one() → int\n    → 1\n",
    )) { dir ->
        assertEquals("1", output(dir, "my-fat-test/src/main.nv").trim())
        val p = Packages.of(File(dir, "my-fat-test"))!!
        assertEquals(listOf("slim", "slim.parts.one", null), listOf(p.moduleOf(File(dir, "my-fat-test/src/main.nv").let { File(it.parentFile, "slim.nv") }),
            p.moduleOf(File(dir, "my-fat-test/src/parts/one.nv")), p.moduleOf(File(dir, "my-fat-test/tests/t.nv"))))
        assertEquals(File(dir, "my-fat-test/src/main.nv"), p.entryFile)
    }

    @Test fun `a module line that disagrees with the file's place is an error, and the fix writes the name`() = inDir(mapOf(
        "p/nv.pkg" to pkg("p"),
        "p/src/main.nv" to "import p.geo.shapes\nfn main()\n    println(area(2))\n",
        "p/src/geo/shapes.nv" to "module something.other\n\npub fn area(n: int) → int\n    → n * n\n",
        "p/src/right.nv" to "module p.right\n\nfn main()\n    println(1)\n",
        "p/tests/t.nv" to "module anything\n\nfn main()\n    println(1)\n",
    )) { dir ->
        val e = errors(dir, "p/src/main.nv").single()
        assertEquals(listOf("module-name", File(dir, "p/src/geo/shapes.nv").path, 1, "p.geo.shapes", "something.other"), listOf(e.code, e.sourcePath, e.line, e.expected, e.found))
        assertEquals("this file is the module 'p.geo.shapes', which its place in the package gives it, and the line says 'something.other'; write `module p.geo.shapes`, or leave the line out", e.message)
        assertEquals("p.geo.shapes", e.fixes.single().edits.single().text)
        assertEquals(emptyList<String>(), errors(dir, "p/src/right.nv").map { it.message })
        // What is beside src/ is no module of the package, and may call itself what it likes.
        assertEquals(emptyList<String>(), errors(dir, "p/tests/t.nv").map { it.message })
    }

    @Test fun `a test imports the package by name and a helper beside it as a file, and is no module itself`() = inDir(mapOf(
        "p/nv.pkg" to pkg("p"),
        "p/src/p.nv" to "pub fn two() → int\n    → 2\n",
        "p/tests/helper.nv" to "pub fn three() → int\n    → 3\n",
        "p/tests/t.nv" to "import p\nimport helper\nfn main()\n    println(two() + three())\n",
        "p/src/reach.nv" to "import p.tests.helper\nfn main()\n    println(three())\n",
    )) { dir ->
        assertEquals("5", output(dir, "p/tests/t.nv").trim())
        assertTrue(errors(dir, "p/src/reach.nv").first().message.startsWith("cannot find module 'p.tests.helper': the package 'p' has no tests/helper.nv in ${File(dir, "p/src").path}"))
    }

    @Test fun `sources beside nv_pkg are said to belong in src`() = inDir(mapOf(
        "p/nv.pkg" to pkg("p", "entry = \"main.nv\""),
        "p/main.nv" to "import p.util\nfn main()\n    println(1)\n",
        "q/nv.pkg" to pkg("q"),
        "q/util.nv" to "pub fn u() → int\n    → 1\n",
        "q/src/x.nv" to "import q.util\nfn main()\n    println(u())\n",
    )) { dir ->
        val found = errors(dir, "p/main.nv").map { it.message }
        assertTrue(found.any { it == "nv.pkg: the entry file 'main.nv' does not exist in ${File(dir, "p/src").path}; the sources of a package are in `src/`, so move ${File(dir, "p/main.nv").path} there" }, found.toString())
        assertEquals("cannot find module 'q.util': the sources of a package are in `src/`: move ${File(dir, "q/util.nv").path} to ${File(dir, "q/src/util.nv").path}",
            errors(dir, "q/src/x.nv").first().message)
    }

    @Test fun `a file in no package imports what is beside it, as before`() = inDir(mapOf(
        "main.nv" to "import lib.shapes\nfn main()\n    println(area(2))\n", "lib/shapes.nv" to "pub fn area(n: int) → int\n    → n * n\n")) { dir ->
        assertEquals(emptyList<String>(), errors(dir, "main.nv").map { it.message })
    }

    // ── visibility and contracts ──────────────────────────────────────────

    @Test fun `pub(pkg) reaches the whole package and no further`() = inDir(chain + mapOf(
        "nums/tests/deep/half_test.nv" to "import nums.squares\nfn main()\n    println(half(3.0))\n",
        "app/src/peek.nv" to "import nums.squares\nfn main()\n    println(half(3.0))\n",
    )) { dir ->
        assertEquals(emptyList<String>(), errors(dir, "nums/tests/deep/half_test.nv").map { it.message })
        val e = errors(dir, "app/src/peek.nv").single()
        assertEquals("not-visible" to "'half' is visible only inside its package, nums; declare it `pub` to use it from here", e.code to e.message)
    }

    @Test fun `in another package only requires is checked`() = inDir(mapOf(
        "app/nv.pkg" to pkg("app", "[dependencies]", "lib = { path = \"../lib\" }"),
        "app/src/main.nv" to "import lib\nfn main()\n    println(wrong(1))\n",
        "app/src/misuse.nv" to "import lib\nfn main()\n    println(wrong(-1))\n",
        "lib/nv.pkg" to pkg("lib"),
        "lib/src/lib.nv" to "pub fn wrong(n: int) → int\n    requires n > 0\n    ensures result > 100\n    → n\n",
        "lib/tests/own.nv" to "import lib\nfn main()\n    println(wrong(1))\n",
    )) { dir ->
        assumeTrue(clangAvailable())
        assertEquals("1", output(dir, "app/src/main.nv"))
        fun fails(file: String, contracts: String = "own"): String {
            val ir = (compile(dir, file, contracts) as CompileResult.IrSuccess).llvmIr
            return runCatching { runProgram(ir) }.fold({ "ran: $it" }, { it.message ?: "" })
        }
        assertTrue("ensures result > 100" in fails("lib/tests/own.nv"), fails("lib/tests/own.nv"))
        assertTrue("requires n > 0" in fails("app/src/misuse.nv"), fails("app/src/misuse.nv"))
        assertTrue("ensures result > 100" in fails("app/src/main.nv", "all"), fails("app/src/main.nv", "all"))
    }
}
