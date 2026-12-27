package nv.tools

import nv.compiler.editor.Colour
import nv.compiler.editor.LanguageService
import java.awt.Font
import java.awt.font.FontRenderContext
import java.awt.geom.AffineTransform
import java.awt.geom.PathIterator
import java.io.File
import java.util.Locale

/**
 * A Nordvest source file as an SVG picture, for a page that cannot colour the language (GitHub
 * shows README.md without a grammar for it). The colours are the editor service's, and every
 * character is a shape, so no font of the reader's machine decides how it looks. The symbols of
 * mathematics come from a font of mathematics and are larger than the letters.
 *
 * The picture keeps the source in its `desc`, which is how a test knows it is not stale.
 */
object CodePictures {
    private const val SIZE = 12f
    private const val LINE = 18.0
    private const val PAD = 16.0
    private const val MIN_WIDTH = 830.0       // the width of a README's column on GitHub
    private const val SYMBOLS = "→∑∏∈∉∀∃∧∨¬⇒≥≤≠÷π∞⊕▷×√"
    private const val LARGE = "∑∏"
    /** Drawn by hand: the triangle of the mathematical font fills its whole height and is thin, and would stand above the brackets. */
    private const val TRIANGLE = '▷'
    /** Drawn with the code font where it has them, so that `≤` is the size of the `<` beside it. */
    private const val AS_CODE = "≤≥≠"

    // GitHub's colours for code on a dark page.
    private const val GROUND = "#151b23"
    private const val TEXT = "#f0f6fc"
    private const val STRING = "#a5d6ff"
    private const val COMMENT = "#9198a1"

    private fun fill(colour: Colour) = when (colour) {
        Colour.KEYWORD, Colour.CONTROL, Colour.WORD -> "#ff7b72"
        Colour.TYPE -> "#ffa657"
        Colour.FUNCTION, Colour.ANNOTATION -> "#d2a8ff"
        Colour.LITERAL, Colour.NUMBER, Colour.SELF, Colour.OPERATOR, Colour.ESCAPE -> "#79c0ff"
        Colour.STRING -> STRING
        Colour.COMMENT, Colour.DOC_COMMENT -> COMMENT
        Colour.INTERPOLATION, Colour.PROPERTY, Colour.VARIABLE -> TEXT
    }

    private val context = FontRenderContext(AffineTransform(), true, true)

    private fun num(v: Double): String {
        val s = String.format(Locale.ROOT, "%.2f", v).trimEnd('0').trimEnd('.')
        return if (s == "-0" || s.isEmpty()) "0" else s
    }

