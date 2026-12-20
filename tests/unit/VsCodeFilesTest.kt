package nv.tests

import nv.compiler.editor.Indentation
import nv.compiler.editor.VsCode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * The files of the Visual Studio Code extension that are written from the compiler's tables.
 * That the grammar's strings and comments are the lexer's is tested where a TextMate grammar
 * can be run: `npm test` in `ide/nv-vscode`.
 */
class VsCodeFilesTest {
    private val root = NvCompilerTestBase().projectDir()

    @Test fun `the files of the extension are the ones the compiler writes`() {
        for ((path, text) in VsCode.files) {
            val file = File(root, "ide/nv-vscode/$path")
            assertTrue(file.exists(), "$file is missing: ./gradlew :tools:vscodeFiles")
            assertEquals(text, file.readText(), "$path is stale: ./gradlew :tools:vscodeFiles")
        }
    }

    /** What the rules do after [line]: the first that matches decides, as in the editor. */
    private fun byRules(line: String): Int {
        val rule = VsCode.enterRules.firstOrNull { Regex(it.before).containsMatchIn(line) } ?: return 0
        return if (rule.indent) 1 else -1
    }

    @Test fun `the Enter key rules say what Indentation says`() {
        for (line in listOf(
            "fn f(x: int) → int", "pub fn f()", "pub(pkg) static fn f()", "    for x ∈ xs", "@outer for i ∈ [0, n[", "class C(x: int) : I",
            "    0:", "    if x > 0", "    else", "    guard let v = f() else", "    let t = spawn", "    defer", "    model → [int]", "    get", "    set(v)",
            "    @c", "@derive(Show, Eq) struct P(x: float)", "    if x > 0 then 1 else 2", "    let y = if c then a else b", "    let model = 3",
            "    → x * 2", "    -> x", "    return x", "    break", "    continue", "    let x = 1", "    print(x)  // done:", "    // a note:", "@test",
            "    x = y  // then", "    match v  // which", "    url = \"https://example.com\"", "    \"a: b\":", "",
        )) assertEquals(Indentation.after(line), byRules(line), "after `$line`")
    }

    @Test fun `the Enter key rules agree with Indentation on the programs of the repository`() {
        val files = (File(root, "tests/conformance").listFiles()!! + File(root, "examples").listFiles()!! + File(root, "stdlib/std").listFiles()!!)
            .filter { it.extension == "nv" }.sortedBy { it.path }
        var lines = 0
        val wrong = ArrayList<String>()
        for (f in files) for ((i, line) in f.readLines().withIndex()) {
            lines++
            if (Indentation.after(line) != byRules(line)) wrong += "${f.name}:${i + 1}: ${Indentation.after(line)} but the rules say ${byRules(line)}: $line"
        }
        assertTrue(lines > 8000, "only $lines lines found")
        // A line that cannot be made to agree (a regular expression does not see all the lexer does) is a reason
        // to say so here, with the line; so far there is none.
        assertTrue(wrong.isEmpty(), "${wrong.size} of $lines lines differ:\n" + wrong.take(40).joinToString("\n"))
    }
}
