package nv.tests

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** What is done with a value that may be missing without an `if` around it: leaving after `??`, the pipe `?|>`, and nil among the arms of a match. */
class OptionalFlowTest : NvCompilerTestBase() {

    private fun prints(src: String) = runProgramOrSkip(compileOk(src))

    @Test fun `leaving the function after a nil`() = assertEquals("8\n-1", prints("""
        fn double(s: str) → int
            let n = s.toInt() ?? → -1
            → n * 2
        fn main()
            print(double("4"))
            print(double("four"))
    """))

    @Test fun `return with no value, break and continue`() = assertEquals("1\n3\nstop\ndone", prints("""
        fn show(words: [str])
            for w in words
                if w == "stop"
                    print(w)
                    let none: int? = nil
                    let n = none ?? return
                    print(n)
                print(w.toInt() ?? continue)
        fn main()
            show(["1", "x", "3", "stop", "5"])
            for w in ["a"]
                let n = w.toInt() ?? break
                print(n)
            print("done")
    """))

    @Test fun `throw after a nil or a failure`() = assertEquals("Ok(3)\nErr(\"no number: x\")\nErr(\"wrapped\")", prints("""
        fn parse(s: str) throws str → int
            → s.toInt() ?? throw "no number: {s}"
        fn again(s: str) throws str → int
            let n = parse(s) ?? throw "wrapped"
            → n
        fn main()
            print(parse("3"))
            print(parse("x"))
            print(again("x"))
    """))

    @Test fun `a Result left with a value of the function`() = assertEquals("4 0", prints("""
        fn orZero(r: Result<int>) → int
            let v = r ?? → 0
            → v
        fn main()
            print("{orZero(Ok(4))} {orZero(Err("no"))}")
    """))

    @Test fun `the pipe passes a value on and nil through`() = assertEquals("5\nnil\n0\n7", prints("""
        fn length(s: str) → int
            → s.length
        fn main()
            let some: str? = "hello"
            let none: str? = nil
            print("{some ?|> length(_)}")
            print("{none ?▷ length(_)}")
            print(none ?|> length(_) ?? 0)
            print("14".toInt() ?|> _ ÷ 2 ?? -1)
    """))

    @Test fun `the pipe on what is never nil is an error`() {
        val errors = compileErrors("fn main()\n    print(\"{\"a\" ?|> _.length}\")\n")
        assertTrue(errors.any { "never nil" in it }, "got: $errors")
    }

    @Test fun `the pipe on a Result passes the error by`() = assertEquals("6\n-1\n-1", prints("""
        fn parse(s: str) → Result<int, str>
            let n = s.toInt() ?? → Err("not a number")
            → Ok(n)
        fn half(n: int) → Result<int, str>
            → if n % 2 == 0 then Ok(n ÷ 2) else Err("odd")
        fn main()
            print(parse("4") ?▷ half(_) ?▷ _ * 3 ?? -1)
            print(parse("5") ?▷ half(_) ?▷ _ * 3 ?? -1)
            print(parse("x") ?|> half(_) ?? -1)
    """))

    @Test fun `steps of a pipe on a Result fail with one type of error`() {
        val errors = compileErrors("fn a() → Result<int, str>\n    → Ok(1)\nfn b(n: int) → Result<int, int>\n    → Ok(n)\nfn main()\n    _ = a() ?▷ b(_)\n")
        assertTrue(errors.any { "one Result cannot hold both" in it }, "got: $errors")
    }

    @Test fun `what a function that returns nothing gives is not used`() {
        val tally = "class Tally\n    pub var n: int = 0\n    pub fn add(k: int)\n        n += k\n"
        for ((line, says) in listOf("print(t.add(2).toString())" to "`add` returns nothing", "print(\"{t.add(2)}\")" to "`add` returns nothing", "print(t.add(2).n)" to "to be asked for `n`")) {
            val errors = compileErrors(tally + "fn main()\n    let t = Tally()\n    $line\n")
            assertTrue(errors.any { says in it || "returns nothing" in it || "has no value" in it }, "$line got: $errors")
        }
    }

    @Test fun `a value and nil as arms are a nullable`() = assertEquals("3 nil", prints("""
        fn value(r: Result<int>) → int?
            let v = match r
                Ok(n): n
                Err(e): nil
            → v
        fn main()
            print("{value(Ok(3))} {value(Err("no"))}")
    """))

    @Test fun `after a nil arm the binding is not nullable`() = assertEquals("none\n6", prints("""
        fn show(n: int?) → str
            match n
                nil: → "none"
                v: → "{v * 2}"
        fn main()
            print(show(nil))
            print(show(3))
    """))

    @Test fun `a nullable number from a function, taken apart at once, is the same number`() {
        val ir = compileOk("""
            fn half(n: int) → int?
                → if n % 2 == 0 then n ÷ 2 else nil
            fn ratio(a: float, b: float) → float?
                if b == 0.0
                    → nil
                → a / b
            fn even(n: int) → bool?
                → if n < 0 then nil else n % 2 == 0
            fn main()
                var total = 0
                for i in [0, 1000[
                    total += half(i) ?? 0
                print(total)
                if let r = ratio(1.0, 4.0)
                    print(r)
                print(ratio(1.0, 0.0) ?? -1.0)
                print("{even(4) ?? false} {even(-1) ?? true} {half(0) ?? 9}")
                let kept = half(8)
                print("{kept}")
        """)
        val expected = "124750\n0.25\n-1.0\ntrue true 0\n4"
        assertEquals(expected, runProgramOrSkip(ir))
        assertEquals(expected, runProgramOrSkip(ir, env = mapOf("NV_GC" to "stress")))
    }

    @Test fun `a jump where there is nothing to leave is an error`() {
        assertTrue(compileErrors("fn main()\n    let s: int? = nil\n    let n = s ?? break\n    print(n)\n").isNotEmpty())
    }
}
