package nv.tests

import nv.compiler.Compiler
import nv.compiler.parser.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

/** `spawn`, `parallel`, `par`, channels and `select`: how they parse, what types they have, what they print. */
class ConcurrencyTest : NvCompilerTestBase() {

    private fun firstStmt(body: String): Stmt =
        (parse("fn t()\n" + body.trimEnd().lines().joinToString("\n") { "    $it" } + "\n").declarations.first() as FunctionDecl).body.first()

    @Nested
    inner class Parsing {
        @Test fun `spawn of a call is an expression`() {
            val s = firstStmt("let f = spawn compute(42)") as LetStmt
            assertTrue(s.initializer is SpawnExpr)
        }

        @Test fun `spawn of a call as a statement`() {
            assertTrue(firstStmt("spawn compute()") is SpawnStmt)
        }

        @Test fun `spawn with an indented block as a statement`() {
            val s = firstStmt("spawn [copy n]\n    println(n)") as SpawnBlockStmt
            assertEquals(listOf("n"), s.captureList.map { it.name })
            assertTrue(s.captureList.single().isCopy)
            assertEquals(1, s.body.size)
        }

        @Test fun `parallel block holds its statements`() {
            val s = firstStmt("parallel\n    spawn a()\n    spawn b()") as ParallelStmt
            assertEquals(2, s.body.size)
        }

        @Test fun `select with a default arm`() {
            val s = firstStmt("select\n    default:\n        println(\"hi\")") as SelectStmt
            assertTrue(s.arms.any { it is DefaultSelectArm })
        }

        @Test fun `spawn prints as SpawnExpr in the syntax tree`() {
            val s = firstStmt("let f = spawn compute()") as LetStmt
            assertTrue(AstPrinter.printInline(s.initializer!!).startsWith("(SpawnExpr"))
        }
    }

    /** `async`, `await` and `go` were replaced by `spawn` and `Task.wait()`; they are ordinary names now. */
    @Nested
    inner class RetiredSyntax {
        @Test fun `async fn is rejected`() {
            assertTrue(compileErrors("async fn work() → int\n    → 1\n").isNotEmpty())
        }

        @Test fun `await of a task is rejected`() {
            assertTrue(compileErrors("fn one() → int\n    → 1\nfn main()\n    let t = spawn one()\n    println(await t)\n").isNotEmpty())
        }

        @Test fun `go statement is rejected`() {
            assertTrue(compileErrors("fn work()\n    println(1)\nfn main()\n    go work()\n").isNotEmpty())
        }

        @Test fun `await and async can be used as names`() {
            val out = runProgramOrSkip(compileOk("fn main()\n    let await = 2\n    let async = 3\n    let go = 4\n    println(await * async * go)\n"))
            assertEquals("24", out.trim())
        }
    }

    @Nested
    inner class Types {
        private fun typesOf(src: String) = Compiler.analyze(src, "<test>").also { assertEquals(emptyList<Any>(), it.errors) }.types.map { it.type }

        @Test fun `spawn of a function returning int is a Task of int`() {
            val types = typesOf("fn compute() → int\n    → 42\nfn main()\n    let f = spawn compute()\n    println(f.wait())\n")
            assertTrue("Task<int>" in types, types.toString())
        }

        @Test fun `receive gives a nullable element`() {
            val types = typesOf("fn main()\n    let ch = Channel<str>(1)\n    ch.send(\"a\")\n    let v = ch.receive()\n    println(v ?? \"none\")\n")
            assertTrue("Channel<str>" in types, types.toString())
            assertTrue("str?" in types, types.toString())
        }

        @Test fun `waiting on something that is not a task is an error`() {
            assertTrue(compileErrors("fn main()\n    let n = 3\n    println(n.wait())\n").isNotEmpty())
        }
    }

    @Nested
    inner class Behaviour {
        @Test fun `tasks return their results`() {
            val out = runProgramOrSkip(compileOk("""
                fn square(n: int) → int
                    → n * n
                fn main()
                    let a = spawn square(6)
                    let b = spawn square(7)
                    println(a.wait() + b.wait())
            """.trimIndent()))
            assertEquals("85", out.trim())
        }

        @Test fun `a spawned block cannot capture a var without copy`() {
            val errs = compileErrors("fn main()\n    var n = 1\n    let t = spawn\n        → n + 1\n    println(t.wait())\n")
            assertTrue(errs.any { "copy n" in it }, errs.toString())
        }

        @Test fun `parallel waits for every task spawned inside it`() {
            val out = runProgramOrSkip(compileOk("""
                fn work(ch: Channel<int>, n: int)
                    ch.send(n * 10)
                fn main()
                    let ch = Channel<int>(4)
                    parallel
                        spawn work(ch, 1)
                        spawn work(ch, 2)
                        spawn work(ch, 3)
                    var sum = 0
                    for i in [1, 3]
                        sum += ch.receive() ?? 0
                    println(sum)
            """.trimIndent()))
            assertEquals("60", out.trim())
        }

        @Test fun `par sums the same as the sequential form`() {
            val out = runProgramOrSkip(compileOk("""
                fn main()
                    let xs = [i for i in [1, 200]]
                    println(∑ x ∈ xs par: x * x)
                    println(∑ x ∈ xs: x * x)
            """.trimIndent()))
            assertEquals(listOf("2686700", "2686700"), out.trim().lines())
        }

        @Test fun `a for loop over a channel ends when it is closed`() {
            val out = runProgramOrSkip(compileOk("""
                fn producer(ch: Channel<int>)
                    for i in [1, 3]
                        ch.send(i)
                    ch.close()
                fn main()
                    let ch = Channel<int>(1)
                    spawn producer(ch)
                    for v in ch
                        println(v)
                    println("done")
            """.trimIndent()))
            assertEquals(listOf("1", "2", "3", "done"), out.trim().lines())
        }

        @Test fun `select takes the timeout when nothing arrives`() {
            val out = runProgramOrSkip(compileOk("""
                fn main()
                    let ch = Channel<int>(1)
                    select
                        v from ch:
                            println(v)
                        after 20ms:
                            println("timeout")
            """.trimIndent()))
            assertEquals("timeout", out.trim())
        }
    }
}
