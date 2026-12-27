package nv.tests

import nv.compiler.doc.DocComment
import nv.compiler.doc.Examples
import nv.compiler.doc.Outline
import nv.compiler.nir.Elaborator
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/** What `nv outline`, `nv api` and `nv example` print: declarations without bodies, doc comments in their fixed shape, and the conformance programs by feature. */
class OutlineTest {

    private val program = """
        /** Shapes and their areas. */
        module shapes

        /**
         * The integer square root: the largest r
         * with r * r ≤ n.
         *
         * Runs in O(√n).
         *
         * panics: n is negative,
         *         which has no root.
         * aka:    sqrt, intSqrt
         * see:    area
         */
        pub pure fn isqrt(n: int) → int
            requires n ≥ 0
            ensures result ^ 2 ≤ n
            example isqrt(99) == 9
            example
                let n = 16
                isqrt(n) == 4
            var r = 0
            while (r + 1) ^ 2 ≤ n
                r += 1
            → r

        /** A circle or a rectangle. */
        @derive(Show)
        pub class Shape(pub w: float,
                        pub h: float)
            var cache: float = 0.0
            invariant w ≥ 0.0

            /** The surface. */
            pub fn area() → float
                ensures result ≥ 0.0
                → w * h

            fn helper() → int
                → 1

        fn main()
            print(isqrt(10))
    """.trimIndent() + "\n"

    private val outline = Outline.of(program, "shapes.nv")!!

    @Test fun `a doc comment is a summary, paragraphs and fields, each of which may run over lines`() {
        val d = outline.entries[0].doc!!
        assertEquals("The integer square root: the largest r with r * r ≤ n.", d.summary)
        assertEquals("Runs in O(√n).", d.body)
        assertEquals(mapOf("panics" to "n is negative, which has no root.", "aka" to "sqrt, intSqrt", "see" to "area"), d.fields)
        assertEquals(listOf("sqrt", "intSqrt"), d.names("aka"))
    }

    @Test fun `a line shaped like a field in the middle of the prose is prose`() {
        val d = DocComment.parse("/**\n * Summary.\n *\n * see: this is not a field\n * because prose follows.\n *\n * nil: when absent\n */")
        assertEquals(mapOf("nil" to "when absent"), d.fields)
        assertTrue("see: this is not a field" in d.body, d.body)
    }

    @Test fun `a doc comment on one line is its summary`() {
        assertEquals("True if the path exists.", DocComment.parse("/** True if the path exists. */").summary)
    }

    @Test fun `the outline has each declaration with its clauses and without its body`() {
        assertEquals("""
            shapes.nv
                   // Shapes and their areas.
                   // The integer square root: the largest r with r * r ≤ n.
               15  pub pure fn isqrt(n: int) → int
                       requires n ≥ 0
                       ensures result ^ 2 ≤ n
                       example isqrt(99) == 9
                       example
                           let n = 16
                           isqrt(n) == 4
                   // A circle or a rectangle.
               29  @derive(Show) pub class Shape(pub w: float, pub h: float)
               31      var cache: float = 0.0
               32      invariant w ≥ 0.0
                       // The surface.
               35      pub fn area() → float
                           ensures result ≥ 0.0
               39      fn helper() → int
               42  fn main()
        """.trimIndent() + "\n", Outline.text(outline))
    }

    @Test fun `the public surface leaves out what is private but keeps invariants`() {
        val shape = outline.onlyPub().entries.first { it.name == "Shape" }
        assertEquals(listOf("invariant", "area"), shape.members.map { it.name })
        assertEquals(listOf("isqrt", "Shape"), outline.onlyPub().entries.map { it.name })
    }

    @Test fun `the outline as JSON carries the clauses and the fields`() {
        val j = Outline.json(outline)
        for (part in listOf("\"module\":\"shapes\"", "\"pure\":true", "\"requires\":[\"n ≥ 0\"]", "\"examples\":[\"isqrt(99) == 9\",\"let n = 16\\n    isqrt(n) == 4\"]",
            "\"aka\":\"sqrt, intSqrt\"", "\"kind\":\"invariant\"")) assertTrue(part in j, "$part not in\n$j")
    }

