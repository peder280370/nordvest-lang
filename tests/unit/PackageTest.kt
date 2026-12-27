package nv.tests

import nv.compiler.CompileError
import nv.compiler.CompileResult
import nv.compiler.Compiler
import nv.compiler.Package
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
        assertEquals(emptyList<String>(), problems("# a comment\nname = \"thing\"  # the name\nversion = \"1.0.0\"\ndescription = \"a # b\"\nlicense = \"MIT\"\n\n[dependencies]\nother = { git = \"https://example.com/other\", version = \"1.2.0\", dir = \"other\" }\n"))
        assertEquals(listOf("2: nv.pkg: there is no key 'main'; the keys are name, version, description, license, entry and nv"), problems("name = \"thing\"\nmain = \"x.nv\"\n"))
        assertEquals(listOf("2: nv.pkg: the value of 'version' is a string in double quotes; found `1`"), problems("name = \"thing\"\nversion = 1\n"))
        assertEquals(listOf("2: nv.pkg: there is no section [build]; the only one is [dependencies]"), problems("name = \"thing\"\n[build]\n"))
        assertEquals(listOf("3: nv.pkg: the dependency 'a' needs the least version that will do: `version = \"1.0.0\"`, fetched from the tag `v1.0.0`"), problems("name = \"thing\"\n[dependencies]\na = { git = \"x\" }\n"))
        assertEquals(listOf("3: nv.pkg: `a = \"1.0.0\"` names no place to fetch 'a' from; write `a = { git = \"<url>\", version = \"1.0.0\" }`"), problems("name = \"thing\"\n[dependencies]\na = \"1.0.0\"\n"))
        assertTrue(problems("name = \"thing\"\n[dependencies]\na = { svn = \"x\" }\n").single().startsWith("3: nv.pkg: a dependency is `a = { path = \"../a\" }`, or `a = { git = \"<url>\", version = \"1.0.0\" }`"))
        assertEquals(listOf("3: nv.pkg: the dependency 'a' needs its version, three numbers: `version = \"1.0.0\"`"), problems("name = \"thing\"\n[dependencies]\na = { url = \"x.zip\" }\n"))
        Packages.parse(File("/nowhere/thing"), "name = \"thing\"\n[dependencies]\na = { url = \"x.zip\", version = \"1.2.0\", key = \"k\" }\n").let {
            assertEquals(emptyList<Any>(), it.problems)
            assertEquals(listOf(true, "x.zip", "1.2.0", "k"), it.dependencies.single().let { d -> listOf(d.url, d.git, d.version, d.key) })
        }
        assertTrue(problems("name = \"thing\"\n[dependencies]\na = { git = \"x\", version = \"1.0\" }\n").single().contains("three numbers"))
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
        "app/c/nv.pkg" to pkg("c", "[dependencies]", "far = { git = \"https://example.com/far\", version = \"1.2.0\" }"),
        "app/c/src/c.nv" to "import far.away\nfn main()\n    print(1)\n",
    )) { dir ->
        assertEquals(listOf("unknown-module" to "cannot find module 'geo.nosuch': the package 'geo' has no nosuch.nv in ${File(dir, "geo/src").path}"),
            errors(dir, "app/src/a.nv").map { it.code to it.message })
        assertEquals("cannot find module 'nosuch.thing': it is not a library module (`std.…`), not a dependency in ${File(dir, "app/nv.pkg").path}, and there is no nosuch/thing.nv in ${File(dir, "app/src").path} or beside this file",
            errors(dir, "app/src/b.nv").single().message)
        // A dependency from git that `nv pkg install` has not fetched: the line of nv.pkg says to, and the import points there.
        assertEquals(listOf("package-file", "unknown-module"), errors(dir, "app/c/src/c.nv").map { it.code }.sorted())
        assertTrue(errors(dir, "app/c/src/c.nv").any { it.message.startsWith("nv.pkg: the dependency 'far' has not been fetched: nv.lock has no line for it; run `nv pkg install`") })
        assertTrue(errors(dir, "app/c/src/c.nv").any { it.message == "cannot find module 'far.away': the dependency 'far' of nv.pkg could not be used, which is an error of its own" })
    }

    @Test fun `a package imports what its own nv_pkg lists`() = inDir(chain + mapOf(
        "app/src/direct.nv" to "import nums\nfn main()\n    print(1)\n")) { dir ->
        val e = errors(dir, "app/src/direct.nv").single()
        assertEquals("unknown-module", e.code)
        assertTrue(e.message.startsWith("the package 'app' does not list 'nums' in its nv.pkg, so it cannot import 'nums'"), e.message)
    }

    private val twins = mapOf(
        "t/nv.pkg" to pkg("t", "entry = \"main.nv\""),
        "t/src/a.nv" to "pub class Item(pub label: str)\npub fn make() → Item\n    → Item(\"a\")\npub fn fromA() → str\n    → make().label\n",
        "t/src/b.nv" to "pub class Item(pub label: str)\npub fn make() → Item\n    → Item(\"b\")\npub fn fromB() → str\n    → make().label\n",
        "t/src/main.nv" to "import a\nimport b\nfn main()\n    println(fromA() + fromB() + a.make().label)\n")

    @Test fun `a file means its own declaration, whatever another file calls the same`() = inDir(twins) { dir ->
        assumeTrue(clangAvailable())
        assertEquals("aba", output(dir, "t/src/main.nv").trim())
    }

    @Test fun `a name that two imports give must say which`() = inDir(twins + mapOf(
        "t/src/both.nv" to "import a\nimport b\nfn main()\n    println(make().label)\n")) { dir ->
        val e = errors(dir, "t/src/both.nv").single()
        assertEquals("ambiguous-name" to "'make' is declared in t.a and t.b, and this file imports them all; say which: `a.make`", e.code to e.message)
    }

    @Test fun `a file sees what it imports and no more`() = inDir(twins + mapOf(
        "t/src/c.nv" to "import a\npub fn viaC() → str\n    → fromB()\n",
        "t/src/far.nv" to "import b\nimport c\nfn main()\n    println(viaC())\n")) { dir ->
        // b is in the program, since far imports it; c does not import it and so does not see it.
        assertEquals("undefined function 'fromB': it is declared in b.nv, which this file does not import; add `import b`", errors(dir, "t/src/far.nv").single().message)
    }

    /** A library with a private part, and a program that uses it. */
    private val vendor = mapOf(
        "lib/nv.pkg" to pkg("lib"),
        "lib/src/lib.nv" to "let table = [10, 20, 30]\n\nfn pick(i: int) → int\n    → table[i]\n\n" +
            "/** The entry at `i`, doubled. */\npub fn entry(i: int) → int\n    requires i >= 0\n    → pick(i) * 2\n\n" +
            "/** Keeps a total. */\npub class Tally(pub name: str)\n    var total: int = 0\n\n    pub fn add(n: int) → int\n        total = total + n\n        → total\n",
        "app/nv.pkg" to pkg("app", "entry = \"main.nv\"", "", "[dependencies]", "lib = { path = \"../out/lib-0.1.0\" }"),
        "app/src/main.nv" to "import lib\n\nfn main()\n    let t = Tally(\"t\")\n    t.add(entry(1))\n    println(\"{t.name} {t.add(2)}\")\n    println(t)\n")

    @Test fun `a program builds against a compiled package`() = inDir(vendor) { dir ->
        assumeTrue(clangAvailable())
        assertEquals(0, nv.tools.Dist.run(Packages.load(File(dir, "lib")), File(dir, "out"), "own"))
        val made = File(dir, "out/lib-0.1.0")
        assertEquals(listOf("code", "interface", "nv.pkg"), made.list()!!.sorted())
        val shown = File(made, "interface/lib.nvi").readText()
        // What the package keeps to itself is not in its interface: not the function, not the global, not the field's name.
        assertFalse("pick" in shown || "table" in shown || "var total" in shown) { shown }
        assertTrue("pub fn entry(i: int) → int\n    requires i >= 0\n    todo()" in shown) { shown }
        // An object printed names its public fields; the private ones go by their slot, in the code as in the interface.
        assertEquals("t 42\nTally(name: \"t\", _p1: 42)", output(dir, "app/src/main.nv").trim())
        assertFalse("total" in File(made, "code/any.ll").readText())
        // An editor shows the declaration as it shows one from source: the interface file has the doc comment.
        val main = File(dir, "app/src/main.nv")
        val hover = nv.compiler.editor.LanguageService().hover(main.readText(), main.path, 5, 11)!!
        assertEquals("pub fn entry(i: int) → int" to true, hover.signature to (hover.doc.any { "The entry at `i`, doubled." in it }))
    }

    @Test fun `no body reaches an interface, whatever the file begins with`() = inDir(mapOf(
        "lib/nv.pkg" to pkg("lib"),
        // No import and no module line, and the first declaration under an @if: there is no line to say where the head of the file ends.
        "lib/src/lib.nv" to "@if(platform == \"windows\")\n    pub fn home() → str\n        → \"the body for windows\"\n@else\n    pub fn home() → str\n        → \"the body elsewhere\"\n\n" +
            "fn secret() → int\n    → 41 + 1\n",
        "lib/src/doc.nv" to "/**\n * What the module is for.\n */\n\npub fn one() → int\n    → secret2()\n\nfn secret2() → int\n    → 1\n")) { dir ->
        assertEquals(0, nv.tools.Dist.run(Packages.load(File(dir, "lib")), File(dir, "out"), "own"))
        val lib = File(dir, "out/lib-0.1.0/interface/lib.nvi").readText()
        assertFalse("the body" in lib || "secret" in lib || "@if" in lib) { lib }
        assertEquals(1, Regex("pub fn home").findAll(lib).count()) { lib }
        val doc = File(dir, "out/lib-0.1.0/interface/doc.nvi").readText()
        assertTrue("What the module is for." in doc && "secret2" !in doc) { doc }
        assertEquals(nv.compiler.Package.TARGETS.map { "$it.ll" }.sorted(), File(dir, "out/lib-0.1.0/code").list()!!.sorted())
    }

    @Test fun `a compiled package for another binary interface is refused`() = inDir(vendor) { dir ->
        assertEquals(0, nv.tools.Dist.run(Packages.load(File(dir, "lib")), File(dir, "out"), "own"))
        File(dir, "out/lib-0.1.0/nv.pkg").let { it.writeText(it.readText().replace("abi = \"${Package.ABI}\"", "abi = \"0\"")) }
        val all = errors(dir, "app/src/main.nv")
        assertTrue(all.any { it.code == "package-file" && "was built for the binary interface 0" in it.message }) { all.joinToString("\n") { it.message } }
    }

    @Test fun `a class of a compiled package cannot be extended`() = inDir(vendor + mapOf(
        "app/src/more.nv" to "import lib\n\nclass Mine(name: str) : Tally\n")) { dir ->
        assertEquals(0, nv.tools.Dist.run(Packages.load(File(dir, "lib")), File(dir, "out"), "own"))
        val e = errors(dir, "app/src/more.nv").single()
        assertEquals("closed-class", e.code)
    }

    @Test fun `versions are compared as numbers and name their tag`() {
        assertTrue(nv.compiler.Versions.compare("0.10.0", "0.9.9") > 0)
        assertEquals(0, nv.compiler.Versions.compare("1.2.0", "1.2.0"))
        assertTrue(nv.compiler.Versions.valid("1.2.3")); assertFalse(nv.compiler.Versions.valid("1.2")); assertFalse(nv.compiler.Versions.valid("v1.2.3"))
        assertEquals("v1.2.0", nv.compiler.Versions.tag(null, "1.2.0"))
        assertEquals("pdf/v1.2.0", nv.compiler.Versions.tag("pdf/", "1.2.0"))
    }

    // ── nv.local ──────────────────────────────────────────────────────────

    /** [chain], and a checkout of `nums` that halves differently, which `app` builds from in place of the one `geo` names. */
    private val checkout = chain + mapOf(
        "work/nv.pkg" to pkg("nums"),
        "work/src/nums.nv" to chain["nums/src/nums.nv"]!!,
        "work/src/squares.nv" to chain["nums/src/squares.nv"]!!.replace("x / 2.0", "x / 4.0"),
        "app/nv.local" to "# what is being worked on\nnums = { path = \"../work\" }\n",
    )

    @Test fun `nv_local puts a checkout in place of a package, wherever the build asks for it`() = inDir(checkout) { dir ->
        val app = Packages.of(File(dir, "app"))!!
        assertEquals(File(dir, "work"), app.graph.packages["nums"]!!.root)
        assertEquals(listOf("nums ../work"), app.graph.local.map { "${it.name} ${it.path}" })
        // A released build is of what the nv.pkg files name, and so is a build of geo: only the file of the package being built is read.
        Packages.asReleased {
            assertEquals(File(dir, "nums"), app.graph.packages["nums"]!!.root)
            assertTrue(app.graph.local.isEmpty())
        }
        assertEquals(File(dir, "work"), app.graph.packages["nums"]!!.root, "and afterwards the checkout again")
        File(dir, "geo/nv.local").writeText("nums = { path = \"../nowhere\" }\n")
        assertEquals(File(dir, "nums"), Packages.of(File(dir, "geo"))!!.graph.packages["nums"]!!.root)
        assumeTrue(clangAvailable())
        assertEquals("area 13.0, half square 1.0\n1.0\n8", output(dir, "app/src/main.nv"))
        assertEquals("area 13.0, half square 2.0\n1.0\n8", Packages.asReleased { output(dir, "app/src/main.nv") })
    }

    @Test fun `a checkout that is not there is passed over, until it arrives`() = inDir(checkout - "work/nv.pkg") { dir ->
        val app = Packages.of(File(dir, "app"))!!
        assertEquals(File(dir, "nums"), app.graph.packages["nums"]!!.root)
        assertTrue(app.graph.problems.isEmpty() && app.graph.local.isEmpty())
        File(dir, "work/nv.pkg").writeText(pkg("nums"))
        assertEquals(File(dir, "work"), app.graph.packages["nums"]!!.root)
    }

    @Test fun `what is wrong in nv_local is said with its line`() {
        fun problems(text: String) = nv.compiler.Local.parse("nv.local", text).problems.map { "${it.line}: ${it.message}" }
        assertEquals(emptyList<String>(), problems("# mine\n\nflate = { path = \"../flate\" }  # for now\n"))
        assertEquals(listOf("1: nv.local: a line is a package and the directory of its checkout, `flate = { path = \"../flate\" }`; found `flate = \"../flate\"`"), problems("flate = \"../flate\"\n"))
        assertEquals(listOf("2: nv.local: 'flate' is given twice"), problems("flate = { path = \"a\" }\nflate = { path = \"b\" }\n"))
        assertTrue(problems("flate = { git = \"https://example.com/flate\", version = \"1.0.0\" }\n").single().startsWith("1: nv.local: a line is a package and the directory"))
        // A name that no package of the build has, and a checkout that is another package or an older one.
        fun said(local: String, more: Map<String, String> = emptyMap()): String {
            var out = ""
            inDir(checkout + more + ("app/nv.local" to local)) { dir -> out = errors(dir, "app/src/main.nv").filter { it.code == "package-file" }.joinToString("\n") { "${File(it.sourcePath).name}:${it.line}: ${it.message}" } }
            return out
        }
        assertEquals("nv.local:1: nv.local: no package of this build is named 'numbers'; a line of nv.local names a package that 'app' depends on, directly or through another (geo, nums)", said("numbers = { path = \"../work\" }\n"))
        assertEquals("nv.local:1: nv.local: the package at ../geo is named 'geo', not 'nums'; a line of nv.local goes by the name the package's own nv.pkg gives it", said("nums = { path = \"../geo\" }\n"))
        val asked = mapOf("geo/nv.pkg" to pkg("geo", "[dependencies]", "nums = { git = \"https://example.com/nums\", version = \"0.2.0\" }"))
        assertEquals("nv.local:1: nv.local: 'nums' at ../work is 0.1.0, and 'geo' asks for 0.2.0 or later; bring the checkout up to date, or take the line out to build with what nv.pkg names", said("nums = { path = \"../work\" }\n", asked))
        // With the checkout new enough, what geo names from git is never looked for: there is no nv.lock here.
        assertEquals("", said("nums = { path = \"../work\" }\n", asked + ("work/nv.pkg" to "name = \"nums\"\nversion = \"0.2.0\"\n")))
    }

    @Test fun `nv_lock is read back as it was written`() {
        val rows = listOf(
            nv.compiler.Locked("pdf", "0.1.0", git = "https://example.com/p", dir = "pdf", commit = "abc", hash = "sha256:00", license = "MIT"),
            nv.compiler.Locked("geo", "0.2.0", path = "../geo"))
        val text = nv.compiler.Lock.text(rows)
        assertEquals(listOf("geo", "pdf"), nv.compiler.Lock.parse(text).keys.toList(), "the lines are in the order of the names")
        assertEquals(rows.toSet(), nv.compiler.Lock.parse(text).values.toSet())
    }

    @Test fun `the hash of a package is of its files, wherever they are`() = inDir(mapOf(
        "a/nv.pkg" to pkg("a"), "a/src/a.nv" to "pub fn one() → int\n    → 1\n", "a/.nv-cache/x.ll" to "left out", "a/nv.lock" to "left out",
        "b/nv.pkg" to pkg("a"), "b/src/a.nv" to "pub fn one() → int\n    → 1\n")) { dir ->
        val a = Packages.treeHash(File(dir, "a"))
        assertTrue(a.startsWith("sha256:") && a.length == 71, a)
        assertEquals(a, Packages.treeHash(File(dir, "b")))
        File(dir, "b/src/a.nv").appendText("\n")
        assertNotEquals(a, Packages.treeHash(File(dir, "b")))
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
        "geo/src/peek.nv" to "import nums.squares\nfn main()\n    println(half(3.0))\n",
    )) { dir ->
        assertEquals(emptyList<String>(), errors(dir, "nums/tests/deep/half_test.nv").map { it.message })
        val e = errors(dir, "geo/src/peek.nv").single()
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

    // ── the nv a package builds with, and what a compiled one was built against ──

    @Test fun `nv in nv_pkg is the oldest compiler the package builds with`() {
        fun problems(text: String) = Packages.parse(File("/nowhere/thing"), text).problems.map { "${it.line}: ${it.message}" }
        assertEquals(emptyList<String>(), problems("name = \"thing\"\nnv = \"0.1\"\n"))
        assertEquals("0.1.0", Packages.parse(File("/nowhere/thing"), "name = \"thing\"\nnv = \"0.1.0\"\n").nv)
        assertEquals(listOf("2: nv.pkg: the package 'thing' needs nv 99.0 or later, and this is nv ${Compiler.VERSION}"), problems("name = \"thing\"\nnv = \"99.0\"\n"))
        assertTrue(problems("name = \"thing\"\nnv = \"latest\"\n").single().contains("two or three numbers"))
    }

    @Test fun `a package cannot use what the library got after the nv it states`() {
        val main = "import std.hash\n\nfn main()\n    println(sha256(\"a\").size())\n    println(sha512(\"a\").size())\n"
        inDir(mapOf("app/nv.pkg" to pkg("app", "nv = \"0.0.9\"", "entry = \"main.nv\""), "app/src/main.nv" to main)) { dir ->
            val e = errors(dir, "app/src/main.nv").single()
            assertEquals("needs-newer-nv", e.code)
            assertEquals(5, e.line)
            assertEquals("'sha512' is in the library since nv 0.1.0, and the nv.pkg of this package says it builds with nv 0.0.9; write `nv = \"0.1.0\"` there, or do without it", e.message)
        }
        inDir(mapOf("app/nv.pkg" to pkg("app", "nv = \"0.0.9\"", "entry = \"main.nv\""),
            "app/src/main.nv" to "import std.crypto\n\nfn main()\n    println(Ed25519.verify(\"\", \"\", \"\"))\n")) { dir ->
            assertEquals(listOf("needs-newer-nv"), errors(dir, "app/src/main.nv").map { it.code })
        }
        inDir(mapOf("app/nv.pkg" to pkg("app", "nv = \"0.1.0\"", "entry = \"main.nv\""), "app/src/main.nv" to main)) { dir -> assertEquals(emptyList<CompileError>(), errors(dir, "app/src/main.nv")) }
        inDir(mapOf("app/nv.pkg" to pkg("app", "entry = \"main.nv\""), "app/src/main.nv" to main)) { dir -> assertEquals(emptyList<CompileError>(), errors(dir, "app/src/main.nv")) }
    }

    @Test fun `a compiled package fits only the packages it was built against`() = inDir(mapOf(
        "top/nv.pkg" to pkg("top", "nv = \"0.1\"", "[dependencies]", "base = { path = \"../base\" }"),
        "top/src/top.nv" to "import base\n\npub fn twice(x: int) → int\n    → 2 * one(x)\n",
        "base/nv.pkg" to pkg("base"),
        "base/src/base.nv" to "pub fn one(x: int) → int\n    → x\n",
        "app/nv.pkg" to pkg("app", "entry = \"main.nv\"", "", "[dependencies]", "top = { path = \"../out/top-0.1.0\" }"),
        "app/src/main.nv" to "import top\n\nfn main()\n    println(twice(4))\n",
    )) { dir ->
        assertEquals(0, nv.tools.Dist.run(Packages.load(File(dir, "top")), File(dir, "out"), "own"))
        val manifest = File(dir, "out/top-0.1.0/nv.pkg")
        val hash = Packages.treeHash(File(dir, "out/base-0.1.0/interface"))
        assertTrue(manifest.readText().endsWith("\n[built-against]\nbase = \"0.1.0 $hash\"\n"), manifest.readText())
        assertTrue("nv = \"0.1\"" in manifest.readText())
        assertEquals(emptyList<String>(), errors(dir, "app/src/main.nv").map { it.message })
        // Another base of the same version: its interface is not the one top saw.
        val base = File(dir, "out/base-0.1.0/nv.pkg"); val was = base.readText()
        base.writeText(was.replace(hash, "sha256:other"))
        assertEquals(listOf("nv.pkg: the compiled package 'top' was built against another 'base' 0.1.0 than the one here: the interface of 'base' is not the one it saw; " +
            "it needs a build of 'top' made against this 'base', or the 'base' it was built against"), errors(dir, "app/src/main.nv").map { it.message })
        // Another version of it.
        base.writeText(was.replace("version = \"0.1.0\"", "version = \"0.2.0\""))
        val e = errors(dir, "app/src/main.nv").single()
        assertEquals("package-file", e.code)
        assertTrue(e.message.startsWith("nv.pkg: the compiled package 'top' was built against 'base' 0.1.0, and this build has 'base' 0.2.0;"), e.message)
        // Built by a compiler that came after this one.
        base.writeText(was)
        manifest.writeText(manifest.readText().replace(Regex("(?m)^nv = \"${Regex.escape(Compiler.VERSION)}\"$"), "nv = \"99.0.0\""))
        assertTrue(errors(dir, "app/src/main.nv").single().message.startsWith("nv.pkg: the compiled package 'top' was built by nv 99.0.0, and this is nv"))
    }

    @Test fun `nv_lock keeps a zip by the hash of its bytes`() {
        val row = nv.compiler.Locked("kit", "0.3.0", git = "https://example.com/kit-0.3.0.zip", dir = "kit-0.3.0", commit = "ab12", hash = "sha256:cd", url = true)
        assertEquals("kit = { version = \"0.3.0\", url = \"https://example.com/kit-0.3.0.zip\", dir = \"kit-0.3.0\", sha256 = \"ab12\", hash = \"sha256:cd\" }", row.line())
        assertEquals(row, nv.compiler.Lock.parse(nv.compiler.Lock.text(listOf(row)))["kit"])
        val git = nv.compiler.Locked("geo", "1.0.0", git = "https://example.com/geo", commit = "ab12")
        assertEquals(git, nv.compiler.Lock.parse(nv.compiler.Lock.text(listOf(git)))["geo"])
        assertTrue("commit = \"ab12\"" in git.line())
    }

    @Test fun `an entry file written after nv_pkg mends the package without nv_pkg changing`() = inDir(mapOf("nv.pkg" to pkg("late", "entry = \"main.nv\""))) { dir ->
        // An editor asks while the package is being written: the answer must not outlive what it was about.
        assertTrue(Packages.load(dir).problems.single().message.contains("does not exist"))
        File(dir, "src").mkdirs()
        File(dir, "src/main.nv").writeText("fn main()\n    println(1)\n")
        assertTrue(Packages.load(dir).problems.isEmpty())
        assertTrue(Packages.load(dir).graph.problems.isEmpty())
    }
}
