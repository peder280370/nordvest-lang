package nv.compiler.editor

import nv.compiler.lexer.KEYWORDS
import nv.compiler.lexer.Symbols
import nv.compiler.lexer.TokenKind

/** What Enter does after a line that [before] matches: one level in, or one level out. */
class EnterRule(val before: String, val indent: Boolean)

/**
 * The files of the Visual Studio Code extension (`ide/nv-vscode`) that describe the language as
 * data, written from the compiler's own tables so that nobody keeps them in step by hand.
 *
 * The extension takes its colours from the language server ([LanguageService.colours]), which is
 * the compiler's lexer. What is here is the little an editor wants before the server has answered
 * and where it never asks it: a TextMate grammar that knows where strings and comments are (the
 * editor pairs no bracket inside one) and the reserved words and symbols, and the brackets,
 * comment marks and Enter key rules.
 *
 * The strings and comments of the grammar are a second description of what the lexer does, and
 * the only one: `ide/nv-vscode/test` compares the two over every program in the repository.
 * `VsCodeFilesTest` keeps the files on disk equal to what this writes; `./gradlew :tools:vscodeFiles` writes them.
 */
object VsCode {
    const val SCOPE = "source.nordvest"
    @Suppress("unused") const val LANGUAGE = "nordvest"

    /** A character of a name, near enough: what may not stand next to a word for it to be that word. */
    private const val NAME_CHAR = """[\p{L}\p{N}\p{M}_]"""

    /** The files, by their path in the extension's directory. */
    val files: Map<String, String> get() = mapOf(
        "syntaxes/nordvest.tmLanguage.json" to grammar(),
        "language-configuration.json" to languageConfiguration(),
    )

    // ── The grammar ──────────────────────────────────────────────────────

