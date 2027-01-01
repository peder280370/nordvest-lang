package nv.tests

import nv.compiler.parser.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/**
 * `gpu` expressions and `Buffer<T>`. A kernel is written twice, for the graphics processor and
 * for the CPU, and every program here is run both ways: the two must print the same.
 */
class GpuTest : NvCompilerTestBase() {

    private val onCpu = mapOf("NV_GPU" to "off")

    /** What [src] prints, having checked that it prints the same where the kernels run on the CPU. */
    private fun both(src: String, env: Map<String, String> = emptyMap()): String {
        val ir = compileOk(src)
        val device = runProgramOrSkip(ir, env)
        assertEquals(runProgramOrSkip(ir, env + onCpu), device, "the twin and the graphics processor disagree")
        return device
    }

    private fun codes(src: String) = checkErrors(src.trimIndent()).map { it.code + ": " + it.message }

    // ── syntax ────────────────────────────────────────────────────────────

    @Test fun `gpu after a collection is marked on the iterable`() {
        val file = parse("""
            fn main()
                let a = [i * 2 for i in [0, 8[ gpu]
                let b = [i * 2 for i in [0, 8[ par]
        """)
        val lets = (file.declarations.first() as FunctionDecl).body.filterIsInstance<LetStmt>()
        fun iterable(s: LetStmt) = (s.initializer as ListComprehensionExpr).generators.single().iterable as ParExpr
        assertTrue(iterable(lets[0]).gpu)
        assertFalse(iterable(lets[1]).gpu)
    }

    @Test fun `gpu is a name anywhere else`() {
        assertEquals("7\n3", both("""
            fn main()
                let gpu = 7
                let xs = [1, 2, 3]
                println(gpu)
                println(xs[gpu - 5])
        """))
    }

    @Test fun `a half-open interval of names closes in front of par and gpu`() {
        assertEquals("[0, 1, 2]\n[0, 2, 4]", both("""
            fn main()
                let n = 3
                println([i for i in [0, n[ par])
                println([i * 2 for i in [0, n[ gpu])
        """))
    }

    // ── kernels ───────────────────────────────────────────────────────────

    @Test fun `tanh of a large number is one on the device too`() {
        // Metal's own tanh gave 0 at 44 and no number from 45, which ended a training in `nan`.
        assertEquals("[1.0, 1.0, 1.0, 1.0, -1.0, -1.0, 0.0]", both("""
            fn main()
                let xs = Buffer.from([11.0, 44.0, 45.0, 1000.0, -45.0, -1000.0, 0.0])
                println([tanh(xs[i]) for i in [0, xs.length[ gpu].toArray())
        """))
    }

    @Test fun `a comprehension over one interval and over two`() {
        assertEquals("[0, 1, 4, 9]\n[0.0, 0.5, 1.0]\n[0, 1, 2, 10, 11, 12]", both("""
            fn main()
                println([i * i for i in [0, 4[ gpu])
                println([i / 2 for i in [0, 2] gpu])
                println([y * 10 + x for y in [0, 2[ for x in [0, 3[ gpu])
        """))
    }

    @Test fun `a kernel calls functions, loops and reads what is outside it`() {
        assertEquals("[1, 1, 2, 6, 24, 120]\n[10, 12, 14]", both("""
            let BASE = 10

            fn factorial(n: int) → int
                var r = 1
                for k in [2, n]
                    r *= k
                → r

            fn main()
                var step = 2
                println([factorial(i) for i in [0, 5] gpu])
                println([BASE + i * step for i in [0, 3[ gpu])
        """))
    }

    @Test fun `a function that a kernel calls may read a global`() {
        assertEquals("[5, 6, 7]", both("""
            let SHIFT = 5

            fn shifted(i: int) → int
                → i + SHIFT

            fn main()
                println([shifted(i) for i in [0, 3[ gpu])
        """))
    }

    @Test fun `reductions`() {
        assertEquals("499500\n3628800\n128.0\ntrue\nfalse\ntrue\n0", both("""
            fn main()
                println(sum i in [0, 1000[ gpu: i)
                println(product i in [1, 10] gpu: i)
                println(sum i in [0, 512[ gpu: 0.25)
                println(forall i in [0, 3000[ gpu: i < 3000)
                println(forall i in [0, 3000[ gpu: i < 2999)
                println(exists i in [0, 3000[ gpu: i == 2999)
                println(sum i in [0, 0[ gpu: i)
        """))
    }

