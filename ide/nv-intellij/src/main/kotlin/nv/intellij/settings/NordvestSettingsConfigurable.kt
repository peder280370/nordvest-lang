package nv.intellij.settings

import com.intellij.openapi.options.Configurable
import javax.swing.JComponent

/** **Settings › Tools › Nordvest**: the `nv` command for running programs, `lldb-dap` for debugging them, and whether operators become symbols as they are typed. */
class NordvestSettingsConfigurable : Configurable {

    private var component: NordvestSettingsComponent? = null

    override fun getDisplayName() = "Nordvest"

    override fun createComponent(): JComponent = NordvestSettingsComponent().also { component = it }.panel

    override fun isModified(): Boolean {
        val c = component ?: return false
        val cfg = NordvestSettings.getInstance().state
        return c.nvBinaryPath != cfg.nvBinaryPath || c.replaceAsciiOperators != cfg.replaceAsciiOperators || c.lldbDapPath != cfg.lldbDapPath
    }

    override fun apply() {
        val c = component ?: return
        val cfg = NordvestSettings.getInstance().state
        cfg.nvBinaryPath = c.nvBinaryPath
        cfg.replaceAsciiOperators = c.replaceAsciiOperators
        cfg.lldbDapPath = c.lldbDapPath
    }

    override fun reset() {
        val c = component ?: return
        val cfg = NordvestSettings.getInstance().state
        c.nvBinaryPath = cfg.nvBinaryPath
        c.replaceAsciiOperators = cfg.replaceAsciiOperators
        c.lldbDapPath = cfg.lldbDapPath
    }

    override fun disposeUIResources() { component = null }
}
