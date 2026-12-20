package nv.intellij.debug

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.process.ProcessOutputTypes
import com.intellij.execution.filters.TextConsoleBuilderFactory
import com.intellij.execution.ui.ExecutionConsole
import com.intellij.icons.AllIcons
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.fileTypes.FileType
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.ColoredTextContainer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.xdebugger.XDebugProcess
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.XDebuggerUtil
import com.intellij.xdebugger.XExpression
import com.intellij.xdebugger.XSourcePosition
import com.intellij.xdebugger.breakpoints.XBreakpointHandler
import com.intellij.xdebugger.breakpoints.XBreakpointProperties
import com.intellij.xdebugger.breakpoints.XLineBreakpoint
import com.intellij.xdebugger.evaluation.EvaluationMode
import com.intellij.xdebugger.evaluation.XDebuggerEditorsProvider
import com.intellij.xdebugger.evaluation.XDebuggerEvaluator
import com.intellij.xdebugger.frame.XCompositeNode
import com.intellij.xdebugger.frame.XExecutionStack
import com.intellij.xdebugger.frame.XNamedValue
import com.intellij.xdebugger.frame.XStackFrame
import com.intellij.xdebugger.frame.XSuspendContext
import com.intellij.xdebugger.frame.XValueChildrenList
import com.intellij.xdebugger.frame.XValueNode
import com.intellij.xdebugger.frame.XValuePlace
import nv.intellij.lang.NordvestFileType
import java.io.File
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * What a debug session starts: the adapter (`lldb-dap`), the program built with debug
 * information, its arguments and directory, the script that makes lldb show values as Nordvest
 * writes them, and a directory to delete when the session is over.
 */
class DebugLaunch(val adapter: String, val program: String, val arguments: List<String>, val directory: String, val script: String?, val scratch: File?)

/**
 * A Nordvest program under lldb, driven through `lldb-dap` by the Debug Adapter Protocol.
 *
 * The IDE asks on its own threads; the adapter's events are handled one at a time on [work],
 * which may wait for answers; everything else chains on the answer without waiting.
 */
class NordvestDebugProcess(session: XDebugSession, private val launch: DebugLaunch) : XDebugProcess(session) {
    private val stopping = AtomicBoolean()
    private val over = AtomicBoolean()
    private val handler = AdapterProcessHandler { stop() }
    private val work = AppExecutorUtil.createBoundedApplicationPoolExecutor("Nordvest debugger", 1)
    private val dap = DapClient(listOf(launch.adapter), { name, body -> work.execute { event(name, body) } }, { finished() })

    /** The breakpoints the IDE has asked for, by the path of their file, and those the adapter has placed, by its number for them. */
    private val asked = HashMap<String, MutableList<XLineBreakpoint<*>>>()
    private val placed = ConcurrentHashMap<Int, XLineBreakpoint<*>>()
    @Volatile private var ready = false
    @Volatile private var exitCode = 0
    @Volatile private var stoppedThread = 0L
    /** The adapter's number for the breakpoint on the runtime's panic function. */
    @Volatile private var panic = -1

    // ── Starting and ending ───────────────────────────────────────────────

    override fun sessionInitialized() {
        if (!handler.isStartNotified) handler.startNotify()
        work.execute {
            try {
                ask("initialize", json("adapterID" to "nordvest", "clientID" to "nordvest-intellij", "linesStartAt1" to true, "columnsStartAt1" to true, "pathFormat" to "path"))
                val arguments = json("program" to launch.program, "cwd" to launch.directory)
                arguments.add("args", JsonArray().apply { launch.arguments.forEach { add(it) } })
                launch.script?.let { arguments.add("initCommands", JsonArray().apply { add("command script import \"$it\"") }) }
                dap.request("launch", arguments).whenComplete { _, e -> if (e != null) fail("The program could not be started: ${e.message}") }
            } catch (e: Exception) {
                fail("The debugger could not be started: ${reason(e)}")
            }
        }
    }

