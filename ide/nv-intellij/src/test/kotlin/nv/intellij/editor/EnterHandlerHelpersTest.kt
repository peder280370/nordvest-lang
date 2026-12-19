package nv.intellij.editor

import kotlin.test.Test
import kotlin.test.assertEquals

/** The part of [NordvestEnterHandler] that is its own. Which lines open a block is the compiler's rule, tested there and in `NordvestPluginTest`. */
class EnterHandlerHelpersTest {
    @Test
    fun `leading white space is the spaces and tabs a line starts with`() {
        assertEquals("", NordvestEnterHandler.leadingWhitespace("fn foo()"))
        assertEquals("    ", NordvestEnterHandler.leadingWhitespace("    let x = 1"))
        assertEquals("\t \t", NordvestEnterHandler.leadingWhitespace("\t \tx"))
        assertEquals("   ", NordvestEnterHandler.leadingWhitespace("   "))
        assertEquals("", NordvestEnterHandler.leadingWhitespace(""))
    }
}
