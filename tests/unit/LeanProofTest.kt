package nv.tests

import nv.compiler.Compiler
import nv.compiler.LeanResult
import nv.compiler.lean.LeanModule
import nv.tools.Prover
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import java.io.File

/**
 * `nv prove`: the Lean that the pure functions of a program become, and what Lean makes of it.
 * The programs are in `tests/proofs/`. The tests that run Lean skip themselves when it is not
 * installed; the others look at the text.
 */
class LeanProofTest {

    private val root: File = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "tests/proofs/cases").isDirectory }
    private val cases = File(root, "tests/proofs/cases")

    /** Programs that wait for models on interfaces (docs/roadmap.md). */
    private val waiting = setOf("iface_collection")

    private fun lean(src: String): LeanModule = (Compiler.lean(src, "<test>") as LeanResult.Module).module

    @TestFactory fun `every case is proved`(): List<DynamicTest> =
        cases.listFiles { f -> f.name.endsWith(".nv") && f.name.removeSuffix(".nv") !in waiting }!!.sortedBy { it.name }.map { f ->
            DynamicTest.dynamicTest(f.name) {
                val lake = Prover.lake(); assumeTrue(lake != null, "Lean is not installed")
                val module = (Prover.translate(f) as LeanResult.Module).module
                assertTrue(module.skipped.isEmpty(), "left out: " + module.skipped.joinToString { "${it.name}: ${it.reason}" })
                assertTrue(module.items.isNotEmpty(), "nothing to prove in ${f.name}")
                val report = Prover.check(f, module, lake!!, axioms = true)!!
                assertTrue(report.ok, report.toText(false))
                // A proof that used `sorry` is not one.
                assertTrue(report.axioms.values.none { "sorryAx" in it }, report.toText(true))
                assertEquals(module.items.flatMap { it.theorems }.toSet(), report.axioms.keys, "every theorem should have been found by name")
            }
        }

    @Test fun `a false contract is reported with the goal that is left`() {
        val lake = Prover.lake(); assumeTrue(lake != null, "Lean is not installed")
        val f = File(root, "tests/proofs/unproved/arith_broken_abs.nv")
        val report = Prover.check(f, (Prover.translate(f) as LeanResult.Module).module, lake!!, axioms = false)!!
        assertFalse(report.ok)
        val text = report.toText(false)
        for (line in File(root, "tests/proofs/unproved/arith_broken_abs.expected").readLines().filter { it.isNotBlank() }) assertTrue(text.contains(line), "expected '$line' in:\n$text")
        assertTrue(text.contains("unproved  brokenAbs"), text)
        assertTrue(report.toJson().contains("\"code\":\"unproved\""), report.toJson())
    }

    @Test fun `a class body that does not do what its contract says of the model is unproved`() {
        val lake = Prover.lake(); assumeTrue(lake != null, "Lean is not installed")
        val f = File(root, "tests/proofs/unproved/class_queue_no_invariant.nv")
        val report = Prover.check(f, (Prover.translate(f) as LeanResult.Module).module, lake!!, axioms = false)!!
        assertFalse(report.ok)
        val text = report.toText(false)
        for (line in File(root, "tests/proofs/unproved/class_queue_no_invariant.expected").readLines().filter { it.isNotBlank() }) assertTrue(text.contains(line), "expected '$line' in:\n$text")
    }

    @Test fun `the classes of the library are proved from their bodies`() {
        val lake = Prover.lake(); assumeTrue(lake != null, "Lean is not installed")
        val f = File(root, "stdlib/std/collections.nv")
        val module = (Prover.translate(f) as LeanResult.Module).module
        val report = Prover.check(f, module, lake!!, axioms = true)!!
        assertTrue(report.ok, report.toText(false))
        assertTrue(report.axioms.values.none { "sorryAx" in it }, report.toText(true))
        val proved = report.proved.map { it.name }.toSet()
        for (name in listOf("Stack.push", "Stack.pop", "Stack.peek", "Queue()", "Queue.enqueue", "Queue.dequeue", "Queue.peek", "Queue.size", "Set.add", "Set.remove", "Set.contains", "listMap"))
            assertTrue(name in proved, "$name is not proved:\n" + report.toText(false))
        // What was proved here is not listed as taken on trust.
        assertTrue(report.trusted.none { it.name.startsWith("Queue") }, report.toText(true))
    }

    @Test fun `isBytes is proved from its loop, and Bytes, which the runtime keeps, is taken on trust`() {
        val lake = Prover.lake(); assumeTrue(lake != null, "Lean is not installed")
        val encoding = File(root, "stdlib/std/encoding.nv")
        val report = Prover.check(encoding, (Prover.translate(encoding) as LeanResult.Module).module, lake!!, axioms = true)!!
        assertTrue(report.ok, report.toText(false))
        assertTrue(report.axioms.values.none { "sorryAx" in it }, report.toText(true))
        assertTrue("isBytes" in report.proved.map { it.name }, report.toText(false))
        // A Bytes is a byte to a byte in the runtime's keeping, so its body is the runtime's: nothing of it is left unproved, and nothing claimed.
        val bytes = File(root, "stdlib/std/bytes.nv")
        val kept = Prover.check(bytes, (Prover.translate(bytes) as LeanResult.Module).module, lake, axioms = true)!!
        assertTrue(kept.ok, kept.toText(false))
        assertTrue(kept.proved.none { it.name.startsWith("Bytes") }, kept.toText(false))
    }

    @Test fun `a name that is a word of Lean is quoted`() {
        val m = lean("pure fn first(prefix: [int]) → int\n    requires len(prefix) > 0\n    ensures result == prefix[0]\n    → prefix[0]\n\nfn main()\n    print(first([1]))\n")
        assertTrue(m.text.contains("«prefix»"), m.text)
        assertFalse(Regex("\\(prefix :").containsMatchIn(m.text), m.text)
    }

    private val counter = "class Counter(start: int)\n    var n: int = 0\n\n    model → int\n        → start + n\n\n    invariant n ≥ 0\n\n"

    @Test fun `a class with a model becomes a structure of its fields and a contract for each method`() {
        val m = lean(counter + "    pub pure fn bump() → int\n        ensures model == old(model) + 1\n        ensures result == old(n)\n        let was = n\n        n = n + 1\n        → was\n\n" +
            "    pub pure fn value() → int\n        ensures result == model\n        → start + n\n\nfn main()\n    print(Counter(1).bump())\n")
        val text = m.text
        assertTrue(text.contains("structure Counter.Impl where\n  start : Int\n  n : Int"), text)
        assertTrue(text.contains("def Counter.Impl.model (self : Counter.Impl) : Int :=\n  self.start + self.n"), text)
        assertTrue(text.contains("def Counter.Impl.inv (self : Counter.Impl) : Prop :=\n  0 ≤ self.n"), text)
        // A method that changes a field returns the object beside its value; the invariant is assumed and has to hold again.
        assertTrue(text.contains("def Counter.Impl.bump (self : Counter.Impl) : Id (Int × Counter.Impl)"), text)
        assertTrue(text.contains("  requires self.inv"), text)
        assertTrue(text.contains("  ensures (result : Int × Counter.Impl) => result.2.model = self.model + 1 ∧ result.1 = self.n ∧ result.2.inv"), text)
        assertTrue(text.contains("  let mut n := self.n"), text)
        assertTrue(text.contains("  return (was, ⟨self.start, n⟩)"), text)
        assertTrue(text.contains("  | spec => nv_hint Counter.bump"), text)
        // One that changes nothing returns its value alone.
        assertTrue(text.contains("def Counter.Impl.value (self : Counter.Impl) : Id Int"), text)
        assertEquals(listOf("Counter()", "Counter.bump", "Counter.value"), m.items.map { it.name })
        assertTrue(m.skipped.isEmpty(), m.skipped.joinToString { it.reason })
    }

    @Test fun `a method that is not pure, and a class without a model, are left out with the reason`() {
        val m = lean(counter + "    pub fn show() → int\n        ensures result == model\n        print(n)\n        → start + n\n\n" +
            "class Plain\n    var k: int = 0\n    pub pure fn get() → int\n        ensures result == k\n        → k\n\nfn main()\n    print(Counter(1).show() + Plain().get())\n")
        assertEquals(setOf("Counter.show", "Plain.get"), m.skipped.map { it.name }.toSet())
        assertTrue(m.skipped.first { it.name == "Counter.show" }.reason.contains("not declared pure"), m.skipped.joinToString { it.reason })
        assertTrue(m.skipped.first { it.name == "Plain.get" }.reason.contains("states no `model`"), m.skipped.joinToString { it.reason })
    }

    @Test fun `a method that says nothing of the model leaves it alone only when its body plainly reads`() {
        val log = "class Log\n    var items: [int] = []\n    var reads: int = 0\n\n    model → [int]\n        → items\n\n" +
            "    pub pure fn add(x: int)\n        ensures model == old(model) + [x]\n        items.push(x)\n\n"
        val use = "\npure fn f() → int\n    ensures result == 1\n    let l = Log()\n    l.add(7)\n    → l.count()\n\nfn main()\n    print(f())\n"
        fun count(body: String) = lean(log + "    pub pure fn count() → int\n        ensures result == len(model)\n" + body + use)
        val reads = count("        var n = 0\n        for x in items\n            n += 1\n        → n\n")
        assertTrue(reads.skipped.none { it.name == "f" }, reads.skipped.joinToString { it.reason })
        assertTrue(reads.trusted.first { it.name == "Log.count" }.equation.contains("the model is left alone"), reads.trusted.joinToString { it.equation })
        // A field assigned, a call that changes an array, a change through a second name, another method of the class.
        for (body in listOf(
            "        reads = reads + 1\n        → len(items)\n",
            "        items.push(0)\n        items.pop()\n        → len(items)\n",
            "        let xs = items\n        xs.clear()\n        → 0\n",
            "        add(0)\n        → len(items) - 1\n",
        )) {
            val m = count(body)
            assertTrue(m.skipped.single { it.name == "f" }.reason.contains("not plainly read-only"), body + m.skipped.joinToString { it.reason })
        }
    }

    @Test fun `a second name for an array that can be changed is refused`() {
        val m = lean("pure fn f(a: [int]) → int\n    ensures result == len(a)\n    var b = a\n    b.push(1)\n    → len(a)\n\n" +
            "pure fn g(a: [int]) → int\n    ensures result == len(a)\n    let b = a\n    → len(b)\n\nfn main()\n    print(f([1]) + g([1]))\n")
        assertTrue(m.skipped.single().let { it.name == "f" && it.reason.contains("second name for 'a'") }, m.skipped.joinToString { it.name + ": " + it.reason })
        assertEquals(listOf("g"), m.items.map { it.name })
    }

    @Test fun `the prelude that ships is the one the hand-written cases build against`() {
        assertTrue(File(root, "tests/proofs/lakefile.toml").readText().contains("compiler/src/main/resources/nv/lean"))
        assertTrue(Compiler.leanSupport().getValue("Nordvest.lean").contains("syntax \"nv_hint \""))
    }

    @Test fun `a contract becomes clauses on a definition`() {
        val text = lean(File(cases, "arith_isqrt.nv").readText()).text
        assertTrue(text.contains("def isqrt (n : Int) : Id Int"), text)
        assertTrue(text.contains("  requires 0 ≤ n"), text)
        assertTrue(text.contains("  ensures (result : Int) => result ^ 2 ≤ n ∧ n < (result + 1) ^ 2"), text)
        assertTrue(text.contains("    invariant exit => (0 ≤ r ∧ r ^ 2 ≤ n) ∧ (exit → ¬ (r + 1) ^ 2 ≤ n)"), text)
        assertTrue(text.contains("    decreasing (n - r ^ 2).toNat"), text)
        assertTrue(text.contains("  | spec => nv_hint isqrt"), text)
    }

    @Test fun `a return inside a for loop becomes a flag and a stronger invariant`() {
        val text = lean(File(cases, "arr_find_return.nv").readText()).text
        assertTrue(text.contains("let mut ret : Option Int := none"), text)
        assertTrue(text.contains("| some v => rest = [] ∧"), text)
        assertTrue(text.contains("if let some v := ret then return v"), text)
    }

    @Test fun `only pure functions are written`() {
        val m = lean("fn noisy(x: int) → int\n    print(x)\n    → x\n\npure fn twice(x: int) → int\n    ensures result == 2 * x\n    → x + x\n\nfn main()\n    print(noisy(twice(2)))\n")
        assertTrue(m.text.contains("def twice"), m.text)
        assertFalse(m.text.contains("noisy"), m.text)
        assertEquals(listOf("twice"), m.items.map { it.name })
    }

    @Test fun `what has no model is left out with the reason`() {
        val m = lean("pure fn half(x: float) → float\n    ensures result * 2.0 == x\n    → x / 2.0\n\npure fn fill(xs: [int], v: int)\n    ensures len(xs) == len(old(xs))\n    for i ∈ [0, len(xs)[\n        xs[i] = v\n\nfn main()\n    print(half(3.0))\n")
        assertEquals(setOf("half", "fill"), m.skipped.map { it.name }.toSet())
        assertTrue(m.skipped.first { it.name == "half" }.reason.contains("float"), m.skipped.joinToString { it.reason })
        assertTrue(m.skipped.first { it.name == "fill" }.reason.contains("changes 'xs'"), m.skipped.joinToString { it.reason })
        assertTrue(m.items.isEmpty())
    }

    @Test fun `a call on an array made for its effect is not taken for a value`() {
        val m = lean("pure fn f(n: int) → [int]\n    ensures len(result) == 2\n    var xs = [n, n]\n    xs.insert(0, n)\n    → xs\n\nfn main()\n    print(f(1))\n")
        assertTrue(m.skipped.single().reason.contains("called for its effect"), m.skipped.single().reason)
        assertTrue(m.items.isEmpty())
    }

    @Test fun `a while loop without decreases is written without its contract`() {
        val m = lean("pure fn down(n: int) → int\n    ensures result ≤ 0\n    var k = n\n    while k > 0\n        k = k - 1\n    → k\n\nfn main()\n    print(down(3))\n")
        assertTrue(m.text.contains("def down (n : Int) : Id Int"), m.text)
        assertFalse(m.text.contains("ensures"), m.text)
        assertTrue(m.skipped.single().reason.contains("no `decreases`"), m.skipped.single().reason)
    }

    @Test fun `division and remainder keep their rounding`() {
        val text = lean("pure fn f(a: int, b: int) → int\n    requires b ≠ 0\n    → a ÷ b + a % b + a ÷ 2\n\nfn main()\n    print(f(7, 2))\n").text
        assertTrue(text.contains("idiv a b + imod a b + a / 2"), text)
    }

    @Test fun `an interval after in is arithmetic, not a list of two`() {
        val text = lean("pure fn inside(x: int, lo: int, hi: int) → bool\n    → x ∈ [lo, hi]\n\nfn main()\n    print(inside(1, 0, 2))\n").text
        assertTrue(text.contains("decide (lo ≤ x ∧ x ≤ hi)"), text)
    }

    @Test fun `a library function is its ensures equation, and is listed as trusted`() {
        val m = lean(File(cases, "lib_fold_map.nv").readText())
        assertTrue(m.text.contains("def listMap"), m.text)
        assertTrue(m.text.contains(": List U := list.map f"), m.text)
        assertEquals(setOf("listFold", "listMap"), m.trusted.map { it.name }.toSet())
        assertTrue(m.trusted.first { it.name == "listMap" }.equation.contains("result == list.map(f)"))
    }

    @Test fun `hints go between the library and the program`() {
        val text = (Compiler.lean(File(cases, "lib_fold_map.nv").readText(), "<test>", hints = "hint sumOfSquares => skip") as LeanResult.Module).module.text
        assertTrue(text.indexOf("def listMap") < text.indexOf("hint sumOfSquares"), text)
        assertTrue(text.indexOf("hint sumOfSquares") < text.indexOf("def sumOfSquares"), text)
    }

    @Test fun `a program with errors is not translated`() {
        assertTrue(Compiler.lean("pure fn f() → int\n    → nope\n", "<test>") is LeanResult.Failure)
    }
}
