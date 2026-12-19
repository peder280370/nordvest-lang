package nv.intellij.run

import com.intellij.execution.ExecutorRegistry
import com.intellij.execution.ProgramRunnerUtil
import com.intellij.execution.RunManager
import com.intellij.execution.configurations.ConfigurationTypeUtil
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.lineMarker.RunLineMarkerContributor
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.psi.PsiElement
import com.intellij.psi.impl.source.tree.LeafPsiElement
import nv.intellij.lexer.NordvestTokenTypes

/**
 * A ▶ in the gutter beside `fn main` and beside each function marked `@test`, on the name of
 * the function. `@test` stands on the same line as `fn` or on the line above it.
 */
class NordvestRunLineMarkerProvider : RunLineMarkerContributor() {

    override fun getInfo(element: PsiElement): Info? {
        if (element !is LeafPsiElement) return null
        if (element.elementType != NordvestTokenTypes.NAME) return null

        val doc      = element.containingFile?.viewProvider?.document ?: return null
        val offset   = element.textOffset
        val lineNum  = doc.getLineNumber(offset)
        val lineStart = doc.getLineStartOffset(lineNum)
        val lineEnd   = doc.getLineEndOffset(lineNum)
        val lineText  = doc.charsSequence.subSequence(lineStart, lineEnd).toString().trim()
        val above     = if (lineNum == 0) "" else doc.charsSequence.subSequence(doc.getLineStartOffset(lineNum - 1), doc.getLineEndOffset(lineNum - 1)).toString().trim()
        val declares  = Regex("^(@\\w+(\\([^)]*\\))?\\s+)*(pub(\\(pkg\\))?\\s+)?(pure\\s+)?fn\\s+" + Regex.escape(element.text) + "\\b").containsMatchIn(lineText)

        return when {
            element.text == "main" && declares && lineText.startsWith("fn") ->
                Info(AllIcons.RunConfigurations.TestState.Run, { "Run 'main'" },
                    *launchActions(element, isTest = false), *launchActions(element, isTest = false, debug = true))

            declares && (lineText.startsWith("@test") || above == "@test") ->
                Info(AllIcons.RunConfigurations.TestState.Run, { "Run test '${element.text}'" },
                    *launchActions(element, isTest = true))

            else -> null
        }
    }

    /**
     * One action that creates (or reuses) a [NordvestRunConfiguration] for the file and starts
     * it: with Run, or with Debug.
     */
    private fun launchActions(anchor: PsiElement, isTest: Boolean, debug: Boolean = false): Array<AnAction> {
        val label = if (isTest) "Run Test" else if (debug) "Debug 'main'" else "Run 'main'"
        return arrayOf(object : AnAction(label, null, if (debug) AllIcons.Actions.StartDebugger else AllIcons.RunConfigurations.TestState.Run) {
            override fun actionPerformed(e: AnActionEvent) {
                val project = anchor.project
                val vFile   = anchor.containingFile?.virtualFile ?: return
                val type    = ConfigurationTypeUtil
                    .findConfigurationType(NordvestRunConfigurationType::class.java)
                val factory = type.configurationFactories
                    .first { if (isTest) it.id == "NordvestTest" else it.id == "NordvestRun" }
                val runManager = RunManager.getInstance(project)

                // Reuse an existing config for this file rather than creating duplicates.
                val settings = runManager.allConfigurationsList
                    .filterIsInstance<NordvestRunConfiguration>()
                    .find { it.filePath == vFile.path && it.isTest == isTest }
                    ?.let { runManager.findSettings(it) }
                    ?: run {
                        val cfg = factory.createTemplateConfiguration(project) as NordvestRunConfiguration
                        cfg.filePath = vFile.path
                        cfg.name = "${if (isTest) "nv test" else "nv run"} ${vFile.nameWithoutExtension}"
                        runManager.createConfiguration(cfg, factory).also { s ->
                            runManager.addConfiguration(s)
                        }
                    }

                runManager.selectedConfiguration = settings
                val executor = ExecutorRegistry.getInstance()
                    .getExecutorById(if (debug) DefaultDebugExecutor.EXECUTOR_ID else DefaultRunExecutor.EXECUTOR_ID) ?: return
                ProgramRunnerUtil.executeConfiguration(settings, executor)
            }
        })
    }
}
