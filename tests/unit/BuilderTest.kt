package nv.tests

import nv.compiler.lexer.Lexer
import nv.compiler.parser.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test

/**
 * Tests for the @builder annotation and BuilderCallExpr.
 *
 *  - Parser tests:     verify that `TypeName.build INDENT field = val DEDENT` produces a BuilderCallExpr.
 *  - Type-check tests: verify field validation and missing-required-field errors.
 *  - IR structure:     verify the constructor call is emitted correctly.
 *  - Integration:      compile + run with clang and check stdout.
 */
class BuilderTest : NvCompilerTestBase() {

    // ── Parser tests ──────────────────────────────────────────────────────────

    @Test fun `@builder annotation parsed on class`() {
        val file = parse("""
            module test
            @builder
            class Request(url: str, method: str = "GET")
        """)
        val cls = file.declarations.filterIsInstance<ClassDecl>().first()
        assertTrue(cls.annotations.any { it.name == "builder" }, "Expected @builder annotation")
    }

    @Test fun `TypeName dot build with indented block produces BuilderCallExpr`() {
        val file = parse("""
            module test
            fn main()
                let req = Request.build
                    url = "https://example.com"
                    method = "POST"
        """)
        val fn = file.declarations.filterIsInstance<FunctionDecl>().first()
        val letStmt = fn.body.filterIsInstance<LetStmt>().first()
        assertTrue(letStmt.initializer is BuilderCallExpr,
            "Expected BuilderCallExpr but got ${letStmt.initializer?.javaClass?.simpleName}")
    }

    @Test fun `BuilderCallExpr captures type name and assignments`() {
        val file = parse("""
            module test
            fn main()
                let req = Request.build
                    url = "https://example.com"
                    method = "POST"
        """)
        val fn = file.declarations.filterIsInstance<FunctionDecl>().first()
        val letStmt = fn.body.filterIsInstance<LetStmt>().first()
        val builder = letStmt.initializer as BuilderCallExpr
        assertEquals("Request", builder.typeName)
        assertEquals(2, builder.assignments.size)
        assertEquals("url", builder.assignments[0].first)
        assertEquals("method", builder.assignments[1].first)
    }

    @Test fun `BuilderCallExpr with single field`() {
        val file = parse("""
            module test
            fn main()
                let p = Point.build
                    x = 1
        """)
        val fn = file.declarations.filterIsInstance<FunctionDecl>().first()
        val letStmt = fn.body.filterIsInstance<LetStmt>().first()
        val builder = letStmt.initializer as BuilderCallExpr
        assertEquals("Point", builder.typeName)
        assertEquals(1, builder.assignments.size)
        assertEquals("x", builder.assignments[0].first)
    }

    @Test fun `dot build without indent block is plain member access`() {
        val file = parse("""
            module test
            fn main()
                let x = Foo.build
        """)
        val fn = file.declarations.filterIsInstance<FunctionDecl>().first()
        val letStmt = fn.body.filterIsInstance<LetStmt>().first()
        // Without an indented block, .build is a regular MemberAccessExpr
        assertTrue(letStmt.initializer is MemberAccessExpr,
            "Expected MemberAccessExpr for plain .build without indent block")
    }

    // ── AstPrinter tests ──────────────────────────────────────────────────────

    @Test fun `AstPrinter renders BuilderCallExpr`() {
        val file = parse("""
            module test
            fn main()
                let req = Request.build
                    url = "https://example.com"
        """)
        val printed = AstPrinter.print(file)
        assertTrue(printed.contains("BuilderCall"), "AstPrinter should output BuilderCall")
        assertTrue(printed.contains("Request"), "AstPrinter should include type name")
    }

    // ── Type-check tests ──────────────────────────────────────────────────────

    @Test fun `@builder class takes defaults for omitted fields`() {
        val ir = compileOk("""
            module test
            @builder
            class Request(url: str, method: str = "GET")
            fn main()
                let req = Request.build
                    url = "https://example.com"
                println(req.url)
                println(req.method)
        """.trimIndent())
        assertEquals("https://example.com\nGET", runProgramOrSkip(ir))
    }

