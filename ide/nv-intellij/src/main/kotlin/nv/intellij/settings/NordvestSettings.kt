package nv.intellij.settings

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PathMacroManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.project.Project
import java.io.File

/** The plugin's settings, kept in `<config>/options/NordvestSettings.xml`. */
@State(name = "NordvestSettings", storages = [Storage("NordvestSettings.xml")])
class NordvestSettings : PersistentStateComponent<NordvestSettings.State> {

    data class State(
        /** The `nv` command that Run and Test use. Empty: looked for, see [nvBinary]. Editing needs no `nv`: the compiler is in the plugin. */
        var nvBinaryPath: String = "",
        /** `->` becomes `→` as it is typed, and so on for the operators that can only be one symbol. */
        var replaceAsciiOperators: Boolean = true,
        /** `lldb-dap`, which Debug drives. Empty: looked for where Xcode, Homebrew or a Linux package puts it. */
        var lldbDapPath: String = "",
    )

    private var myState = State()

    override fun getState(): State = myState
    override fun loadState(state: State) { myState = state }

    companion object {
        fun getInstance(): NordvestSettings = ApplicationManager.getApplication().getService(NordvestSettings::class.java)

        /**
         * The `nv` to run programs with: the one set here; else an `nv` at the top of the project
         * (a checkout of the language itself); else one in the usual places, since an application
         * started from the Dock does not have the shell's PATH; else plain `nv`.
         */
        fun nvBinary(project: Project): String {
            fun usable(path: String) = File(path).let { it.isFile && it.canExecute() }
            val configured = getInstance().state.nvBinaryPath
            if (configured.isNotBlank()) {
                val expanded = PathMacroManager.getInstance(ApplicationManager.getApplication()).expandPath(configured)
                if (expanded != null && usable(expanded)) return expanded
            }
            val home = System.getProperty("user.home")
            val places = listOfNotNull(project.basePath?.let { "$it/nv" }, "/opt/homebrew/bin/nv", "/usr/local/bin/nv", "/usr/bin/nv", "$home/.local/bin/nv", "$home/bin/nv")
            return places.firstOrNull(::usable) ?: "nv"
        }
    }
}
