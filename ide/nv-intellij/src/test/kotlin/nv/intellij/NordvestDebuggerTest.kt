package nv.intellij

import com.intellij.execution.ProgramRunnerUtil
import com.intellij.execution.RunManager
import com.intellij.execution.configurations.ConfigurationTypeUtil
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.SimpleTextAttributes
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.XDebuggerManager
import com.intellij.xdebugger.XDebuggerUtil
import com.intellij.xdebugger.breakpoints.XBreakpointProperties
import com.intellij.xdebugger.evaluation.XDebuggerEvaluator
import com.intellij.xdebugger.frame.XCompositeNode
import com.intellij.xdebugger.frame.XDebuggerTreeNodeHyperlink
import com.intellij.xdebugger.frame.XFullValueEvaluator
import com.intellij.xdebugger.frame.XNamedValue
import com.intellij.xdebugger.frame.XStackFrame
import com.intellij.xdebugger.frame.XValue
import com.intellij.xdebugger.frame.XValueChildrenList
import com.intellij.xdebugger.frame.XValueNode
import com.intellij.xdebugger.frame.XValuePlace
import com.intellij.xdebugger.frame.presentation.XValuePresentation
import nv.intellij.debug.NordvestDebugProcess
import nv.intellij.debug.NordvestDebugRunner
import nv.intellij.debug.NordvestLineBreakpointType
import nv.intellij.run.NordvestRunConfiguration
import nv.intellij.run.NordvestRunConfigurationType
import nv.intellij.settings.NordvestSettings
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.swing.Icon

/**
 * Debug, from the breakpoint to the end of the program, in a headless IDE with the real `nv`
 * and `lldb-dap`. Skipped where either is missing.
 */
class NordvestDebuggerTest : BasePlatformTestCase() {
    override fun runInDispatchThread() = false

    private val program = """
        fn total(xs: [int], name: str) → int
            var sum = 0
            for x in xs
                sum = sum + x
            → sum

        fn main()
            let xs = [1, 2, 3]
            let t = total(xs, "abc")
            print("total {t}")
    """.trimIndent() + "\n"

    /** The `nv` of this checkout, if its JAR has been built. */
    private fun nv(): File? = generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
        .firstOrNull { File(it, "nv").isFile && File(it, "tools/build/libs/nv.jar").isFile }?.let { File(it, "nv") }

    fun testValuesAreShownWithoutTheirAddress() {
        assertEquals("[1, 2, 3]", NordvestDebugProcess.shown("0x000000735e410000 [1, 2, 3]"))
        assertEquals("\"abc\"", NordvestDebugProcess.shown("0x0000000100018030 \"abc\""))
        assertEquals("0x10", NordvestDebugProcess.shown("0x10"))
        assertEquals("42", NordvestDebugProcess.shown("42"))
    }

    /** Debugs [text] with breakpoints on [lines] (from 0) and hands the session, once started, to [body] with what the program printed. */
    private fun debugging(text: String, lines: List<Int>, body: (XDebugSession, StringBuffer, () -> Unit) -> Unit) {
        val nv = nv()
        if (nv == null || NordvestDebugRunner.adapter() == null) { System.err.println("skipped: no nv.jar or no lldb-dap"); return }
        NordvestSettings.getInstance().state.nvBinaryPath = nv.path
        val dir = FileUtil.createTempDirectory("nv-debugger-test", null, true)
        val source = File(dir, "prog.nv").apply { writeText(text) }
        val file = LocalFileSystem.getInstance().refreshAndFindFileByIoFile(source)!!
        val manager = XDebuggerManager.getInstance(project)
        val type = XDebuggerUtil.getInstance().findBreakpointType(NordvestLineBreakpointType::class.java)
        val descriptors = ArrayList<com.intellij.execution.ui.RunContentDescriptor>()
        val clear = { WriteAction.runAndWait<Throwable> { manager.breakpointManager.allBreakpoints.filter { it.type == type }.forEach { manager.breakpointManager.removeBreakpoint(it) } } }
        try {
            WriteAction.runAndWait<Throwable> {
                for (line in lines) manager.breakpointManager.addLineBreakpoint(type, file.url, line, null as XBreakpointProperties<*>?)
            }
            ApplicationManager.getApplication().invokeAndWait {
                val configType = ConfigurationTypeUtil.findConfigurationType(NordvestRunConfigurationType::class.java)
                val factory = configType.configurationFactories.first { it.id == "NordvestRun" }
                val config = factory.createTemplateConfiguration(project) as NordvestRunConfiguration
                config.filePath = source.path
                config.name = "debug prog"
                val settings = RunManager.getInstance(project).createConfiguration(config, factory)
                ProgramRunnerUtil.executeConfiguration(settings, DefaultDebugExecutor.getDebugExecutorInstance())
            }
            val session = await("the session to start") { manager.debugSessions.firstOrNull() }
            descriptors += session.runContentDescriptor
            val printed = StringBuffer()
            session.debugProcess.processHandler.addProcessListener(object : com.intellij.execution.process.ProcessListener {
                override fun onTextAvailable(event: com.intellij.execution.process.ProcessEvent, outputType: com.intellij.openapi.util.Key<*>) { printed.append(event.text) }
            })
            body(session, printed, clear)
        } finally {
            manager.debugSessions.forEach { it.stop() }
            // The console of a session is an editor the IDE makes for the session's tab (XDebugSessionTab), and it lives
            // until the tab is closed, which a person does and nothing here. Newer IDEs make it apart from the run
            // content, so removing that does not release it: what is left without a file is that console.
            ApplicationManager.getApplication().invokeAndWait {
                val contents = com.intellij.execution.ui.RunContentManager.getInstance(project)
                for (d in (descriptors + contents.allDescriptors).distinct()) {
                    contents.removeRunContent(DefaultDebugExecutor.getDebugExecutorInstance(), d)
                    Disposer.dispose(d)
                }
                com.intellij.testFramework.PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
                val editors = com.intellij.openapi.editor.EditorFactory.getInstance()
                editors.allEditors.filter { it.project == project && !it.isDisposed && it.virtualFile == null }.forEach { editors.releaseEditor(it) }
            }
            clear()
            NordvestSettings.getInstance().state.nvBinaryPath = ""
            FileUtil.delete(dir)
        }
    }

