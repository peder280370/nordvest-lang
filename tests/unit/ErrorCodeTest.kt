package nv.tests

import nv.compiler.CompileError
import nv.compiler.CompileResult
import nv.compiler.Compiler
import nv.compiler.ErrorCodes
import nv.tools.CheckReport
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files

/**
 * Every error has a name; `nv explain` describes each name with a program that has the error
 * and the program put right; `nv check` reports errors with their spans, types and fixes.
 */
class ErrorCodeTest : NvCompilerTestBase() {

    private fun errors(src: String): List<CompileError> =
        (Compiler.compile(src, "<test>") as? CompileResult.Failure)?.errors ?: emptyList()

    private fun body(vararg lines: String) = "fn main()\n" + lines.joinToString("\n") { "    $it" } + "\n"

    /** [src] with the edits of every fix made. */
    private fun fixed(src: String): String {
        val lines = src.lines().toMutableList()
        val edits = errors(src).flatMap { it.fixes }.flatMap { it.edits }.sortedWith(compareBy({ -it.line }, { -it.column }))
        for (e in edits) {
            assertEquals(e.line, e.endLine, "an edit over several lines")
            val l = lines[e.line - 1]
            lines[e.line - 1] = l.substring(0, e.column - 1) + e.text + l.substring(e.endColumn - 1)
        }
        return lines.joinToString("\n")
    }

    // ── nv explain ────────────────────────────────────────────────────────

    @Test fun `codes are short names`() {
        for (code in ErrorCodes.all) assertTrue(code.matches(Regex("[a-z]+(-[a-z]+)*")), code)
        assertEquals(ErrorCodes.explanations.size, ErrorCodes.all.size, "a code explained twice")
    }

    @Test fun `the wrong program of each explanation has that error`() {
        for (e in ErrorCodes.explanations) {
            val wrong = e.wrong ?: continue
            val found = errors(wrong)
            assertTrue(found.any { it.code == e.code }, "${e.code}: expected that code, got ${found.map { it.code + ": " + it.message }}")
        }
    }

    @Test fun `the right program of each explanation compiles`() {
        for (e in ErrorCodes.explanations) {
            val right = e.right ?: continue
            assertEquals(emptyList<String>(), errors(right).map { it.code + ": " + it.message }, e.code)
        }
    }

    @Test fun `an explanation has both programs or neither`() {
        for (e in ErrorCodes.explanations) assertEquals(e.wrong == null, e.right == null, e.code)
    }

    @Test fun `every code a message can be given is explained`() {
        val src = File("../compiler/src/main/kotlin/nv/compiler/Diagnostics.kt").takeIf { it.exists() }?.readText() ?: return
        val assigned = Regex("\" to \"([a-z-]+)\"").findAll(src).map { it.groupValues[1] }.toSet()
        assertTrue(assigned.size > 20, "found ${assigned.size}")
        assertEquals(emptySet<String>(), assigned - ErrorCodes.all)
    }

    @Test fun `every error has a code`() {
        for (e in ErrorCodes.explanations) for (found in errors(e.wrong ?: continue)) assertTrue(found.code in ErrorCodes.all, found.code + ": " + found.message)
    }

    // ── spans and types ───────────────────────────────────────────────────

    @Test fun `a type mismatch carries both types and the span of the expression`() {
        val e = errors(body("let s: int = \"hi\"", "print(s)")).single()
        assertEquals("type-mismatch", e.code)
        assertEquals("int", e.expected); assertEquals("str", e.found)
        assertEquals(listOf(2, 18, 2, 22), listOf(e.line, e.column, e.endLine, e.endColumn))
    }

    @Test fun `a mismatched argument keeps the types`() {
        val e = errors("fn f(a: int) → int\n    → a\nfn main()\n    print(f(2.5))\n").single()
        assertEquals(listOf("type-mismatch", "int", "float"), listOf(e.code, e.expected, e.found))
    }

    @Test fun `codes of common errors`() {
        fun code(src: String) = errors(src).map { it.code }
        assertEquals(listOf("undefined-name"), code(body("print(nope)")))
        assertEquals(listOf("undefined-function"), code(body("nope(1)")))
        assertEquals(listOf("no-member"), code(body("let xs = [1]", "print(xs.nope)")))
        assertEquals(listOf("assign-to-let"), code(body("let k = 1", "k = 2")))
        assertEquals(listOf("syntax"), code(body("let = 3")))
        assertEquals(listOf("no-ternary"), code(body("let y = 1 > 0 ? 1 : 0", "print(y)")))
    }

    // ── fixes ─────────────────────────────────────────────────────────────

