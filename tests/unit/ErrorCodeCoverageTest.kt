package nv.tests

import nv.compiler.ErrorCodes
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.io.File

/**
 * An error raised with a message alone gets its code from the message (`ErrorCodes.of`), and one
 * that no pattern there knows is `other`, which `nv explain` can say nothing about. This reads the
 * messages where the elaborator raises them and holds the number without a code to what it was:
 * a new message needs a pattern and an explanation, or a `code =` where it is raised.
 */
class ErrorCodeCoverageTest : NvCompilerTestBase() {

    /** Each message the elaborator raises with no code of its own, as written, with 1 standing for whatever is put into it. */
    private fun raised(): List<Pair<String, String>> {
        // The message, and the rest of its line with the next: where a code is given, it is there.
        val site = Regex("""\b(?:err|ElabError)\(\s*"((?:[^"\\]|\\.)*)"([^\n]*\n?[^\n]*)""")
        val dir = File(projectDir(), "compiler/src/main/kotlin/nv/compiler/nir")
        return dir.listFiles { f -> f.extension == "kt" }!!.sortedBy { it.name }.flatMap { f ->
            site.findAll(f.readText()).filter { "code =" !in it.groupValues[2] }
                .map { f.name to it.groupValues[1].replace(Regex("""\$\{[^}]*\}|\$\w+"""), "1").replace("\\\"", "\"") }
        }
    }

    @Test
    fun `the messages without a code are no more than they were`() {
        val all = raised()
        assertTrue(all.size > 150, "the elaborator's messages were not found: ${all.size}")
        val without = all.filter { ErrorCodes.of(it.second) == ErrorCodes.OTHER }
        assertTrue(without.size <= UNCODED,
            "${without.size} messages have no error code, and there were $UNCODED: give the new one a pattern in ErrorCodes.byMessage " +
            "and an explanation, or `code =` where it is raised.\n" + without.joinToString("\n") { "  ${it.first}: ${it.second}" })
        // When some are given codes, the number here goes down with them.
        assertEquals(UNCODED, without.size, "fewer messages are without a code now: lower UNCODED to ${without.size}")
    }

    private companion object {
        /** Messages of the elaborator that are `other` today (docs/PLAN.txt, section 7). */
        const val UNCODED = 78
    }
}
