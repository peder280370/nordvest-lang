package nv.tests

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Programs the compiler must reject, with the message a user sees.
 * The programs that must run are in tests/conformance.
 */
class CompileErrorTest : NvCompilerTestBase() {

    private fun rejects(fragment: String, src: String) {
        val errors = compileErrors(src)
        assertTrue(errors.any { it.contains(fragment) }, "expected an error containing '$fragment', got: $errors")
    }

    // ── modules ────────────────────────────────────────────────────────────

    @Test fun `two top-level lets that each read the other`() = rejects("each need the other to be set first", """
        let a = b + 1
        let b = double()

        fn double() → int
            → a * 2

        fn main()
            println(a + b)
    """)

    @Test fun `a top-level let that reads itself through a function`() = rejects("reads 'cache' itself", """
        let cache: [int] = filled()

        fn filled() → [int]
            → cache + [1]

        fn main()
            println(cache)
    """)

    @Test fun `importing a library module that has no implementation`() = rejects("std.unicode is not available yet", """
        import std.unicode

        fn main()
            println(1)
    """)

    @Test fun `importing a module that does not exist`() = rejects("cannot find module 'nosuch.thing'", """
        import nosuch.thing

        fn main()
            println(1)
    """)

    // ── match ──────────────────────────────────────────────────────────────

    @Test fun `match on a sealed class that misses a variant`() = rejects("non-exhaustive match; missing cases: Rect", """
        sealed class Shape
            Circle(r: float)
            Rect(w: float, h: float)

        fn area(s: Shape) → float
            match s
                Circle(r): → 3.0 * r * r

        fn main()
            println(area(Circle(1.0)))
    """)

    @Test fun `match on a nullable that misses nil`() = rejects("non-exhaustive match", """
        fn show(x: int?) → str
            match x
                1: → "one"

        fn main()
            println(show(1))
    """)

    // ── concurrency ────────────────────────────────────────────────────────

    @Test fun `a spawned block may not capture a var`() = rejects("copy count", """
        fn main()
            var count = 0
            let t = spawn
                → count + 1
            println(t.wait())
    """)

    @Test fun `a par loop cannot have a label`() = rejects("par loop cannot have a label", """
        fn main()
            @outer for x in [1, 2, 3] par
                println(x)
    """)

    // ── unsafe, pointers and vectors ───────────────────────────────────────

    @Test fun `reading through a pointer outside unsafe`() = rejects("only allowed inside an unsafe block", """
        fn peek(p: ptr<int>) → int
            → p[0]

        fn main()
            println(1)
    """)

    @Test fun `pointer arithmetic outside unsafe`() = rejects("pointer arithmetic is only allowed inside an unsafe block", """
        fn next(p: ptr<int>) → ptr<int>
            → p + 1

        fn main()
            println(1)
    """)

    @Test fun `a pointer to a managed type`() = rejects("ptr<…> points at", """
        fn f(p: ptr<str>)
            println(1)

        fn main()
            println(1)
    """)

    @Test fun `a vector of the wrong width`() = rejects("f64x4 takes 1 or 4 values", """
        fn main()
            let v = f64x4(1.0, 2.0)
            println(v.sum())
    """)

    @Test fun `a vector stored in an array`() = rejects("SIMD vector lives in registers", """
        fn main()
            let v = f64x2(1.0, 2.0)
            let xs = [v]
            println(1)
    """)

    @Test fun `integer vectors have no division`() = rejects("integer lanes have no SIMD division", """
        fn main()
            let v = i64x2(4, 8) / i64x2(2)
            println(v.sum())
    """)

    // ── functions ──────────────────────────────────────────────────────────

    @Test fun `a function that can end without returning its value`() = rejects("'bump' returns 'int', but its body can end without returning a value", """
        class Counter(start: int)
            var count: int = 0
            fn bump() → int
                count = count + 1
        fn main()
            println(Counter(0).bump())
    """)

    @Test fun `a branch that does not return`() = rejects("can end without returning a value", """
        fn sign(n: int) → int
            if n > 0
                → 1
            else if n < 0
                → -1
        fn main()
            println(sign(3))
    """)

    @Test fun `returning on every branch, from a loop that never ends, or by panicking is enough`() {
        val out = runProgramOrSkip(compileOk("""
            fn sign(n: int) → int
                if n > 0
                    → 1
                else
                    → -1
            fn firstOver(limit: int) → int
                var i = 0
                while true
                    i += 7
                    if i > limit
                        → i
            fn must(n: int?) → int
                if let v = n
                    → v
                panic("nothing")
            fn main()
                println(sign(-4) + firstOver(20) + must(3))
        """))
        assertEquals("23", out.trim())
    }

    @Test fun `a loop with a break can fall out of the function`() = rejects("can end without returning a value", """
        fn find(xs: [int]) → int
            while true
                if xs.len > 0
                    break
                → 0
        fn main()
            println(find([1]))
    """)

    @Test fun `unwrapping a value that is never nil`() = rejects("'!' unwraps a nullable or a Result, but this is 'int'", """
        fn f(x: int) → int
            → x!
        fn main()
            println(f(1))
    """)

    @Test fun `two parameters with one name`() = rejects("'f' has two parameters named 'x'", """
        fn f(x: int, x: int) → int
            → x
    """)

    @Test fun `a body field that repeats a constructor parameter`() = rejects("'P' already has a field named 'x'", """
        class P(x: int)
            var x: int = 0
    """)

    // ── whole programs ─────────────────────────────────────────────────────