    fun grammar(): String {
        fun scope(name: String) = "$name.nordvest"
        fun named(name: String) = mapOf("name" to scope(name))
        fun include(what: String) = mapOf("include" to what)
        // The longest first: `==>` before `=>`.
        fun words(ws: Collection<String>) = ws.sortedWith(compareBy({ -it.length }, { it })).joinToString("|") { quote(it) }

        val interpolationEnd = mapOf("0" to named("punctuation.definition.template-expression.end"))
        // A string ends on its line whatever is open in it, so everything inside one gives up there too.
        val nested = listOf(include("#brackets"), include("\$self"))
        fun bracket(open: String, close: String) = mapOf("begin" to open, "end" to """$close|(?=$)""", "patterns" to nested)
        // Directly in an interpolation, and not inside a bracket there, a colon starts a format: text up to the `}`.
        val format = mapOf("match" to """(:)([^}"]*)""", "captures" to mapOf("2" to named("string.unquoted.format")))
        // Unless it is a quantifier's: from `∈` or the word `in` to the next colon is the range of one (`rangesBefore` in the lexer).
        val range = mapOf("begin" to """∈|(?<= )in(?= )""", "end" to """:|(?=[}"]|$)""", "patterns" to nested)
        val constants = Symbols.all.filter { it.kind == TokenKind.CONST_PI || it.kind == TokenKind.CONST_INF || it.kind == TokenKind.CONST_E }
        val quantifiers = Symbols.all.filter { it.kind in setOf(TokenKind.FORALL, TokenKind.EXISTS, TokenKind.SUM, TokenKind.PRODUCT) }
        val operators = Symbols.all.filter { it !in constants && it !in quantifiers }.map { it.text } + Symbols.operators.keys

        /** The lines indented under `@c` or `@cpp`: another language, and none of ours inside. */
        fun cBlock(word: String, language: String) = mapOf(
            "begin" to """^([ \t]*)(@$word)[ \t]*$""",
            "while" to """^(?:\1[ \t]+|[ \t]*$)""",
            "beginCaptures" to mapOf("2" to named("storage.type.annotation")),
            "contentName" to "meta.embedded.block.$language",
            // The second matches nothing. It is there because a rule whose only pattern is a grammar
            // that is not installed is dropped, and the C would then be read as Nordvest.
            "patterns" to listOf(include("source.$language"), mapOf("match" to "(?!)")),
        )

        return json(mapOf(
            "\$schema" to "https://raw.githubusercontent.com/martinring/tmlanguage/master/tmlanguage.json",
            "information_for_contributors" to listOf(
                "Generated from the compiler's tables by nv.compiler.editor.VsCode: do not edit.",
                "Write it again with ./gradlew :tools:vscodeFiles",
            ),
            "name" to "Nordvest",
            "scopeName" to SCOPE,
            "patterns" to listOf(include("#comments"), include("#c-blocks"), include("#strings"), include("#words")),
            "repository" to mapOf(
                "comments" to mapOf("patterns" to listOf(
                    mapOf("name" to scope("comment.block.documentation"), "begin" to """/\*\*(?!/)""", "end" to """\*/"""),
                    mapOf("name" to scope("comment.block"), "begin" to """/\*""", "end" to """\*/"""),
                    mapOf("name" to scope("comment.line.double-slash"), "match" to """//.*$"""),
                )),
                "c-blocks" to mapOf("patterns" to listOf(cBlock("cpp", "cpp"), cBlock("c", "c"))),
                "strings" to mapOf("patterns" to listOf(
                    // `r` opens a raw string only where a token starts: `bar"x"` is a name and a string.
                    mapOf("name" to scope("string.quoted.triple.raw"), "begin" to """(?<!$NAME_CHAR)r""${'"'}""", "end" to "\"\"\""),
                    mapOf("name" to scope("string.quoted.double.raw"), "match" to """(?<!$NAME_CHAR)r"[^"]*"?"""),
                    mapOf(
                        "name" to scope("string.quoted.double"), "begin" to "\"", "end" to "\"|$",
                        "patterns" to listOf(
                            mapOf("name" to scope("constant.character.escape"), "match" to """\\(?:u\{[0-9A-Fa-f]{1,6}\}|u[0-9A-Fa-f]{4}|.)"""),
                            mapOf(
                                "begin" to """\{""", "end" to """\}|(?=$)""",
                                "beginCaptures" to mapOf("0" to named("punctuation.definition.template-expression.begin")),
                                "endCaptures" to interpolationEnd,
                                "contentName" to scope("meta.embedded.line"),
                                "patterns" to listOf(range, format) + nested,
                            ),
                        ),
                    ),
                    // One character or one escape. Anything else is not a literal, and colours nothing.
                    mapOf(
                        "name" to scope("string.quoted.single"), "match" to """'(?:(\\(?:u\{[0-9A-Fa-f]{1,6}\}|u[0-9A-Fa-f]{4}|.))|[^\\])'""",
                        "captures" to mapOf("1" to named("constant.character.escape")),
                    ),
                )),
                // Not the square ones: in `{x ∈ [1, 5[}` they do not pair, and only the lexer can tell. The price
                // is that a colon inside them, as in `{["a": 1]}`, is taken for the start of a format.
                "brackets" to mapOf("patterns" to listOf(bracket("""\(""", """\)"""), bracket("""\{""", """\}"""))),
                // What follows is for the moment before the language server has answered, and for where there is
                // none. The words are in the four groups the server colours them in; the last three rules are
                // guesses from the look of a name, which the server then puts right.
                "words" to mapOf("patterns" to
                    listOf(
                        Colour.CONTROL to "keyword.control", Colour.LITERAL to "constant.language",
                        Colour.SELF to "variable.language", Colour.KEYWORD to "keyword.other",
                    ).map { (colour, name) ->
                        val group = KEYWORDS.filter { LanguageService.keyword(it.value) == colour }.keys
                        mapOf("name" to scope(name), "match" to "(?<!$NAME_CHAR)(?:${words(group)})(?!$NAME_CHAR)")
                    } + listOf(
                        mapOf("name" to scope("constant.numeric"), "match" to words(constants.map { it.text })),
                        mapOf("name" to scope("keyword.other"), "match" to words(quantifiers.map { it.text })),
                        mapOf("name" to scope("keyword.operator"), "match" to words(operators)),
                        mapOf("name" to scope("constant.numeric"), "match" to """(?<!$NAME_CHAR)\d[\p{L}\p{N}_]*(?:\.\d[\p{L}\p{N}_]*)?"""),
                        mapOf("name" to scope("entity.name.type"), "match" to """(?<!$NAME_CHAR)\p{Lu}$NAME_CHAR*"""),
                        mapOf("name" to scope("entity.name.function"), "match" to """(?<!$NAME_CHAR)[\p{L}_]$NAME_CHAR*(?=\()"""),
                        mapOf("name" to scope("variable.other"), "match" to """(?<!$NAME_CHAR)[\p{L}_]$NAME_CHAR*"""),
                    )),
            ),
        ))
    }

    /** [text] with every character that means something in a regular expression escaped. */
    private fun quote(text: String) = text.map { if (it in """\^$.|?*+()[]{}""") "\\$it" else it.toString() }.joinToString("")

    // ── The language configuration ───────────────────────────────────────

