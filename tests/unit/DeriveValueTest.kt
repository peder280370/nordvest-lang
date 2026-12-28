package nv.tests

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/**
 * `@derive(Value)`: what it refuses, and that what it writes is checked as the program's own code is.
 * What the two methods do is the conformance program `derive_value`.
 */
class DeriveValueTest : NvCompilerTestBase() {
    @Test fun `a field it has no form for is said, with the way out`() {
        val errors = compileErrors("""
            @derive(Value)
            class Reading(at: (int, int), label: str)
            fn main()
                print(1)
        """)
        assertTrue(errors.any { it.startsWith("@derive(Value) cannot write the field 'at' of type (") || it.startsWith("@derive(Value) cannot write the field 'at'") }, "$errors")
        assertTrue(errors.any { it.contains("by hand") }, "$errors")
    }

    @Test fun `a generic type is refused`() {
        val errors = compileErrors("""
            @derive(Value)
            class Box<T>(item: T)
            fn main()
                print(1)
        """)
        assertTrue(errors.any { it.startsWith("@derive(Value) is not for a generic type") }, "$errors")
    }

    @Test fun `a field whose type has no toValue is an error of the program`() {
        val errors = compileErrors("""
            class Plain(n: int)
            @derive(Value)
            class Holder(inner: Plain)
            fn main()
                print(Holder(Plain(1)).toValue().toJson())
        """)
        assertTrue(errors.any { it.contains("toValue") || it.contains("fromValue") }, "$errors")
    }

    @Test fun `an outline says the two methods, which are in no line of the source`() {
        val outline = nv.compiler.doc.Outline.of("@derive(Value)\npub class Doc(pub name: str)\n\n@derive(Value)\nrecord Own(n: int)\n    pub fn toValue() → Value\n        → Int(n)\n", "<test>")!!
        val doc = outline.entries.first { it.name == "Doc" }
        assertEquals(listOf("pub fn toValue() → Value", "pub static fn fromValue(v: Value) → Result<Doc, str>", "pub fn field(name: str) → any?", "pub fn setField(name: str, to: any) → bool"), doc.members.map { it.signature })
        assertTrue(doc.members.all { it.pub && it.doc != null } && doc.members[1].doc!!.fields.containsKey("Err"))
        assertEquals(listOf("toValue", "fromValue"), outline.entries.first { it.name == "Own" }.members.map { it.name }, "the one it writes itself, and the one that is derived")
    }

    @Test fun `a class is given a setter by field name, and a weak field is no part of its value`() {
        val ir = compileOk("""
            @derive(Value)
            class Page(number: int)
                weak var doc: Doc? = nil
            @derive(Value)
            class Doc(name: str)
                var id: int? = nil
                var pages: [Page] = []
                var tags: [str] = []
                let fixed: int = 1
            fn given<T>(item: T, field: str, to: any) → bool
                let held: any = item
                let s = held as? Fielded ?? → false
                → s.setField(field, to)
            fn back<T>(held: any) → T
                → held as! T
            fn main()
                let d = Doc("a")
                let p = Page(1)
                let pages: [any] = [p]
                let tags: [any] = ["x"]
                println("{d.setField("pages", pages)} {d.setField("tags", tags)} {d.setField("id", 7)} {d.setField("id", "x")} {d.setField("fixed", 2)} {d.setField("name", "b")} {d.setField("pages", tags)}")
                println("{given(p, "doc", d)} {given(p, "doc", p)} {given(3, "doc", d)}")
                println("{d.pages[0] == p} {(p.doc!) == d} {d.id ?? 0} {d.tags}")
                println(d.toValue().toJson())
                let again: Doc = back(d)
                let n: int = back(5)
                println("{again == d} {n}")
                let id = d.field("id") ?? → println("no id")
                let held = d.field("pages") ?? → println("no pages")
                println("{id as? int ?? 0} {len(Fields.items(held) ?? [])} {d.field("name") ?▷ _.toString() ?? "?"} {p.field("doc") ≠ nil} {d.field("nope") == nil}")
        """.trimIndent())
        assertEquals("true true true false false false false\ntrue false false\ntrue true 7 [\"x\"]\n{\"name\":\"a\",\"id\":7,\"pages\":[{\"number\":1}],\"tags\":[\"x\"],\"fixed\":1}\ntrue 5\n7 1 a true true", runProgramOrSkip(ir)?.trim() ?: return)
    }

    @Test fun `a class given for a generic interface settles its type parameter`() {
        val ir = compileOk("""
            interface Source<T>
                fn one() → T
            class Fixed<T>(item: T) : Source<T>
                fn one() → T
                    → item
            fn first<U>(of: Source<U>) → U
                → of.one()
            fn main()
                println(first(Fixed<str>("a")).length + first(Fixed<int>(41)))
        """.trimIndent())
        assertEquals("42", runProgramOrSkip(ir)?.trim() ?: return)
    }

    @Test fun `inside a type a bare name is the type's own before a function of the file`() {
        val ir = compileOk("""
            fn label(n: int) → str
                → "the file's {n}"
            class Box(n: int)
                fn label(k: int) → str
                    → "the box's {k}"
                fn both() → str
                    → label(n)
            fn main()
                println("{Box(3).both()}, {label(4)}")
        """.trimIndent())
        assertEquals("the box's 3, the file's 4", runProgramOrSkip(ir)?.trim() ?: return)
    }

    @Test fun `an any is not asked whether it is an array of something`() {
        val errors = compileErrors("fn f(x: any) → bool\n    → x is [str]\nfn main()\n    print(f(1))\n")
        assertTrue(errors.any { it.contains("cannot be asked whether it is") }, "$errors")
    }

    @Test fun `the methods are those of the type`() {
        val ir = compileOk("""
            @derive(Value, Eq)
            record Point(x: int, y: float, label: str?)
            fn main()
                let p = Point(1, 2.5, nil)
                let v = p.toValue()
                println(v.toJson())
                println((Point.fromValue(v) ?? Point(0, 0.0, "none")) == p)
                println(Point.fromValue(Map(["x": Int(1), "y": Int(2)])) ?▷ _.y ?? -1.0)
                println(Point.fromValue(Map(["x": Int(1)])).error() ?? "read")
        """)
        assertEquals("{\"x\":1,\"y\":2.5,\"label\":null}\ntrue\n2.0\n'y' is missing", runProgramOrSkip(ir))
    }
}
