package nv.intellij

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.testFramework.fixtures.CompletionAutoPopupTester

/** The completion popup that comes up by itself while a name is typed, which a test that asks for completion does not show. */
class NordvestAutoPopupTest : BasePlatformTestCase() {
    override fun runInDispatchThread() = false

    fun testThePopupComesUpWhileTyping() {
        val tester = CompletionAutoPopupTester(myFixture)
        tester.runWithAutoPopupEnabled {
            myFixture.configureByText("prog.nv", "fn find(xs: [int], key: int) → int\n    <caret>\n    → -1\n")
            tester.typeWithPauses("ens")
            assertEquals(listOf("ensures"), tester.lookup?.items?.map { it.lookupString })
            tester.typeWithPauses("ures res")
            assertTrue(tester.lookup?.items?.map { it.lookupString }.toString(), tester.lookup?.items?.any { it.lookupString == "result" } == true)
        }
    }
}