    @Test fun `a sum of more terms than one thread adds up`() {
        // 1024 terms to a group: the groups are combined by the runtime.
        assertEquals("12502500\n5000.0", both("""
            fn main()
                println(sum i in [1, 5000] gpu: i)
                println(sum i in [0, 10000[ gpu: 0.5)
        """))
    }

    @Test fun `bits of whole numbers in a kernel, and in an expression that is a float`() {
        // `(seed >> 40) / 2.0`: the float wanted of the quotient is not wanted of the 40.
        assertEquals("0.5\n[5, 12, 13]\n0.75", both("""
            fn half(seed: int) → float
                → ((seed >> 4) & 255) / 16.0

            fn main()
                println(half(128))
                println([(i << 2) ⊕ (i & 1) | 4 for i in [1, 3] gpu])
                let b = [half(i * 64) for i in [3, 3] gpu]
                println(b[0])
        """))
    }

    @Test fun `a float in a kernel has 32 bits`() {
        // 16777217 is the first whole number that a float of 32 bits cannot hold.
        assertEquals("16777216.0\n16777217.0", both("""
            fn main()
                let big = 16777216
                let b = [i + big.toFloat() for i in [1, 1] gpu]
                println(b[0])
                println(1 + big.toFloat())
        """))
    }

    @Test fun `a Buffer feeds the next expression and is read at any index`() {
        assertEquals("[1.0, 3.0, 5.0, 5.0]", both("""
            fn main()
                let xs = Buffer.from([1.0, 2.0, 3.0, 0.0])
                let n = xs.length
                println([xs[i] + (if i > 0 then xs[i - 1] else 0.0) + (if i == n - 1 then 2.0 else 0.0) for i in [0, n[ gpu])
        """))
    }

    @Test fun `vector elements`() {
        assertEquals("[(0.0, 0.0, 0.0, 1.0), (2.0, 4.0, 6.0, 1.0)]\n12.0", both("""
            fn main()
                let ps = [f64x4(i.toFloat(), i * 2.0, i * 3.0, 0.5) * 2.0 for i in [0, 2[ gpu]
                println(ps)
                let p = ps[1]
                println(p[0] + p[1] + p[2])
        """))
    }

    @Test fun `what would panic in a kernel is a panic afterwards`() {
        val src = """
            import std.test

            fn main()
                let xs = Buffer.from([1, 2])
                var zero = 0
                println(panicMessage(() → use([xs[i] for i in [0, 3[ gpu])) ?? "none")
                println(panicMessage(() → use([7 div zero for i in [0, 3[ gpu])) ?? "none")
                println(panicMessage(() → use([i * 3000000000 for i in [0, 3[ gpu])) ?? "none")

            fn use(b: Buffer<i32>)
                println(b.length)
        """
        val out = both(src).lines()
        assertTrue(out[0].endsWith("an index was out of range"), out[0])
        assertTrue(out[1].endsWith("an integer was divided by zero"), out[1])
        assertTrue(out[2].endsWith("a whole number did not fit the 32 bits of a Buffer<i32>"), out[2])
    }

    // ── Buffer ────────────────────────────────────────────────────────────

    @Test fun `NV_GPU_STATS says what each expression cost when the program ends`() {
        val src = """
            fn doubled(x: Buffer<f32>) → Buffer<f32>
                → [x[i] * 2.0 for i ∈ [0, x.length[ gpu]

            fn main()
                var x = Buffer.from([1.0, 2.0, 3.0])
                for round in [0, 5[
                    x = doubled(x)
                println(x.toArray())
        """
        val ir = compileOk(src)
        assertEquals("[32.0, 64.0, 96.0]", runProgramOrSkip(ir).trim())
        for (env in listOf(mapOf("NV_GPU_STATS" to "1"), mapOf("NV_GPU_STATS" to "1") + onCpu)) {
            val out = runProgramOrSkip(ir, env).lines()
            assertEquals("[32.0, 64.0, 96.0]", out[0])
            assertTrue(out[1].startsWith("nv: gpu expressions on the ${if (env.size == 1) "device" else "cores"}: 4 runs after the first of each"), out[1])
            // One expression: four runs after the first, three elements a run, and where it is written.
            val row = out[3].trim().split(Regex("\\s+"))
            assertEquals("4", row[3]); assertEquals("3", row[5])
            assertTrue(Regex(""":\d+$""").containsMatchIn(out[3]), out[3])
        }
    }

