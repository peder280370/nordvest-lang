package nv.tests

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.Random
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import java.util.zip.InflaterInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * std.archive against the JDK's java.util.zip (which is zlib): each reads what the other wrote.
 * What the module offers is the conformance programs `lib_archive`, `lib_zip` and `lib_tar`.
 */
class ArchiveRuntimeTest : NvCompilerTestBase() {
    @Test fun `the runtime defines what the module calls`() {
        for (name in listOf("nv_deflate_expand", "nv_deflate_compress", "nv_deflate_adler32", "nv_hash_crc32_bytes",
            "nv_deflate_expand_through", "nv_deflate_compress_through", "nv_hash_crc32_more", "nv_file_seek")) assertTrue(runtimeDefines(name), name)
    }

    /** Bytes that compress in part: words repeated, runs, and stretches with no pattern. */
    private fun sample(size: Int, seed: Long): ByteArray {
        val random = Random(seed)
        val words = listOf("fjord", "nordvest", "blåbær", "0123456789", "the ", "\n", "  ")
        val out = ByteArrayOutputStream()
        while (out.size() < size) when (random.nextInt(5)) {
            0 -> out.write(ByteArray(random.nextInt(40)).also { random.nextBytes(it) })
            1 -> out.write(ByteArray(random.nextInt(600)) { 7 })
            else -> out.write(words[random.nextInt(words.size)].toByteArray())
        }
        return out.toByteArray().copyOf(size)
    }

    private fun inTemp(body: (File) -> Unit) {
        val dir = Files.createTempDirectory("nv_archive_").toFile()
        try { body(dir) } finally { dir.deleteRecursively() }
    }

    private fun nv(path: File) = path.absolutePath.replace("\\", "\\\\")

    @Test fun `what zlib compressed is expanded, at every level and strategy`() = inTemp { dir ->
        val data = sample(300_000, 1)
        File(dir, "plain").writeBytes(data)
        val names = mutableListOf<String>()
        for (level in listOf(0, 1, 6, 9)) for (strategy in listOf(Deflater.DEFAULT_STRATEGY, Deflater.HUFFMAN_ONLY, Deflater.FILTERED)) {
            val deflater = Deflater(level, true).also { it.setStrategy(strategy) }
            val bytes = ByteArrayOutputStream().also { DeflaterOutputStream(it, deflater).use { s -> s.write(data) } }.toByteArray()
            names += "raw-$level-$strategy"
            File(dir, names.last()).writeBytes(bytes)
        }
        File(dir, "gz").writeBytes(ByteArrayOutputStream().also { GZIPOutputStream(it).use { s -> s.write(data) } }.toByteArray())
        File(dir, "zlib").writeBytes(ByteArrayOutputStream().also { DeflaterOutputStream(it).use { s -> s.write(data) } }.toByteArray())
        val out = runProgramOrSkip(compileOk("""
            import std.archive
            import std.bytes
            import std.fs
            fn main()
                let dir = "${nv(dir)}"
                let plain = readBytes(joinPath(dir, "plain"))!
                let names = [${names.joinToString { "\"$it\"" }}]
                println(∀ name ∈ names: Deflate.expand(readBytes(joinPath(dir, name))!).value() ?▷ _.equals(plain) ?? false)
                println(Gzip.expand(readBytes(joinPath(dir, "gz"))!).value() ?▷ _.equals(plain) ?? false)
                println(Zlib.expand(readBytes(joinPath(dir, "zlib"))!).value() ?▷ _.equals(plain) ?? false)
        """))
        assertEquals("true\ntrue\ntrue", out)
    }