    fun testABreakpointStopsTheProgramAndShowsItsVariables() {
        // On `sum = sum + x`, line 4.
        debugging(program, listOf(3)) { session, printed, clear ->
            await("the breakpoint") { session.takeIf { it.isSuspended } }
            assertEquals(3, session.currentPosition?.line)
            assertEquals("prog.nv", session.currentPosition?.file?.name)
            val frame = session.currentStackFrame!!
            val locals = children(frame)
            assertEquals(mapOf("xs" to "[1, 2, 3]", "name" to "\"abc\"", "sum" to "0", "x" to "1"), locals.associate { it.first to it.second })
            assertEquals(listOf("xs", "name", "sum", "x"), locals.map { it.first })
            assertEquals("int", locals.first { it.first == "sum" }.third)
            assertEquals("1", evaluate(frame, "sum + x"))

            // Over the line, then on to the same breakpoint in the next turn of the loop.
            session.stepOver(false)
            await("the step") { session.takeIf { it.isSuspended && it.currentPosition?.line != 3 } }
            assertEquals("1", children(session.currentStackFrame!!).first { it.first == "sum" }.second)
            session.resume()
            await("the breakpoint again") { session.takeIf { it.isSuspended && it.currentPosition?.line == 3 } }
            assertEquals("2", children(session.currentStackFrame!!).first { it.first == "x" }.second)

            // Without the breakpoint the program runs to its end.
            clear()
            session.resume()
            await("the program to end") { session.takeIf { it.isStopped } }
            assertEquals(0, session.debugProcess.processHandler.exitCode)
            assertTrue(printed.toString(), printed.contains("total 6"))
        }
    }

    fun testAPanicStopsWhereItHappened() {
        debugging("fn main()\n    let xs = [1, 2]\n    let i = 5\n    print(xs[i])\n", emptyList()) { session, printed, _ ->
            await("the panic") { session.takeIf { it.isSuspended } }
            await("the frame of the program") { session.takeIf { it.currentPosition?.file?.name == "prog.nv" } }
            assertEquals(3, session.currentPosition?.line)
            val shown = children(session.currentStackFrame!!)
            assertEquals("frame ${session.currentStackFrame} at ${session.currentPosition?.file?.name}:${session.currentPosition?.line} shows $shown", "5", shown.firstOrNull { it.first == "i" }?.second)
            assertTrue(printed.toString(), printed.contains("Stopped at a panic: index 5 out of bounds for length 2"))
            session.resume()
            await("the program to end") { session.takeIf { it.isStopped } }
            assertEquals(101, session.debugProcess.processHandler.exitCode)
        }
    }

    private fun <T : Any> await(what: String, seconds: Int = 120, get: () -> T?): T {
        val end = System.currentTimeMillis() + seconds * 1000L
        while (System.currentTimeMillis() < end) {
            get()?.let { return it }
            Thread.sleep(50)
        }
        throw AssertionError("timed out waiting for $what")
    }

    private fun evaluate(frame: XStackFrame, expression: String): String {
        val result = CompletableFuture<XValue>()
        frame.evaluator!!.evaluate(expression, object : XDebuggerEvaluator.XEvaluationCallback {
            override fun evaluated(value: XValue) { result.complete(value) }
            override fun errorOccurred(message: String) { result.completeExceptionally(AssertionError(message)) }
        }, null)
        return presented(result.get(30, TimeUnit.SECONDS)).first
    }

    /** The variables of a frame: name, value, type. */
    private fun children(frame: XStackFrame): List<Triple<String, String, String?>> {
        val result = CompletableFuture<XValueChildrenList>()
        frame.computeChildren(object : XCompositeNode {
            override fun addChildren(children: XValueChildrenList, last: Boolean) { result.complete(children) }
            override fun tooManyChildren(remaining: Int) {}
            override fun setAlreadySorted(alreadySorted: Boolean) {}
            override fun setErrorMessage(errorMessage: String) { result.completeExceptionally(AssertionError(errorMessage)) }
            override fun setErrorMessage(errorMessage: String, link: XDebuggerTreeNodeHyperlink?) { result.completeExceptionally(AssertionError(errorMessage)) }
            override fun setMessage(message: String, icon: Icon?, attributes: SimpleTextAttributes, link: XDebuggerTreeNodeHyperlink?) {}
        })
        val list = result.get(30, TimeUnit.SECONDS)
        return (0 until list.size()).map { i -> presented(list.getValue(i)).let { Triple((list.getValue(i) as XNamedValue).name, it.first, it.second) } }
    }

    private fun presented(value: XValue): Pair<String, String?> {
        var out: Pair<String, String?>? = null
        value.computePresentation(object : XValueNode {
            override fun setPresentation(icon: Icon?, type: String?, value: String, hasChildren: Boolean) { out = value to type }
            override fun setPresentation(icon: Icon?, presentation: XValuePresentation, hasChildren: Boolean) {}
            override fun setFullValueEvaluator(fullValueEvaluator: XFullValueEvaluator) {}
        }, XValuePlace.TREE)
        return out!!
    }
}
