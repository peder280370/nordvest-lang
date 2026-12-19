package nv.tests

import nv.compiler.Compiler
import nv.compiler.backend.detectHostArch
import nv.compiler.lexer.Lexer
import nv.compiler.parser.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

/** Phase 2.2: inline assembly (@asm) and raw bytes (@bytes) feature tests. */
class AsmTest {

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

    private fun compileIr(src: String, targetArch: String): String {
        val result = Compiler.compile(src, "<test>", targetArch)
        return when (result) {
            is nv.compiler.CompileResult.IrSuccess -> result.llvmIr
            is nv.compiler.CompileResult.Failure   -> fail("Compile failed: ${result.errors.first().message}")
            else -> fail("Unexpected result: $result")
        }
    }

    // ── Parser: @asm[arch] ─────────────────────────────────────────────────

    @Nested inner class ParserAsmTests {

        @Test fun `parse basic @asm arm64 block`() {
            val stmt = parseStmt("@asm[arm64]\n        \"nop\"\n")
            assertTrue(stmt is AsmStmt, "Expected AsmStmt, got ${stmt::class.simpleName}")
            stmt as AsmStmt
            assertEquals("arm64", stmt.arch)
            assertTrue(stmt.features.isEmpty())
            assertEquals(listOf("nop"), stmt.instructions)
            assertTrue(stmt.clobbers.isEmpty())
        }

        @Test fun `parse @asm x86_64 block`() {
            val stmt = parseStmt("@asm[x86_64]\n        \"nop\"\n")
            stmt as AsmStmt
            assertEquals("x86_64", stmt.arch)
            assertEquals(listOf("nop"), stmt.instructions)
        }

        @Test fun `parse @asm with feature flag`() {
            val stmt = parseStmt("@asm[x86_64, avx2]\n        \"vpaddq %ymm0, %ymm1, %ymm0\"\n")
            stmt as AsmStmt
            assertEquals("x86_64", stmt.arch)
            assertEquals(listOf("avx2"), stmt.features)
            assertEquals(listOf("vpaddq %ymm0, %ymm1, %ymm0"), stmt.instructions)
        }

        @Test fun `parse @asm with multiple features`() {
            val stmt = parseStmt("@asm[x86_64, avx2, bmi2]\n        \"nop\"\n")
            stmt as AsmStmt
            assertEquals(listOf("avx2", "bmi2"), stmt.features)
        }

        @Test fun `parse @asm with multiple instructions`() {
            val stmt = parseStmt("""
                @asm[arm64]
                        "mov x0, #1"
                        "mov x1, #2"
                        "add x0, x0, x1"
            """.trimIndent() + "\n")
            stmt as AsmStmt
            assertEquals(listOf("mov x0, #1", "mov x1, #2", "add x0, x0, x1"), stmt.instructions)
        }

        @Test fun `parse @asm with clobbers`() {
            val stmt = parseStmt("""
                @asm[x86_64]
                        "cpuid"
                        clobbers: ["rbx", "rcx", "rdx"]
            """.trimIndent() + "\n")
            stmt as AsmStmt
            assertEquals(listOf("cpuid"), stmt.instructions)
            assertEquals(listOf("rbx", "rcx", "rdx"), stmt.clobbers)
        }

        @Test fun `@asm in function with fallback body parses both`() {
            val src = """
                fn nop() → int
                    @asm[arm64]
                        "nop"
                    → 0
            """.trimIndent()
            val file = parseOk(src)
            val fn = file.declarations.first() as FunctionDecl
            assertEquals(2, fn.body.size)
            assertTrue(fn.body[0] is AsmStmt)
            assertTrue(fn.body[1] is ReturnStmt)
        }

        @Test fun `multiple @asm blocks for different arches`() {
            val src = """
                fn nop() → unit
                    @asm[arm64]
                        "nop"
                    @asm[x86_64]
                        "nop"
            """.trimIndent()
            val file = parseOk(src)
            val fn = file.declarations.first() as FunctionDecl
            assertEquals(2, fn.body.size)
            assertEquals("arm64",  (fn.body[0] as AsmStmt).arch)
            assertEquals("x86_64", (fn.body[1] as AsmStmt).arch)
        }
    }

    // ── Parser: @bytes[arch] ───────────────────────────────────────────────

