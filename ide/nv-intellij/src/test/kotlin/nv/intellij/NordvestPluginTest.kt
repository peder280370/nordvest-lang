package nv.intellij

import com.intellij.codeInsight.highlighting.HighlightUsagesHandler
import com.intellij.codeInsight.navigation.actions.GotoDeclarationAction
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.psi.codeStyle.CodeStyleManager
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import nv.intellij.analysis.NordvestDocumentationTarget
import nv.intellij.analysis.NordvestDocumentationTargetProvider
import nv.intellij.index.NordvestSymbolIndex
import nv.intellij.lang.NordvestFile
import nv.intellij.lexer.NordvestLexer
import nv.intellij.lexer.NordvestSyntaxHighlighter
import nv.intellij.lexer.NordvestTokenTypes
import nv.intellij.settings.NordvestSettings
import nv.intellij.structure.OutlineElement

/**
 * The plugin in a headless IDE, on real files: what the editor shows is what the compiler,
 * linked into the plugin, says about them.
 */
class NordvestPluginTest : BasePlatformTestCase() {

    private val program = """
        /** Twice the number. */
        fn double(n: int) → int
            ensures result == n * 2
            → n * 2

        class Counter(start: int)
            var count: int = 0
            fn bump() → int
                count = count + 1
                → count

        fn main()
            let total = double(21)
            let c = Counter(0)
            print(total + c.bump())
    """.trimIndent() + "\n"

    private fun open(text: String = program) = myFixture.configureByText("prog.nv", text) as NordvestFile

    // ── Lexer ─────────────────────────────────────────────────────────────

    fun testLexerCoversTheTextAndRestartsOnlyAtRest() {
        val text = "let xs = [\n    \"a {1 + 2}\",\n]\nlet y = \"never closed\nfn f() → int\n"
        val lexer = NordvestLexer()
        lexer.start(text, 0, text.length, 0)
        var at = 0
        val restarts = ArrayList<Int>()
        while (lexer.tokenType != null) {
            assertEquals(at, lexer.tokenStart)
            if (lexer.state == 0) restarts += lexer.tokenStart
            at = lexer.tokenEnd
            lexer.advance()
        }
        assertEquals(text.length, at)
        assertEquals(listOf(0, text.indexOf("let y"), text.indexOf("fn f")), restarts)
        // From a restart the tokens are the same.
        val from = text.indexOf("fn f")
        lexer.start(text, from, text.length, 0)
        assertEquals(NordvestTokenTypes.KEYWORD, lexer.tokenType)
        assertEquals(from, lexer.tokenStart)
    }

    // ── Annotator ─────────────────────────────────────────────────────────

    fun testErrorsAreTheCompilers() {
        open("fn main()\n    let x: int = \"text\"\n    print(x)\n")
        val errors = myFixture.doHighlighting(HighlightSeverity.ERROR)
        assertEquals(errors.toString(), 1, errors.size)
        assertEquals("\"text\"", errors[0].text)
        assertTrue(errors[0].description, errors[0].description.contains("[type-mismatch]"))
    }

    fun testACleanFileHasNoErrors() {
        open()
        assertEmpty(myFixture.doHighlighting(HighlightSeverity.ERROR))
    }

    fun testNamesAreColouredByMeaning() {
        val file = open()
        val infos = myFixture.doHighlighting()
        fun keyAt(needle: String) = infos.firstOrNull { it.startOffset == program.indexOf(needle) && it.forcedTextAttributesKey != null }?.forcedTextAttributesKey
        assertEquals(NordvestSyntaxHighlighter.WORD, keyAt("ensures"))
        assertEquals(NordvestSyntaxHighlighter.FUNCTION, keyAt("double(n"))
        assertEquals(NordvestSyntaxHighlighter.FUNCTION, keyAt("double(21)"))
        assertEquals(NordvestSyntaxHighlighter.TYPE, keyAt("Counter(start"))
        assertEquals(NordvestSyntaxHighlighter.TYPE, keyAt("int)"))
        assertNull(keyAt("total + c"))
        assertNotNull(file)
    }

