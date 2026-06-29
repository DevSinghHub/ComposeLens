package com.perfcompanion.actions

import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.testFramework.LightVirtualFile
import com.perfcompanion.analysis.ComposablePerfAnalyzer
import com.perfcompanion.checks.OverdrawRiskCheck
import com.perfcompanion.instrumentation.InstrumentationStateService
import com.perfcompanion.model.Finding
import com.perfcompanion.model.Severity
import org.jetbrains.kotlin.psi.KtNamedFunction

class AnalyzeOverdrawRiskAction : AnAction() {

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return
        val psiFile = e.getData(CommonDataKeys.PSI_FILE) ?: return

        val elementAtCaret = psiFile.findElementAt(editor.caretModel.offset)
        val function = PsiTreeUtil.getParentOfType(elementAtCaret, KtNamedFunction::class.java)
        val isComposable = function?.annotationEntries?.any { it.shortName?.asString() == "Composable" } == true

        if (function == null || !isComposable) {
            Messages.showWarningDialog(project, "Place your caret inside a @Composable function first.", "No composable found")
            return
        }

        ProgressManager.getInstance().run(object : Task.Backgroundable(project, "Analyzing overdraw risks", true) {
            override fun run(indicator: ProgressIndicator) {
                val composables = ApplicationManager.getApplication().runReadAction<List<KtNamedFunction>> {
                    ComposablePerfAnalyzer().findReachableComposables(function, project)
                }

                val check = OverdrawRiskCheck()
                val allFindings = composables.flatMap { check.analyze(it) }
                val rootName = function.name ?: "unknown"
                val scannedNames = composables.mapNotNull { it.name }

                val markdown = buildOverdrawReport(rootName, scannedNames, allFindings)
                ApplicationManager.getApplication().invokeLater {
                    // Store in session state so it is included in the Generate Report PDF
                    val state = project.service<InstrumentationStateService>()
                    state.recordOverdrawRiskReport(
                        InstrumentationStateService.OverdrawRiskReport(
                            rootComposable      = rootName,
                            scannedComposables  = scannedNames,
                            findings            = allFindings
                        )
                    )
                    openReport(project, rootName, markdown)
                }
            }
        })
    }

    private fun buildOverdrawReport(rootName: String, scanned: List<String>, findings: List<Finding>): String = buildString {
        appendLine("# Overdraw risk report: $rootName")
        appendLine()
        appendLine("Composables scanned: ${scanned.joinToString(", ")}")
        appendLine()

        appendLine("## What is overdraw?")
        appendLine()
        appendLine("Overdraw happens when the GPU draws the same pixel more than once per frame — a background " +
                "painted, then covered by another background, then text drawn on top. The first two draws wasted " +
                "work. On Android TV (large display, fixed GPU budget), overdraw causes visible frame drops.")
        appendLine()
        appendLine("Enable **Developer Options → Show GPU Overdraw** on device to visualize it:")
        appendLine("- True color = no overdraw (1x)")
        appendLine("- Blue = 1x overdraw (acceptable)")
        appendLine("- Green = 2x overdraw (worth investigating)")
        appendLine("- Light red = 3x overdraw (problematic)")
        appendLine("- Dark red = 4x+ overdraw (fix this)")
        appendLine()

        if (findings.isEmpty()) {
            appendLine("✅ No overdraw patterns detected in this pass.")
            appendLine()
            appendLine("> This is a static heuristic — use GPU Overdraw visualization on device for a definitive check.")
            return@buildString
        }

        val highCount = findings.count { it.severity == Severity.HIGH }
        val mediumCount = findings.count { it.severity == Severity.MEDIUM }

        appendLine("| Severity | Count |")
        appendLine("|---|---|")
        appendLine("| 🔴 High | $highCount |")
        appendLine("| 🟠 Medium | $mediumCount |")
        appendLine()

        val byComposable = findings.groupBy { it.functionName }
        appendLine("## Findings by composable")
        appendLine()

        for ((composableName, composableFindings) in byComposable) {
            appendLine("### `$composableName`")
            appendLine("`${composableFindings.first().filePath}:${composableFindings.first().lineNumber}`")
            appendLine()

            for (finding in composableFindings) {
                val icon = if (finding.severity == Severity.HIGH) "🔴" else "🟠"
                val checkLabel = when (finding.checkId) {
                    "OVERDRAW_CHAINED_BACKGROUND" -> "Chained backgrounds"
                    "OVERDRAW_MIXED_DRAW_BACKGROUND" -> "Background + custom draw"
                    "OVERDRAW_BACKGROUND_IN_LAZY" -> "Background inside lazy item"
                    else -> finding.checkId
                }
                appendLine("**$icon $checkLabel** (line ${finding.lineNumber})")
                appendLine()
                appendLine(finding.message)
                appendLine()
                appendLine("**Fix:** ${finding.suggestion}")
                appendLine()
            }
        }

        appendLine("---")
        appendLine("> Static analysis only — use Developer Options → Show GPU Overdraw on device to confirm and measure actual pixel-level overdraw.")
    }

    private fun openReport(project: Project, name: String, content: String) {
        val file = LightVirtualFile("overdraw-report-$name.md", content)
        FileEditorManager.getInstance(project).openFile(file, true)
    }
}