    @Nested inner class ParserBytesTests {

        @Test fun `parse basic @bytes block`() {
            val stmt = parseStmt("@bytes[x86_64]\n        0x90\n")
            assertTrue(stmt is BytesStmt)
            stmt as BytesStmt
            assertEquals("x86_64", stmt.arch)
            assertEquals(listOf(0x90), stmt.bytes)
        }

        @Test fun `parse @bytes with multiple bytes on one line`() {
            val stmt = parseStmt("@bytes[x86_64]\n        0x90, 0x90, 0x90\n")
            stmt as BytesStmt
            assertEquals(listOf(0x90, 0x90, 0x90), stmt.bytes)
        }

        @Test fun `parse @bytes arm64`() {
            val stmt = parseStmt("@bytes[arm64]\n        0x1f, 0x20, 0x03, 0xd5\n")
            stmt as BytesStmt
            assertEquals("arm64", stmt.arch)
            assertEquals(listOf(0x1f, 0x20, 0x03, 0xd5), stmt.bytes)
        }
    }

    // ── AstPrinter ──────────────────────────────────────────────────────────

    @Nested inner class AstPrinterTests {

        @Test fun `AstPrinter prints AsmStmt`() {
            val stmt = parseStmt("@asm[arm64]\n        \"nop\"\n")
            val out = AstPrinter.print(stmt)
            assertTrue(out.contains("Asm"), "Expected 'Asm' in: $out")
            assertTrue(out.contains("arm64"), "Expected 'arm64' in: $out")
            assertTrue(out.contains("nop"), "Expected 'nop' in: $out")
        }

        @Test fun `AstPrinter prints AsmStmt with features`() {
            val stmt = parseStmt("@asm[x86_64, avx2]\n        \"nop\"\n")
            val out = AstPrinter.print(stmt)
            assertTrue(out.contains("features=[avx2]"), "Expected features=[avx2] in: $out")
        }

        @Test fun `AstPrinter prints AsmStmt with clobbers`() {
            val stmt = parseStmt("@asm[x86_64]\n        \"cpuid\"\n        clobbers: [\"rbx\"]\n")
            val out = AstPrinter.print(stmt)
            assertTrue(out.contains("clobbers=[rbx]"), "Expected clobbers=[rbx] in: $out")
        }

        @Test fun `AstPrinter prints BytesStmt`() {
            val stmt = parseStmt("@bytes[x86_64]\n        0x90\n")
            val out = AstPrinter.print(stmt)
            assertTrue(out.contains("Bytes"), "Expected 'Bytes' in: $out")
            assertTrue(out.contains("x86_64"), "Expected 'x86_64' in: $out")
            assertTrue(out.contains("0x90"), "Expected '0x90' in: $out")
        }
    }

    // ── Type checker ────────────────────────────────────────────────────────

    @Nested inner class TypeCheckerTests {

        @Test fun `asm stmt in function has no type errors`() {
            noErrors("""
                fn nop() → unit
                    @asm[arm64]
                        "nop"
            """.trimIndent())
        }

        @Test fun `asm stmt with fallback has no type errors`() {
            noErrors("""
                fn add(a: int, b: int) → int
                    @asm[arm64]
                        "add x0, x0, x1"
                    → a + b
            """.trimIndent())
        }

        @Test fun `bytes stmt in function has no type errors`() {
            noErrors("""
                fn nop_sled() → unit
                    @bytes[x86_64]
                        0x90, 0x90, 0x90
            """.trimIndent())
        }

        @Test fun `multiple arch-specific asm blocks compile cleanly`() {
            noErrors("""
                fn nop() → unit
                    @asm[arm64]
                        "nop"
                    @asm[x86_64]
                        "nop"
            """.trimIndent())
        }
    }

    // ── Codegen: arch-selection ─────────────────────────────────────────────

