package nv.tests

import nv.compiler.Compiler
import nv.compiler.backend.Hoist
import nv.compiler.backend.HoistPlan
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/**
 * Which loops are emitted a second time without bounds checks (`Hoist.plan`). A loop wrongly
 * given a plan reads outside an array, so each rule that refuses one has a case here.
 */
class HoistTest {

    /** The plan of each loop of the function `f`, outermost first. */
    private fun plans(body: String, before: String = ""): List<HoistPlan?> {
        val src = before + "fn f(xs: [float], ys: [float], n: int) → float\n    var s = 0.0\n" +
            body.trimIndent().prependIndent("    ") + "\n    → s\n\nfn main()\n    print(f([1.0], [2.0], 1))\n"
        val program = Compiler.nir(src, "hoist.nv") ?: fail("the program has errors:\n$src")
        return Hoist.plans(program.fns.first { it.info.name == "f" }.body)
    }

    @Test
    fun `a counted loop that only reads an array has a plan with that array`() {
        val p = plans("for i in [0, n[\n    s += xs[i]").single()
        assertNotNull(p)
        assertEquals(1, p!!.spans.size)
        assertFalse(p.closed)
        assertNull(p.spans[0].base)
    }

    @Test
    fun `a closed interval is a closed plan`() {
        assertTrue(plans("for i in [0, n]\n    s += xs[i]").single()!!.closed)
    }

    @Test
    fun `two arrays and an offset the loop does not change are two spans`() {
        val p = plans("for i in [0, n[\n    s += xs[i] * ys[i + 1]").single()!!
        assertEquals(2, p.spans.size)
        assertEquals(1, p.spans.count { it.base != null })
    }

    @Test
    fun `an index back from the counter is a span that counts down`() {
        val p = plans("for i in [1, n[\n    s += xs[i - 1]").single()!!
        assertTrue(p.spans.single().minus)
    }

    @Test
    fun `writing to an element is allowed`() {
        assertNotNull(plans("for i in [0, n[\n    xs[i] = ys[i] * 2.0").single())
    }

    @Test
    fun `a loop that calls a function of the program has no plan`() {
        assertNull(plans("for i in [0, n[\n    s += g(xs[i])", before = "fn g(x: float) → float\n    → x + 1.0\n\n").single())
    }

    @Test
    fun `a loop that may make an array longer or shorter has no plan`() {
        assertNull(plans("for i in [0, n[\n    xs.push(xs[i])").single())
        assertNull(plans("for i in [0, n[\n    s += xs[i]\n    _ = ys.pop()").single())
    }

    @Test
    fun `a loop that indexes no array has no plan`() {
        assertNull(plans("for i in [0, n[\n    s += 1.0").single())
    }

    @Test
    fun `an offset that the loop changes has no plan`() {
        assertNull(plans("var k = 0\nfor i in [0, n[\n    s += xs[i + k]\n    k += 1").single())
    }

    @Test
    fun `a loop that does not count by one has no plan`() {
        assertNull(plans("var i = 0\nwhile i < n\n    s += xs[i]\n    i += 2").single())
    }

    @Test
    fun `of two nested loops only the inner one has a plan`() {
        val (outer, inner) = plans("for i in [0, n[\n    for j in [0, n[\n        s += xs[j]")
        assertNull(outer)
        assertNotNull(inner)
    }
}
