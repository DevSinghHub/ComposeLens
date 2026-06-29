package com.perfcompanion.actions

import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.testFramework.LightVirtualFile
import com.perfcompanion.analysis.ComposablePerfAnalyzer
import com.perfcompanion.instrumentation.InstrumentationStateService
import com.perfcompanion.model.PerformanceReport
import com.perfcompanion.report.MarkdownReportGenerator
import com.intellij.openapi.components.service
import org.jetbrains.kotlin.psi.KtNamedFunction

class AnalyzeComposablePerfAction : AnAction() {

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return
        val psiFile = e.getData(CommonDataKeys.PSI_FILE) ?: return

        val elementAtCaret = psiFile.findElementAt(editor.caretModel.offset)
        val function = PsiTreeUtil.getParentOfType(elementAtCaret, KtNamedFunction::class.java)

        if (function == null) {
            Messages.showWarningDialog(
                project,
                "Place your caret inside a @Composable function first.",
                "No composable found"
            )
            return
        }

        val isComposable = function.annotationEntries.any { it.shortName?.asString() == "Composable" }
        if (!isComposable) {
            Messages.showWarningDialog(
                project,
                "'${function.name}' isn't annotated @Composable.",
                "Not a composable"
            )
            return
        }

        // Cross-file PSI resolution can touch many files, so this runs as a cancellable
        // background task rather than blocking the EDT like the same-file-only V1 did.
        ProgressManager.getInstance().run(object : Task.Backgroundable(project, "Analyzing composable performance", true) {
            override fun run(indicator: ProgressIndicator) {
                val report: PerformanceReport = ApplicationManager.getApplication().runReadAction<PerformanceReport> {
                    ComposablePerfAnalyzer().analyze(function, project)
                }
                val markdown = MarkdownReportGenerator.generate(report)
                ApplicationManager.getApplication().invokeLater {
                    // Store in session state so it is included in the Generate Report PDF
                    val state = project.service<InstrumentationStateService>()
                    state.recordStaticRecompositionReport(
                        InstrumentationStateService.StaticRecompositionReport(report = report)
                    )
                    openReport(project, function.name ?: "report", markdown)
                }
            }
        })
    }

    // V1: opens an ephemeral in-memory file rather than writing to disk, so nothing
    // needs cleanup. Swap for ScratchRootType if you want it to persist across IDE restarts.
    private fun openReport(project: Project, composableName: String, content: String) {
        val file = LightVirtualFile("perf-report-$composableName.md", content)
        FileEditorManager.getInstance(project).openFile(file, true)
    }
}