    @Nested inner class CodegenTests {

        @Test fun `asm block for matching arch emits inline asm`() {
            val ir = compileIr("""
                fn nop() → unit
                    @asm[arm64]
                        "nop"
            """.trimIndent(), targetArch = "arm64")
            assertTrue(ir.contains("asm sideeffect"), "Expected 'asm sideeffect' in IR:\n$ir")
            assertTrue(ir.contains("nop"), "Expected 'nop' in IR:\n$ir")
        }

        @Test fun `asm block for non-matching arch is skipped`() {
            val ir = compileIr("""
                fn nop() → unit
                    @asm[x86_64]
                        "nop"
            """.trimIndent(), targetArch = "arm64")
            assertFalse(ir.contains("asm sideeffect"), "Expected NO asm in IR for non-matching arch:\n$ir")
        }

        @Test fun `x86_64 asm block is emitted on x86_64 target`() {
            val ir = compileIr("""
                fn nop() → unit
                    @asm[x86_64]
                        "nop"
            """.trimIndent(), targetArch = "x86_64")
            assertTrue(ir.contains("asm sideeffect"), "Expected 'asm sideeffect' in IR:\n$ir")
        }

        @Test fun `multiple instructions are joined in IR`() {
            val ir = compileIr("""
                fn add_tweak() → unit
                    @asm[arm64]
                        "mov x0, #1"
                        "mov x1, #2"
            """.trimIndent(), targetArch = "arm64")
            assertTrue(ir.contains("mov x0, #1"), "Expected first instruction in IR:\n$ir")
            assertTrue(ir.contains("mov x1, #2"), "Expected second instruction in IR:\n$ir")
        }

        @Test fun `clobbers are emitted as LLVM constraint string`() {
            val ir = compileIr("""
                fn do_cpuid() → unit
                    @asm[x86_64]
                        "cpuid"
                        clobbers: ["rbx", "rcx", "rdx"]
            """.trimIndent(), targetArch = "x86_64")
            assertTrue(ir.contains("~{rbx}"), "Expected ~{rbx} in IR:\n$ir")
            assertTrue(ir.contains("~{rcx}"), "Expected ~{rcx} in IR:\n$ir")
        }

        @Test fun `bytes stmt for matching arch emits dot-byte directive`() {
            val ir = compileIr("""
                fn nop_sled() → unit
                    @bytes[x86_64]
                        0x90, 0x90, 0x90
            """.trimIndent(), targetArch = "x86_64")
            assertTrue(ir.contains(".byte"), "Expected '.byte' in IR:\n$ir")
            assertTrue(ir.contains("0x90"), "Expected '0x90' in IR:\n$ir")
        }

        @Test fun `bytes stmt for non-matching arch is skipped`() {
            val ir = compileIr("""
                fn nop_sled() → unit
                    @bytes[x86_64]
                        0x90, 0x90, 0x90
            """.trimIndent(), targetArch = "arm64")
            assertFalse(ir.contains(".byte"), "Expected NO .byte in IR for non-matching arch:\n$ir")
        }

        @Test fun `asm fallback body is emitted when arch does not match`() {
            // The pure-Nordvest return stmt should still be emitted regardless
            val ir = compileIr("""
                fn get_val() → int
                    @asm[x86_64]
                        "mov rax, 42"
                    → 42
            """.trimIndent(), targetArch = "arm64")
            // Should have a ret i64 with the constant 42 (or equivalent)
            assertTrue(ir.contains("ret"), "Expected 'ret' in fallback IR:\n$ir")
        }

        @Test fun `detectHostArch returns a non-empty string`() {
            val arch = detectHostArch()
            assertTrue(arch.isNotEmpty(), "detectHostArch() returned empty string")
        }

        @Test fun `compile with default arch succeeds`() {
            val result = Compiler.compile("""
                fn noop() → int
                    → 0
            """.trimIndent(), "<test>")
            assertTrue(result is nv.compiler.CompileResult.IrSuccess)
        }
    }

    // ── Example files ───────────────────────────────────────────────────────

    /**
     * Verifies that the example and golden source files parse and type-check
     * without errors.  Codegen for the class-based example requires Phase 2
     * class emission; the golden test covers end-to-end execution.
     */
    @Nested inner class ExampleFileTests {

        /** Read a file relative to the project root (resolved from the test working dir). */
        private fun readProjectFile(relPath: String): String {
            val projectDir = java.io.File(System.getProperty("projectDir", ".."))
            return projectDir.resolve(relPath).readText()
        }

        @Test fun `examples fast_math parses without errors`() {
            val src = readProjectFile("examples/fast_math.nv")
            val tokens = nv.compiler.lexer.Lexer(src).tokenize()
            val result = Parser(tokens, "examples/fast_math.nv").parse()
            assertFalse(result is ParseResult.Failure,
                "Expected parse success but got errors")
        }

        @Test fun `examples fast_math typechecks without errors`() {
            val src = readProjectFile("examples/fast_math.nv")
            val errs = typeErrors(src)
            assertTrue(errs.isEmpty(),
                "Expected no type errors but got: ${errs.map { it.message }}")
        }

        @Test fun `golden asm source parses without errors`() {
            val src = readProjectFile("tests/golden/asm/asm.nv")
            val tokens = nv.compiler.lexer.Lexer(src).tokenize()
            val result = Parser(tokens, "tests/golden/asm/asm.nv").parse()
            assertFalse(result is ParseResult.Failure,
                "Expected parse success but got errors")
        }

        @Test fun `golden asm source typechecks without errors`() {
            val src = readProjectFile("tests/golden/asm/asm.nv")
            val errs = typeErrors(src)
            assertTrue(errs.isEmpty(),
                "Expected no type errors but got: ${errs.map { it.message }}")
        }

        @Test fun `golden asm source compiles to IR on host arch`() {
            val src = readProjectFile("tests/golden/asm/asm.nv")
            val result = Compiler.compile(src, "tests/golden/asm/asm.nv")
            assertTrue(result is nv.compiler.CompileResult.IrSuccess,
                "Expected IrSuccess but got: $result")
            val ir = (result as nv.compiler.CompileResult.IrSuccess).llvmIr
            assertTrue(ir.contains("asm sideeffect"),
                "Expected 'asm sideeffect' in IR for host arch")
        }
    }

