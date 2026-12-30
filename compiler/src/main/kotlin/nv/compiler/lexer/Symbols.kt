package nv.compiler.lexer

/**
 * One symbol of the language: the character, the token it is, how it is written in ASCII, and the
 * names an editor accepts for typing it (`\forall`, `\->`). The first name is the one to show.
 */
class Symbol(val text: String, val kind: TokenKind, val ascii: String, val names: List<String>, val meaning: String)

/** A letter that is an ordinary name character, with the name an editor accepts for typing it. */
class Letter(val text: String, val name: String)

/**
 * The symbols of the language, in one place: the lexer reads the characters from here, the
 * formatter the ASCII spellings, and an editor the names for typing them.
 */
object Symbols {
    /** The pipeline that passes nil by: `?` and the pipeline's symbol, one token. It begins with a `?`, so it is no row of [all], which goes by first characters. */
    const val NIL_PIPELINE = "?▷"
    const val NIL_PIPELINE_ASCII = "?|>"

    val all: List<Symbol> = listOf(
        Symbol("∀", TokenKind.FORALL, "forall", listOf("forall", "all"), "for all"),
        Symbol("∃", TokenKind.EXISTS, "exists", listOf("exists", "ex"), "there exists"),
        Symbol("∑", TokenKind.SUM, "sum", listOf("sum"), "sum"),
        Symbol("∏", TokenKind.PRODUCT, "product", listOf("prod", "product"), "product"),
        Symbol("∈", TokenKind.ELEM_OF, "in", listOf("in"), "element of"),
        Symbol("∉", TokenKind.NOT_ELEM_OF, "!in", listOf("notin", "!in"), "not an element of"),
        Symbol("⇒", TokenKind.IMPLIES, "==>", listOf("implies", "=>", "==>"), "implies"),
        Symbol("∧", TokenKind.AND, "&&", listOf("and", "&&"), "and"),
        Symbol("∨", TokenKind.OR, "||", listOf("or", "||"), "or"),
        Symbol("¬", TokenKind.NOT, "!", listOf("not", "neg"), "not"),
        Symbol("▷", TokenKind.PIPELINE, "|>", listOf("pipe", "|>", "triangleright"), "pipeline: the value on the left into the call on the right"),
        Symbol("→", TokenKind.ARROW, "->", listOf("to", "->"), "arrow: return, lambda, result type"),
        Symbol("≤", TokenKind.LEQ, "<=", listOf("leq", "le", "<="), "less than or equal"),
        Symbol("≥", TokenKind.GEQ, ">=", listOf("geq", "ge", ">="), "greater than or equal"),
        Symbol("≠", TokenKind.NEQ, "!=", listOf("neq", "ne", "!="), "not equal"),
        Symbol("÷", TokenKind.INT_DIV, "div", listOf("div"), "integer division, rounding down"),
        Symbol("⊕", TokenKind.XOR_OP, "xor", listOf("xor", "oplus"), "exclusive or"),
        Symbol("π", TokenKind.CONST_PI, "math.pi", listOf("pi"), "the constant π"),
        Symbol("ℯ", TokenKind.CONST_E, "math.e", listOf("e", "euler"), "the constant ℯ, the base of the natural logarithm"),
        Symbol("∞", TokenKind.CONST_INF, "math.inf", listOf("inf", "infty"), "infinity"),
    )

    /** Greek letters, which are name characters like any other letter. `π` is not among them: it is the constant. */
    val letters: List<Letter> = listOf(
        "alpha" to "α", "beta" to "β", "gamma" to "γ", "delta" to "δ", "epsilon" to "ε", "zeta" to "ζ", "eta" to "η",
        "theta" to "θ", "iota" to "ι", "kappa" to "κ", "lambda" to "λ", "mu" to "μ", "nu" to "ν", "xi" to "ξ",
        "rho" to "ρ", "sigma" to "σ", "tau" to "τ", "upsilon" to "υ", "phi" to "φ", "chi" to "χ", "psi" to "ψ", "omega" to "ω",
        "Gamma" to "Γ", "Delta" to "Δ", "Theta" to "Θ", "Lambda" to "Λ", "Xi" to "Ξ", "Pi" to "Π", "Sigma" to "Σ",
        "Phi" to "Φ", "Psi" to "Ψ", "Omega" to "Ω",
    ).map { (name, text) -> Letter(text, name) }

    private val byChar: Map<Char, Symbol> = all.associateBy { it.text[0] }
    private val byKind: Map<TokenKind, Symbol> = all.associateBy { it.kind }

    /** The symbol this character is, or null for any other character. */
    fun of(c: Char): Symbol? = byChar[c]

    /** The symbol of a token kind, or null when the kind has none. */
    fun of(kind: TokenKind): Symbol? = byKind[kind]

    /** How the symbol of [kind] is written: the character, or its ASCII spelling. */
    fun spell(kind: TokenKind, ascii: Boolean): String = byKind.getValue(kind).let { if (ascii) it.ascii else it.text }

    /**
     * The ASCII operators that can only be the symbol they stand for, with that symbol: `->` is
     * always `→`. Not here: `!`, which is also the force-unwrap, and the words, which are names elsewhere.
     */
    val operators: Map<String, String> = all.filter { s -> s.ascii.none { it.isLetter() } && s.ascii != "!" }.associate { it.ascii to it.text } + (NIL_PIPELINE_ASCII to NIL_PIPELINE)
}