    private fun escape(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    /** The source a picture was made from. */
    fun sourceOf(svg: String): String? =
        Regex("<desc>(.*?)</desc>", RegexOption.DOT_MATCHES_ALL).find(svg)?.groupValues?.get(1)
            ?.replace("&lt;", "<")?.replace("&gt;", ">")?.replace("&amp;", "&")

    /** [source], the text of the file at [path], drawn with [codeFont] and the symbols with [mathsFont]. */
    fun picture(source: String, path: String, codeFont: Font, mathsFont: Font): String {
        val code = codeFont.deriveFont(SIZE)
        val symbol = mathsFont.deriveFont(SIZE * 1.3f)
        val large = mathsFont.deriveFont(SIZE * 1.1f)
        val other = mathsFont.deriveFont(SIZE)
        val cell = code.getStringBounds("m", context).width

        // Each shape is written once and used wherever its character stands.
        val shapes = HashMap<String, String>()
        val defs = StringBuilder()
        /** The outline of [c]: its left edge at 0, or with [centred] its middle, and its baseline at 0. */
        fun shape(font: Font, c: Char, centred: Boolean): String = shapes.getOrPut("${font.fontName} ${font.size2D} $c") {
            val glyphs = font.createGlyphVector(context, c.toString())
            val shift = if (centred) -glyphs.getGlyphMetrics(0).advanceX / 2 else 0f
            val d = StringBuilder()
            val p = DoubleArray(6)
            val it = glyphs.getOutline(shift, 0f).getPathIterator(null)
            while (!it.isDone) {
                val (letter, count) = when (it.currentSegment(p)) {
                    PathIterator.SEG_MOVETO -> "M" to 2
                    PathIterator.SEG_LINETO -> "L" to 2
                    PathIterator.SEG_QUADTO -> "Q" to 4
                    PathIterator.SEG_CUBICTO -> "C" to 6
                    else -> "Z" to 0
                }
                d.append(letter).append((0 until count).joinToString(" ") { num(p[it]) })
                it.next()
            }
            val id = "g${shapes.size}"
            defs.append("<path id=\"$id\" d=\"$d\"/>\n")
            id
        }

        /**
         * The pipeline's triangle: as tall as a lower-case letter, its middle where the middle of `+` is,
         * and its line as thick as the bar of `+`. An outline, so a triangle with a smaller one cut out.
         */
        fun triangle(): String = shapes.getOrPut("triangle") {
            val plus = code.createGlyphVector(context, "+").visualBounds
            val h = code.createGlyphVector(context, "x").visualBounds.height * 1.05
            val w = h * 0.82
            val cy = plus.centerY
            val t = code.createGlyphVector(context, "-").visualBounds.height
            val pts = listOf(-w / 2 to cy - h / 2, w / 2 to cy, -w / 2 to cy + h / 2)
            // The centre of the circle inside the triangle, towards which the inner one shrinks.
            val side = Math.hypot(w, h / 2)
            val r = (w * h / 2) / (h / 2 + side)
            val ix = -w / 2 + r
            val k = (r - t) / r
            val inner = pts.map { (x, y) -> ix + (x - ix) * k to cy + (y - cy) * k }.reversed()
            fun path(ps: List<Pair<Double, Double>>) = "M" + ps.joinToString("L") { "${num(it.first)} ${num(it.second)}" } + "Z"
            val id = "g${shapes.size}"
            defs.append("<path id=\"$id\" d=\"${path(pts)}${path(inner)}\"/>\n")
            id
        }

        val lines = source.trimEnd('\n').split("\n")
        val colours = LanguageService().colours(source, path).groupBy { it.line }
        val body = StringBuilder()
        for ((n, line) in lines.withIndex()) {
            if (line.isBlank()) continue
            val fills = Array(line.length) { TEXT }
            for (c in colours[n + 1].orEmpty())
                for (i in c.column - 1 until minOf(line.length, c.column - 1 + c.length)) fills[i] = fill(c.colour)
            body.append("<g transform=\"translate(0 ${num(PAD + n * LINE + 12)})\">")
            var open: String? = null
            for ((i, c) in line.withIndex()) {
                if (c == ' ') continue
                if (fills[i] != open) {
                    if (open != null) body.append("</g>")
                    body.append("<g fill=\"${fills[i]}\">")
                    open = fills[i]
                }
                var x = PAD + i * cell
                var y = 0.0
                val prose = fills[i] == STRING || fills[i] == COMMENT
                val id = when {
                    // In the middle of its cell and larger than the letters. A sum or a product is
                    // followed by a space, and leans into it.
                    !prose && c in LARGE -> { x += cell / 2 + 2.0; y = 1.5; shape(large, c, true) }
                    c in AS_CODE && code.canDisplay(c) -> shape(code, c, false)
                    !prose && c == TRIANGLE -> { x += cell / 2; triangle() }
                    !prose && c in SYMBOLS -> { x += cell / 2; y = 1.0; shape(symbol, c, true) }
                    code.canDisplay(c) -> shape(code, c, false)
                    else -> { x += cell / 2; shape(other, c, true) }
                }
                body.append("<use xlink:href=\"#$id\" x=\"${num(x)}\"")
                if (y != 0.0) body.append(" y=\"${num(y)}\"")
                body.append("/>")
            }
            if (open != null) body.append("</g>")
            body.append("</g>\n")
        }
        val width = num(maxOf(MIN_WIDTH, Math.ceil(lines.maxOf { it.length } * cell + 2 * PAD)))
        val height = num(lines.size * LINE + 2 * PAD - 4)
        return "<svg xmlns=\"http://www.w3.org/2000/svg\" xmlns:xlink=\"http://www.w3.org/1999/xlink\" width=\"$width\" height=\"$height\" viewBox=\"0 0 $width $height\">\n" +
            "<desc>${escape(source)}</desc>\n<defs>\n$defs</defs>\n" +
            "<rect width=\"100%\" height=\"100%\" rx=\"6\" fill=\"$GROUND\"/>\n$body</svg>\n"
    }
}

/** Writes a picture beside each `.nv` file of the directory given, with the two fonts given as files. */
fun main(args: Array<String>) {
    if (args.size != 3) error("usage: CodePictures <directory> <code font> <font of mathematics>")
    val fonts = args.drop(1).map { path ->
        val file = File(path)
        if (!file.exists()) error("no font at $path: name one with -PcodeFont=… or -PmathsFont=…")
        Font.createFont(Font.TRUETYPE_FONT, file)
    }
    for (file in File(args[0]).listFiles { f -> f.extension == "nv" }.orEmpty().sortedBy { it.name }) {
        val picture = File(file.parentFile, file.nameWithoutExtension + ".svg")
        val text = CodePictures.picture(file.readText(), file.path, fonts[0], fonts[1])
        if (!picture.exists() || picture.readText() != text) { picture.writeText(text); println("wrote $picture") }
    }
}