    @Test fun `what the library compressed is expanded by zlib, and is of zlib's size`() = inTemp { dir ->
        val data = sample(300_000, 2)
        File(dir, "plain").writeBytes(data)
        val out = runProgramOrSkip(compileOk("""
            import std.archive
            import std.bytes
            import std.fs
            fn main()
                let dir = "${nv(dir)}"
                let plain = readBytes(joinPath(dir, "plain"))!
                for level in [0, 9]
                    _ = writeBytes(joinPath(dir, "gz-{level}"), Gzip.compress(plain, level))
                _ = writeBytes(joinPath(dir, "zlib"), Zlib.compress(plain))
                _ = writeBytes(joinPath(dir, "empty"), Gzip.compress(Bytes()))
                println("written")
        """))
        assertEquals("written", out)
        val sizes = (0..9).map { level ->
            val file = File(dir, "gz-$level")
            assertArrayEquals(data, GZIPInputStream(file.inputStream()).use { it.readBytes() }, "level $level")
            file.length()
        }
        assertArrayEquals(data, InflaterInputStream(File(dir, "zlib").inputStream()).use { it.readBytes() })
        assertEquals(0, GZIPInputStream(File(dir, "empty").inputStream()).use { it.readBytes() }.size)
        val zlib = ByteArrayOutputStream().also { GZIPOutputStream(it).use { s -> s.write(data) } }.size()
        assertTrue(sizes[0] > data.size, "level 0 stores")
        assertTrue(sizes[6] < zlib * 1.05, "level 6 is ${sizes[6]} bytes, where zlib gives $zlib")
        assertTrue(sizes[9] <= sizes[6] && sizes[6] <= sizes[1], "$sizes")
    }

