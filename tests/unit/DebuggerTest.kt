package nv.tests

import nv.compiler.Compiler
import nv.compiler.CompileResult
import nv.compiler.backend.Toolchain
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/**
 * What a debugger is told about a program built with debug information, and what lldb then
 * shows. The lldb tests skip themselves where lldb is missing or may not start a process.
 */
class DebuggerTest : NvCompilerTestBase() {

    private val program = """
        enum Color
            Red
            Green

        class Counter(name: str)
            var count: int = 0
            var on: bool = true
            fn bump(step: int) → int
                count = count + step
                → count

        fn first<T>(items: [T]) → T
            let head = items[0]
            → head

        let limit = 99

        fn main()
            let n = 21
            let ratio = 2.5
            let label = "hellø"
            let xs = [1, 2, 3]
            let ages = ["Alice": 95]
            let c = Counter("c1")
            let maybe: int? = 5
            let pair = (1, "two")
            let col = Color.Green
            let ch = 'x'
            var captured = 7
            let add = k → k + captured
            let total = c.bump(n)
            let h = first(["a", "b"])
            print("{label} {total} {add(1)} {h} {limit} {ratio} {xs.len} {ages.len} {maybe} {pair} {col} {ch}")
    """.trimIndent() + "\n"

    private fun lineOf(text: String) = program.lines().indexOfFirst { it.contains(text) } + 1

    private fun ir(path: String = "sample.nv"): String =
        (Compiler.compile(program, path, debugInfo = true) as CompileResult.IrSuccess).llvmIr

    @Test fun `locals and parameters are described`() {
        val text = ir()
        assertTrue(text.contains("emissionKind: FullDebug"), "full debug information")
        assertTrue(Regex("""!DILocalVariable\(name: "step", arg: 2,""").containsMatchIn(text), "a parameter, after self")
        assertTrue(Regex("""!DILocalVariable\(name: "n", scope: !\d+, file: !\d+, line: ${lineOf("let n = 21")},""").containsMatchIn(text), "a local with its line")
        assertTrue(text.contains("call void @llvm.dbg.declare("), "variables are tied to their slots")
        assertTrue(text.contains("!DIGlobalVariable(name: \"limit\""), "a top-level binding")
    }

    @Test fun `types carry their Nordvest names`() {
        val text = ir()
        for (name in listOf("int", "float", "str", "[int]", "[str: int]", "Counter", "int?", "(int, str)", "Color", "char", "T"))
            assertTrue(text.contains("DW_TAG_typedef, name: \"$name\""), "typedef $name")
        assertTrue(text.contains("name: \"nv.Counter\"") && text.contains("DW_TAG_member, name: \"count\""), "a class and its fields")
        assertTrue(text.contains("!DIEnumerator(name: \"Green\", value: 1)"), "enum cases")
    }

    @Test fun `a captured variable is found in its cell`() {
        assertTrue(Regex("""metadata ptr %v\.\d+, metadata !\d+, metadata !DIExpression\(DW_OP_deref, DW_OP_plus_uconst, 16\)""").containsMatchIn(ir()))
    }

    @Test fun `compiler temporaries are not shown`() {
        assertFalse(Regex("""!DILocalVariable\(name: "\$(?!d\.)""").containsMatchIn(ir()), "only the descriptors of type parameters keep a hidden name")
    }

    @Test fun `the runtime can describe a value to a debugger`() {
        assertTrue(runtimeDefines("nv_debug_describe"))
        assertTrue(runtimeDefines("nv_debug_describe_word"))
    }

    @Test fun `the debugger script is written to the cache`() {
        val script = Toolchain.debuggerScript()
        assertEquals("nv_lldb.py", script.name)
        assertTrue(script.readText().contains("def __lldb_init_module"))
    }

    // ── lldb ──────────────────────────────────────────────────────────────

    /** Builds the program, stops it at each of [stops] in turn and runs its commands there; returns what lldb printed. */
    private fun lldb(stops: List<Pair<String, List<String>>>): String {
        assumeTrue(clangAvailable(), "clang not available")
        val lldbPresent = try {
            ProcessBuilder("lldb", "--version").redirectErrorStream(true).start().let { it.inputStream.readBytes(); it.waitFor(20, TimeUnit.SECONDS) && it.exitValue() == 0 }
        } catch (_: Exception) { false }
        assumeTrue(lldbPresent, "lldb not available")
        val tmp = Files.createTempDirectory("nv_debugger_").toFile()
        try {
            val source = File(tmp, "sample.nv").also { it.writeText(program) }
            val ll = File(tmp, "out.ll").also { it.writeText(ir(source.path)) }
            val bin = File(tmp, "sample")
            val linked = Toolchain.link(ll, bin, debug = true)
            assertTrue(linked.ok, "clang failed:\n${linked.output}")
            val script = File(tmp, "commands.lldb")
            script.writeText(buildString {
                appendLine("command script import \"${Toolchain.debuggerScript().absolutePath}\"")
                stops.forEach { appendLine("breakpoint set --file sample.nv --line ${lineOf(it.first)}") }
                appendLine("run")
                for ((_, commands) in stops) { commands.forEach { appendLine(it) }; appendLine("continue") }
            })
            val p = ProcessBuilder("lldb", "-b", "-s", script.absolutePath, bin.absolutePath).redirectErrorStream(true).directory(tmp).start()
            val out = p.inputStream.bufferedReader().readText()
            p.waitFor(60, TimeUnit.SECONDS)
            // A sandbox or container may forbid lldb from starting or tracing a process.
            assumeTrue(out.contains("stop reason = breakpoint"), "lldb could not stop the program here:\n$out")
            return out
        } finally { tmp.deleteRecursively() }
    }

    @Test fun `lldb stops in a method and names it`() {
        val out = lldb(listOf("count = count + step" to listOf("bt", "frame variable")))
        assertTrue(out.contains("Counter.bump"), out)
        assertTrue(out.contains("(int) step = 21"), out)
        assertTrue(out.contains("(Counter) self = Counter(name: \"c1\", count: 0, on: true)"), out)
    }

    @Test fun `lldb shows values as the language writes them`() {
        val out = lldb(listOf("print(\"{label}" to listOf("frame variable", "frame variable -P 1 xs c", "target variable limit", "expr n + total")))
        for (line in listOf(
            "(int) n = 21", "(float) ratio = 2.5", "(str) label = \"hellø\"", "([int]) xs = [1, 2, 3]", "([str: int]) ages = [\"Alice\": 95]",
            "(Counter) c = Counter(name: \"c1\", count: 21, on: true)", "(int?) maybe = 5", "((int, str)) pair = (1, \"two\")",
            "(Color) col = Green", "(char) ch = 'x'", "(int) captured = 7", "(str) h = \"a\"", "(int) limit = 99",
        )) assertTrue(out.contains(line), "expected `$line` in:\n$out")
        assertTrue(out.contains("[2] = 3"), "array elements as children:\n$out")
        assertTrue(out.contains("count = 21") && out.contains("on = true"), "fields as children:\n$out")
        assertTrue(Regex("""\(int\) \$\d+ = 42""").containsMatchIn(out), "expressions over variables:\n$out")
    }

    @Test fun `lldb shows a value whose type is a type parameter`() {
        val out = lldb(listOf("→ head" to listOf("frame variable")))
        assertTrue(out.contains("([T]) items = [\"a\", \"b\"]"), out)
        assertTrue(out.contains("(T) head = \"a\""), out)
    }
}
