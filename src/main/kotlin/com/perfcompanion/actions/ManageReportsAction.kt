package com.perfcompanion.actions

import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.Messages
import com.perfcompanion.instrumentation.InstrumentationStateService

/**
 * Opens the Manage Reports dialog — a visual list of every report cached in this session,
 * with per-entry Remove buttons so the user can exclude individual reports from the final PDF
 * without wiping the whole session.
 *
 * If nothing is cached yet, shows a brief info message explaining which actions produce data.
 */
class ManageReportsAction : AnAction() {

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val state   = project.service<InstrumentationStateService>()

        val hasStatic              = state.currentStaticReport() != null
        val hasCounts              = state.currentCounts().isNotEmpty()
        val hasOverdraw            = state.currentOverdrawCaptureReports().isNotEmpty()
        val hasStaticRecomposition = state.currentStaticRecompositionReports().isNotEmpty()
        val hasOverdrawRisk        = state.currentOverdrawRiskReports().isNotEmpty()

        if (!hasStatic && !hasCounts && !hasOverdraw && !hasStaticRecomposition && !hasOverdrawRisk) {
            Messages.showInfoMessage(
                project,
                "No reports are cached in this session yet.\n\n" +
                        "Reports are added as you run the analysis actions:\n" +
                        "  • 'Analyze Composable Performance' → Static Recomposition Analysis\n" +
                        "  • 'Analyze Overdraw Risks'         → Static Overdraw Risk Analysis\n" +
                        "  • 'Inject Recomposition Tracking'  → Inject Static Analysis report\n" +
                        "  • 'Stop Capture & Show Report'     → Recomposition Counts report\n" +
                        "  • 'Capture Overdraw Screenshot'    → Overdraw Capture (one per run)\n\n" +
                        "Run any of these first, then open Manage Reports to review or remove them.",
                "No reports yet"
            )
            return
        }

        ManageReportsDialog(project, state).show()
    }
}