    @Test fun `a zip the JDK wrote is read, and one the library wrote is read by the JDK`() = inTemp { dir ->
        val big = sample(100_000, 3)
        // Written as a stream, so sizes and checksums come after each file and not before it.
        ZipOutputStream(File(dir, "java.zip").outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("docs/")); zip.closeEntry()
            zip.putNextEntry(ZipEntry("docs/blåbær.txt")); zip.write("søt".toByteArray()); zip.closeEntry()
            zip.putNextEntry(ZipEntry("big.bin")); zip.write(big); zip.closeEntry()
            zip.setLevel(0)
            zip.putNextEntry(ZipEntry("stored.txt")); zip.write("as it is".toByteArray()); zip.closeEntry()
            zip.setComment("made by the JDK")
        }
        File(dir, "big").writeBytes(big)
        val out = runProgramOrSkip(compileOk("""
            import std.archive
            import std.bytes
            import std.fs
            fn main()
                let dir = "${nv(dir)}"
                let zip = Zip.open(joinPath(dir, "java.zip"))!
                println(zip.names)
                println("{zip.text("docs/blåbær.txt")} {zip.text("stored.txt")}")
                println(zip.bytes("big.bin").value() ?▷ _.equals(readBytes(joinPath(dir, "big"))!) ?? false)
                zip.addText("added.txt", "by Nordvest", modified: 1700000000)
                zip.add("run.sh", Bytes.ofStr("#!/bin/sh\n"), mode: 493)
                println(zip.save(joinPath(dir, "nv.zip")))
        """))
        assertEquals("[\"docs/\", \"docs/blåbær.txt\", \"big.bin\", \"stored.txt\"]\nOk(\"søt\") Ok(\"as it is\")\ntrue\ntrue", out)
        ZipFile(File(dir, "nv.zip")).use { zip ->
            assertEquals(listOf("docs/", "docs/blåbær.txt", "big.bin", "stored.txt", "added.txt", "run.sh"), zip.entries().toList().map { it.name })
            assertArrayEquals(big, zip.getInputStream(zip.getEntry("big.bin")).readBytes())
            assertEquals("søt", zip.getInputStream(zip.getEntry("docs/blåbær.txt")).readBytes().decodeToString())
            assertEquals("by Nordvest", zip.getInputStream(zip.getEntry("added.txt")).readBytes().decodeToString())
            assertEquals(1700000000L, zip.getEntry("added.txt").lastModifiedTime.toMillis() / 1000)
            assertTrue(zip.getEntry("docs/").isDirectory)
        }
        // And as a stream, which reads the header before each file and never the directory at the end.
        val streamed = ZipInputStream(File(dir, "nv.zip").inputStream()).use { zip ->
            generateSequence { zip.nextEntry }.map { it.name to zip.readBytes().size }.toList()
        }
        assertEquals(listOf("docs/" to 0, "docs/blåbær.txt" to 4, "big.bin" to big.size, "stored.txt" to 8, "added.txt" to 11, "run.sh" to 10), streamed)
    }

    @Test fun `gzip a piece at a time reads the JDK's and is read by it`() = inTemp { dir ->
        val data = sample(3_000_000, 5)
        File(dir, "plain").writeBytes(data)
        // Two members one after another, and a header with a name and a comment in it.
        File(dir, "java.gz").outputStream().use { out ->
            GZIPOutputStream(out).also { it.write(data, 0, 1_000_000); it.finish() }
            GZIPOutputStream(out).also { it.write(data, 1_000_000, 2_000_000); it.finish() }
        }
        val out = runProgramOrSkip(compileOk("""
            import std.archive
            import std.bytes
            import std.fs
            import std.io
            fn main()
                let dir = "${nv(dir)}"
                println(Gzip.expandFile(joinPath(dir, "java.gz"), joinPath(dir, "back")))
                println(readBytes(joinPath(dir, "back"))!.equals(readBytes(joinPath(dir, "plain"))!))
                println(Gzip.expandFile(joinPath(dir, "java.gz"), joinPath(dir, "no"), limit: 2999999).isErr() ∧ ¬exists(joinPath(dir, "no")))
                // In pieces of three bytes, so that every field of the header and the end lies across two.
                var made = 0
                println(Gzip.expandPieces(File.open(joinPath(dir, "java.gz"))!.chunks(3), piece → piece.length > 0))
                for level in [0, 1, 6, 9]
                    println(Gzip.compressFile(joinPath(dir, "plain"), joinPath(dir, "nv-{level}.gz"), level))
        """))
        assertEquals("Ok(3000000)\ntrue\ntrue\nOk(3000000)" + "\nOk(3000000)".repeat(4), out)
        val sizes = listOf(0, 1, 6, 9).map { level ->
            val file = File(dir, "nv-$level.gz")
            assertArrayEquals(data, GZIPInputStream(file.inputStream()).use { it.readBytes() }, "level $level")
            file.length()
        }
        val zlib = ByteArrayOutputStream().also { GZIPOutputStream(it).use { s -> s.write(data) } }.size()
        assertTrue(sizes[0] > data.size && sizes[2] < zlib * 1.05 && sizes[3] < zlib * 1.05 && sizes[2] < sizes[1], "$sizes, where zlib gives $zlib")
    }

    @Test fun `a directory packed a piece at a time is read by the JDK, and the JDK's zip is unpacked`() = inTemp { dir ->
        val big = sample(2_500_000, 7)
        val tree = File(dir, "tree").also { File(it, "docs/deep").mkdirs(); File(it, "empty").mkdirs() }
        File(tree, "big.bin").writeBytes(big)
        File(tree, "docs/blåbær.txt").writeText("søt")
        File(tree, "docs/deep/nothing").writeBytes(ByteArray(0))
        File(tree, "run.sh").also { it.writeText("#!/bin/sh\n"); it.setExecutable(true) }
        ZipOutputStream(File(dir, "java.zip").outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("in/big.bin")); zip.write(big); zip.closeEntry()
            zip.setLevel(0)
            zip.putNextEntry(ZipEntry("in/stored.txt")); zip.write("as it is".toByteArray()); zip.closeEntry()
        }
        val out = runProgramOrSkip(compileOk("""
            import std.archive
            import std.bytes
            import std.fs
            fn main()
                let dir = "${nv(dir)}"
                println(Zip.pack(joinPath(dir, "tree"), joinPath(dir, "nv.zip")))
                println(Tar.pack(joinPath(dir, "tree"), joinPath(dir, "nv.tar.gz")))
                let java = Zip.open(joinPath(dir, "java.zip"))!
                println(java.extractTo(joinPath(dir, "out")))
                println(readBytes(joinPath(dir, "out/in/big.bin"))!.equals(readBytes(joinPath(dir, "tree/big.bin"))!))
                println(readText(joinPath(dir, "out/in/stored.txt")))
                println(java.extractTo(joinPath(dir, "small"), limit: 1000).isErr())
                println(Tar.unpack(joinPath(dir, "nv.tar.gz"), joinPath(dir, "untarred")))
                println(readBytes(joinPath(dir, "untarred/big.bin"))!.equals(readBytes(joinPath(dir, "tree/big.bin"))!))
        """))
        assertEquals("Ok(7)\nOk(7)\nOk(2)\ntrue\nas it is\ntrue\nOk(4)\ntrue", out)
        val names = listOf("big.bin", "docs/", "docs/blåbær.txt", "docs/deep/", "docs/deep/nothing", "empty/", "run.sh")
        ZipFile(File(dir, "nv.zip")).use { zip ->
            assertEquals(names, zip.entries().toList().map { it.name }.sorted())
            assertArrayEquals(big, zip.getInputStream(zip.getEntry("big.bin")).readBytes())
            assertEquals("søt", zip.getInputStream(zip.getEntry("docs/blåbær.txt")).readBytes().decodeToString())
        }
        // As a stream: the sizes of each file come after its bytes, which is what the JDK then reads.
        val streamed = ZipInputStream(File(dir, "nv.zip").inputStream()).use { zip ->
            generateSequence { zip.nextEntry }.map { it.name to zip.readBytes().size }.toList().sortedBy { it.first }
        }
        assertEquals(names.zip(listOf(big.size, 0, 4, 0, 0, 0, 10)), streamed)
        assertTrue(Files.isExecutable(File(dir, "untarred/run.sh").toPath()))
    }

    @Test fun `archives a piece at a time survive a collection at every allocation`() = inTemp { dir ->
        File(dir, "tree/sub").mkdirs()
        File(dir, "tree/a.txt").writeText("nordvest og blåbær, ".repeat(60))
        File(dir, "tree/sub/b.txt").writeText("b")
        val ir = compileOk("""
            import std.archive
            import std.bytes
            import std.fs
            fn main()
                let dir = "${nv(dir)}"
                println(Zip.pack(joinPath(dir, "tree"), joinPath(dir, "t.zip")))
                println(Zip.open(joinPath(dir, "t.zip")) ?▷ _.extractTo(joinPath(dir, "z")))
                println(Tar.pack(joinPath(dir, "tree"), joinPath(dir, "t.tgz")))
                println(Tar.unpack(joinPath(dir, "t.tgz"), joinPath(dir, "t")))
                println("{readText(joinPath(dir, "z/a.txt")) ?▷ _.length} {readText(joinPath(dir, "t/sub/b.txt"))}")
        """)
        val calm = runProgramOrSkip(ir)
        assertEquals("Ok(3)\nOk(2)\nOk(3)\nOk(2)\n1200 b", calm)
        assertEquals(calm, runProgramOrSkip(ir, env = mapOf("NV_GC" to "stress")))
    }

    @Test fun `archives survive a collection at every allocation`() {
        val ir = compileOk("""
            import std.archive
            import std.bytes
            fn main()
                let text = Bytes.ofStr("nordvest og blåbær, " * 40)
                let zip = Zip()
                zip.add("a.txt", text)
                zip.addText("b/c.txt", "c")
                let back = Zip.read(zip.toBytes())!
                println("{back.names} {back.bytes("a.txt").value() ?▷ _.equals(text) ?? false}")
                let tar = Tar()
                tar.add("a.txt", text)
                println(Tar.read(Gzip.expand(Gzip.compress(tar.toBytes()))!)!.text("a.txt") ?▷ _.length)
        """)
        val calm = runProgramOrSkip(ir)
        assertEquals("[\"a.txt\", \"b/c.txt\"] true\n800", calm)
        assertEquals(calm, runProgramOrSkip(ir, env = mapOf("NV_GC" to "stress")))
    }
}
