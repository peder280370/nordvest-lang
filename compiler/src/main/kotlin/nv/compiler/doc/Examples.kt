package nv.compiler.doc

import nv.compiler.Compiler

/** A row of IMPL.txt: a feature, whether it runs, and the conformance programs that show it. */
class FeatureRow(val section: String, val status: String, val feature: String, val programs: List<String>,
    /** The lines under the row: what the feature does and does not do. */
    val note: String = "")

/**
 * The conformance programs, packed with the compiler: each is a small program that is known to run, with
 * the output it prints. They are found through the rows of IMPL.txt, whose right-hand column names them.
 */
object Examples {
    private fun resource(path: String): String? = Compiler::class.java.getResourceAsStream(path)?.bufferedReader()?.readText()

    fun source(program: String): String? = resource("/nv/examples/$program.nv")
    fun expected(program: String): String? = resource("/nv/examples/$program.expected")

    /** The rows of [impl] (IMPL.txt) that name a program. A row may run over several lines; the lines after the first are indented under its text. */
    fun rows(impl: String, exists: (String) -> Boolean): List<FeatureRow> {
        val out = ArrayList<FeatureRow>()
        var section = ""
        val row = Regex("""^ {2}(ok|WRONG|ERROR|-) {2,}(\S.*?)(?: {2,}(\S.*))?$""")
        val heading = Regex("""^[A-Z][A-Za-z ,/&-]*$""")
        for (l in impl.lines()) {
            if (heading.matches(l.trimEnd()) && !l.startsWith(" ")) { section = l.trim(); continue }
            val m = row.find(l.trimEnd())
            if (m != null) {
                val names = m.groupValues[3].split(',', ' ').map { it.trim() }.filter { it.isNotEmpty() && exists(it) }
                out += FeatureRow(section, m.groupValues[1], m.groupValues[2].trim(), names)
            } else if (out.isNotEmpty() && l.startsWith("         ") && l.isNotBlank()) {
                // A continuation: more text, and sometimes more programs at its end.
                val last = out.removeAt(out.size - 1)
                val words = l.trim().split(Regex(" {2,}"))
                val names = words.last().split(',', ' ').map { it.trim() }.filter { it.isNotEmpty() && exists(it) }
                val text = if (names.isNotEmpty() && words.size > 1) words.dropLast(1).joinToString(" ") else if (names.isNotEmpty()) "" else l.trim()
                out += FeatureRow(last.section, last.status, last.feature, last.programs + names, (last.note + " " + text).trim())
            }
        }
        return out.filter { it.programs.isNotEmpty() }
    }

    /** The name of every program packed. */
    val all: List<String> by lazy { resource("/nv/examples/index.txt")?.lines()?.filter { it.isNotBlank() } ?: emptyList() }

    /** The rows of IMPL.txt, then a row for each program that none of them names: its opening comment, or its name. */
    val rows: List<FeatureRow> by lazy { withUnnamed(rows(resource("/nv/IMPL.txt") ?: "") { it in all }, all, ::source) }

    fun withUnnamed(rows: List<FeatureRow>, all: List<String>, source: (String) -> String?): List<FeatureRow> {
        val named = rows.flatMap { it.programs }.toSet()
        return rows + all.filter { it !in named }.map { p ->
            val comment = source(p)?.lines()?.takeWhile { it.startsWith("//") }?.joinToString(" ") { it.removePrefix("//").trim() }.orEmpty()
            FeatureRow("Other programs", "ok", comment.ifEmpty { p.replace('_', ' ') }, listOf(p))
        }
    }

    /** Every program, in order, once. */
    val programs: List<String> get() = rows.flatMap { it.programs }.distinct()

    /** The rows that [word] names: a program by its name, or else the rows whose text or program names contain every word of it. */
    fun find(word: String): List<FeatureRow> {
        rows.filter { word in it.programs }.takeIf { it.isNotEmpty() }?.let { return it.map { r -> FeatureRow(r.section, r.status, r.feature, listOf(word), r.note) } }
        val words = word.lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        return rows.filter { r -> val hay = (r.feature + " " + r.note + " " + r.programs.joinToString(" ") + " " + r.section).lowercase(); words.all { it in hay } }
    }
}