    fun testACompilerFixIsAQuickFix() {
        open("fn sign(n: int) → int\n    if n > 0\n        → 1\n    elif n < 0\n        → -1\n    → 0\n")
        myFixture.doHighlighting()
        val fix = myFixture.getAllQuickFixes().firstOrNull { it.familyName == "Nordvest compiler fix" }
        assertNotNull("a fix for elif", fix)
        myFixture.launchAction(fix!!)
        assertTrue(myFixture.editor.document.text, myFixture.editor.document.text.contains("    else if n < 0\n"))
    }

    // ── Hover, navigation, completion, formatting ─────────────────────────

    fun testDocumentationIsTheDeclarationWithItsContract() {
        val file = open()
        val targets = NordvestDocumentationTargetProvider().documentationTargets(file, program.indexOf("double(21)") + 2)
        assertEquals(1, targets.size)
        val html = (targets[0] as NordvestDocumentationTarget).computeDocumentationHint()
        assertTrue(html, html.contains("fn double(n: int) → int") && html.contains("ensures result == n * 2") && html.contains("Twice the number."))
        assertEmpty(NordvestDocumentationTargetProvider().documentationTargets(file, program.indexOf("fn main")))
    }

    fun testGoToDeclaration() {
        open()
        val target = GotoDeclarationAction.findTargetElement(project, myFixture.editor, program.indexOf("double(21)") + 2)
        assertNotNull(target)
        assertEquals(program.indexOf("double(n"), target!!.textRange.startOffset)
    }

    fun testGoToDeclarationInTheLibrary() {
        val text = "import std.math\n\nfn main()\n    print(gcd(12, 18))\n"
        open(text)
        val target = GotoDeclarationAction.findTargetElement(project, myFixture.editor, text.indexOf("gcd") + 1)
        assertNotNull(target)
        assertEquals("gcd", target!!.text)
        assertEquals("std.math.nv", target.containingFile.name)
    }

    fun testGoToDeclarationOfATypeWhereItIsNamed() {
        val text = "import std.sql\nimport std.value\n\n@derive(Value)\npub class Page(pub number: int)\n\n@derive(Value)\npub class Book(pub name: str)\n    pub var pages: [Page] = []\n\n" +
            "fn pages() → Mapped<Page>\n    → Mapped<Page>(\"pages\", p → p.toValue(), v → Page.fromValue(v))\n\nfn main()\n    print(Book(\"a\").pages.length)\n"
        open(text)
        fun target(needle: String) = GotoDeclarationAction.findTargetElement(project, myFixture.editor, text.indexOf(needle) + 1)
        val page = target("Page] = []")
        assertNotNull(page)
        assertEquals(text.indexOf("Page(pub number"), page!!.textRange.startOffset)
        val mapped = target("Mapped<Page>\n")
        assertNotNull(mapped)
        assertEquals("Mapped", mapped!!.text)
        assertEquals("std.sql.nv", mapped.containingFile.name)
        val value = target("Value)\npub class Book")
        assertNotNull(value)
        assertEquals("Value", value!!.text)
        assertEquals("std.value.nv", value.containingFile.name)
    }