    @Test fun `@builder struct takes defaults for omitted fields`() {
        val ir = compileOk("""
            module test
            @builder
            struct Point(x: int, y: int = 0)
            fn main()
                let p = Point.build
                    x = 10
                println(p.x)
                println(p.y)
        """.trimIndent())
        assertEquals("10\n0", runProgramOrSkip(ir))
    }

    @Test fun `missing required field emits error`() {
        val errs = compileErrors("""
            module test
            @builder
            class Request(url: str, method: str = "GET")
            fn main()
                let req = Request.build
                    method = "POST"
        """)
        assertTrue(errs.any { "url" in it },
            "Expected missing-field error for 'url' but got: $errs")
    }

    @Test fun `unknown field emits error`() {
        val errs = compileErrors("""
            module test
            @builder
            class Request(url: str)
            fn main()
                let req = Request.build
                    url    = "https://example.com"
                    typo   = "oops"
        """)
        assertTrue(errs.any { "typo" in it },
            "Expected error mentioning unknown field 'typo' but got: $errs")
    }

    @Test fun `all required fields provided — no error`() {
        val ir = compileOk("""
            module test
            @builder
            class Request(url: str, method: str)
            fn main()
                let req = Request.build
                    url    = "https://example.com"
                    method = "POST"
                println("ok")
        """)
        assertNotNull(ir)
    }

    // ── IR structure tests ────────────────────────────────────────────────────

    @Test fun `builder block overrides a default`() {
        val ir = compileOk("""
            module test
            @builder
            class Request(url: str, method: str = "GET")
            fn main()
                let req = Request.build
                    url = "https://example.com"
                    method = "POST"
                println(req.method)
        """.trimIndent())
        assertEquals("POST", runProgramOrSkip(ir))
    }

    @Test fun `builder with only defaults fills all fields`() {
        val ir = compileOk("""
            module test
            @builder
            class Config(host: str = "localhost", port: int = 8080)
            fn main()
                let cfg = Config.build
                    host = "example.com"
                println(cfg.host)
                println(cfg.port)
        """.trimIndent())
        assertEquals("example.com\n8080", runProgramOrSkip(ir))
    }

    @Test fun `builder on struct sets every field`() {
        val ir = compileOk("""
            module test
            @builder
            struct Vec2(x: float, y: float)
            fn main()
                let v = Vec2.build
                    y = 2.0
                    x = 1.0
                println(v.x)
                println(v.y)
        """.trimIndent())
        assertEquals("1.0\n2.0", runProgramOrSkip(ir))
    }

    // ── Integration tests (require clang) ────────────────────────────────────

    @Test fun `builder produces correct value — class`() {
        assumeTrue(clangAvailable(), "clang not available")
        val ir = compileOk("""
            module test
            @builder
            class Request(url: str, method: str = "GET")
            fn main()
                let req = Request.build
                    url = "https://example.com"
                println(req.url)
                println(req.method)
        """)
        val out = runProgram(ir)
        assertEquals("https://example.com\nGET", out)
    }

    @Test fun `builder produces correct value — override default`() {
        assumeTrue(clangAvailable(), "clang not available")
        val ir = compileOk("""
            module test
            @builder
            class Request(url: str, method: str = "GET")
            fn main()
                let req = Request.build
                    url    = "https://example.com"
                    method = "POST"
                println(req.url)
                println(req.method)
        """)
        val out = runProgram(ir)
        assertEquals("https://example.com\nPOST", out)
    }

    @Test fun `builder produces correct value — struct`() {
        assumeTrue(clangAvailable(), "clang not available")
        val ir = compileOk("""
            module test
            @builder
            struct Point(x: int, y: int = 0)
            fn main()
                let p = Point.build
                    x = 42
                println(p.x)
                println(p.y)
        """)
        val out = runProgram(ir)
        assertEquals("42\n0", out)
    }
}
