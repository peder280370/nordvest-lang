package nv.tests

import nv.compiler.Compiler
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

/** Which names a program may use where, and what each use refers to. */
class NameResolutionTest {

    private fun accepted(src: String) {
        val errs = checkErrors(src.trimIndent() + "\n").map { it.message }
        assertTrue(errs.isEmpty(), "Expected no errors but got: $errs")
    }

    /** The program is rejected, with a message that mentions each of [words]. */
    private fun rejected(src: String, vararg words: String) {
        val errs = checkErrors(src.trimIndent() + "\n").map { it.message }
        assertTrue(errs.isNotEmpty(), "Expected an error")
        for (w in words) assertTrue(errs.any { w in it }, "Expected an error mentioning '$w' but got: $errs")
    }

    /** Line (from 1) of the declaration that the use of [name] on [line] refers to. */
    private fun definitionLine(src: String, name: String, line: Int): Int? {
        val a = Compiler.analyze(src.trimIndent() + "\n", "<test>")
        assertEquals(emptyList<String>(), a.errors.map { it.message })
        return a.uses.first { it.name == name && it.line == line }.definition?.line
    }

    @Nested
    inner class BuiltIns {
        @Test fun `the built-in types are known`() = accepted("""
            fn a(x: int) → int
                → x
            fn b(x: bool) → bool
                → x
            fn c(x: str) → str
                → x
            fn d(x: float) → float
                → x
            fn e(x: char) → char
                → x
        """)

        @Test fun `print and println are known`() = accepted("fn main()\n    print(\"a\")\n    println(\"b\")\n")

        @Test fun `nil, true and false are known`() = accepted("""
            fn a() → str?
                → nil
            fn b() → bool
                → true ∧ ¬false
        """)
    }

    @Nested
    inner class ForwardReferences {
        @Test fun `a function can call one declared later`() = accepted("""
            fn a() → int
                → b()
            fn b() → int
                → 42
        """)

        @Test fun `a class can be used before its declaration`() = accepted("""
            fn make() → Point
                → Point(1.0, 2.0)
            class Point(x: float, y: float)
        """)

        @Test fun `a top-level let can be read by a function declared before it`() = accepted("""
            fn f() → int
                → x
            let x = 42
        """)

        @Test fun `a sealed class can be used before its declaration`() = accepted("""
            fn describe(s: Shape) → str
                → "shape"
            sealed class Shape
                Circle(radius: float)
                Rect(w: float, h: float)
        """)
    }

    @Nested
    inner class Scopes {
        @Test fun `an inner block sees an outer variable`() = accepted("""
            fn f() → int
                let x = 1
                if true
                    → x
                → 0
        """)

        @Test fun `an inner let may shadow an outer one`() {
            val src = """
                fn f() → int
                    let x = 1
                    if true
                        let x = 2
                        → x
                    → x
            """
            accepted(src)
            assertEquals(4, definitionLine(src, "x", 5))
            assertEquals(2, definitionLine(src, "x", 6))
        }

        @Test fun `a for-loop variable is in scope in the body`() = accepted("""
            fn f()
                for i in [1, 2, 3]
                    println(i)
        """)

        @Test fun `a for-loop variable is not in scope after the loop`() = rejected("""
            fn f()
                for i in [1, 2, 3]
                    println(i)
                println(i)
        """, "'i'")

        @Test fun `a variable declared in a branch is not in scope after it`() = rejected("""
            fn f(c: bool) → int
                if c
                    let inner = 1
                → inner
        """, "'inner'")

        @Test fun `parameters are in scope in the body`() = accepted("""
            fn add(a: int, b: int) → int
                → a + b
        """)

        @Test fun `a lambda parameter is in scope in its body and captures work`() = accepted("""
            fn f() → int
                let k = 10
                let g = x → x + k
                → g(1)
        """)

        @Test fun `match bindings are in scope in their arm only`() = rejected("""
            sealed class Shape
                Circle(radius: float)
                Square(side: float)
            fn f(s: Shape) → float
                match s
                    Circle(r): → r
                    Square(d): → r
        """, "'r'")

        @Test fun `fields are in scope in methods`() = accepted("""
            class Counter(start: int)
                var count: int = 0
                fn bump() → int
                    count = count + start
                    → count
        """)
    }

