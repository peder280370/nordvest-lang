package nv.intellij.debug

import com.intellij.execution.ExecutionException
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.configurations.RunProfile
import com.intellij.execution.configurations.RunProfileState
import com.intellij.execution.configurations.RunnerSettings
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.execution.runners.AsyncProgramRunner
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.ui.RunContentDescriptor
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.util.io.FileUtil
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.xdebugger.XDebugProcess
import com.intellij.xdebugger.XDebugProcessStarter
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.XDebuggerManager
import nv.intellij.run.NordvestRunConfiguration
import nv.intellij.settings.NordvestSettings
import org.jetbrains.concurrency.AsyncPromise
import org.jetbrains.concurrency.Promise
import java.io.File

/**
 * Debug for an "nv run" configuration: builds the program with debug information
 * (`nv build -g`) and starts it under `lldb-dap`. Test configurations are not debugged yet.
 */
class NordvestDebugRunner : AsyncProgramRunner<RunnerSettings>() {
    override fun getRunnerId() = "NordvestDebugRunner"

    override fun canRun(executorId: String, profile: RunProfile) =
        executorId == DefaultDebugExecutor.EXECUTOR_ID && profile is NordvestRunConfiguration && !profile.isTest

    override fun execute(environment: ExecutionEnvironment, state: RunProfileState): Promise<RunContentDescriptor?> {
        val config = environment.runProfile as NordvestRunConfiguration
        val project = environment.project
        FileDocumentManager.getInstance().saveAllDocuments()
        val promise = AsyncPromise<RunContentDescriptor?>()
        // Building takes seconds, so not on the thread that draws.
        AppExecutorUtil.getAppExecutorService().execute {
            try {
                val launch = prepare(project, config)
                ApplicationManager.getApplication().invokeLater {
                    try {
                        promise.setResult(start(environment, object : XDebugProcessStarter() {
                            override fun start(session: XDebugSession): XDebugProcess = NordvestDebugProcess(session, launch)
                        }))
                    } catch (e: Throwable) {
                        launch.scratch?.let { FileUtil.delete(it) }
                        promise.setError(e)
                    }
                }
            } catch (e: Throwable) {
                promise.setError(e)
            }
        }
        return promise
    }

    /**
     * Starts the session and gives its tab. IDEs from 2026 have a builder for this and log an
     * error when the tab is asked of the session instead; 2025.2, which the plugin is built
     * against, has only the session. So the builder is looked for by name.
     */
    private fun start(environment: ExecutionEnvironment, starter: XDebugProcessStarter): RunContentDescriptor? {
        val manager = XDebuggerManager.getInstance(environment.project)
        val builderOf = try { XDebuggerManager::class.java.getMethod("newSessionBuilder", XDebugProcessStarter::class.java) } catch (_: NoSuchMethodException) { null }
            ?: return manager.startSession(environment, starter).runContentDescriptor
        try {
            val type = Class.forName("com.intellij.xdebugger.XDebugSessionBuilder", true, XDebuggerManager::class.java.classLoader)
            val builder = type.getMethod("environment", ExecutionEnvironment::class.java).invoke(builderOf.invoke(manager, starter), environment)
            val result = type.getMethod("startSession").invoke(builder)
            val resultType = Class.forName("com.intellij.xdebugger.XSessionStartedResult", true, XDebuggerManager::class.java.classLoader)
            return resultType.getMethod("getRunContentDescriptor").invoke(result) as RunContentDescriptor?
        } catch (e: java.lang.reflect.InvocationTargetException) {
            throw e.targetException
        }
    }

    companion object {
        /** Builds the program of [config] for debugging and finds what the session needs. Slow: not on the thread that draws. */
        fun prepare(project: Project, config: NordvestRunConfiguration): DebugLaunch {
            val source = File(config.filePath)
            if (!source.isFile) throw ExecutionException("No such file: ${config.filePath}")
            val adapter = adapter() ?: throw ExecutionException(
                "lldb-dap was not found. It comes with LLVM and with Xcode's command line tools; its path can be set under Settings › Tools › Nordvest.")
            val nv = NordvestSettings.nvBinary(project)
            val directory = project.basePath?.takeIf { File(it).isDirectory } ?: source.parent
            val scratch = FileUtil.createTempDirectory("nv-debug", null, true)
            try {
                val program = File(scratch, source.nameWithoutExtension).path
                val build = run(listOf(nv, "build", source.path, "-g", "-o", program), directory, 300_000)
                if (build.exitCode != 0 || !File(program).isFile)
                    throw ExecutionException((build.stderr + build.stdout).trim().ifEmpty { "nv build failed" })
                val script = run(listOf(nv, "debug", "--script"), directory, 60_000).takeIf { it.exitCode == 0 }?.stdout?.trim()?.takeIf { File(it).isFile }
                val arguments = config.extraArgs.split(Regex("\\s+")).filter { it.isNotBlank() }
                return DebugLaunch(adapter, program, arguments, directory, script, scratch)
            } catch (e: Throwable) {
                FileUtil.delete(scratch)
                throw e
            }
        }

        private fun run(command: List<String>, directory: String, timeout: Int) = try {
            CapturingProcessHandler(GeneralCommandLine(command).withWorkDirectory(directory)).runProcess(timeout)
        } catch (e: ExecutionException) {
            throw ExecutionException("${command.first()} could not be run: ${e.message}. The nv command can be set under Settings › Tools › Nordvest.")
        }

        /** `lldb-dap`: the one in the settings, else where Xcode, Homebrew or a Linux package puts it. */
        fun adapter(): String? {
            fun usable(path: String) = File(path).let { it.isFile && it.canExecute() }
            NordvestSettings.getInstance().state.lldbDapPath.trim().takeIf { it.isNotEmpty() }?.let { return it.takeIf(::usable) }
            val places = ArrayList<String>()
            if (SystemInfo.isMac) {
                try {
                    val found = CapturingProcessHandler(GeneralCommandLine("/usr/bin/xcrun", "-f", "lldb-dap")).runProcess(20_000)
                    if (found.exitCode == 0) places += found.stdout.trim()
                } catch (_: Exception) {}
                places += listOf("/opt/homebrew/opt/llvm/bin/lldb-dap", "/usr/local/opt/llvm/bin/lldb-dap", "/Library/Developer/CommandLineTools/usr/bin/lldb-dap")
            }
            val names = listOf("lldb-dap") + (22 downTo 18).map { "lldb-dap-$it" }
            for (dir in (System.getenv("PATH") ?: "").split(File.pathSeparator) + listOf("/usr/bin", "/usr/local/bin"))
                for (name in names) places += File(dir, if (SystemInfo.isWindows) "$name.exe" else name).path
            return places.firstOrNull { it.isNotBlank() && usable(it) }
        }
    }
}
