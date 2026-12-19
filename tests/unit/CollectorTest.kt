package nv.tests

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The collector (nv_gc.c): memory that is no longer reachable is reused, and what is reachable
 * survives, also with a collection forced at every allocation (NV_GC=stress).
 */
class CollectorTest : NvCompilerTestBase() {

    // The tests that count collections name the mode themselves, so that running the whole suite
    // with NV_GC=stress in the environment does not turn six million allocations into six million collections.
    private val stats = mapOf("NV_GC_STATS" to "1", "NV_GC" to "on")
    private val stress = mapOf("NV_GC" to "stress")

    /** The numbers of the summary that NV_GC_STATS prints: collections and megabytes live at the end. */
    private fun summary(output: String): Pair<Int, Double> {
        val m = Regex("""gc: (\d+) collections.* ([\d.]+) MB live""").find(output) ?: error("no collector summary in:\n$output")
        return m.groupValues[1].toInt() to m.groupValues[2].toDouble()
    }
    private fun lines(output: String) = output.lines().filter { it.isNotBlank() && !it.startsWith("gc:") }

    /** Shared by several programs below; ends with a blank line. */
    private val links = """
        class Link(value: int, var next: Link?)

        fn chain(n: int) → Link?
            var head: Link? = nil
            for i in [1, n]
                head = Link(i, head)
            → head

        fn total(start: Link?) → int
            var sum = 0
            var at = start
            while true
                if let link = at
                    sum += link.value
                    at = link.next
                else
                    break
            → sum
    """.trimIndent() + "\n\n"

    @Test
    fun `garbage is collected and the heap stays small`() {
        val out = runProgramOrSkip(compileOk(links + """
            fn main()
                var sum = 0
                for round in [0, 600[
                    sum += total(chain(10000)) % 7
                println(sum)
        """.trimIndent()), stats)
        // Six million links of 32 bytes would be 190 MB if nothing were freed.
        val (collections, live) = summary(out)
        assertEquals(listOf((600 * (50005000 % 7)).toString()), lines(out))
        assertTrue(collections >= 3, "expected several collections, got $collections")
        assertTrue(live < 20.0, "expected a small heap at the end, got $live MB")
    }

    @Test
    fun `cycles are collected`() {
        val out = runProgramOrSkip(compileOk("""
            class Ring(id: int, var other: Ring?)

            fn main()
                var count = 0
                for i in [0, 2000000[
                    let a = Ring(i, nil)
                    let b = Ring(i, a)
                    a.other = b
                    count += 1
                println(count)
        """.trimIndent()), stats)
        val (collections, live) = summary(out)
        assertEquals(listOf("2000000"), lines(out))
        assertTrue(collections >= 3 && live < 20.0, "collections $collections, live $live MB")
    }

    @Test
    fun `NV_GC off never collects`() {
        val out = runProgramOrSkip(compileOk("""
            fn main()
                var n = 0
                for i in [0, 300000[
                    n += "item {i}".len
                println(n)
        """.trimIndent()), stats + mapOf("NV_GC" to "off"))
        assertEquals(0, summary(out).first)
    }

    @Test
    fun `reachable data survives a collection at every allocation`() {
        val src = links + """
            class Pair(name: str, values: [int])

            var kept: Link? = nil

            fn main()
                kept = chain(50)
                var byName: [str: Pair] = [:]
                for i in [0, 20[
                    byName["p{i}"] = Pair("pair {i}", [i, i * 2, i * 3])
                let squares = [i * i for i in [0, 30[]
                let add = (x: int) → x + squares[3]
                var sum = 0
                for round in [0, 30[
                    sum += total(chain(40)) + add(round)
                if let p = byName["p7"]
                    println("{p.name} {p.values}")
                println(sum)
                println(total(kept))
                println(squares[29])
        """.trimIndent()
        val ir = compileOk(src)
        assertEquals(lines(runProgramOrSkip(ir)), lines(runProgramOrSkip(ir, stress)))
    }

    @Test
    fun `values waiting in a channel survive`() {
        val out = runProgramOrSkip(compileOk(links + """
            fn main()
                let ch = Channel<Link>(8)
                for i in [1, 8]
                    if let c = chain(i * 10)
                        ch.send(c)
                var junk = 0
                for round in [0, 50[
                    junk += total(chain(100))
                var sum = 0
                for i in [1, 8]
                    if let got = ch.receive()
                        sum += total(got)
                println(sum)
        """.trimIndent()), stress)
        assertEquals(listOf((1..8).sumOf { (it * 10) * (it * 10 + 1) / 2 }.toString()), lines(out))
    }

    @Test
    fun `tasks allocate at the same time`() {
        val src = links + """
            fn work(id: int, results: Channel<int>)
                let mine = chain(100)
                var sum = 0
                for round in [0, 20[
                    sum += total(chain(60)) + "task {id} round {round}".len
                results.send(sum + total(mine) + id)

            fn main()
                let results = Channel<int>(2)
                for id in [1, 5]
                    spawn work(id, results)
                var sum = 0
                for i in [1, 5]
                    sum += results.receive() ?? 0
                println(sum)
        """.trimIndent()
        val ir = compileOk(src)
        val expected = lines(runProgramOrSkip(ir))
        repeat(3) { assertEquals(expected, lines(runProgramOrSkip(ir, stress))) }
    }

    @Test
    fun `a spawned task that nobody waits for keeps what it was given`() {
        val out = runProgramOrSkip(compileOk(links + """
            fn report(data: Link?, done: Channel<int>)
                var junk = 0
                for round in [0, 20[
                    junk += total(chain(50))
                done.send(total(data))

            fn main()
                let done = Channel<int>(1)
                spawn report(chain(200), done)
                println(done.receive() ?? 0)
        """.trimIndent()), stress)
        assertEquals(listOf("20100"), lines(out))
    }

    @Test
    fun `dropped channels and tasks are finalised`() {
        val out = runProgramOrSkip(compileOk("""
            fn one() → int
                → 1

            fn main()
                var sum = 0
                for i in [0, 3000[
                    let ch = Channel<int>(1)
                    ch.send(i)
                    sum += ch.receive() ?? 0
                for i in [0, 200[
                    sum += (spawn one()).wait()
                println(sum)
        """.trimIndent()), stats + mapOf("NV_GC" to "stress"))
        assertEquals(listOf((3000 * 2999 / 2 + 200).toString()), lines(out))
    }

    @Test
    fun `the runtime has a collector`() {
        assertTrue(runtimeDefines("nv_gc_collect"))
        assertTrue(runtimeDefines("nv_plat_world_stop"))
    }
}
