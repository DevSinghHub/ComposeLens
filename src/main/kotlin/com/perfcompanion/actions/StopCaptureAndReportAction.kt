package com.perfcompanion.actions

import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.ui.Messages
import com.intellij.testFramework.LightVirtualFile
import com.perfcompanion.instrumentation.InstrumentationStateService
import com.perfcompanion.instrumentation.LogcatCapture
import com.perfcompanion.report.MergedReportGenerator

class StopCaptureAndReportAction : AnAction() {

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val state = project.service<InstrumentationStateService>()

        val adbPath = state.captureAdbPath
        if (adbPath == null) {
            Messages.showWarningDialog(
                project,
                "No capture in progress — run 'Start Performance Capture' first.",
                "Nothing to stop"
            )
            return
        }
        val deviceSerial = state.captureDeviceSerial

        ProgressManager.getInstance().run(object : Task.Backgroundable(project, "Reading recomposition counts", false) {
            override fun run(indicator: ProgressIndicator) {
                val counts = LogcatCapture.dumpAndCountRecompositions(adbPath, deviceSerial)
                val instrumented = state.currentInstrumented()
                val staticReport = state.currentStaticReport()
                val markdown = MergedReportGenerator.generate(staticReport, instrumented, counts)

                ApplicationManager.getApplication().invokeLater {
                    state.recordCounts(counts)
                    val file = LightVirtualFile("performance-report-combined.md", markdown)
                    FileEditorManager.getInstance(project).openFile(file, true)
                    state.clearCapture()
                }
            }
        })
    }
}
