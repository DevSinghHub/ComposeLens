package com.perfcompanion.actions

import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.Messages
import com.perfcompanion.instrumentation.InstrumentationStateService
import com.perfcompanion.report.HtmlPdfReportGenerator
import java.awt.Desktop
import java.io.File
import java.net.URI
import java.nio.file.Files

class GeneratePdfReportAction : AnAction() {

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val state = project.service<InstrumentationStateService>()

        val staticReport        = state.currentStaticReport()
        val instrumented        = state.currentInstrumented()
        val counts              = state.currentCounts()
        val overdrawCaptures    = state.currentOverdrawCaptureReports()

        // We need at least ONE of: static analysis data, recomposition counts,
        // or an overdraw screenshot capture to build a meaningful report.
        val hasStaticData    = staticReport != null
        val hasCountData     = instrumented.isNotEmpty()
        val hasOverdrawData  = overdrawCaptures.isNotEmpty()

        if (!hasStaticData && !hasCountData && !hasOverdrawData) {
            Messages.showWarningDialog(
                project,
                "No analysis data found for this session.\n\n" +
                    "The combined PDF report can include data from any (or all) of these steps:\n" +
                    "  • 'Inject Recomposition Tracking' → static analysis + recomposition counts\n" +
                    "  • 'Start / Stop Performance Capture' → measured recomposition counts\n" +
                    "  • 'Capture Overdraw Screenshot' → overdraw pixel + layer analysis\n\n" +
                    "Run at least one of the above, then try again.",
                "No data available"
            )
            return
        }

        val html = HtmlPdfReportGenerator.generate(
            staticReport     = staticReport,
            instrumented     = instrumented,
            counts           = counts,
            overdrawCaptures = overdrawCaptures
        )

        val rootName = staticReport?.rootComposable
            ?: overdrawCaptures.firstOrNull()?.composableName
            ?: "composable"
        val fileName = "perf-report-$rootName.html"

        val outputFile = try {
            val tmpDir = Files.createTempDirectory("compose-perf-companion").toFile()
            val file = File(tmpDir, fileName)
            file.writeText(html, Charsets.UTF_8)
            file
        } catch (ex: Exception) {
            Messages.showErrorDialog(project, "Failed to write report file: ${ex.message}", "Error")
            return
        }

        // Build a human-readable summary of what is included in this report
        val includedSections = buildList {
            if (hasStaticData || hasCountData) add("static analysis" + if (hasCountData) " + recomposition counts" else "")
            if (hasOverdrawData) add("${overdrawCaptures.size} overdraw capture(s): " +
                overdrawCaptures.joinToString(", ") { it.composableName })
        }.joinToString("\n  • ", prefix = "  • ")

        val opened = tryOpenInBrowser(outputFile)
        if (opened) {
            Messages.showInfoMessage(
                project,
                "Combined report opened in your browser.\n\n" +
                    "Sections included:\n$includedSections\n\n" +
                    "Saved at: ${outputFile.absolutePath}\n\n" +
                    "To save as PDF: press Ctrl+P (or Cmd+P) → choose 'Save as PDF' as the printer.",
                "Report ready"
            )
        } else {
            Messages.showInfoMessage(
                project,
                "Combined report saved to:\n${outputFile.absolutePath}\n\n" +
                    "Sections included:\n$includedSections\n\n" +
                    "Open it in any browser, then Ctrl+P → Save as PDF.",
                "Report saved"
            )
        }
    }

    private fun tryOpenInBrowser(file: File): Boolean = try {
        if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
            Desktop.getDesktop().browse(URI("file://${file.absolutePath}"))
            true
        } else {
            false
        }
    } catch (ex: Exception) {
        false
    }
}