    // ── Operands, results and clobbers ─────────────────────────────────────

    @Nested inner class OperandTests {

        private val operands = """
            fn addMul(a: int, b: int, c: int) → int
                @asm[arm64]
                    "madd {ret}, {a}, {b}, {c}"
                @asm[x86_64]
                    "mov {a}, {ret}"
                    "imul {b}, {ret}"
                    "add {c}, {ret}"
                    clobbers: ["cc"]
                → -1

            fn half(x: float) → float
                let two = 2.0
                @asm[arm64]
                    "fdiv {ret:d}, {x:d}, {two:d}"
                @asm[x86_64]
                    "movapd {x}, {ret}"
                    "divsd {two}, {ret}"
                → -1.0

            fn main()
                println(addMul(6, 7, 8))
                println(half(9.0))
        """.trimIndent()

        @Test fun `operands are bound to registers and the result is returned`() {
            val arch = System.getProperty("os.arch")
            val target = when (arch) { "aarch64", "arm64" -> "arm64"; "amd64", "x86_64" -> "x86_64"; else -> null }
            org.junit.jupiter.api.Assumptions.assumeTrue(target != null, "no @asm block for $arch")
            // The Nordvest fallbacks return -1, so this output can only come from the assembly.
            assertEquals("50\n4.5", NvCompilerTestBase().runProgramOrSkip(compileIr(operands, target!!)))
        }

        @Test fun `operand names become positional references with register constraints`() {
            val ir = compileIr(operands, "x86_64")
            assertTrue(ir.contains("asm sideeffect \"mov \$1, \$0\\0Aimul \$2, \$0\\0Aadd \$3, \$0\", \"=&r,r,r,r,~{cc}\""), "integer operands:\n$ir")
            assertTrue(ir.contains("\"=&x,x,x\""), "float operands use vector registers on x86_64:\n$ir")
            val arm = compileIr(operands, "arm64")
            assertTrue(arm.contains("\${0:d}, \${1:d}, \${2:d}") && arm.contains("\"=&w,w,w\""), "float operands on arm64:\n$arm")
        }

        @Test fun `an instruction that is not a string is a parse error`() {
            val result = Compiler.compile("fn f()\n    @asm[arm64]\n        nop\n", "<test>", "arm64")
            val errors = (result as? nv.compiler.CompileResult.Failure)?.errors?.map { it.message } ?: emptyList()
            assertTrue(errors.any { it.contains("instruction in quotes") }, "got: $errors")
        }

        @Test fun `an operand that is not a local variable is an error`() {
            val result = Compiler.compile("fn f() → int\n    @asm[arm64]\n        \"mov {ret}, {nosuch}\"\n    → 0\n", "<test>", "arm64")
            val errors = (result as? nv.compiler.CompileResult.Failure)?.errors?.map { it.message } ?: emptyList()
            assertTrue(errors.any { it.contains("nosuch") }, "got: $errors")
        }
    }

    // ── Debug information ──────────────────────────────────────────────────

    @Nested inner class DebugInfoTests {

        private val program = "fn twice(n: int) → int\n    let m = n * 2\n    → m\n\nfn main()\n    println(twice(21))\n"

        private fun ir(debug: Boolean): String =
            (Compiler.compile(program, "sample.nv", debugInfo = debug) as nv.compiler.CompileResult.IrSuccess).llvmIr

        @Test fun `no debug metadata unless asked for`() {
            assertFalse(ir(false).contains("!dbg"), "plain builds carry no debug information")
        }

        @Test fun `debug build describes functions and lines`() {
            val text = ir(true)
            assertTrue(text.contains("!llvm.dbg.cu"), "compile unit")
            assertTrue(text.contains("!DIFile(filename: \"sample.nv\""), "source file")
            assertTrue(text.contains("!DISubprogram(name: \"twice\"") && text.contains("line: 1,"), "function with its line")
            assertTrue(text.contains("!DILocation(line: 2,") && text.contains("!DILocation(line: 3,"), "statement lines")
        }

        @Test fun `debug build links and runs`() {
            assertEquals("42", NvCompilerTestBase().runProgramOrSkip(ir(true)))
        }
    }
}
