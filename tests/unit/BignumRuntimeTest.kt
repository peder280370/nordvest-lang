package nv.tests

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode
import java.util.Random

/**
 * std.bignum against the JDK's BigInteger and BigDecimal, on numbers made from a fixed seed.
 * What the module offers is the conformance programs `lib_bignum` and `lib_decimal`.
 */
class BignumRuntimeTest : NvCompilerTestBase() {
    @Test fun `the runtime defines what the module calls`() {
        val module = java.io.File(projectDir(), "stdlib/std/bignum.nv").readText()
        val called = Regex("""@extern\(fn: "(nv_big_\w+)"\)""").findAll(module).map { it.groupValues[1] }.toList()
        assertTrue(called.size >= 20, "std.bignum declares the functions: $called")
        for (name in called) assertTrue(runtimeDefines(name), "$name is not defined in the runtime")
    }

    private fun floorDiv(a: BigInteger, b: BigInteger): BigInteger {
        val (q, r) = a.divideAndRemainder(b)
        return if (r.signum() != 0 && r.signum() != b.signum()) q - BigInteger.ONE else q
    }

    @Test fun `whole numbers agree with BigInteger`() {
        val random = Random(20261229)
        // Sizes on both sides of where multiplication changes its method, and of a word.
        val pairs = listOf(1 to 1, 31 to 32, 64 to 33, 200 to 64, 2000 to 900, 3000 to 2990, 9000 to 9000, 20000 to 300).flatMap { (m, n) ->
            listOf(BigInteger(m, random) to BigInteger(n, random).add(BigInteger.ONE), BigInteger(m, random).negate() to BigInteger(n, random).add(BigInteger.ONE),
                BigInteger(m, random) to BigInteger(n, random).add(BigInteger.ONE).negate())
        }
        val source = StringBuilder("import std.bignum\nfn big(text: str) → BigInt\n    → BigInt.parse(text)!\n\nfn main()\n")
        val expected = mutableListOf<String>()
        for ((a, b) in pairs) {
            source.append("    row(big(\"$a\"), big(\"$b\"))\n")
            val m = b.abs()
            expected += listOf(a + b, a - b, a * b, floorDiv(a, b), a.rem(b), a.divide(b), a.mod(m), a.gcd(b), a.abs().sqrt(), a.shiftLeft(77), a.shiftRight(13),
                a.modPow(BigInteger.valueOf(65537), m), a.pow(3), a.and(b), a.or(b), a.xor(b), a.and(b.negate()), a.negate().xor(b)).joinToString(" ") + " ${a.compareTo(b).coerceIn(-1, 1)} ${a.abs().bitLength()} ${a.toString(36)}"
        }
        source.append("""
            |
            |fn row(a: BigInt, b: BigInt)
            |    let m = b.abs()
            |    println("{a + b} {a - b} {a * b} {a ÷ b} {a.remainder(b)} {a.quotient(b)} {a.mod(m)} {a.gcd(b)} {a.abs().sqrt()} {a.shl(77)} {a.shr(13)} {a.modPow(BigInt.of(65537), m)} {a ^ 3} {a & b} {a | b} {a ⊕ b} {a & -b} {-a ⊕ b} {a.compare(b)} {a.bitLength} {a.inRadix(36)}")
            |""".trimMargin())
        assertEquals(expected.joinToString("\n"), runProgramOrSkip(compileOk(source.toString())))
    }

    @Test fun `decimals agree with BigDecimal in every way of rounding`() {
        val random = Random(7)
        val modes = listOf("HalfEven" to RoundingMode.HALF_EVEN, "HalfUp" to RoundingMode.HALF_UP, "HalfDown" to RoundingMode.HALF_DOWN, "Up" to RoundingMode.UP,
            "Down" to RoundingMode.DOWN, "Ceiling" to RoundingMode.CEILING, "Floor" to RoundingMode.FLOOR)
        val source = StringBuilder("import std.bignum\nfn d(text: str) → Decimal\n    → Decimal.parse(text)!\n\nfn main()\n")
        val expected = mutableListOf<String>()
        repeat(40) { i ->
            val a = BigDecimal(BigInteger(40 + i, random).let { if (i % 3 == 0) it.negate() else it }, i % 9)
            val b = BigDecimal(BigInteger(1 + i % 30, random).add(BigInteger.ONE).let { if (i % 4 == 0) it.negate() else it }, i % 5)
            val (name, mode) = modes[i % modes.size]
            source.append("    row(d(\"${a.toPlainString()}\"), d(\"${b.toPlainString()}\"), Rounding.$name)\n")
            expected += listOf(a + b, a - b, a * b, a.divide(b, 6, mode), a.setScale(1, mode), a.divide(b, 0, mode)).joinToString(" ") { it.toPlainString() } +
                " ${a.compareTo(b).coerceIn(-1, 1)}"
        }
        // Halves, where the ways differ.
        for (text in listOf("0.5", "1.5", "2.5", "-0.5", "-1.5", "-2.5", "0.25", "-0.35", "1.05")) for ((name, mode) in modes) {
            source.append("    println(d(\"$text\").round(${if (text.length > 4) 1 else 0}, Rounding.$name))\n")
            expected += BigDecimal(text).setScale(if (text.length > 4) 1 else 0, mode).toPlainString()
        }
        source.append("""
            |
            |fn row(a: Decimal, b: Decimal, mode: Rounding)
            |    println("{a + b} {a - b} {a * b} {a.divide(b, 6, mode)} {a.round(1, mode)} {a.divide(b, 0, mode)} {a.compare(b)}")
            |""".trimMargin())
        assertEquals(expected.joinToString("\n"), runProgramOrSkip(compileOk(source.toString())))
    }

    @Test fun `numbers survive a collection at every allocation`() {
        val ir = compileOk("""
            import std.bignum
            fn main()
                var product = BigInt.of(1)
                for i in [1, 60]
                    product = product * BigInt.of(i)
                println(product)
                println(product.sqrt())
                println(Decimal.parse("1")!.divide(Decimal.parse("7")!, 30))
        """)
        val calm = runProgramOrSkip(ir)
        assertEquals("8320987112741390144276341183223364380754172606361245952449277696409600000000000000", calm.lines()[0])
        assertEquals("0.142857142857142857142857142857", calm.lines()[2])
        assertEquals(calm, runProgramOrSkip(ir, env = mapOf("NV_GC" to "stress")))
    }

    @Test fun `what cannot be done panics and says why`() {
        val out = runProgramOrSkip(compileOk("""
            import std.bignum
            import std.test
            fn main()
                println(panicMessage(() → BigInt.of(1) ÷ BigInt.of(0)) ?? "no panic")
                println(panicMessage(() → BigInt.of(-4).sqrt()) ?? "no panic")
                println(panicMessage(() → Decimal.of(1).divide(Decimal.of(0), 2)) ?? "no panic")
        """))
        assertEquals(3, out.lines().size, out)
        assertTrue(out.lines().none { it == "no panic" }, out)
        assertTrue(out.lines().all { it.contains("requires") }, out)
    }
}
