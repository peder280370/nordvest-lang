package nv.tests

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Sequences as they run: a function that yields is resumed for each element, and the combinators ask for no more than they give. */
class SequenceRuntimeTest : NvCompilerTestBase() {

    private fun prints(src: String) = runProgramOrSkip(compileOk(src))

    private val naturals = """
        fn naturals() → Sequence<int>
            var n = 0
            while true
                yield n
                n += 1
    """

    @Test fun `an endless sequence is taken from`() =
        assertEquals("[0, 1, 2, 3]", prints("$naturals\n        fn main()\n            print(naturals().take(4).toArray())\n"))

    @Test fun `a chain asks for no more than it gives`() = assertEquals("made 0\nmade 1\nmade 2\nmade 3\n[20, 30]", prints("""
        fn made() → Sequence<int>
            var n = 0
            while true
                print("made {n}")
                yield n
                n += 1
        fn main()
            print(made().filter(n → n ≥ 2).map(n → n * 10).take(2).toArray())
    """))

    @Test fun `the combinators`() = assertEquals(
        "[4, 5]\n[0, 1, 2]\n[3, 4]\n[(0, 10), (1, 11)]\n[(0, \"a\"), (1, \"b\")]\n[[0, 1], [2, 3], [4]]\n[0, 0, 1, 1]", prints("""
        $naturals
        fn main()
            print(naturals().drop(4).take(2).toArray())
            print(naturals().takeWhile(n → n < 3).toArray())
            print(naturals().take(5).dropWhile(n → n < 3).toArray())
            print(naturals().zip(naturals().drop(10)).take(2).toArray())
            print(["a", "b"].lazy().enumerate().toArray())
            print(naturals().take(5).chunked(2).toArray())
            print(naturals().take(2).flatMap(n → [n, n]).toArray())
    """))

    @Test fun `what ends a sequence`() = assertEquals("10\n3\ntrue false\n6\n2\nnil", prints("""
        $naturals
        fn main()
            print(naturals().take(5).reduce(0, (a, b) → a + b))
            print(naturals().find(n → n * n > 5) ?? -1)
            print("{naturals().any(n → n == 7)} {naturals().take(9).all(n → n < 5)}")
            print(naturals().take(6).count())
            let few = naturals().take(3)
            _ = few.next()
            _ = few.next()
            print(few.next() ?? -1)
            print("{few.next()}")
    """))

    @Test fun `a sequence of strings and of objects`() = assertEquals("b! c!\n3", prints("""
        class Box(pub n: int)
        fn words() → Sequence<str>
            for w in ["a", "b", "c"]
                yield w
        fn boxes() → Sequence<Box>
            for i in [1, 2]
                yield Box(i)
        fn main()
            print(words().drop(1).map(w → "{w}!").toArray().join(" "))
            print(∑ b ∈ boxes().toArray(): b.n)
    """))

    @Test fun `a method that yields sees its object`() = assertEquals("[2, 4, 6]", prints("""
        class Scale(pub factor: int)
            pub fn of(xs: [int]) → Sequence<int>
                for x in xs
                    yield x * factor
        fn main()
            print(Scale(2).of([1, 2, 3]).toArray())
    """))

    @Test fun `a class with next is a sequence for a for`() = assertEquals("3\n2\n1", prints("""
        class Down(var n: int)
            fn next() → int?
                if n == 0
                    → nil
                n -= 1
                → n + 1
        fn main()
            for x in Down(3)
                print(x)
    """))

    @Test fun `many elements, with collections on the way`() {
        val ir = compileOk("""
            fn lines() → Sequence<str>
                for i in [0, 20000[
                    yield "line {i}"
            fn main()
                print(lines().filter(l → l.endsWith("7")).map(l → l.length).reduce(0, (a, b) → a + b))
        """)
        assertEquals("18889", runProgramOrSkip(ir, env = mapOf("NV_GC" to "stress")))
    }

    @Test fun `yield outside the function that is the sequence is an error`() {
        val errors = compileErrors("""
            fn each() → Sequence<int>
                [1, 2].forEach(x → yield x)
        """)
        assertTrue(errors.any { "yield" in it }, "got: $errors")
    }

    @Test fun `the runtime has the sequence functions`() {
        for (name in listOf("nv_gen_new", "nv_gen_next", "nv_gen_next_into", "nv_gen_map", "nv_gen_filter", "nv_gen_flat_map", "nv_gen_limit",
            "nv_gen_drop", "nv_gen_take_while", "nv_gen_drop_while", "nv_gen_zip", "nv_gen_enumerate", "nv_gen_chunked", "nv_gen_from_array"))
            assertTrue(runtimeDefines(name), name)
    }
}