    private fun event(name: String, body: JsonObject) {
        when (name) {
            "initialized" -> {
                ready = true
                synchronized(asked) { asked.keys.toList() }.forEach(::place)
                // Every panic goes through this function of the runtime: stopping there shows where and with what, before the program is gone.
                try {
                    val arguments = JsonObject().apply { add("breakpoints", JsonArray().apply { add(json("name" to PANIC)) }) }
                    panic = ask("setFunctionBreakpoints", arguments).getAsJsonArray("breakpoints")?.firstOrNull()?.asJsonObject?.get("id")?.asInt ?: -1
                } catch (_: Exception) {}
                try { ask("configurationDone") } catch (e: Exception) { fail("The program could not be started: ${reason(e)}") }
            }
            "stopped" -> try { stopped(body) } catch (e: Exception) { fail("The debugger did not answer: ${reason(e)}") }
            "output" -> when (body.get("category")?.asString ?: "console") {
                "stdout" -> handler.notifyTextAvailable(body.get("output")?.asString ?: "", ProcessOutputTypes.STDOUT)
                "stderr" -> handler.notifyTextAvailable(body.get("output")?.asString ?: "", ProcessOutputTypes.STDERR)
            }
            "exited" -> exitCode = body.get("exitCode")?.asInt ?: 0
            "terminated" -> stop()
        }
    }

    override fun stop() {
        if (!stopping.compareAndSet(false, true)) return
        dap.request("disconnect", json("terminateDebuggee" to true)).orTimeout(3, TimeUnit.SECONDS).whenComplete { _, _ -> dap.close() }
    }

    /** The adapter is gone: the program's process is over as far as the IDE is concerned. */
    private fun finished() {
        if (!over.compareAndSet(false, true)) return
        stopping.set(true)
        launch.scratch?.let { FileUtil.delete(it) }
        handler.exited(exitCode)
        session.stop()
        work.shutdown()
    }

    private fun fail(message: String) {
        handler.notifyTextAvailable(message + "\n", ProcessOutputTypes.STDERR)
        stop()
    }

    override fun doGetProcessHandler(): ProcessHandler = handler

    override fun createConsole(): ExecutionConsole =
        TextConsoleBuilderFactory.getInstance().createBuilder(session.project).console.also { it.attachToProcess(handler) }

    // ── Breakpoints ───────────────────────────────────────────────────────

    private val lines = object : XBreakpointHandler<XLineBreakpoint<XBreakpointProperties<*>>>(NordvestLineBreakpointType::class.java) {
        override fun registerBreakpoint(breakpoint: XLineBreakpoint<XBreakpointProperties<*>>) = change(breakpoint, true)
        override fun unregisterBreakpoint(breakpoint: XLineBreakpoint<XBreakpointProperties<*>>, temporary: Boolean) = change(breakpoint, false)
    }

    override fun getBreakpointHandlers(): Array<XBreakpointHandler<*>> = arrayOf(lines)

    private fun change(breakpoint: XLineBreakpoint<*>, add: Boolean) {
        val path = VfsUtilCore.urlToPath(breakpoint.fileUrl)
        synchronized(asked) {
            val list = asked.getOrPut(path) { ArrayList() }
            list.remove(breakpoint)
            if (add) list.add(breakpoint)
        }
        if (ready && !stopping.get()) work.execute { place(path) }
    }

    /** Tells the adapter which lines of a file hold a breakpoint now; it answers which of them it could place. */
    private fun place(path: String) {
        val wanted = synchronized(asked) { asked[path]?.toList() ?: emptyList() }
        val arguments = JsonObject().apply {
            add("source", json("path" to path))
            add("breakpoints", JsonArray().apply {
                for (b in wanted) add(json("line" to b.line + 1).also { o -> b.conditionExpression?.expression?.takeIf { it.isNotBlank() }?.let { o.addProperty("condition", it) } })
            })
        }
        val answer = try { ask("setBreakpoints", arguments).getAsJsonArray("breakpoints") } catch (e: Exception) {
            wanted.forEach { session.setBreakpointInvalid(it, reason(e)) }
            return
        }
        placed.values.removeAll(wanted.toSet())
        for ((i, b) in wanted.withIndex()) {
            val a = answer?.get(i)?.asJsonObject
            a?.get("id")?.asInt?.let { placed[it] = b }
            if (a?.get("verified")?.asBoolean == true) session.setBreakpointVerified(b)
            else session.setBreakpointInvalid(b, a?.get("message")?.asString ?: "No code was generated for this line")
        }
    }

