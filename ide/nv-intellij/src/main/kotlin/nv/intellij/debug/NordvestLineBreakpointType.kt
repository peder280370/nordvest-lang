package nv.intellij.debug

import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.xdebugger.breakpoints.XBreakpointProperties
import com.intellij.xdebugger.breakpoints.XLineBreakpointType
import nv.intellij.lang.NordvestFileType

/** A breakpoint on a line of a `.nv` file. It is what lets the gutter take the click; a line holds one. */
class NordvestLineBreakpointType : XLineBreakpointType<XBreakpointProperties<*>>("nordvest-line", "Nordvest Line Breakpoints") {
    override fun canPutAt(file: VirtualFile, line: Int, project: Project): Boolean {
        if (file.fileType != NordvestFileType) return false
        val document = FileDocumentManager.getInstance().getDocument(file) ?: return false
        if (line < 0 || line >= document.lineCount) return false
        val text = document.charsSequence.subSequence(document.getLineStartOffset(line), document.getLineEndOffset(line)).trim()
        return text.isNotEmpty() && !text.startsWith("//")
    }

    override fun createBreakpointProperties(file: VirtualFile, line: Int): XBreakpointProperties<*>? = null
}
