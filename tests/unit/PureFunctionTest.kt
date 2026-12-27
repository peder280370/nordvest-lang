package nv.tests

import nv.compiler.format.Formatter
import nv.compiler.lexer.Lexer
import nv.compiler.parser.ParseResult
import nv.compiler.parser.Parser
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/**
 * `pure fn`: what it may do is in `tests/conformance/pure_functions.nv`; here is what it may not,
 * and the edges.
 */
class PureFunctionTest : NvCompilerTestBase() {

    private fun run(src: String): String = runProgramOrSkip(compileOk(src))

    private fun rejects(fragment: String, src: String) {
        val errors = compileErrors(src)
        assertTrue(errors.any { it.contains(fragment) }, "expected an error containing '$fragment', got: $errors")
    }

    @Test fun `pure stays an ordinary name`() {
        assertEquals("3", run("fn main()\n    let pure = 3\n    print(pure)\n"))
    }

    @Test fun `a pure extern function keeps its purity when it has a contract`() {
        assertEquals("1", run("""
@extern(fn: "nv_arr_index_of_i64")
pure fn position(list: [int], item: int) → int
    requires list.length > 0
pure fn second(list: [int]) → int
    requires list.length > 1
    → position(list, list[1])
fn main()
    print(second([7, 8, 9]))
"""))
    }

    @Test fun `printing is an effect`() = rejects("'f' is declared pure, but it prints", """
pure fn f(x: int) → int
    print(x)
    → x
fn main()
    print(f(1))
""")

    @Test fun `calling a function that is not declared pure`() = rejects("calls 'helper', which is not declared pure (its body has no effects, so it can be)", """
fn helper(x: int) → int
    → x + 1
pure fn f(x: int) → int
    → helper(x)
fn main()
    print(f(1))
""")

    @Test fun `an effect reached through a lambda`() = rejects("calls 'noisy', which is not declared pure", """
fn noisy(x: int) → int
    print(x)
    → x
pure fn f(xs: [int]) → [int]
    → xs.map(y → noisy(y))
fn main()
    print(f([1]))
""")

    @Test fun `reading a global that changes`() = rejects("reads the global 'counter', which can change", """
var counter = 0
pure fn f() → int
    → counter
fn main()
    counter = 2
    print(f())
""")

    @Test fun `assigning a global`() = rejects("assigns the global 'counter'", """
var counter = 0
pure fn f()
    counter = 5
fn main()
    f()
""")

    @Test fun `starting a task`() = rejects("uses tasks or channels", """
pure fn one() → int
    → 1
pure fn f() → int
    let t = spawn one()
    → t.wait()
fn main()
    print(f())
""")

    @Test fun `an implementation of a pure method must be pure`() = rejects("'Sq.area' replaces the pure method 'Shape.area', so it must be declared pure", """
interface Shape
    pure fn area() → float
class Sq(side: float) : Shape
    fn area() → float
        → side * side
fn main()
    print(Sq(1.0).area())
""")

    @Test fun `an extern function is pure when it says so`() {
        assertEquals("3", run("""
@extern(fn: "nv_str_len") pure fn length(s: str) → int
pure fn f(s: str) → int
    → length(s)
fn main()
    print(f("abc"))
"""))
        rejects("calls 'length', an @extern function that is not declared pure", """
@extern(fn: "nv_str_len") fn length(s: str) → int
pure fn f(s: str) → int
    → length(s)
fn main()
    print(f("abc"))
""")
    }

    @Test fun `a constructor and a method that changes self are allowed`() {
        assertEquals("7", run("""
class Acc(var n: int)
    pure fn add(k: int)
        n = n + k
pure fn f() → int
    let a = Acc(3)
    a.add(4)
    → a.n
fn main()
    print(f())
"""))
    }

    @Test fun `recursion is allowed`() {
        assertEquals("120", run("""
pure fn fact(n: int) → int
    → if n ≤ 1 then 1 else n * fact(n - 1)
fn main()
    print(fact(5))
"""))
    }

    @Test fun `the formatter keeps the word`() {
        val src = "pure fn f(x: int) → int\n    → x\n\nclass C(var n: int)\n    pure fn get() → int\n        → n\n"
        val lexer = Lexer(src)
        val file = (Parser(lexer.tokenize(), "<test>").parse() as ParseResult.Success).file
        val out = Formatter().format(file, lexer.comments)
        assertTrue(out.contains("pure fn f(x: int)"), out)
        assertTrue(out.contains("    pure fn get()"), out)
    }

    // ── tables: a top-level array that is only read (tests/conformance/pure_tables.nv has what is allowed) ──

    private val reader = "pure fn at(i: int) → int\n    → T[i]\n"

    @Test fun `an array that is passed on is not a table`() = rejects("reads the global 'T', an array that something could change: it is used as a value (line 7)",
        "let T = [1, 2, 3]\n" + reader + "fn change(xs: [int])\n    xs[0] = 9\nfn main()\n    change(T)\n    print(at(0))\n")

    @Test fun `nor one that has another name`() = rejects("an array that something could change: it is the value of a variable",
        "let T = [1, 2, 3]\n" + reader + "fn main()\n    var other = T\n    other.push(4)\n    print(at(0))\n")

    @Test fun `nor one that is written to or grown`() {
        rejects("an array that something could change", "let T = [1, 2, 3]\n" + reader + "fn main()\n    T[0] = 9\n    print(at(0))\n")
        rejects("an array that something could change", "let T = [1, 2, 3]\n" + reader + "fn main()\n    T.push(9)\n    print(at(0))\n")
    }

    @Test fun `nor one whose row is handed out`() = rejects("one of its rows is used as a value",
        "let T = [[1], [2]]\npure fn at(i: int) → int\n    → T[i][0]\nfn main()\n    T[0].push(9)\n    print(at(0))\n")

    @Test fun `nor one that a lambda holds or that is another global's value`() {
        rejects("an array that something could change", "let T = [1, 2, 3]\n" + reader + "fn main()\n    let f = () → T\n    f().push(1)\n    print(at(0))\n")
        rejects("an array that something could change", "var S = [1, 2, 3]\nlet T = S\n" + reader + "fn main()\n    print(at(0))\n")
        rejects("an array that something could change", "let T = [1, 2, 3]\nlet U = T\n" + reader + "fn main()\n    U.push(1)\n    print(at(0))\n")
    }

    @Test fun `an array of objects is never a table`() = rejects("reads the global 'T', which can change",
        "class Box(var n: int)\nlet T = [Box(1)]\npure fn at(i: int) → int\n    → T[i].n\nfn main()\n    print(at(0))\n")

    @Test fun `a table is read by a pure function and still an ordinary array elsewhere`() {
        assertEquals("2 3 true 6", run("let T = [1, 2, 3]\npure fn at(i: int) → int\n    → T[i]\npure fn all() → int\n    var s = 0\n    for x in T\n        s += x\n    → s\n" +
            "fn main()\n    print(\"{at(1)} {T.length} {2 ∈ T} {all()}\")\n"))
    }
}
