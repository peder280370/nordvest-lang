package nv.tests

import nv.compiler.Compiler
import nv.compiler.CompileResult
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/**
 * `model → T` in a class, and which clauses run where (`--contracts`). What a model does when its
 * contracts hold is in `tests/conformance/contract_model.nv`.
 */
class ModelClauseTest : NvCompilerTestBase() {

    private fun rejects(fragment: String, src: String) {
        val errors = compileErrors(src)
        assertTrue(errors.any { it.contains(fragment) }, "expected an error containing '$fragment', got: $errors")
    }

    private fun ir(src: String, contracts: String): String =
        (Compiler.compile(src, "<test>", contracts = contracts) as CompileResult.IrSuccess).llvmIr

    private val box = """
class Box
    var items: [int] = []
    model → [int]
        → items
    pub fn add(x: int)
        ensures model == old(model) + [x]
        items.push(x)
    pub fn addBroken(x: int)
        ensures model == old(model) + [x]
        items.push(x + 1)
"""

    @Test fun `model stays an ordinary name`() {
        assertEquals("4", runProgramOrSkip(compileOk("fn main()\n    let model = 4\n    print(model)\n")))
    }

    @Test fun `the formatter keeps the model line`() {
        val src = box + "fn main()\n    Box().add(1)\n"
        val lexer = nv.compiler.lexer.Lexer(src)
        val file = (nv.compiler.parser.Parser(lexer.tokenize(), "<test>").parse() as nv.compiler.parser.ParseResult.Success).file
        val out = nv.compiler.format.Formatter().format(file, lexer.comments)
        assertTrue(out.contains("    model → [int]\n        → items\n"), out)
        assertFalse(out.contains("@model") || out.contains("fn model"), out)
        assertEquals("", compileErrors(out).joinToString())
    }

    @Test fun `a model cannot be read by code that runs`() = rejects("'model' says what the object is, for its contracts", box + """
fn main()
    let b = Box()
    print(b.model)
""")

    @Test fun `a model cannot be read in requires`() = rejects("'model' cannot be read in requires", """
class Box
    var items: [int] = []
    model → [int]
        → items
    pub fn first() → int
        requires len(model) > 0
        → items[0]
fn main()
    print(Box().first())
""")

    @Test fun `a model must be pure`() = rejects("the model of 'Box' must be pure, but it prints", """
class Box
    var items: [int] = []
    model → [int]
        print("looked")
        → items
    pub fn add(x: int)
        ensures len(model) == len(old(model)) + 1
        items.push(x)
fn main()
    Box().add(1)
""")

    @Test fun `contracts none runs no clause`() {
        val src = box + "fn main()\n    let b = Box()\n    b.addBroken(1)\n    print(\"done\")\n"
        assertEquals("done", runProgramOrSkip(ir(src, "none")))
        assertTrue(runProgramOrSkip(ir("fn main()\n    print(panicMessage(() → f()) ?? \"none\")\nfn f()\n    assert 1 == 2\n", "own")).contains("assert"))
    }

    // What a client pays for the library's own clauses can only be seen in what is compiled, so
    // these two look at the program's text: the message of a clause is there only when it is checked.
    @Test fun `a program does not run the postconditions of the library`() {
        val src = "import std.collections\nfn main()\n    let q = Queue<int>()\n    q.enqueue(1)\n    print(q.size())\n"
        assertFalse(ir(src, "own").contains("ensures model"))
        assertTrue(ir(src, "all").contains("ensures model"))
    }

    @Test fun `a program does run the preconditions of the library`() {
        val src = "import std.collections\nfn main()\n    let b = BitSet(8)\n    b.add(3)\n    print(b.contains(3))\n"
        assertTrue(ir(src, "own").contains("requires"))
    }

    @Test fun `the collections hold their contracts`() {
        val src = """
import std.collections
fn main()
    let q = Queue<int>()
    for i ∈ [0, 200[
        q.enqueue(i)
    var s = 0
    while !q.isEmpty()
        s = s + (q.dequeue() ?? 0)
    let st = Stack<int>()
    st.push(1)
    st.push(2)
    let top = st.pop() ?? 0
    let set = Set<int>()
    set.add(3)
    set.add(3)
    set.add(4)
    set.remove(3)
    print(s, top, st.size(), set.toArray())
"""
        assertEquals("19900 2 1 [4]", runProgramOrSkip(ir(src, "all")))
    }
}
