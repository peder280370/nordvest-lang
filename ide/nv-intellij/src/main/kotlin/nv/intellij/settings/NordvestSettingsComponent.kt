package nv.intellij.settings

import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.FormBuilder
import javax.swing.JPanel

/** The panel of [NordvestSettingsConfigurable]. */
class NordvestSettingsComponent {

    val nvBinaryPathField = TextFieldWithBrowseButton()
    val lldbDapPathField  = TextFieldWithBrowseButton()
    val replaceAsciiBox   = JBCheckBox("Turn ASCII operators into symbols as they are typed (-> to →, <= to ≤, != to ≠, && to ∧, …)")

    val panel: JPanel = FormBuilder.createFormBuilder()
        .addLabeledComponent(JBLabel("nv command for Run and Test:"), nvBinaryPathField, true)
        .addTooltip("Leave blank to use ./nv in the project, or nv in the usual places. Editing needs no nv: the compiler is part of the plugin.")
        .addLabeledComponent(JBLabel("lldb-dap for Debug:"), lldbDapPathField, true)
        .addTooltip("Leave blank to use the one that comes with Xcode's command line tools or with LLVM.")
        .addComponent(replaceAsciiBox)
        .addTooltip("A name after a backslash always works: \\forall and a space gives ∀.")
        .addComponentFillVertically(JPanel(), 0)
        .panel

    var nvBinaryPath: String
        get() = nvBinaryPathField.text.trim()
        set(v) { nvBinaryPathField.text = v }

    var lldbDapPath: String
        get() = lldbDapPathField.text.trim()
        set(v) { lldbDapPathField.text = v }

    var replaceAsciiOperators: Boolean
        get() = replaceAsciiBox.isSelected
        set(v) { replaceAsciiBox.isSelected = v }
}