    fun testTheActionGoesToATypeAndAFunction() {
        val text = "import std.value\n\n@derive(Value)\npub class Page(pub number: int)\n\n@derive(Value)\npub class Book(pub name: str)\n    pub var pages: [Page] = []\n\n" +
            "fn twice(n: int) → int\n    → n * 2\n\nfn main()\n    print(Book(\"a\").pages.length + twice(2))\n"
        open(text)
        fun landed(needle: String): Int {
            myFixture.editor.caretModel.moveToOffset(text.indexOf(needle) + 1)
            myFixture.performEditorAction("GotoDeclaration")
            com.intellij.testFramework.PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            return myFixture.editor.caretModel.offset
        }
        assertEquals(text.indexOf("twice(n"), landed("twice(2)"))
        assertEquals(text.indexOf("Page(pub number"), landed("Page] = []"))
        // Into the library: the module opens, with the caret on the name.
        myFixture.editor.caretModel.moveToOffset(text.indexOf("Value)\npub class Book") + 1)
        myFixture.performEditorAction("GotoDeclaration")
        com.intellij.testFramework.PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        val manager = com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project)
        assertEquals("std.value.nv", manager.selectedFiles.firstOrNull()?.name)
        val there = manager.selectedTextEditor!!
        assertTrue(there.document.text.substring(there.caretModel.offset).startsWith("Value"))
    }

    fun testUsagesInTheFile() {
        val file = open()
        myFixture.editor.caretModel.moveToOffset(program.indexOf("total + c") + 1)
        val handler = HighlightUsagesHandler.createCustomHandler<com.intellij.psi.PsiElement>(myFixture.editor, file)
        assertNotNull(handler)
        handler!!.computeUsages(handler.targets)
        assertEquals(listOf(program.indexOf("total = double"), program.indexOf("total + c")), handler.readUsages.map { it.startOffset })
    }

    fun testCompletionAfterADotGivesTheMembers() {
        open()
        myFixture.doHighlighting()
        myFixture.editor.caretModel.moveToOffset(program.length)
        myFixture.type("    c.")
        myFixture.completeBasic()
        val items = myFixture.lookupElementStrings ?: emptyList()
        assertTrue(items.toString(), items.contains("bump") && items.contains("count"))
        assertFalse(items.toString(), items.contains("toUpper"))
    }

    fun testCompletionOfferesClauseWordsAndTheNamesOfTheFile() {
        open("fn find(xs: [int], key: int) → int\n    \n    → -1\n")
        fun offered(typed: String): List<String> {
            myFixture.editor.caretModel.moveToOffset(myFixture.editor.document.text.indexOf("\n    \n") + 5)
            myFixture.type(typed)
            myFixture.completeBasic()
            val items = myFixture.lookupElementStrings
            val line = myFixture.editor.document.text.split('\n')[1]
            WriteCommandAction.runWriteCommandAction(project) {
                val d = myFixture.editor.document
                d.replaceString(d.getLineStartOffset(1), d.getLineEndOffset(1), "    ")
            }
            return items ?: listOf(line.trim().substringAfterLast(' '))
        }
        assertTrue(offered("ens").contains("ensures"))
        assertTrue(offered("ensures res").contains("result"))
        assertTrue(offered("ensures result == ke").contains("key"))
    }

    fun testACompletedKeywordTakesItsSpaceUnlessItCanStandAlone() {
        fun completed(typed: String): String {
            open("fn f()\n    ")
            myFixture.editor.caretModel.moveToOffset(myFixture.editor.document.textLength)
            myFixture.type(typed)
            myFixture.completeBasic()
            myFixture.lookup?.let { myFixture.type("\n") }
            myFixture.type("|")
            return myFixture.editor.document.text.substringAfterLast("\n    ")
        }
        assertEquals("while |", completed("whi"))
        assertEquals("ensures |", completed("ensu"))
        assertEquals("continue|", completed("contin"))
    }

    fun testEnterIndentsAfterALineThatOpensABlock() {
        fun after(line: String, indent: String = ""): String {
            open(indent + line)
            myFixture.editor.caretModel.moveToOffset(myFixture.editor.document.textLength)
            myFixture.type("\n")
            return myFixture.editor.document.text.substringAfterLast('\n')
        }
        assertEquals("    ", after("pure fn find(xs: [int], key: int) → int"))
        assertEquals("        ", after("for x in xs", "    "))
        assertEquals("        ", after("if x == key", "    "))
        assertEquals("    ", after("let y = if a then b else c", "    "))
        assertEquals("    ", after("let y = 1", "    "))
        assertEquals("        ", after("0: // nothing", "    "))
        assertEquals("    ", after("→ i", "        "))
        assertEquals("    ", after("class Counter(start: int) // counts"))
    }

    fun testReformatIsNvFmt() {
        open("fn f(a: int) -> bool\n    -> a >= 0 && a != 3\n")
        WriteCommandAction.runWriteCommandAction(project) { CodeStyleManager.getInstance(project).reformat(myFixture.file) }
        myFixture.checkResult("fn f(a: int) → bool\n    → a ≥ 0 ∧ a ≠ 3\n")
    }

    // ── Typing symbols ────────────────────────────────────────────────────

    fun testANameAfterABackslashBecomesTheSymbol() {
        open("")
        myFixture.type("let ok = \\forall x \\in xs: x \\neq 0 \\and \\alpha > \\pi ")
        myFixture.checkResult("let ok = ∀ x ∈ xs: x ≠ 0 ∧ α > π ")
    }

    fun testAnAsciiOperatorBecomesItsSymbolAsItIsTyped() {
        open("")
        myFixture.type("fn f(a: int) -> bool")
        myFixture.checkResult("fn f(a: int) → bool")
        myFixture.type("\n    -> a <= 1 || a != 2 && a >= 3 ==> a << 1 > 0")
        assertTrue(myFixture.editor.document.text, myFixture.editor.document.text.endsWith("→ a ≤ 1 ∨ a ≠ 2 ∧ a ≥ 3 ⇒ a << 1 > 0"))
    }

    fun testAnAsciiSpellingIsMarkedWhereTheCompilerSaysItIsOne() {
        // With the replacement as typed off, or the text would not stay ASCII.
        myFixture.enableInspections(nv.intellij.inspections.AsciiToUnicodeInspection())
        open("fn half(n: int) -> int\n    let div = n div 2\n    → div  // a -> b\n")
        val marked = myFixture.doHighlighting().filter { it.description?.contains("can be written") == true }
        assertEquals(listOf("'->' can be written '→'", "'div' can be written '÷'"), marked.map { it.description })
        assertEquals(listOf("->", "div"), marked.map { myFixture.editor.document.text.substring(it.startOffset, it.endOffset) })
        // The second is the operator, not the variable of the same name before it.
        assertEquals("    let div = n ", myFixture.editor.document.text.lines()[1].substring(0, marked[1].startOffset - myFixture.editor.document.getLineStartOffset(1)))
        val fix = myFixture.getAllQuickFixes().first { it.text == "Replace with '÷'" }
        myFixture.launchAction(fix)
        myFixture.checkResult("fn half(n: int) -> int\n    let div = n ÷ 2\n    → div  // a -> b\n")
    }

    fun testOperatorsInAStringOrACommentStayAsTyped() {
        open("")
        myFixture.type("let s = \"a -> b\" // x <= y")
        myFixture.checkResult("let s = \"a -> b\" // x <= y")
    }

    fun testTheSettingTurnsOperatorReplacementOff() {
        val state = NordvestSettings.getInstance().state
        state.replaceAsciiOperators = false
        try {
            open("")
            myFixture.type("a -> b")
            myFixture.checkResult("a -> b")
        } finally { state.replaceAsciiOperators = true }
    }

    // ── Structure and index ───────────────────────────────────────────────

    fun testStructureViewIsTheOutline() {
        val root = OutlineElement(open(), null, "")
        val top = root.children.map { it as OutlineElement }
        assertEquals(listOf("fn double(n: int) → int", "class Counter(start: int)", "fn main()"), top.map { it.presentableText })
        assertEquals(listOf("var count: int = 0", "fn bump() → int"), top[1].children.map { (it as OutlineElement).presentableText })
    }

    fun testTheIndexHoldsDeclarationsAndMembers() {
        val declared = NordvestSymbolIndex.declarations(program, "/prog.nv").mapValues { NordvestSymbolIndex.decode(it.value) }
        assertEquals(setOf("double", "Counter", "count", "bump", "main"), declared.keys)
        assertEquals("fn", declared["bump"]!![0].kind)
        assertEquals("Counter", declared["bump"]!![0].within)
        assertEquals(program.substring(0, program.indexOf("fn bump")).count { it == '\n' } + 1, declared["bump"]!![0].line)
        assertEmpty(NordvestSymbolIndex.declarations("fn broken( -> \"", "/x.nv").keys)
    }
}
