package nv.tests

import nv.compiler.Compiler
import nv.compiler.lexer.Lexer
import nv.compiler.parser.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

/** Phase 2.3: GPU acceleration (@gpu) feature tests. */
class GpuTest {

    // ── Helpers ────────────────────────────────────────────────────────────

    private fun parseOk(src: String): SourceFile {
        val tokens = Lexer(src).tokenize()
        return when (val result = Parser(tokens, "<test>").parse()) {
            is ParseResult.Success   -> result.file
            is ParseResult.Recovered -> result.file
            is ParseResult.Failure   -> fail("Parse failed: ${result.errors.first().message}")
        }
    }

    private fun typeErrors(src: String): List<nv.compiler.CompileError> = checkErrors(src)

    private fun noErrors(src: String) {
        val errs = typeErrors(src)
        assertTrue(errs.isEmpty(), "Expected no type errors but got: ${errs.map { it.message }}")
    }

    private fun compileIr(src: String): String {
        val result = Compiler.compile(src, "<test>")
        return when (result) {
            is nv.compiler.CompileResult.IrSuccess -> result.llvmIr
            is nv.compiler.CompileResult.Failure   -> fail("Compile failed: ${result.errors.first().message}")
            else -> fail("Unexpected result: $result")
        }
    }

    // ── Parser: @gpu annotation ────────────────────────────────────────────

    @Nested inner class ParserTests {

        @Test fun `@gpu annotation parses on function`() {
            val file = parseOk("""
                @gpu
                fn matmul(a: float, b: float) → float
                    → a * b
            """.trimIndent())
            val fn = file.declarations.first() as FunctionDecl
            assertTrue(fn.annotations.any { it.name == "gpu" }, "Expected @gpu annotation")
        }

        @Test fun `@gpu annotation with arguments parses`() {
            val file = parseOk("""
                @gpu(threads: 256)
                fn kernel(x: float) → float
                    → x
            """.trimIndent())
            val fn = file.declarations.first() as FunctionDecl
            assertTrue(fn.annotations.any { it.name == "gpu" }, "Expected @gpu annotation")
        }

        @Test fun `function without @gpu has no gpu annotation`() {
            val file = parseOk("""
                fn regular(x: float) → float
                    → x
            """.trimIndent())
            val fn = file.declarations.first() as FunctionDecl
            assertFalse(fn.annotations.any { it.name == "gpu" }, "Did not expect @gpu annotation")
        }
    }

    // ── Type checker: @gpu ─────────────────────────────────────────────────

    @Nested inner class TypeCheckerTests {

        @Test fun `@gpu function type-checks correctly`() {
            noErrors("""
                @gpu
                fn matmul(a: float, b: float) → float
                    → a * b
            """.trimIndent())
        }

        @Test fun `@gpu function with unit return type-checks`() {
            noErrors("""
                @gpu
                fn kernel(x: float)
                    let y = x * 2.0
            """.trimIndent())
        }

        @Test fun `GpuBuffer is not a type yet`() {
            val errs = typeErrors("fn process(buf: GpuBuffer<float>) → float\n    → 0.0\n")
            assertTrue(errs.any { "GpuBuffer" in it.message }, errs.map { it.message }.toString())
        }
    }

    // ── Codegen: @gpu ──────────────────────────────────────────────────────

    @Nested inner class CodegenTests {

        @Test fun `@gpu function compiles as an ordinary function until there is a GPU back end`() {
            val ir = compileIr("""
                @gpu
                fn matmul(a: float, b: float) → float
                    → a * b

                fn main()
                    println(matmul(3.0, 4.0))
            """.trimIndent())
            assertEquals("12.0", NvCompilerTestBase().runProgramOrSkip(ir))
        }

        @Test fun `@gpu function still defines function body`() {
            val ir = compileIr("""
                @gpu
                fn kernel(x: float) → float
                    → x
            """.trimIndent())
            assertTrue(ir.contains("define"), "Expected 'define' in IR:\n$ir")
        }

        @Test fun `non-gpu function has no gpu comment`() {
            val ir = compileIr("""
                fn regular(x: float) → float
                    → x
            """.trimIndent())
            assertFalse(ir.contains("; @gpu kernel"), "Did not expect gpu kernel comment:\n$ir")
        }

        @Test fun `GpuBuffer is a compile error until there is a GPU back end`() {
            val result = Compiler.compile("""
                fn process(buf: GpuBuffer<float>) → float
                    → 0.0
            """.trimIndent(), "<test>")
            val errors = (result as? nv.compiler.CompileResult.Failure)?.errors?.map { it.message } ?: emptyList()
            assertTrue(errors.any { it.contains("GpuBuffer") }, "expected an error naming GpuBuffer, got: $errors")
        }
    }
}
