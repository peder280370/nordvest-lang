package nv.tests

import nv.compiler.nir.Layout
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/**
 * The compiler names functions and struct members of the C runtime in Kotlin. These tests hold
 * each such name to the C: a call of a function that is not there would otherwise be found only
 * when a program that reaches it is linked.
 */
class RuntimeNamesTest : NvCompilerTestBase() {

    /** Written by the emitter in place, so there is no function of the name: see `emitX` in LlvmEmitter.kt. */
    private val inPlace = setOf("nv_yield")

    private fun kotlinSources() = File(projectDir(), "compiler/src/main/kotlin").walkTopDown().filter { it.extension == "kt" }.toList()

    @Test
    fun `every runtime function the compiler calls is defined in the runtime`() {
        val call = Regex("""\b(?:rt|XRt)\(\s*"(nv_[a-z0-9_]+)"""")
        val missing = sortedSetOf<String>()
        var seen = 0
        for (f in kotlinSources()) for (m in call.findAll(f.readText())) {
            seen++
            val name = m.groupValues[1]
            if (name !in inPlace && !runtimeDefines(name)) missing += "$name (${f.name})"
        }
        assertTrue(seen > 200, "the pattern no longer finds the calls: $seen found")
        assertEquals(emptySet<String>(), missing, "called by the compiler and defined nowhere in the C runtime")
    }

    @Test
    fun `every function with an into twin has both in the runtime`() {
        val text = File(projectDir(), "compiler/src/main/kotlin/nv/compiler/nir/Runtime.kt").readText()
        val names = Regex(""""(nv_[a-z0-9_]+)"""").findAll(text.substringAfter("val INTO").substringBefore("\n")).map { it.groupValues[1] }.toList()
        assertTrue(names.size >= 4)
        for (n in names) {
            assertTrue(runtimeDefines(n), "$n is not in the runtime")
            assertTrue(runtimeDefines(n + "_into"), "${n}_into is not in the runtime")
        }
    }

    @Test
    fun `the words the compiler reads objects at are where the C structs have them`() {
        assumeTrue(clangAvailable(), "clang not available")
        val tmp = Files.createTempDirectory("nv_layout_").toFile()
        try {
            for (h in listOf("nv_runtime.h", "nv_platform.h"))
                nv.compiler.backend.Toolchain::class.java.getResourceAsStream("/nv/runtime/$h")?.use { File(tmp, h).writeBytes(it.readBytes()) }
            fun at(struct: String, member: String, word: Int) =
                "_Static_assert(offsetof($struct, $member) == 8 * $word, \"$struct.$member is not at word $word\");"
            val c = File(tmp, "layout.c")
            c.writeText(listOf(
                "#include <stddef.h>", "#include \"nv_runtime.h\"",
                at("NvObj", "fields", Layout.FIELDS),
                at("NvStr", "data", Layout.STR_DATA),
                at("NvArray", "len", Layout.ARRAY_LEN), at("NvArray", "cap", Layout.ARRAY_CAP), at("NvArray", "data", Layout.ARRAY_DATA),
                at("NvBox", "value", Layout.BOX_VALUE),
                at("NvCell", "value", Layout.CELL_VALUE),
                at("NvResult", "is_err", Layout.RESULT_IS_ERR), at("NvResult", "value", Layout.RESULT_VALUE),
                at("NvTuple", "items", Layout.TUPLE_ITEMS),
                at("NvClosure", "fn", Layout.CLOSURE_FN), at("NvClosure", "caps", Layout.CLOSURE_CAPTURES),
                // NvType and NvFrame, member by member as Layout.TYPE and Layout.FRAME write them.
                "_Static_assert(sizeof(NvType) == 8 * ${Layout.TYPE.count { it == ',' } + 1}, \"NvType has another number of members\");",
                at("NvFrame", "where", 1), at("NvFrame", "line", 2),
            ).joinToString("\n") + "\n")
            val p = ProcessBuilder("clang", "-fsyntax-only", "-I", tmp.absolutePath, c.absolutePath).redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText()
            assertTrue(p.waitFor(60, TimeUnit.SECONDS) && p.exitValue() == 0, "Layout.kt and nv_runtime.h disagree:\n$out")
        } finally { tmp.deleteRecursively() }
    }
}
