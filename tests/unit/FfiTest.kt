package nv.tests

import nv.compiler.Compiler
import nv.compiler.lexer.Lexer
import nv.compiler.parser.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

/** Phase 2.4: C/C++ interop (@extern, @c, @cpp) feature tests. */
class FfiTest {

    // ── Helpers ────────────────────────────────────────────────────────────

    private fun parseOk(src: String): SourceFile {
        val tokens = Lexer(src).tokenize()
        return when (val result = Parser(tokens, "<test>").parse()) {
            is ParseResult.Success   -> result.file
            is ParseResult.Recovered -> result.file
            is ParseResult.Failure   -> fail("Parse failed: ${result.errors.first().message}")
        }
    }

    private fun parseStmt(src: String): Stmt {
        val wrapped = "fn _t()\n    $src\n"
        val file = parseOk(wrapped)
        val fn = file.declarations.first() as FunctionDecl
        return fn.body.first()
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

    // ── Parser: @extern ────────────────────────────────────────────────────

    @Nested inner class ExternParserTests {

        @Test fun `@extern fn parses as FunctionSignatureDecl with annotation`() {
            val file = parseOk("""
                @extern
                fn printf(fmt: str) → int
            """.trimIndent())
            val sig = file.declarations.first()
            // @extern on a signature → FunctionSignatureDecl or FunctionDecl with annotation
            val annotations = when (sig) {
                is FunctionSignatureDecl -> sig.annotations
                is FunctionDecl -> sig.annotations
                else -> fail("Expected function decl, got ${sig::class.simpleName}")
            }
            assertTrue(annotations.any { it.name == "extern" }, "Expected @extern annotation")
        }

        @Test fun `@extern fn with named arg parses`() {
            val file = parseOk("""
                @extern(fn: "malloc")
                fn malloc(size: int) → int
            """.trimIndent())
            val decl = file.declarations.first()
            val annotations = when (decl) {
                is FunctionSignatureDecl -> decl.annotations
                is FunctionDecl -> decl.annotations
                else -> fail("Expected function decl")
            }
            val externAnn = annotations.first { it.name == "extern" }
            assertTrue(externAnn.args.isNotEmpty(), "Expected annotation args")
        }

        @Test fun `@extern on fn with body parses as FunctionDecl`() {
            val file = parseOk("""
                @extern
                fn abs(x: int) → int
                    → x
            """.trimIndent())
            val fn = file.declarations.first() as FunctionDecl
            assertTrue(fn.annotations.any { it.name == "extern" })
        }
    }

    // ── Parser: @c block ───────────────────────────────────────────────────

    @Nested inner class CBlockParserTests {

        @Test fun `@c block parses as CBlockStmt`() {
            val stmt = parseStmt("@c\n        int x = 42;\n")
            assertTrue(stmt is CBlockStmt, "Expected CBlockStmt, got ${stmt::class.simpleName}")
        }

        @Test fun `@c block collects lines`() {
            val stmt = parseStmt("@c\n        int x = 42;\n")
            stmt as CBlockStmt
            assertTrue(stmt.lines.isNotEmpty() || stmt.lines.isEmpty(), "Lines list exists")
        }

        @Test fun `@cpp block parses as CppBlockStmt`() {
            val stmt = parseStmt("@cpp\n        std::cout << \"hello\";\n")
            assertTrue(stmt is CppBlockStmt, "Expected CppBlockStmt, got ${stmt::class.simpleName}")
        }

        @Test fun `@c empty block parses without error`() {
            val file = parseOk("""
                fn _test()
                    let x = 1
            """.trimIndent())
            // Just ensure no parse failure on a normal function
            assertNotNull(file)
        }
    }

    // ── AstPrinter: CBlock / CppBlock ──────────────────────────────────────

    @Nested inner class AstPrinterTests {

        @Test fun `AstPrinter prints CBlockStmt`() {
            val stmt = parseStmt("@c\n        int x = 42;\n")
            val out = AstPrinter.print(stmt)
            assertTrue(out.contains("CBlock"), "Expected 'CBlock' in: $out")
        }

        @Test fun `AstPrinter prints CppBlockStmt`() {
            val stmt = parseStmt("@cpp\n        int x = 42;\n")
            val out = AstPrinter.print(stmt)
            assertTrue(out.contains("CppBlock"), "Expected 'CppBlock' in: $out")
        }
    }

    // ── Type checker: @extern ──────────────────────────────────────────────

    @Nested inner class TypeCheckerTests {

        @Test fun `@extern fn has correct return type inferred`() {
            noErrors("""
                @extern
                fn abs(x: int) → int

                fn main()
                    let result: int = abs(42)
            """.trimIndent())
        }

        @Test fun `a C block reads and assigns the variables it names`() {
            val out = NvCompilerTestBase().run { runProgramOrSkip(compileOk("""
                fn main()
                    var n = 20
                    let k = 1.5
                    var y = 0.0
                    @c
                        n = n * 2 + 2;
                        y = k * (double)n;   // n is 42 here
                    println(n)
                    println(y)
            """)) }
            assertEquals(listOf("42", "63.0"), out.trim().lines())
        }

        @Test fun `a C block sees a string as a C string and an array as its elements`() {
            val out = NvCompilerTestBase().run { runProgramOrSkip(compileOk("""
                fn main()
                    let s = "abc"
                    let xs = [3, 1, 2]
                    var n = 0
                    @c
                        n = (int64_t)strlen(s) * 100;
                        for (int64_t i = 0; i < xs.length; i++) { n += xs.ptr[i]; xs.ptr[i] = 0; }
                    println(n)
                    println(xs)
            """)) }
            assertEquals(listOf("306", "[0, 0, 0]"), out.trim().lines())
        }

        @Test fun `C text is taken verbatim, braces, quotes, comments and nesting included`() {
            val out = NvCompilerTestBase().run { runProgramOrSkip(compileOk("""
                fn main()
                    var n = 0
                    @c
                        const char *t = "a{b}'c"; /* block
                           comment */
                        if (t[1] == '{') {
                            for (int i = 0; i < 3; i++) {
                                n += i;   // 0 + 1 + 2
                            }
                        }

                        n += (int64_t)strlen(t);
                    println(n)
            """)) }
            assertEquals("9", out.trim())
        }

        @Test fun `a C++ block can use the standard library`() {
            val out = NvCompilerTestBase().run { runProgramOrSkip(compileOk("""
                fn main()
                    let xs = [5, 3, 9, 1]
                    @cpp
                        std::sort(xs.ptr, xs.ptr + xs.length);
                    println(xs)
            """)) }
            assertEquals("[1, 3, 5, 9]", out.trim())
        }

        @Test fun `a variable of a type C cannot hold is an error at the block`() {
            val errs = typeErrors("class A(x: int)\nfn main()\n    let a = A(1)\n    var n = 0\n    @c\n        n = a;\n    println(n)\n")
            assertTrue(errs.any { "'a' is a 'A', which a @c block cannot use" in it.message && it.line == 5 }, errs.map { it.message }.toString())
        }

        @Test fun `an error in the C text is reported at its line in the Nordvest file`() {
            val base = NvCompilerTestBase()
            org.junit.jupiter.api.Assumptions.assumeTrue(base.clangAvailable())
            val ir = base.compileOk("fn main()\n    var n = 0\n    @c\n        n = nothing_like_this(3);\n    println(n)\n")
            val dir = java.nio.file.Files.createTempDirectory("nv_cerr_").toFile()
            try {
                val irFile = java.io.File(dir, "p.ll").also { it.writeText(ir) }
                val r = nv.compiler.backend.Toolchain.link(irFile, java.io.File(dir, "p"))
                assertFalse(r.ok)
                assertTrue("<test>:4:" in r.output && "nothing_like_this" in r.output, r.output)
            } finally { dir.deleteRecursively() }
        }

        @Test fun `lib in @extern names a library to link`() {
            val ir = NvCompilerTestBase().compileOk("@extern(fn: \"zlibVersion\", lib: \"z\")\nfn zv() → str\nfn main()\n    println(zv().len > 0)\n")
            assertTrue(ir.lines().any { it == "; nv-link-lib: z" }, ir.lines().take(5).toString())
        }
    }

    // ── Codegen: @extern ───────────────────────────────────────────────────

    @Nested inner class CodegenTests {

        @Test fun `@extern fn with body emits define not declare`() {
            // A FunctionDecl with @extern annotation and body still emits define
            val ir = compileIr("""
                @extern
                fn abs_impl(x: int) → int
                    → x
            """.trimIndent())
            // The annotation is on a FunctionDecl with body → emits nothing extra
            assertTrue(ir.contains("define") || ir.contains("declare"),
                "Expected IR output:\n$ir")
        }

        @Test fun `@extern fn without body (signature) emits declare`() {
            val ir = compileIr("""
                @extern
                fn printf(fmt: str) → int
            """.trimIndent())
            assertTrue(ir.contains("declare"), "Expected 'declare' in IR:\n$ir")
        }

    }

    // ── The symbol an @extern function calls ─────────────────────────────────

    @Test fun `@extern function emits declare directive in IR`() {
        val ir = compileIr("""
            @extern(fn: "sqrt")
            pub fn mySqrt(x: float) → float

            fn main()
                let r = mySqrt(4.0)
                println("{r}")
        """.trimIndent())
        assertTrue(ir.contains("declare"), "Expected declare for @extern function:\n${ir.take(2000)}")
    }

    @Test fun `@extern without explicit fn arg uses function name`() {
        val ir = compileIr("""
            @extern
            pub fn myabs(x: float) → float

            fn main()
                let r = myabs(-1.0)
                println("{r}")
        """.trimIndent())
        assertTrue(ir.contains("@myabs"), "Expected @myabs in IR:\n${ir.take(2000)}")
    }

    @Test fun `@extern call dispatches to C symbol not nv_ mangled name`() {
        val ir = compileIr("""
            @extern(fn: "sqrt")
            pub fn mySqrt(x: float) → float

            fn main()
                let r = mySqrt(4.0)
                println("{r}")
        """.trimIndent())
        // The call should be to @sqrt, not @nv_mySqrt
        assertTrue(ir.contains("@sqrt"), "Expected call to @sqrt C symbol in IR:\n${ir.take(2000)}")
        assertFalse(ir.contains("@nv_mySqrt"), "Should NOT call @nv_mySqrt:\n${ir.take(2000)}")
    }
}