    // ── Stopping at a place ───────────────────────────────────────────────

    private fun stopped(body: JsonObject) {
        val id = body.get("threadId")?.asLong ?: return
        stoppedThread = id
        val stacks = ask("threads").getAsJsonArray("threads").map { it.asJsonObject }.map { ThreadStack(it.get("id").asLong, it.get("name")?.asString ?: "Thread") }
        val active = stacks.firstOrNull { it.id == id } ?: ThreadStack(id, "Thread")
        active.load()
        val context = Suspended(active, if (stacks.any { it.id == id }) stacks else listOf(active) + stacks)
        val hit = body.getAsJsonArray("hitBreakpointIds")?.firstNotNullOfOrNull { placed[it.asInt] }
        if (hit != null) {
            if (!session.breakpointReached(hit, null, context)) dap.request("continue", json("threadId" to id))
            return
        }
        // A panic or a signal: say which, and show the first frame that is in a source file, since the top ones are the runtime's.
        if (body.getAsJsonArray("hitBreakpointIds")?.any { it.asInt == panic } == true) {
            val message = try {
                shown(ask("evaluate", json("expression" to "(const char *)\$arg1", "frameId" to (active.frames?.firstOrNull()?.id ?: 0L), "context" to "watch")).get("result")?.asString ?: "")
            } catch (_: Exception) { "" }
            handler.notifyTextAvailable("Stopped at a panic${if (message.isEmpty()) "" else ": " + message.trim('"')}\n", ProcessOutputTypes.SYSTEM)
        } else if (body.get("reason")?.asString == "exception")
            handler.notifyTextAvailable("Stopped: ${body.get("description")?.asString ?: "exception"}\n", ProcessOutputTypes.SYSTEM)
        // The runtime's frames above the program's are left out of the stack, before the session is told: it
        // opens on the first frame it is given, and newer IDEs choose that frame more than once and later,
        // so that naming another one (getTopFrame, setCurrentStackFrame) holds only some of the time.
        active.frames?.let { frames ->
            val own = frames.indexOfFirst { it.sourcePosition != null }
            if (own > 0) active.frames = frames.drop(own)
        }
        session.positionReached(context)
    }

    private inner class Suspended(val active: ThreadStack, val all: List<ThreadStack>) : XSuspendContext() {
        override fun getActiveExecutionStack(): XExecutionStack = active
        override fun getExecutionStacks(): Array<XExecutionStack> = all.toTypedArray()
    }

    private inner class ThreadStack(val id: Long, name: String) : XExecutionStack(name) {
        @Volatile var frames: List<Frame>? = null

        /** Asks for the frames and waits: only on [work]. */
        fun load(): List<Frame> {
            val answer = ask("stackTrace", json("threadId" to id, "startFrame" to 0, "levels" to 200))
            return (answer.getAsJsonArray("stackFrames")?.map { it.asJsonObject } ?: emptyList()).map { f ->
                val path = f.getAsJsonObject("source")?.get("path")?.asString
                Frame(f.get("id").asLong, f.get("name")?.asString ?: "?", path?.let { LocalFileSystem.getInstance().findFileByPath(it) }, f.get("line")?.asInt ?: 0, path)
            }.also { frames = it }
        }

        override fun getTopFrame(): XStackFrame? = frames?.firstOrNull()

        override fun computeStackFrames(firstFrameIndex: Int, container: XStackFrameContainer) {
            frames?.let { container.addStackFrames(it.drop(firstFrameIndex), true); return }
            work.execute {
                try { container.addStackFrames(load().drop(firstFrameIndex), true) } catch (e: Exception) { container.errorOccurred(reason(e)) }
            }
        }
    }

    private inner class Frame(val id: Long, val name: String, val file: VirtualFile?, val line: Int, val path: String?) : XStackFrame() {
        private val position = file?.takeIf { line > 0 }?.let { XDebuggerUtil.getInstance().createPosition(it, line - 1) }
        private val evaluator = Evaluator(id)

        override fun getSourcePosition(): XSourcePosition? = position
        override fun getEvaluator(): XDebuggerEvaluator = evaluator
        override fun getEqualityObject(): Any = name

        override fun customizePresentation(component: ColoredTextContainer) {
            component.append(name, if (position != null) SimpleTextAttributes.REGULAR_ATTRIBUTES else SimpleTextAttributes.GRAYED_ATTRIBUTES)
            if (path != null && line > 0) component.append("  ${File(path).name}:$line", SimpleTextAttributes.GRAYED_ATTRIBUTES)
            component.setIcon(AllIcons.Debugger.Frame)
        }

        override fun computeChildren(node: XCompositeNode) {
            dap.request("scopes", json("frameId" to id)).whenComplete { body, e ->
                val scopes = body?.getAsJsonArray("scopes")?.map { it.asJsonObject }
                val locals = scopes?.firstOrNull { it.get("presentationHint")?.asString == "locals" || it.get("name")?.asString == "Locals" } ?: scopes?.firstOrNull()
                if (e != null || locals == null) node.setErrorMessage(e?.let(::reason) ?: "No variables")
                else fill(node, locals.get("variablesReference").asLong, 0, 0)
            }
        }
    }

    // ── Values ────────────────────────────────────────────────────────────

    /** The children of a scope, an object or an array. An array longer than [PAGE] is asked for a part at a time. */
    private fun fill(node: XCompositeNode, reference: Long, indexed: Int, from: Int) {
        val arguments = json("variablesReference" to reference)
        if (indexed > PAGE) { arguments.addProperty("filter", "indexed"); arguments.addProperty("start", from); arguments.addProperty("count", PAGE) }
        dap.request("variables", arguments).whenComplete { body, e ->
            if (e != null) { node.setErrorMessage(reason(e)); return@whenComplete }
            val variables = body.getAsJsonArray("variables")?.map { it.asJsonObject } ?: emptyList()
            val list = XValueChildrenList()
            for (v in variables) list.add(value(v.get("name")?.asString ?: "?", v, "value"))
            val shown = from + variables.size
            val more = indexed > PAGE && variables.isNotEmpty() && shown < indexed
            node.addChildren(list, !more)
            if (more) node.tooManyChildren(indexed - shown) { fill(node, reference, indexed, shown) }
        }
    }

    private fun value(name: String, v: JsonObject, field: String) = Value(name, v.get(field)?.asString ?: "", v.get("type")?.asString,
        v.get("variablesReference")?.asLong ?: 0, v.get("indexedVariables")?.asInt ?: 0, v.get("evaluateName")?.asString)

    private inner class Value(name: String, val text: String, val type: String?, val reference: Long, val indexed: Int, val expression: String?) : XNamedValue(name) {
        override fun computePresentation(node: XValueNode, place: XValuePlace) =
            node.setPresentation(if (indexed > 0) AllIcons.Debugger.Db_array else if (reference > 0) AllIcons.Debugger.Value else AllIcons.Debugger.Db_primitive,
                type, shown(text), reference > 0)

        override fun computeChildren(node: XCompositeNode) = fill(node, reference, indexed, 0)
        override fun getEvaluationExpression(): String? = expression
    }

    private inner class Evaluator(val frame: Long) : XDebuggerEvaluator() {
        override fun evaluate(expression: String, callback: XEvaluationCallback, expressionPosition: XSourcePosition?) {
            dap.request("evaluate", json("expression" to expression, "frameId" to frame, "context" to "watch")).whenComplete { body, e ->
                if (e != null) callback.errorOccurred(reason(e)) else callback.evaluated(value(expression, body, "result"))
            }
        }

        /** The name under the mouse, so that resting on a variable shows its value. */
        override fun getExpressionRangeAtOffset(project: Project, document: Document, offset: Int, sideEffectsAllowed: Boolean): TextRange? {
            val text = document.charsSequence
            fun inName(c: Char) = c.isLetterOrDigit() || c == '_'
            if (offset >= text.length || !inName(text[offset])) return null
            var start = offset
            var end = offset
            while (start > 0 && inName(text[start - 1])) start--
            while (end < text.length && inName(text[end])) end++
            return if (text[start].isDigit()) null else TextRange(start, end)
        }
    }

    override fun getEditorsProvider(): XDebuggerEditorsProvider = Editors

    private object Editors : XDebuggerEditorsProvider() {
        override fun getFileType(): FileType = NordvestFileType
        override fun createDocument(project: Project, expression: XExpression, sourcePosition: XSourcePosition?, mode: EvaluationMode): Document =
            EditorFactory.getInstance().createDocument(expression.expression)
    }

    // ── Going on ──────────────────────────────────────────────────────────

    private fun thread(context: XSuspendContext?) = json("threadId" to ((context as? Suspended)?.active?.id ?: stoppedThread))

    override fun resume(context: XSuspendContext?) { dap.request("continue", thread(context)) }
    override fun startStepOver(context: XSuspendContext?) { dap.request("next", thread(context)) }
    override fun startStepInto(context: XSuspendContext?) { dap.request("stepIn", thread(context)) }
    override fun startStepOut(context: XSuspendContext?) { dap.request("stepOut", thread(context)) }
    override fun startPausing() { dap.request("pause", json("threadId" to stoppedThread)) }

    /** A breakpoint that lldb removes when it is hit, and then on: the protocol has no request for this. */
    override fun runToPosition(position: XSourcePosition, context: XSuspendContext?) {
        val command = "`breakpoint set --one-shot true --file \"${position.file.path}\" --line ${position.line + 1}"
        dap.request("evaluate", json("expression" to command, "context" to "repl")).whenComplete { _, _ -> dap.request("continue", thread(context)) }
    }

    // ── Helpers ───────────────────────────────────────────────────────────

    /** A request whose answer is waited for: only on [work]. */
    private fun ask(command: String, arguments: JsonObject = JsonObject()): JsonObject = dap.request(command, arguments).get(20, TimeUnit.SECONDS)

    private fun reason(e: Throwable): String = generateSequence(e) { it.cause }.last().let { it.message ?: it.javaClass.simpleName }

    private class AdapterProcessHandler(private val end: () -> Unit) : ProcessHandler() {
        override fun destroyProcessImpl() = end()
        override fun detachProcessImpl() = end()
        override fun detachIsDefault() = false
        override fun getProcessInput(): OutputStream? = null
        fun exited(code: Int) = notifyProcessTerminated(code)
    }

    companion object {
        private const val PAGE = 200
        private const val PANIC = "nv_panic_c"

        /** A value as lldb gives it, without the address it puts before a reference: `0x000000735e410000 [1, 2, 3]` is `[1, 2, 3]`. */
        fun shown(value: String): String = Regex("^0x[0-9a-fA-F]+\\s+(\\S.*)$", RegexOption.DOT_MATCHES_ALL).find(value)?.groupValues?.get(1) ?: value

        private fun json(vararg fields: Pair<String, Any>) = JsonObject().apply {
            for ((k, v) in fields) when (v) {
                is String -> addProperty(k, v); is Number -> addProperty(k, v); is Boolean -> addProperty(k, v)
                else -> throw IllegalArgumentException(k)
            }
        }
    }
}
