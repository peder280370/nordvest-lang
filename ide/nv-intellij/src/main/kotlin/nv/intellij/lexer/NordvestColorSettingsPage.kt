package nv.intellij.lexer

import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.openapi.fileTypes.SyntaxHighlighter
import com.intellij.openapi.options.colors.AttributesDescriptor
import com.intellij.openapi.options.colors.ColorDescriptor
import com.intellij.openapi.options.colors.ColorSettingsPage
import nv.intellij.lang.NordvestIcons
import javax.swing.Icon

/** **Settings › Editor › Color Scheme › Nordvest**: every colour, shown on a small program. */
class NordvestColorSettingsPage : ColorSettingsPage {

    private val descriptors = arrayOf(
        AttributesDescriptor("Keyword",                    NordvestSyntaxHighlighter.KEYWORD),
        AttributesDescriptor("Contextual word (requires, pure, forall…)", NordvestSyntaxHighlighter.WORD),
        AttributesDescriptor("Symbol (∀ → ≤ and -> <=…)",  NordvestSyntaxHighlighter.SYMBOL),
        AttributesDescriptor("Type",                       NordvestSyntaxHighlighter.TYPE),
        AttributesDescriptor("Function",                   NordvestSyntaxHighlighter.FUNCTION),
        AttributesDescriptor("Name",                       NordvestSyntaxHighlighter.NAME),
        AttributesDescriptor("Annotation",                 NordvestSyntaxHighlighter.ANNOTATION),
        AttributesDescriptor("Number",                     NordvestSyntaxHighlighter.NUMBER),
        AttributesDescriptor("String",                     NordvestSyntaxHighlighter.STRING),
        AttributesDescriptor("String interpolation braces", NordvestSyntaxHighlighter.INTERPOLATION),
        AttributesDescriptor("Comment",                    NordvestSyntaxHighlighter.COMMENT),
        AttributesDescriptor("Doc comment",                NordvestSyntaxHighlighter.DOC_COMMENT),
        AttributesDescriptor("Operator",                   NordvestSyntaxHighlighter.OPERATOR),
        AttributesDescriptor("Punctuation",                NordvestSyntaxHighlighter.PUNCTUATION),
        AttributesDescriptor("Parentheses",                NordvestSyntaxHighlighter.PARENTHESES),
        AttributesDescriptor("Brackets",                   NordvestSyntaxHighlighter.BRACKETS),
        AttributesDescriptor("Braces",                     NordvestSyntaxHighlighter.BRACES),
        AttributesDescriptor("C in an @c block",           NordvestSyntaxHighlighter.C_SOURCE),
    )

    override fun getIcon(): Icon = NordvestIcons.FILE
    override fun getHighlighter(): SyntaxHighlighter = NordvestSyntaxHighlighter()

    // The tags stand for what the annotator adds in an editor: here nothing has been compiled.
    override fun getDemoText(): String = """
        module demo

        import std.math

        @derive(All)
        struct <t>Point</t>(x: <t>float</t>, y: <t>float</t>)

        sealed class <t>Shape</t>
            <t>Circle</t>(radius: <t>float</t>)
            <t>Rect</t>(w: <t>float</t>, h: <t>float</t>)

        /** The area of a shape. */
        <w>pure</w> fn <f>area</f>(s: <t>Shape</t>) → <t>float</t>
            <w>ensures</w> result ≥ 0.0
            match s
                Circle(r): → π * r^2
                Rect(w, h): → w * h

        fn <f>mean</f>(values: [<t>float</t>]) → <t>float</t>
            <w>requires</w> values.count > 0
            // the sum over the count
            → (∑ x ∈ values: x) / values.count.<f>toFloat</f>()

        fn <f>main</f>()
            let origin = <t>Point</t>(0.0, 0.0)
            let ok = ∀ x ∈ [1, 10]: x ≠ 0 ∧ x <= 10
            <f>print</f>("area = {<f>area</f>(<t>Circle</t>(2.0))}, {ok}")
    """.trimIndent()

    override fun getAdditionalHighlightingTagToDescriptorMap(): Map<String, TextAttributesKey> = mapOf(
        "t" to NordvestSyntaxHighlighter.TYPE,
        "f" to NordvestSyntaxHighlighter.FUNCTION,
        "w" to NordvestSyntaxHighlighter.WORD,
    )

    override fun getAttributeDescriptors(): Array<AttributesDescriptor> = descriptors
    override fun getColorDescriptors(): Array<ColorDescriptor> = ColorDescriptor.EMPTY_ARRAY
    override fun getDisplayName(): String = "Nordvest"
}
