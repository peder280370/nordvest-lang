package nv.tests

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The library and a program keep their names apart: a library module calls its own, and those of the
 * modules it imports, whatever the program or another module has named the same.
 */
class LibraryNamesTest : NvCompilerTestBase() {

    @Test fun `a function of the program does not stand in for a method that a library class calls by its bare name`() {
        val src = """
            import std.toml

            fn fail(message: str, status: int)
                print("{message} {status}")

            fn main()
                let s = Settings.of("port = 8080")!
                print(s.args(["--prot=1"]).error() ?? "accepted")
                print(Toml.parse("a = ").isErr())
                fail("mine", 2)
        """.trimIndent() + "\n"
        assertEquals("--prot: there is no option 'prot'; did you mean 'port'?\ntrue\nmine 2", runProgramOrSkip(compileOk(src)))
    }

    @Test fun `a name that two modules have is the one of the module the program imports`() {
        // std.io and std.fs each have a public `writeText`; only that of std.io says whether it wrote.
        fun src(first: String, second: String) = """
            import $first
            import $second

            fn main()
                let there = Path("x").exists()
                let wrote: bool = writeText("/nowhere/x", "y")
                print(wrote ∨ there)
        """.trimIndent() + "\n"
        compileOk(src("std.io", "std.fs"))
        assertTrue(compileErrors(src("std.fs", "std.io")).any { "expected bool" in it })
        compileOk(src("std.io", "std.time"))
    }

    @Test fun `two modules that each have a Text are both used in one program`() {
        val src = """
            import std.template
            import std.html
            import std.value

            fn main()
                let page = Template.html("<p>\{\{ name }}</p>")!.render(Map(["name": Str("a < b")]))!
                print(Html.parse(page).first("p")?.text() ?? "none")
                print(Element("i", [:], [Text("x")]).toHtml())
                print(nothing())
        """.trimIndent() + "\n"
        // `nothing` is a helper that std.template keeps to itself: to a program it is no name at all.
        assertTrue(compileErrors(src).single().contains("undefined function 'nothing'"))
        val runs = src.replace("    print(nothing())\n", "")
        assertEquals("a < b\n<i>x</i>", runProgramOrSkip(compileOk(runs)))
    }

    @Test fun `maps with the same entries are equal, in whatever order they were put`() {
        val src = """
            fn main()
                var a = ["x": 1, "y": 2]
                var b = ["y": 2]
                b["x"] = 1
                print(a == b, a == ["x": 1], a == ["x": 1, "y": 3], [["k": [1, 2]]] == [["k": [1, 2]]])
        """.trimIndent() + "\n"
        assertEquals("true false false true", runProgramOrSkip(compileOk(src)))
    }

    @Test fun `a scanner reads a text piece by piece and says where it is`() {
        val src = """
            import std.string

            fn main()
                let s = Scanner("key = 'væ rdi'\nnext line")
                let key = s.word()
                s.skipSpace()
                print(key, s.take("="), s.take("="), s.peek() == ' ')
                s.skipSpace()
                print(s.next() == '\'', s.through("'") ?? "?", s.until("zzz") == nil, s.place())
                print(s.upTo("\n").length, s.line(), s.next() == '\n', s.line(), s.column(), s.rest())
                s.at = 0
                print(s.line(), s.span("yek"), s.atEnd(), Scanner("ab").wellFormed())
        """.trimIndent() + "\n"
        val out = runProgramOrSkip(compileOk(src))
        assertEquals("key true false true\ntrue væ rdi true line 1, column 15\n0 1 true 2 1 next line\n1 key false true", out)
    }
}
