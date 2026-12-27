package nv.tests

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** The members of the built-in types are rows of one table (`Builtins.kt`): what follows from a row is tested here. */
class BuiltinMembersTest : NvCompilerTestBase() {

    @Test
    fun `a member answers to each of its names`() {
        val out = runProgramOrSkip(compileOk("""
            fn main()
                let xs = [3, 1, 3, 2]
                print(xs.distinct().length)
                print(xs.unique().size)
                print(xs.fold(0, (a, b) → a + b))
                print(xs.reduce(0, (a, b) → a + b))
                let m = ["a": 1]
                print(m.has("a") ∧ m.containsKey("a") ∧ m.contains("a"))
                print("abc".uppercase() + "ABC".toLower())
        """))
        assertEquals("3\n3\n9\n9\ntrue\nABCabc", out)
    }

    @Test
    fun `a misspelt member is offered the nearest name, whichever of a member's names that is`() {
        fun said(src: String) = compileErrors(src).joinToString("\n")
        assertTrue("did you mean 'append'" in said("fn main()\n    var xs = [1]\n    xs.apend(2)"), said("fn main()\n    var xs = [1]\n    xs.apend(2)"))
        assertTrue("did you mean 'isClosed'" in said("fn f(c: Channel<int>) → bool\n    → c.isClosd()"))
        assertTrue("did you mean 'unwrapOr'" in said("fn f(r: Result<int, str>) → int\n    → r.unwrapOrr(1)"))
        assertTrue("did you mean 'takeWhile'" in said("fn f(s: Sequence<int>) → Sequence<int>\n    → s.takeWhil(x → x > 0)"))
    }

    @Test
    fun `a sequence answers what an array does by collecting first, and nothing more`() {
        val out = runProgramOrSkip(compileOk("""
            fn three() → Sequence<int>
                yield 2
                yield 1
                yield 2
            fn main()
                print(three().distinct().length)
                print(three().max())
        """))
        assertEquals("2\n2", out)
        assertTrue(compileErrors("fn three() → Sequence<int>\n    yield 1\nfn main()\n    three().push(4)").any { "no method 'push'" in it })
    }
}
