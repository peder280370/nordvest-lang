package nv.tests

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.security.MessageDigest
import java.text.Normalizer

/**
 * std.unicode held to the JDK, which has the same version of the standard: the four normal forms of every
 * code point between a letter and a mark, and the category of every code point. The test files of the
 * standard itself are `tests/unicode/run.sh`; what a program does with the module is `lib_unicode`.
 */
class UnicodeRuntimeTest : NvCompilerTestBase() {
    @Test fun `the runtime defines what the module calls`() {
        for (name in listOf("nv_unicode_normalize", "nv_unicode_fold", "nv_unicode_category", "nv_unicode_combining", "nv_unicode_version",
            "nv_unicode_graphemes", "nv_unicode_grapheme_count")) assertTrue(runtimeDefines(name), name)
    }

    private fun sha(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

    private val categories = mapOf(
        Character.UNASSIGNED to "Cn", Character.UPPERCASE_LETTER to "Lu", Character.LOWERCASE_LETTER to "Ll", Character.TITLECASE_LETTER to "Lt",
        Character.MODIFIER_LETTER to "Lm", Character.OTHER_LETTER to "Lo", Character.NON_SPACING_MARK to "Mn", Character.COMBINING_SPACING_MARK to "Mc",
        Character.ENCLOSING_MARK to "Me", Character.DECIMAL_DIGIT_NUMBER to "Nd", Character.LETTER_NUMBER to "Nl", Character.OTHER_NUMBER to "No",
        Character.CONNECTOR_PUNCTUATION to "Pc", Character.DASH_PUNCTUATION to "Pd", Character.START_PUNCTUATION to "Ps", Character.END_PUNCTUATION to "Pe",
        Character.INITIAL_QUOTE_PUNCTUATION to "Pi", Character.FINAL_QUOTE_PUNCTUATION to "Pf", Character.OTHER_PUNCTUATION to "Po",
        Character.MATH_SYMBOL to "Sm", Character.CURRENCY_SYMBOL to "Sc", Character.MODIFIER_SYMBOL to "Sk", Character.OTHER_SYMBOL to "So",
        Character.SPACE_SEPARATOR to "Zs", Character.LINE_SEPARATOR to "Zl", Character.PARAGRAPH_SEPARATOR to "Zp", Character.CONTROL to "Cc",
        Character.FORMAT to "Cf", Character.SURROGATE to "Cs", Character.PRIVATE_USE to "Co",
    ).mapKeys { it.key.toInt() }

    @Test fun `every code point is normalised and categorised as the JDK does`() {
        val out = runProgramOrSkip(compileOk("""
            import std.hash
            import std.unicode

            fn main()
                for block in [0, 272[
                    var forms: [str] = []
                    var kinds: [str] = []
                    for c in [max(1, block * 4096), (block + 1) * 4096[ if c < 0xD800 ∨ c > 0xDFFF
                        let s = "a" + c.toChar().toString() + "\u{301}"
                        forms.push(Unicode.nfc(s) + Unicode.nfd(s) + Unicode.nfkc(s) + Unicode.nfkd(s))
                        kinds.push(Unicode.category(c.toChar()))
                    println("{block} {sha256(forms.join(""))} {sha256(kinds.join(""))}")
        """.trimIndent()), tmpPrefix = "nv_unicode_")
        val lines = out.trim().lines()
        assertEquals(272, lines.size)
        for (block in 0 until 272) {
            val forms = StringBuilder()
            val kinds = StringBuilder()
            for (c in maxOf(1, block * 4096) until (block + 1) * 4096) if (c < 0xD800 || c > 0xDFFF) {
                val s = "a" + String(Character.toChars(c)) + "\u0301"
                for (form in listOf(Normalizer.Form.NFC, Normalizer.Form.NFD, Normalizer.Form.NFKC, Normalizer.Form.NFKD)) forms.append(Normalizer.normalize(s, form))
                kinds.append(categories[Character.getType(c)])
            }
            val (number, formHash, kindHash) = lines[block].split(" ")
            assertEquals(block, number.toInt())
            assertEquals(sha(forms.toString()), formHash, "the normal forms of the code points from U+%04X".format(block * 4096))
            assertEquals(sha(kinds.toString()), kindHash, "the categories of the code points from U+%04X".format(block * 4096))
        }
    }

    @Test fun `bytes that are no UTF-8 are read as the replacement character`() {
        val out = runProgramOrSkip(compileOk("""
            import std.bytes
            import std.unicode

            fn main()
                let broken = Bytes.of([0x61, 0xFF, 0xC3, 0x28, 0xED, 0xA0, 0x80, 0xF4, 0x90, 0x80, 0x80, 0xC0, 0xAF, 0xE2, 0x82]).rawText()
                println(Unicode.nfd(broken + "é").chars().map(c → c.toInt().toHex()).join(" "))
                println(Unicode.fold(broken).chars().map(c → c.toInt().toHex()).join(" "))
                println("{Unicode.graphemeCount(broken)} {Unicode.graphemes(broken).join("") == broken}")
                println("{Unicode.category(0x110000.toChar())} {Unicode.category((-1).toChar())} {Unicode.combining(0x7FFFFFFF.toChar())}")
        """.trimIndent()), tmpPrefix = "nv_unicode_")
        val lines = out.trim().lines()
        // a, then one U+FFFD for each byte that begins nothing, and ( as itself.
        assertEquals("61 fffd fffd 28 fffd fffd fffd fffd fffd fffd fffd fffd fffd fffd fffd 65 301", lines[0])
        assertEquals("61 fffd fffd 28 fffd fffd fffd fffd fffd fffd fffd fffd fffd fffd fffd", lines[1])
        assertEquals("15 true", lines[2])
        assertEquals("Cn Cn 0", lines[3])
    }
}
