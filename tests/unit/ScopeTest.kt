package nv.tests

import nv.compiler.nir.ElabError
import nv.compiler.nir.Scope
import nv.compiler.parser.Visibility
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** What a file sees of the top-level names of a program: the rules of `Scope`, with no program elaborated. */
class ScopeTest {
    private class Decl(val name: String, val file: String, val vis: Visibility = Visibility.PUBLIC) { override fun toString() = "$name of $file" }

    private class World {
        val scope = Scope(home = { (it as Decl).file }, visibility = { (it as Decl).vis }, module = { it.substringAfterLast('/').removeSuffix(".nv") })
        val names = scope.Names(Decl::class.java)
        fun declare(d: Decl): Decl {
            scope.tables.getOrPut(d.file) { HashMap() }[d.name] = d
            scope.seenFrom(d.file) { names[d.name] = d }
            return d
        }
        fun import(from: String, vararg files: String) { scope.imports.getOrPut(from) { LinkedHashSet() } += files }
        fun from(file: String, name: String): Decl? = scope.seenFrom(file) { names[name] }
    }

    @Test
    fun `a file's own declaration stands in front of one it imports`() {
        val w = World()
        val own = w.declare(Decl("area", "/p/a.nv")); w.declare(Decl("area", "/p/b.nv"))
        w.import("/p/a.nv", "/p/b.nv")
        assertSame(own, w.from("/p/a.nv", "area"))
    }

    @Test
    fun `a file sees what it imports and nothing else of the program`() {
        val w = World()
        val b = w.declare(Decl("area", "/p/b.nv")); w.declare(Decl("volume", "/p/c.nv")); w.declare(Decl("main", "/p/a.nv"))
        w.import("/p/a.nv", "/p/b.nv")
        assertSame(b, w.from("/p/a.nv", "area"))
        assertNull(w.from("/p/a.nv", "volume"))
    }

    @Test
    fun `a name that two imported files both give must be said in full`() {
        val w = World()
        w.declare(Decl("area", "/p/b.nv")); w.declare(Decl("area", "/p/c.nv")); w.declare(Decl("main", "/p/a.nv"))
        w.import("/p/a.nv", "/p/b.nv", "/p/c.nv")
        val e = assertThrows(ElabError::class.java) { w.from("/p/a.nv", "area") }
        assertTrue("declared in b and c" in e.message!! && "`b.area`" in e.message!!, e.message)
    }

    @Test
    fun `of two imported declarations of a name, one that is private to its file is no rival`() {
        val w = World()
        w.declare(Decl("area", "/p/b.nv", Visibility.FILE_PRIVATE)); val c = w.declare(Decl("area", "/p/c.nv")); w.declare(Decl("main", "/p/a.nv"))
        w.import("/p/a.nv", "/p/b.nv", "/p/c.nv")
        assertSame(c, w.from("/p/a.nv", "area"))
    }

    @Test
    fun `the library's own code means the library's declaration, and a program means its own`() {
        val w = World()
        val theirs = w.declare(Decl("mean", "<std>/stats.nv")); val mine = w.declare(Decl("mean", "/p/a.nv"))
        assertSame(theirs, w.from("<std>/stats.nv", "mean"))
        assertSame(mine, w.from("/p/a.nv", "mean"))
        // A file of the program that declares no `mean` and imports none still finds the library's.
        w.declare(Decl("other", "/p/b.nv"))
        assertSame(theirs, w.from("/p/b.nv", "mean"))
    }

    @Test
    fun `a library module means the names of the modules it imports, whatever another module was loaded since`() {
        val w = World()
        val xml = w.declare(Decl("Text", "<std>/xml.nv")); w.declare(Decl("main", "<std>/html.nv"))
        val template = w.declare(Decl("Text", "<std>/template.nv", Visibility.FILE_PRIVATE))
        w.scope.libraryImports.getOrPut("<std>/html.nv") { LinkedHashSet() } += "<std>/xml.nv"
        assertSame(xml, w.from("<std>/html.nv", "Text"))
        assertSame(template, w.from("<std>/template.nv", "Text"))
        // A program that names it gets the public one, and never what a module keeps to itself.
        w.declare(Decl("main", "/p/a.nv"))
        assertSame(xml, w.from("/p/a.nv", "Text"))
    }

    @Test
    fun `the library's own code never means a declaration of the program`() {
        val w = World()
        w.declare(Decl("parse", "<std>/toml.nv")); w.declare(Decl("fail", "/p/a.nv"))
        assertNull(w.from("<std>/toml.nv", "fail"))
    }

    @Test
    fun `what a file keeps to itself or to its directory is refused from elsewhere`() {
        val w = World()
        w.scope.file = "/p/a.nv"
        w.scope.checkVisible("f", "/p/a.nv", Visibility.FILE_PRIVATE, null)
        w.scope.checkVisible("f", "/p/b.nv", Visibility.PUBLIC, null)
        w.scope.checkVisible("f", "/p/b.nv", Visibility.PACKAGE, null)
        w.scope.checkVisible("f", "<std>/io.nv", Visibility.FILE_PRIVATE, null)
        assertTrue("private to b.nv" in assertThrows(ElabError::class.java) { w.scope.checkVisible("f", "/p/b.nv", Visibility.FILE_PRIVATE, null) }.message!!)
        assertTrue("only inside its package" in assertThrows(ElabError::class.java) { w.scope.checkVisible("f", "/q/b.nv", Visibility.PACKAGE, null) }.message!!)
    }

    @Test
    fun `the file names are seen from is put back, also when what ran in between failed`() {
        val w = World()
        w.scope.file = "/p/a.nv"
        runCatching { w.scope.seenFrom("/p/b.nv") { error("no") } }
        assertEquals("/p/a.nv", w.scope.file)
    }
}
