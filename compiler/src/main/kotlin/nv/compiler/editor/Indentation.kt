package nv.compiler.editor

/**
 * How the line after a given line is indented, for an editor's Enter key. A block has no
 * closing mark in Nordvest and most lines that open one end in nothing special, so this goes
 * by what the line starts with. It is a guess from one line: a declaration without a body
 * (in an interface, or `@extern`) gets a level too, and the writer takes it back.
 */
object Indentation {
    /** Words that open a block when a line starts with them, after any modifiers. */
    internal val OPENERS = setOf(
        "fn", "class", "struct", "record", "interface", "sealed", "enum", "extend",
        "for", "while", "match", "select", "unsafe", "parallel", "init",
    )
    /** Names that open a block only as the words they are in a class: `model → T`, `get`, `set(v)`. */
    internal val CONTEXTUAL = setOf("model", "get", "set")
    internal val MODIFIERS = setOf("pub", "pure", "static", "override", "weak", "unowned")
    /** Words after which nothing in the block can follow. */
    internal val LEAVERS = setOf("return", "break", "continue")
    /** Words that open a block when they end the line: `guard let x = f() else`, `defer`, `x = spawn`. */
    internal val TRAILING = setOf("else", "defer", "spawn", "unsafe", "parallel", "then")

    /** +1 when the line opens a block, -1 when it leaves the one it is in, otherwise 0. */
    /**
     * A line that ends with the `{` of a lambda, or with the `→` after its parameters: its statements are
     * the lines below (`xs.forEach { x →`). One pattern for this file and for the editors that go by
     * regular expressions, so that both answer alike.
     */
    const val BLOCK_LAMBDA = """^(?!\s*(?://|/?\*)).*\{\s*(?:[^{}"'/]*(?:→|->))?\s*(?://.*)?$"""
    private val blockLambda = Regex(BLOCK_LAMBDA)

    fun after(line: String): Int {
        if (blockLambda.containsMatchIn(line)) return 1
        val words = PieceScanner.all(line)
            .filter { it.kind != PieceKind.WHITESPACE && it.kind != PieceKind.COMMENT && it.kind != PieceKind.DOC_COMMENT }
            .map { it to line.substring(it.start, it.end) }
        if (words.isEmpty()) return 0
        val last = words.last().second
        if (last == ":" || last in TRAILING) return 1
        // Past annotations with their arguments, a loop's label, and modifiers such as `pub(pkg)`.
        var i = 0
        while (i < words.size) {
            val (piece, text) = words[i]
            if (piece.kind == PieceKind.ANNOTATION || text in MODIFIERS) {
                i++
                if (i < words.size && words[i].second == "(") {
                    var depth = 0
                    while (i < words.size) {
                        if (words[i].second == "(") depth++ else if (words[i].second == ")" && --depth == 0) { i++; break }
                        i++
                    }
                }
            } else break
        }
        // An annotation alone on its line (`@test`, `@c`) is followed by what it belongs to, or opens C.
        if (i == words.size) return if (line.trim() == "@c" || line.trim() == "@cpp") 1 else 0
        val first = words[i].second
        val rest = words.drop(i + 1).map { it.second }
        return when {
            first in OPENERS -> 1
            first in CONTEXTUAL -> if (rest.isEmpty() || rest[0] == "→" || rest[0] == "->" || rest[0] == "(") 1 else 0
            first == "if" || first == "else" -> if ("then" in rest) 0 else 1
            first == "guard" -> 0
            first == "→" || first == "->" || first in LEAVERS -> -1
            else -> 0
        }
    }
}