    /**
     * [Indentation.after] as regular expressions over the line before the cursor, in the order they
     * are tried. They go by the same words, and `VsCodeFilesTest` holds them to the same answer for
     * every line of every program in the repository.
     */
    val enterRules: List<EnterRule> get() {
        fun words(ws: Collection<String>) = ws.sorted().joinToString("|")
        val comment = """\s*(?://.*)?$"""
        // Annotations with their arguments, a loop's label, and modifiers such as `pub(pkg)`.
        val before = """^\s*(?:(?:@\w+|(?:${words(Indentation.MODIFIERS)})\b)(?:\s*\((?:[^()]|\([^()]*\))*\))?\s*)*"""
        return listOf(
            EnterRule(Indentation.BLOCK_LAMBDA, indent = true),
            // Up to the last word, a string is passed over whole, so that `"https://…"` is not a colon and a comment;
            // and a line that opens a `/* … */` is none of this rule's, since `https://…` may stand in one.
            // A `"""` opens a raw string of several lines, which is passed over to its end or the line's: the plain string
            // cannot begin at one (it holds a character, or is `""` with no third quote), so nothing reads into it.
            EnterRule("""^(?:[^"/]|"{3}(?:[^"]|"(?!""))*(?:"{3}|$)|"(?:[^"\\]|\\.)+"|""(?!")|/(?![/*]))*(?::|\b(?:${words(Indentation.TRAILING)}))$comment""", indent = true),
            EnterRule("""^\s*@c(?:pp)?\s*$""", indent = true),
            EnterRule("""$before(?:${words(Indentation.OPENERS)})\b""", indent = true),
            EnterRule("""$before(?:${words(Indentation.CONTEXTUAL)})\s*(?:→|->|\(|(?://.*)?$)""", indent = true),
            EnterRule("""$before(?:if|else)\b(?!.*\bthen\b)""", indent = true),
            EnterRule("""$before(?:→|->|(?:${words(Indentation.LEAVERS)})\b)""", indent = false),
        )
    }

    fun languageConfiguration(): String {
        fun pair(open: String, close: String, vararg notIn: String) =
            mapOf("open" to open, "close" to close) + (if (notIn.isEmpty()) emptyMap() else mapOf("notIn" to notIn.toList()))
        val round = listOf("(", ")"); val square = listOf("[", "]"); val curly = listOf("{", "}")
        // A symbol is not part of the name beside it: `x∈xs` is three words. π and ∞ are words of their own.
        val symbols = Symbols.all.filter { it.kind != TokenKind.CONST_PI && it.kind != TokenKind.CONST_INF && it.kind != TokenKind.CONST_E }.joinToString("") { it.text }
        return json(mapOf(
            "comments" to mapOf("lineComment" to "//", "blockComment" to listOf("/*", "*/")),
            "brackets" to listOf(round, square, curly),
            // Not the square ones: an interval such as `[a, b[` or `]a, b[` would count as unbalanced.
            "colorizedBracketPairs" to listOf(round, curly),
            "autoClosingPairs" to listOf(
                pair("(", ")"), pair("[", "]"), pair("{", "}"),
                pair("\"", "\"", "string", "comment"), pair("'", "'", "string", "comment"),
                pair("/*", " */", "string", "comment"),
            ),
            "surroundingPairs" to listOf(round, square, curly, listOf("\"", "\""), listOf("'", "'")),
            "wordPattern" to """(-?\d*\.\d\w*)|([^\s`~!@#%^&*()\-=+\[{\]}\\|;:'",.<>/?$symbols]+)""",
            "onEnterRules" to enterRules.map {
                mapOf("beforeText" to it.before, "action" to mapOf("indent" to if (it.indent) "indent" else "outdent"))
            },
        ))
    }

    // ── JSON ─────────────────────────────────────────────────────────────

    private fun json(value: Any?, depth: Int = 0): String {
        val pad = "  ".repeat(depth + 1); val end = "  ".repeat(depth)
        return when (value) {
            is Map<*, *> -> value.entries.joinToString(",\n", "{\n", "\n$end}") { (k, v) -> "$pad${string(k as String)}: ${json(v, depth + 1)}" }
            is List<*> ->
                if (value.all { it is String }) value.joinToString(", ", "[", "]") { string(it as String) }
                else value.joinToString(",\n", "[\n", "\n$end]") { pad + json(it, depth + 1) }
            is String -> string(value)
            else -> throw IllegalArgumentException("no JSON for $value")
        } + if (depth == 0) "\n" else ""
    }

    private fun string(s: String) = nv.compiler.Json.string(s)
}