    @Test fun `reads whose index goes evenly with a loop are checked once in front of it, and say the same`() {
        val src = """
            import std.test

            fn row(x: Buffer<f32>, w: Buffer<f32>, d: int, m: int) → Buffer<f32>
                → [∑ k ∈ [0, d[: x[i * d + k] * w[k * m + j] for i ∈ [0, 2[ for j ∈ [0, m[ gpu]

            fn main()
                let x = Buffer.from([1.0, 2.0, 3.0, 4.0, 5.0, 6.0])
                let w = Buffer.from([1.0, 0.0, 0.0, 1.0, 2.0, 2.0])
                println(row(x, w, 3, 2).toArray())
                // Backwards, with a step below zero, and from a place that is not the start.
                println([∑ k ∈ [1, 4[: x[5 - k] - x[k] for i ∈ [0, 2[ gpu].toArray())
                // Whole numbers, and an index the counter has no part in.
                let n = Buffer.from([3, 1, 4, 1, 5, 9])
                println([∑ k ∈ [0, 3[: n[2 * k + i] * n[i] for i ∈ [0, 2[ gpu].toArray())
                // A read that no turn comes to, at an index that is outside: nothing is wrong.
                println([∑ k ∈ [0, 4[: if k < 3 then x[2 * k] else 0.0 for i ∈ [0, 2[ gpu].toArray())
                println([∑ k ∈ [0, 4[: if k > 9 then x[k - 2] else 1.0 for i ∈ [0, 2[ gpu].toArray())
                // A loop of no turns reads nothing, wherever its indices would lie.
                println([∑ k ∈ [0, i[: x[k + 100] for i ∈ [0, 1[ gpu].toArray())
                // The last index outside, and the first: both are errors as they were.
                println(panicMessage(() → use(row(x, w, 3, 3))) ?? "none")
                println(panicMessage(() → use([∑ k ∈ [0, 3[: x[k - 1 + i] for i ∈ [0, 2[ gpu])) ?? "none")
                println(panicMessage(() → use([∑ k ∈ [0, 4[: if k < 4 then x[2 * k] else 0.0 for i ∈ [0, 2[ gpu])) ?? "none")

            fn use(b: Buffer<f32>)
                println(b.length)
        """
        val out = both(src).lines()
        assertEquals("[7.0, 8.0, 16.0, 17.0]", out[0])
        assertEquals("[3.0, 3.0]", out[1])
        assertEquals("[36, 11]", out[2])
        assertEquals("[9.0, 9.0]", out[3])
        assertEquals("[4.0, 4.0]", out[4])
        assertEquals("[0.0]", out[5])
        for (i in 6..8) assertTrue(out[i].endsWith("an index was out of range"), out[i])
    }

    @Test fun `a division that a loop does not change is computed before it, and not at all where the loop runs no turn`() {
        val src = """
            import std.test

            fn main()
                let w = 3
                var zero = 0
                // The row and the column of a place, found in every term of the sum.
                let sums = [∑ s ∈ [0, i % w + 1[: (i ÷ w) * 10 + i % w + s for i in [0, 7[ gpu]
                println(sums)
                // Under a condition a division is computed only where the condition holds.
                println([∑ s ∈ [0, 2[: if i > 9 then i ÷ zero else s for i in [0, 3[ gpu])
                println([∑ s ∈ [0, 0[: i ÷ zero + s for i in [0, 3[ gpu])
                println(panicMessage(() → use([∑ s ∈ [0, 2[: i ÷ zero + s for i in [0, 3[ gpu])) ?? "none")

            fn use(b: Buffer<i32>)
                println(b.length)
        """
        val out = both(src).lines()
        assertEquals("[0, 3, 9, 10, 23, 39, 20]", out[0])
        assertEquals("[1, 1, 1]", out[1])
        assertEquals("[0, 0, 0]", out[2])
        assertTrue(out[3].endsWith("an integer was divided by zero"), out[3])
    }

    @Test fun `a Buffer is made, read, written and turned into an array`() {
        assertEquals("[0.0, 1.5, 0.0]\n3\n[4, 5]\n[4, 5]\n2.5", both("""
            fn main()
                let b = Buffer<f32>(3)
                b[1] = 1.5
                println(b)
                println(b.length)
                let n = Buffer.from([4, 5])
                println(n)
                println(n.toArray())
                b[1] += 1.0
                println(b[1])
        """))
    }

