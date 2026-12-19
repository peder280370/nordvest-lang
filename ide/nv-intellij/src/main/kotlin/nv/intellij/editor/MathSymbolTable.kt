package nv.intellij.editor

import nv.compiler.lexer.Symbols

/**
 * The names that can be typed after a backslash, and what each gives. The symbols and their
 * names are the compiler's (`Symbols`): the lexer reads the same table, so nothing is offered
 * here that the language does not have.
 */
object MathSymbolTable {

    data class Entry(
        /** What is typed after the backslash, e.g. `forall`. */
        val name: String,
        val symbol: String,
        val description: String,
        /** The code point, e.g. `U+2200`. */
        val codepoint: String,
    )

    private fun codepoint(s: String) = "U+" + s.codePointAt(0).toString(16).uppercase().padStart(4, '0')

    /** Every symbol once, under its first name: what the picker shows. */
    val ALL: List<Entry> =
        Symbols.all.map { Entry(it.names.first(), it.text, "${it.meaning}  (ASCII: ${it.ascii})", codepoint(it.text)) } +
        Symbols.letters.map { Entry(it.name, it.text, "Greek letter ${it.name}", codepoint(it.text)) }

    private val byName: Map<String, Entry> = ALL.associateBy { it.name } +
        Symbols.all.flatMap { s -> s.names.map { n -> n to Entry(n, s.text, s.meaning, codepoint(s.text)) } }

    /** The entry for a name typed after `\`, or null. Names are case-sensitive: `\Delta` is not `\delta`. */
    fun lookup(name: String): Entry? = byName[name]

    /** The entries a prefix could become, or whose description mentions it. */
    fun matching(prefix: String): List<Entry> =
        if (prefix.isEmpty()) ALL
        else (byName.values.filter { it.name.startsWith(prefix) }.distinctBy { it.symbol } +
              ALL.filter { it.description.contains(prefix, ignoreCase = true) }).distinctBy { it.symbol }

    /** A character that can be part of a name after `\`. */
    fun isNameChar(c: Char): Boolean = c.isLetterOrDigit() || c in "-><=!&|_"
}
