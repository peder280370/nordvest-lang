package nv.tests

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Collections made and filled without a loop of statements (PLAN.txt D23). */
class CollectionBuildingTest : NvCompilerTestBase() {

    private fun prints(src: String) = runProgramOrSkip(compileOk(src))

    @Test fun `a comprehension that builds a map`() = assertEquals("""["a": 1, "bb": 2]
[1: 1, 3: 9]
0""", prints("""
        fn main()
            print([w: w.length for w in ["a", "bb"]])
            print([n: n * n for n in [1, 4] if n % 2 == 1])
            let none: [str: int] = [k: 1 for k in ["x"] if k == "y"]
            print(none.length)
    """))

    @Test fun `a later key replaces an earlier one`() =
        assertEquals("""[1: "b"]""", prints("fn main()\n    print([1: s for s in [\"a\", \"b\"]])\n"))

    @Test fun `a filter after each for of a comprehension`() = assertEquals("[(2, 1), (4, 1), (4, 3)]", prints("""
        fn main()
            print([(a, b) for a in [1, 4] if a % 2 == 0 for b in [1, 4] if b < a ∧ b % 2 == 1])
    """))

    @Test fun `a filter on a for statement`() = assertEquals("2\n4\nb", prints("""
        fn main()
            for n in [1, 5] if n % 2 == 0
                print(n)
            for (k, v) in ["a": 1, "b": 2] if v > 1
                print(k)
    """))

    @Test fun `a lambda that takes a tuple apart`() = assertEquals("""[3, 7]
[("b", 2)]""", prints("""
        fn main()
            print([(1, 2), (3, 4)].map((a, b) → a + b))
            print([("a", 1), ("b", 2)].filter((name, n) → n > 1))
    """))

    @Test fun `tuple assignment swaps`() = assertEquals("2 1", prints("""
        fn main()
            var (a, b) = (1, 2)
            (a, b) = (b, a)
            print("{a} {b}")
    """))

    @Test fun `pushAll, chunked, groupBy, minBy and maxBy`() = assertEquals(
        """[1, 2, 3, 4]
[[1, 2, 3], [4]]
[1: ["a", "c"], 2: ["bb"]]
bb a
nil""", prints("""
        fn main()
            var xs = [1, 2]
            xs.pushAll([3, 4])
            print(xs)
            print(xs.chunked(3))
            let words = ["a", "bb", "c"]
            print(words.groupBy(w → w.length))
            print("{words.maxBy(w → w.length)} {words.minBy(w → w.length)}")
            let none: [str] = []
            print("{none.minBy(w → w.length)}")
    """))

    @Test fun `setAll, copy and mapValues`() = assertEquals("""["a": 1, "b": 3, "c": 4]
["a": 1, "b": 2]
["a": 10, "b": 30, "c": 40]""", prints("""
        fn main()
            let m = ["a": 1, "b": 2]
            let c = m.copy()
            c.setAll(["b": 3, "c": 4])
            print(c)
            print(m)
            print(c.mapValues(v → v * 10))
    """))

    @Test fun `a quantifier in an interpolation, with a format after it`() = assertEquals("6 true|    6|", prints("""
        fn main()
            let xs = [1, 2, 3]
            print("{∑ x ∈ xs: x} {∀ x ∈ xs: x > 0}|{∑ x ∈ xs: x:5}|")
    """))

    @Test fun `the runtime has the functions`() {
        for (name in listOf("nv_array_push_all", "nv_array_chunked", "nv_array_group_by", "nv_array_extreme_by", "nv_map_set_all", "nv_map_copy",
            "nv_map_map_values", "nv_file_read_bytes", "nv_file_write_bytes"))
            assertTrue(runtimeDefines(name), name)
    }
}
