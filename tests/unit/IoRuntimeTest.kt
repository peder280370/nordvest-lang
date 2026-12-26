package nv.tests

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Tests for IoRuntime: std.io file operations (nv_file_*).
 */
class IoRuntimeTest : NvCompilerTestBase() {

    @Test fun `stdlib io module has IOError and File operations`() {
        val f = File(projectDir(), "stdlib/std/io.nv")
        assertTrue(f.exists())
        val c = f.readText()
        assertTrue(c.contains("sealed class IOError"),   "IOError sealed class missing")
        assertTrue(c.contains("nv_file_open_read"),      "nv_file_open_read @extern missing")
        assertTrue(c.contains("nv_file_open_write"),     "nv_file_open_write @extern missing")
        assertTrue(c.contains("nv_file_close"),          "nv_file_close @extern missing")
        assertTrue(c.contains("nv_file_read_line"),      "nv_file_read_line @extern missing")
        assertTrue(c.contains("nv_file_read_all"),       "nv_file_read_all @extern missing")
        assertTrue(c.contains("nv_file_write"),          "nv_file_write @extern missing")
        assertTrue(c.contains("nv_file_exists"),         "nv_file_exists @extern missing")
    }

    @Test fun `IO runtime functions are defined in the C runtime`() {
        compileOk("module test\nfn main()\n    println(\"ok\")")
        assertTrue(runtimeDefines("nv_file_open_read"),   "nv_file_open_read missing")
        assertTrue(runtimeDefines("nv_file_close"),      "nv_file_close missing")
        assertTrue(runtimeDefines("nv_file_write"),      "nv_file_write missing")
        assertTrue(runtimeDefines("nv_file_read_line"),   "nv_file_read_line missing")
        assertTrue(runtimeDefines("nv_file_read_all"),    "nv_file_read_all missing")
        assertTrue(runtimeDefines("nv_file_exists"),       "nv_file_exists missing")
    }

    @Test fun `program using file operations compiles`() {
        val ir = compileOk("""
            module test
            @extern(fn: "nv_file_open_write")  pub fn fileOpenWrite(path: str) → str?
            @extern(fn: "nv_file_close")       pub fn fileClose(file: str)
            @extern(fn: "nv_file_writeln")     pub fn fileWriteln(file: str, s: str)
            @extern(fn: "nv_file_exists")      pub fn fileExists(path: str) → bool
            fn main()
                if fileExists("/tmp")
                    println("tmp exists")
        """.trimIndent())
        assertTrue(ir.contains("@nv_file_exists"))
    }

    @Test fun `file write and read run correctly`() {
        assumeTrue(clangAvailable())
        val ir = compileOk("""
            module test
            @extern(fn: "nv_file_open_write")  pub fn fileWrite(path: str) → str?
            @extern(fn: "nv_file_open_read")   pub fn fileRead(path: str) → str?
            @extern(fn: "nv_file_close")       pub fn fileClose(file: str)
            @extern(fn: "nv_file_write")       pub fn fileWriteStr(file: str, s: str)
            @extern(fn: "nv_file_read_all")    pub fn fileReadAll(file: str) → str
            @extern(fn: "nv_file_exists")      pub fn fileExists(path: str) → bool
            fn main()
                let path = "/tmp/nv_io_test.txt"
                let wf = fileWrite(path)
                if let f = wf
                    fileWriteStr(f, "hello from nordvest")
                    fileClose(f)
                if fileExists(path)
                    let rf = fileRead(path)
                    if let f2 = rf
                        let content = fileReadAll(f2)
                        fileClose(f2)
                        println(content)
        """.trimIndent())
        val out = runProgram(ir)
        assertEquals("hello from nordvest", out)
    }

    @Test fun `lines and bytes of a file come as sequences`() {
        val path = java.io.File.createTempFile("nv_io_stream", ".txt").also { it.deleteOnExit() }.absolutePath.replace("\\", "/")
        val ir = compileOk("""
            import std.io
            import std.bytes
            fn main()
                let path = "$path"
                if let out = File.create(path)
                    out.writeBytes(Bytes.of("one\ntwo\nthree\n".bytes()))
                    out.close()
                print(fileLines(path).map(l → l.length).toArray())
                print(fileLines(path).take(1).toArray())
                if let f = File.open(path)
                    print(f.chunks(5).map(piece → piece.length).toArray())
                    print("{f.readBytes(4)}")
                    f.close()
                print(fileLines("{path}.none").count())
        """.trimIndent())
        assertEquals("[3, 3, 5]\n[\"one\"]\n[5, 5, 4]\nnil\n0", runProgram(ir, env = mapOf("NV_GC" to "stress")))
    }
}
