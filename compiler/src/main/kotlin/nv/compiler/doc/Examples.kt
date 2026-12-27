package nv.compiler.doc

import nv.compiler.Compiler

/** A row of docs/status.md: a feature, whether it runs, and the conformance programs that show it. */
class FeatureRow(val section: String, val status: String, val feature: String, val programs: List<String>,
    /** The lines under the row: what the feature does and does not do. */
    val note: String = "")

/**
 * The conformance programs, packed with the compiler: each is a small program that is known to run, with
 * the output it prints. They are found through the tables of docs/status.md, whose right-hand column names them.
 */
object Examples {
    private fun resource(path: String): String? = Compiler::class.java.getResourceAsStream(path)?.bufferedReader()?.readText()

    fun source(program: String): String? = resource("/nv/examples/$program.nv")
    fun expected(program: String): String? = resource("/nv/examples/$program.expected")

    /**
     * The rows of [status] (docs/status.md) that name a program. A row is one line of a Markdown table,
     * `| ok | feature<br>notes | `program`, `program` |`, under the heading of its section.
     */
    fun rows(status: String, exists: (String) -> Boolean): List<FeatureRow> {
        val out = ArrayList<FeatureRow>()
        var section = ""
        val row = Regex("""^\| (ok|WRONG|ERROR|-) \| (.*) \|(.*)\|$""")
        val bar = Regex("""(?<!\\)\|""")
        fun plain(cell: String) = cell.replace(Regex("""\\([|*<\[\]_])"""), "$1").trim()
        for (l in status.lines()) {
            if (l.startsWith("#")) { section = l.trimStart('#').trim(); continue }
            val m = row.find(l.trimEnd()) ?: continue
            if (bar.containsMatchIn(m.groupValues[2]) || bar.containsMatchIn(m.groupValues[3])) continue
            val text = m.groupValues[2].split("<br>", limit = 2)
            val names = Regex("`([^`]+)`").findAll(m.groupValues[3]).map { it.groupValues[1] }.filter(exists).toList()
            out += FeatureRow(section, m.groupValues[1], plain(text[0]), names, plain(text.getOrElse(1) { "" }))
        }
        return out.filter { it.programs.isNotEmpty() }
    }

    /** The name of every program packed. */
    val all: List<String> by lazy { resource("/nv/examples/index.txt")?.lines()?.filter { it.isNotBlank() } ?: emptyList() }

    /** The rows of docs/status.md, then a row for each program that none of them names: its opening comment, or its name. */
    val rows: List<FeatureRow> by lazy { withUnnamed(rows(resource("/nv/status.md") ?: "") { it in all }, all, ::source) }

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