    @Test fun `a Buffer is bytes and bytes are a Buffer`() {
        val src = """
            import std.bytes

            fn main()
                let made = [i.toFloat() * 1.5 for i in [0, 3000[ gpu]
                let bytes = Bytes.ofFloats(made)
                println(bytes.length)
                let back = bytes.floats() ?? → println("none")
                println(∀ i ∈ [0, 3000[: back[i] == made[i])
                println(Bytes.ofInts(Buffer.from([-5, 5])).ints() ?▷ _.toArray() ?? [])
                println(Bytes.of([1, 2, 3]).ints() == nil)
                println(Bytes.of([1, 2, 3, 4, 5, 6]).floats() == nil)
                let each = Bytes.of([0, 255, 7]).toBuffer()
                println(∑ i ∈ [0, each.length[ gpu: each[i])
                println(Bytes().toBuffer().length)
        """
        assertEquals("12000\ntrue\n[-5, 5]\ntrue\ntrue\n262\n0", both(src).trim())
        assertTrue(runtimeDefines("nv_buffer_to_bytes") && runtimeDefines("nv_buffer_from_bytes") && runtimeDefines("nv_buffer_from_each_byte"))
    }

    @Test fun `a Buffer checks its index and what it is given`() {
        val out = both("""
            import std.test

            fn main()
                let b = Buffer<i32>(2)
                println(panicMessage(() → read(b, 2)) ?? "none")
                println(panicMessage(() → write(b, 5000000000)) ?? "none")

            fn read(b: Buffer<i32>, i: int)
                println(b[i])

            fn write(b: Buffer<i32>, v: int)
                b[0] = v
        """).lines()
        assertEquals("index 2 out of range for a Buffer of length 2", out[0])
        assertTrue("32 bits" in out[1], out[1])
    }

    @Test fun `the pages of Buffers count towards the next collection`() {
        // 200 buffers of 32 MB: without the count nothing would be collected and the program would hold 6 GB.
        val out = runProgramOrSkip(compileOk("""
            fn main()
                var last = 0.0
                for round in [1, 200]
                    let b = Buffer<f32>(8000000)
                    b[round] = 1.0
                    last += b[round]
                println(last)
        """), mapOf("NV_GC_STATS" to "1", "NV_GC" to "on"))
        assertTrue(out.lines().first() == "200.0", out)
        val collections = Regex("""gc: (\d+) collections""").find(out)?.groupValues?.get(1)?.toInt() ?: fail("no collector summary in:\n$out")
        assertTrue(collections >= 50, "only $collections collections")
    }

    @Test fun `kernels and Buffers with a collection at every allocation`() {
        assertEquals("[0, 2, 4, 6]\n6\n[0.0, 1.0, 2.0, 3.0]", both("""
            fn main()
                let a = [i * 2 for i in [0, 4[ gpu]
                println(a)
                println(sum i in [0, 4[ gpu: i)
                let b = Buffer.from([0.0, 1.0, 2.0, 3.0])
                println([b[i] for i in [0, b.length[ gpu])
        """, mapOf("NV_GC" to "stress")))
    }

    // ── what a kernel cannot hold ─────────────────────────────────────────

    @Test fun `errors name what a kernel cannot do`() {
        fun one(body: String, want: String) {
            val found = codes("fn shout(i: int) → int\n    println(\"{i}\")\n    → i\n\nfn again(n: int) → int\n    → if n < 1 then 0 else again(n - 1)\n\nfn main()\n" +
                body.trimIndent().lines().joinToString("\n") { "    $it" } + "\n")
            assertTrue(found.any { it.startsWith("gpu: ") && want in it }, "wanted '$want' in $found")
        }
        one("let a = [shout(i) for i in [0, 3[ gpu]", "calls 'shout', which prints")
        one("let a = [again(i) for i in [0, 3[ gpu]", "calls itself")
        one("let xs = [1.0]\nlet a = [xs[i] for i in [0, 1[ gpu]", "Buffer.from(xs)")
        one("let xs = [1.0]\nlet a = [i for i in xs gpu]", "write the collection as an interval")
        one("let a = [\"x\" for i in [0, 3[ gpu]", "float, int or f64x4")
        one("var t = 0\nfor i in [0, 3[ gpu\n    t += i", "write `par`")
        one("let a = [i for y in [0, 2[ gpu for i in [0, 3[]", "after the last interval")
        one("let b = Buffer<str>(3)", "f32, i32 or f32x4")
    }