    @Nested
    inner class Duplicates {
        @Test fun `two functions with the same name and parameters`() =
            rejected("fn foo() → int\n    → 1\nfn foo() → int\n    → 2\n", "foo")

        @Test fun `two types with the same name`() =
            rejected("class Foo(a: int)\nclass Foo(b: str)\n", "Foo")

        @Test fun `two parameters with the same name`() =
            rejected("fn f(x: int, x: int) → int\n    → x\n", "'x'")

        @Test fun `two fields with the same name`() =
            rejected("class P(x: int)\n    var x: int = 0\n", "'x'")

        @Test fun `a second let of the same name in one block shadows the first`() = accepted("""
            fn f() → str
                let x = 1
                let x = "now a string"
                → x
        """)
    }

    @Nested
    inner class Undefined {
        @Test fun `an undefined function`() = rejected("fn f()\n    ghost()\n", "ghost")
        @Test fun `an undefined parameter type`() = rejected("fn f(x: Phantasm) → int\n    → 1\n", "Phantasm")
        @Test fun `an undefined variable`() = rejected("fn f() → int\n    → missing\n", "missing")
        @Test fun `an undefined return type`() = rejected("fn f() → Ghost\n    → Ghost()\n", "Ghost")
        @Test fun `an undefined member`() = rejected("class A(x: int)\nfn f(a: A) → int\n    → a.y\n", "'y'")
        @Test fun `an undefined method`() = rejected("class A(x: int)\nfn f(a: A) → int\n    → a.go()\n", "'go'")
    }

    @Nested
    inner class Imports {
        @Test fun `a library module can be imported and used by its name`() = accepted("""
            import std.math
            fn f() → float
                → math.sqrt(2.0)
        """)

        @Test fun `a library module can be imported under another name`() = accepted("""
            import std.math as m
            fn f() → float
                → m.sqrt(2.0)
        """)

        @Test fun `a library class can be constructed without an import`() = accepted("""
            fn f() → int
                let s = Stack<int>()
                s.push(1)
                → s.size()
        """)

        @Test fun `a library class's static function can be called without an import`() = accepted("""
            fn f() → str
                → Path.of("a/b.txt").name()
        """)

        @Test fun `a module that does not exist`() = rejected("import nowhere.nothing\nfn main()\n    println(1)\n", "nowhere.nothing")

        @Test fun `a member a module does not have`() = rejected("import std.math\nfn f() → float\n    → math.nothing(2.0)\n", "nothing")
    }

    @Nested
    inner class Uses {
        @Test fun `a call refers to the function's declaration`() {
            assertEquals(1, definitionLine("fn foo() → int\n    → 1\nfn bar() → int\n    → foo()\n", "foo", 4))
        }

        @Test fun `a read refers to the let`() {
            assertEquals(2, definitionLine("fn f() → int\n    let x = 42\n    → x\n", "x", 3))
        }

        @Test fun `a read of a parameter refers to the parameter`() {
            assertEquals(1, definitionLine("fn f(n: int) → int\n    → n\n", "n", 2))
        }

        @Test fun `a constructor call refers to the class`() {
            assertEquals(1, definitionLine("class Dog(name: str)\nfn f() → Dog\n    → Dog(\"Rex\")\n", "Dog", 3))
        }

        @Test fun `a file with only literals records no uses`() {
            assertTrue(Compiler.analyze("fn f() → int\n    → 42\n", "<test>").uses.isEmpty())
        }

        @Test fun `a built-in has no source definition`() {
            val a = Compiler.analyze("fn main()\n    print(\"hi\")\n", "<test>")
            assertTrue(a.uses.none { it.definition != null })
        }
    }
}