    @Test fun `a program with no main still type-checks its functions`() = rejects("undefined name 'missing'", """
        fn helper() → int
            → missing + 1
    """)

    @Test fun `a function without pub cannot be called from another file`() {
        val dir = java.nio.file.Files.createTempDirectory("nv_modules_").toFile()
        try {
            java.io.File(dir, "util.nv").writeText("module util\n\npub fn shown() → int\n    → hidden() + 1\n\nfn hidden() → int\n    → 1\n")
            val main = java.io.File(dir, "main.nv")
            fun errorsOf(body: String): List<String> {
                main.writeText("import util\n\nfn main()\n    println($body)\n")
                val r = nv.compiler.Compiler.compile(main.readText(), main.path)
                return (r as? nv.compiler.CompileResult.Failure)?.errors?.map { it.message } ?: emptyList()
            }
            assertTrue(errorsOf("shown()").isEmpty(), "a pub function is callable")
            assertTrue(errorsOf("hidden()").any { it.contains("'hidden' is private to util.nv") }, "a private one is not")
        } finally { dir.deleteRecursively() }
    }

    /** Compiles main.nv next to util.nv (and sub/deep.nv) and returns the error messages. */
    private fun twoFiles(util: String, main: String, deep: String? = null): List<String> {
        val dir = java.nio.file.Files.createTempDirectory("nv_visibility_").toFile()
        try {
            java.io.File(dir, "util.nv").writeText(util.trimIndent() + "\n")
            if (deep != null) { java.io.File(dir, "sub").mkdir(); java.io.File(dir, "sub/deep.nv").writeText(deep.trimIndent() + "\n") }
            val m = java.io.File(dir, "main.nv").also { it.writeText(main.trimIndent() + "\n") }
            val r = nv.compiler.Compiler.compile(m.readText(), m.path)
            return (r as? nv.compiler.CompileResult.Failure)?.errors?.map { it.message } ?: emptyList()
        } finally { dir.deleteRecursively() }
    }

    private val shapes = """
        module util
        pub class Box(pub width: int, depth: int)
            pub var label: str = "box"
            var secret: int = 7
            pub fn volume() → int
                → width * depth * hidden()
            fn hidden() → int
                → secret
        class Crate(size: int)
        pub(pkg) fn packed() → int
            → 3
    """

    @Test fun `pub types, fields and methods are usable from another file`() {
        val errs = twoFiles(shapes, """
            import util
            fn main()
                let b = Box(2, 3)
                b.label = "big"
                println(b.width + b.volume() + packed())
        """)
        assertEquals(emptyList<String>(), errs)
    }

    @Test fun `a type without pub cannot be used from another file`() {
        val errs = twoFiles(shapes, "import util\nfn main()\n    let c = Crate(1)\n    println(1)\n")
        assertTrue(errs.any { "'Crate' is private to util.nv" in it }, errs.toString())
        val errs2 = twoFiles(shapes, "import util\nfn take(c: Crate) → int\n    → 1\nfn main()\n    println(1)\n")
        assertTrue(errs2.any { "'Crate' is private to util.nv" in it }, errs2.toString())
    }

    @Test fun `a field without pub cannot be read or written from another file`() {
        val read = twoFiles(shapes, "import util\nfn main()\n    println(Box(2, 3).depth)\n")
        assertTrue(read.any { "'depth' is private to util.nv" in it }, read.toString())
        val write = twoFiles(shapes, "import util\nfn main()\n    let b = Box(2, 3)\n    b.secret = 1\n")
        assertTrue(write.any { "'secret' is private to util.nv" in it }, write.toString())
    }

    @Test fun `a method without pub cannot be called from another file`() {
        val errs = twoFiles(shapes, "import util\nfn main()\n    println(Box(2, 3).hidden())\n")
        assertTrue(errs.any { "'hidden' is private to util.nv" in it }, errs.toString())
    }

    @Test fun `pub(pkg) reaches the files of its directory and no further`() {
        val deep = "module sub.deep\npub(pkg) fn inner() → int\n    → 1\npub fn outer() → int\n    → inner() + 1\n"
        assertEquals(emptyList<String>(), twoFiles(shapes, "import sub.deep\nfn main()\n    println(outer())\n", deep))
        val errs = twoFiles(shapes, "import sub.deep\nfn main()\n    println(inner())\n", deep)
        assertTrue(errs.any { "'inner' is visible only inside its package" in it }, errs.toString())
    }

    @Test fun `override must replace something, and replacing needs override`() {
        val base = "class Base(n: int)\n    fn who() → str\n        → \"base\"\n"
        rejects("'who' replaces the method of 'Base'; write `override fn who`", base + "class D(n: int) : Base\n    fn who() → str\n        → \"d\"\n")
        rejects("'whom' is marked override, but no superclass or interface of 'D' has a method of that name",
            base + "class D(n: int) : Base\n    override fn whom() → str\n        → \"d\"\n")
        assertEquals(emptyList<String>(), compileErrors(base + "class D(n: int) : Base\n    override fn who() → str\n        → \"d\"\n"))
    }

    @Test fun `a SIMD vector stored in an array is reported at its line`() {
        val r = nv.compiler.Compiler.compile("fn main()\n    let v = f64x2(1.0, 2.0)\n    let xs = [v]\n    println(xs.len)\n", "<test>")
        val e = (r as nv.compiler.CompileResult.Failure).errors.first { "SIMD vector" in it.message }
        assertEquals(3, e.line)
    }
}