    @Test fun `every library module has an outline, and a doc comment above an extern declaration is found`() {
        for (m in Elaborator.STD_MODULES) assertNotNull(Outline.ofModule(m), m)
        val fs = Outline.ofModule("fs")!!
        assertEquals("True if the path exists.", fs.entries.first { it.name == "exists" }.doc?.summary)
        assertEquals("pub fn exists(path: str) → bool", fs.entries.first { it.name == "exists" }.signature)
        val queue = Outline.ofModule("collections")!!.entries.first { it.name == "Queue" }
        assertTrue(queue.members.any { it.kind == "model" } && queue.members.first { it.name == "enqueue" }.clauses.isNotEmpty())
        assertTrue("std.collections.Queue" in Outline.full("collections", "Queue", queue))
    }

    // ── nv doc --check ────────────────────────────────────────────────────

    @Test fun `the lint asks for a summary, for nil and Err, and for a see that names something`() {
        val src = """
            /** Things that can go wrong. */
            module lintme

            pub fn bare(x: int) → int
                → x

            /** Finds it. */
            pub fn find(x: int) → int?
                → nil

            /**
             * Loads it.
             *
             * @param x the thing
             *
             * see: find, nowhere
             */
            pub fn load(x: int) → Result<int, str>
                → Ok(x)

            /** Stores it. */
            pub fn store(x: int) throws str → int
                → x

            /**
             * Finds it properly.
             *
             * nil: nothing matches.
             */
            pub fn findWell(x: int) → int?
                → nil

            /**
             * Reads it.
             *
             * Err: the thing is not there, or it is there and
             * cannot be read.
             */
            pub fn read(x: int) → Result<int, str>
                → Ok(x)

            fn hidden(x: int) → int?
                → nil

            /** A box. */
            pub class Box(v: int)
                pub fn get() → int
                    → v
                fn secret() → int
                    → v
        """.trimIndent() + "\n"
        val found = Outline.lint(Outline.of(src, "lintme.nv")!!).map { it.rule + " " + it.symbol }
        assertEquals(listOf("missing-summary bare", "missing-nil find", "missing-err load", "unresolved-see load", "restates-signature load",
            "missing-err store", "field-not-read read", "missing-summary Box.get"), found)
    }

    @Test fun `every public declaration of the library is documented, with nil and Err where it can fail`() {
        val names = Elaborator.STD_MODULES.mapNotNull { Outline.ofModule(it) }.flatMap { o -> o.onlyPub().entries.flatMap { it.flat() } }.flatMap { (q, e) -> listOf(q, e.name) }.toSet()
        val findings = Elaborator.STD_MODULES.flatMap { m -> Outline.lint(Outline.ofModule(m)!!) { it in names } }
        assertEquals(emptyList<String>(), findings.map { it.toString() })
        for (m in Elaborator.STD_MODULES) assertTrue(Outline.ofModule(m)!!.doc?.summary.orEmpty().length in 10..90, "the summary of std.$m is one short sentence")
    }

    @Test fun `aka holds the names a thing has elsewhere`() {
        val readText = Outline.ofModule("fs")!!.entries.first { it.name == "Path" }.members.first { it.name == "readText" }
        assertTrue("slurp" in readText.doc!!.names("aka") && readText.doc!!.fields["nil"]!!.startsWith("the file does not exist"))
    }

    // ── nv example ────────────────────────────────────────────────────────

    @Test fun `every conformance program is packed with the compiler and can be found`() {
        val root = NvCompilerTestBase().projectDir()
        val onDisk = File(root, "tests/conformance").listFiles()!!.filter { it.extension == "nv" }.map { it.nameWithoutExtension }.toSet()
        assertEquals(onDisk, Examples.programs.toSet())
        assertEquals(emptyList<String>(), Examples.programs.filter { Examples.source(it) == null || Examples.expected(it) == null })
        // The rows of docs/status.md are read: most programs are found through one.
        val byRow = Examples.rows(File(root, "docs/status.md").readText()) { it in onDisk }
        assertTrue(byRow.size > 60 && byRow.any { it.feature.startsWith("let / var") && it.programs == listOf("var_float") }, "${byRow.size} rows")
    }

    @Test fun `a feature is found by the name of its program or by words of its row`() {
        assertEquals(listOf("contract_old"), Examples.find("contract_old").flatMap { it.programs })
        assertTrue(Examples.find("loop invariant").flatMap { it.programs }.contains("contract_loop_invariant"))
        assertTrue(Examples.find("no such feature anywhere").isEmpty())
    }
}