    @Test fun `making the fixes of each habit gives a program that compiles`() {
        val programs = listOf(
            body("let k = 2 ** 3", "print(k)"),
            body("for i in 0..3", "    print(i)"),
            body("let n = 4", "for i in 0..<n", "    print(i)"),
            body("let a = true", "if a and a", "    print(1)"),
            body("let a = true", "if a or a", "    print(1)"),
            "def twice(a: int) → int\n    → a * 2\n" + body("print(twice(2))"),
            body("let a = 1", "if a > 1", "    print(1)", "elif a > 0", "    print(2)"),
            body("let mut k = 2", "k = 3", "print(k)"),
            body("const k = 2", "print(k)"),
            body("var i = 0", "i++", "print(i)"),
            body("let a = 1", "if a > 0:", "    print(1)"),
            body("print(\"value {}\")"),
            body("let a = 7 // 2", "print(a)"),
            body("let n: int? = null", "print(n == nil)"),
            body("let total = 3", "print(totl)"),
            "fn fetch() → int\n    → 1\n" + body("let v = await fetch()", "print(v)"),
            "async fn fetch() → int\n    → 1\n" + body("print(fetch())"),
        )
        for (p in programs) {
            val before = errors(p)
            assertTrue(before.isNotEmpty() && before.all { it.fixes.isNotEmpty() }, "expected a fix for each error of:\n$p\ngot ${before.map { it.code to it.fixes }}")
            val after = fixed(p)
            assertEquals(emptyList<String>(), errors(after).map { it.message }, "after the fixes:\n$after")
        }
    }

    @Test fun `a fix says exactly what to put where`() {
        val e = errors(body("let k = 2 ** 3", "print(k)")).single()
        val edit = e.fixes.single().edits.single()
        assertEquals(listOf(2, 15, 2, 17), listOf(edit.line, edit.column, edit.endLine, edit.endColumn))
        assertEquals("^", edit.text)
    }

    // ── nv check ──────────────────────────────────────────────────────────

    private fun inDir(files: Map<String, String>, test: (File) -> Unit) {
        val dir = Files.createTempDirectory("nv_check_").toFile()
        try { files.forEach { (n, s) -> File(dir, n).also { it.parentFile.mkdirs() }.writeText(s) }; test(dir) } finally { dir.deleteRecursively() }
    }

    @Test fun `check reports nothing for a program that is right`() = inDir(mapOf("a.nv" to body("print(1)"))) { dir ->
        val r = CheckReport.of(listOf(File(dir, "a.nv").path))
        assertEquals(0, r.errors.size)
        assertEquals("{\"version\":1,\"files\":1,\"errors\":0,\"diagnostics\":[]}", r.toJson())
        assertEquals("nv check: 1 file, no errors\n", r.toText())
    }

    @Test fun `check lists each todo with the type its place needs, and they are not errors`() =
        inDir(mapOf("a.nv" to "fn area(w: float, h: float) → float\n    todo()\n" + body("let n: int = todo(\"later\")", "let xs = [todo(), 1]", "print(n)"))) { dir ->
            val r = CheckReport.of(listOf(File(dir, "a.nv").path))
            assertEquals(0, r.errors.size)
            assertEquals(listOf("area" to "float", "main" to "int", "main" to null), r.holes.map { it.function to it.expected })
            val text = r.toText()
            assertTrue(text.contains("a.nv:2:5: note[hole]: not implemented in 'area': this must be a `float`"), text)
            assertTrue(text.endsWith("nv check: 1 file, no errors, 3 holes (`todo()`)\n"), text)
            val json = r.toJson()
            assertTrue(json.contains("\"errors\":0") && json.contains("\"code\":\"hole\",\"severity\":\"note\"") && json.contains("\"expected\":\"float\",\"function\":\"area\""), json)
        }

    @Test fun `check walks a directory and reports each file's errors`() =
        inDir(mapOf("a.nv" to body("print(1)"), "sub/b.nv" to body("let s: int = \"hi\"", "print(s)"), "c.nv" to body("let k = 2 ** 3", "print(k)"))) { dir ->
            val r = CheckReport.of(listOf(dir.path))
            assertEquals(3, r.files.size)
            assertEquals(listOf("no-double-star", "type-mismatch"), r.errors.map { it.code })
            val text = r.toText()
            assertTrue(text.contains("c.nv:2:16: error[no-double-star]: there is no `**`"), text)
            assertTrue(text.contains("        let s: int = \"hi\"\n                     ^^^^\n"), text)
            assertTrue(text.endsWith("nv check: 3 files, 2 errors\n"), text)
        }

    @Test fun `check as JSON has the code, span, types and fixes`() = inDir(mapOf("a.nv" to body("let s: int = \"a\\\"b\"", "let k = 2 ** 3"))) { dir ->
        val json = CheckReport.of(listOf(File(dir, "a.nv").path)).toJson()
        assertTrue(json.startsWith("{\"version\":1,\"files\":1,\"errors\":2,\"diagnostics\":["), json)
        assertTrue(json.contains("\"code\":\"type-mismatch\",\"severity\":\"error\",\"message\":\"type mismatch: expected int, found str\""), json)
        assertTrue(json.contains("\"line\":2,\"column\":18,\"endLine\":2,\"endColumn\":24,\"expected\":\"int\",\"found\":\"str\",\"fixes\":[]"), json)
        assertTrue(json.contains("\"fixes\":[{\"title\":\"write `^`\",\"edits\":[{\"file\":"), json)
        assertTrue(json.contains("\"line\":3,\"column\":15,\"endLine\":3,\"endColumn\":17,\"text\":\"^\"}]}]"), json)
        assertNotNull(Regex("\"file\":\"[^\"]*a\\.nv\"").find(json))
    }
}