    @Test fun `a struct of numbers is a value in a kernel`() {
        val out = both("""
            struct Hit(index: int, distance: float)

            struct Weighed(hit: Hit, weight: float, on: bool)

                fn total → float
                    → if on then hit.distance * weight else 0.0

            fn nearest(xs: Buffer<f32>, to: float) → Hit
                var best = Hit(-1, 1.0e30)
                for i in [0, xs.length[
                    let d = if xs[i] > to then xs[i] - to else to - xs[i]
                    if d < best.distance
                        best = Hit(i, d)
                → best

            fn farther(h: Hit) → Hit
                var copy = h
                copy.distance += 1.0
                copy.index = copy.index * 10
                → copy

            fn main()
                let xs = Buffer.from([1.0, 5.0, 9.0, 4.5])
                println([nearest(xs, i * 2.0).index for i ∈ [0, 5[ gpu])
                println([farther(nearest(xs, i * 2.0)).distance for i ∈ [0, 5[ gpu])
                println([farther(nearest(xs, i * 2.0)).index for i ∈ [0, 5[ gpu])
                println([Weighed(nearest(xs, 4.0), i * 1.0, i ≠ 1).total for i ∈ [0, 3[ gpu])
                println(∑ i ∈ [0, 5[ gpu: nearest(xs, i * 2.0).index)
        """.trimIndent())
        assertEquals("[0, 0, 3, 1, 2]\n[2.0, 2.0, 1.5, 2.0, 2.0]\n[0, 0, 30, 10, 20]\n[0.0, 0.0, 1.0]\n6", out.trim())
    }

    @Test fun `a kernel has structs of numbers and no other objects`() {
        fun one(body: String, want: String) {
            val found = codes("struct Hit(index: int, distance: float)\n\nstruct Named(name: str, n: int)\n\nclass Box(n: int)\n\n" +
                "fn pushed(h: Hit) → Hit\n    h.distance = 0.0\n    → h\n\nfn main()\n" + body.trimIndent().lines().joinToString("\n") { "    $it" } + "\n")
            assertTrue(found.any { it.startsWith("gpu: ") && want in it }, "wanted '$want' in $found")
        }
        one("let a = [Box(i).n for i in [0, 3[ gpu]", "structs of numbers")
        one("let a = [Named(\"x\", i).n for i in [0, 3[ gpu]", "uses the struct Named, whose field")
        one("let a = [pushed(Hit(i, 1.0)).index for i in [0, 3[ gpu]", "copy it first")
        one("let h = Hit(1, 2.0)\nlet a = [h.index + i for i in [0, 3[ gpu]", "takes int, float, bool and Buffer values from outside")
    }

    @Test fun `there is no @gpu`() {
        val found = codes("@gpu\nfn kernel(x: float) → float\n    → x\n\nfn main()\n    println(kernel(1.0))\n")
        assertTrue(found.any { it.startsWith("gpu: there is no @gpu") }, found.toString())
    }

    // ── what travels with the module ──────────────────────────────────────

    @Test fun `a program with a kernel carries its source and its twin, and one without carries nothing`() {
        val with = compileOk("fn main()\n    println([i for i in [0, 3[ gpu])\n")
        assertTrue("; nv-c-begin kernel" in with)
        assertTrue("kernel void nv_kernel" in with)
        assertTrue("_twin(" in with)
        assertFalse("nv-c-begin kernel" in compileOk("fn main()\n    println([i for i in [0, 3[ par])\n"))
    }

    @Test fun `the runtime has what the compiler calls`() {
        for (name in listOf("nv_gpu_map", "nv_gpu_reduce_f", "nv_gpu_reduce_i", "nv_buffer_new", "nv_buffer_from", "nv_buffer_to_array",
            "nv_buffer_get_f", "nv_buffer_get_i", "nv_buffer_get_lane", "nv_buffer_set_f", "nv_buffer_set_i", "nv_buffer_set_lane", "nv_buffer_len"))
            assertTrue(runtimeDefines(name), name)
    }
}
