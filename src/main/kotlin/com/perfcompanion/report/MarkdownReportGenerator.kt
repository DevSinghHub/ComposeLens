package com.perfcompanion.report

import com.perfcompanion.model.Finding
import com.perfcompanion.model.PerformanceReport
import com.perfcompanion.model.Severity

object MarkdownReportGenerator {

    fun generate(report: PerformanceReport): String = buildString {
        appendLine("# Performance review: ${report.rootComposable}")
        appendLine()
        appendLine("Composables scanned: ${report.composablesScanned.joinToString(", ")}")
        appendLine()
        appendLine("| Severity | Count |")
        appendLine("|---|---|")
        appendLine("| High | ${report.highCount} |")
        appendLine("| Medium | ${report.mediumCount} |")
        appendLine("| Low | ${report.lowCount} |")
        appendLine()

        if (report.wasTruncated) {
            appendLine("> ⚠️ Scan stopped early — call tree exceeded the composable limit. Results may be incomplete.")
            appendLine()
        }

        // ── Recomposition risk table ──────────────────────────────────────────────────
        appendLine("## Recomposition risk (static estimate)")
        appendLine()
        appendLine("> **What these columns mean:**")
        appendLine("> - **Composable** — function name, click the link to open the file in the editor")
        appendLine("> - **Risk** — tier based on weighted score: High (≥5), Medium (2–4), Low (1), Minimal (0)")
        appendLine("> - **Score** — weighted sum of findings in this composable: each High finding = 3 pts, Medium = 1 pt")
        appendLine("> - **Findings** — total count of distinct issues detected")
        appendLine("> - **Location** — file path and line number where the composable is defined")
        appendLine(">")
        appendLine("> ⚠️ This is a static **heuristic**, not a measured count. Use Inject + Capture for real recomposition numbers.")
        appendLine()
        appendLine("| Composable | Risk | Score | Findings | Location |")
        appendLine("|---|---|---|---|---|")
        for (risk in report.riskScores) {
            val link = "[${risk.composableName}](file://${risk.filePath})"
            appendLine("| $link | ${risk.tier.label} | ${risk.score} | ${risk.findingCount} | `${risk.filePath}:${risk.lineNumber}` |")
        }
        appendLine()

        if (report.findings.isEmpty()) {
            appendLine("No static issues found in this pass.")
            return@buildString
        }

        // ── Findings grouped by check ─────────────────────────────────────────────────
        appendLine("## Findings")
        appendLine()

        val overdrawFindings = report.findings.filter { it.checkId.startsWith("OVERDRAW") }
        val perfFindings = report.findings.filter { !it.checkId.startsWith("OVERDRAW") }

        if (perfFindings.isNotEmpty()) {
            appendLine("### Performance issues")
            appendLine()
            renderFindingsList(perfFindings)
        }
        if (overdrawFindings.isNotEmpty()) {
            appendLine("### Overdraw risks")
            appendLine()
            appendLine("> **Overdraw** = the GPU draws the same pixel more than once. Enable " +
                "**Developer Options → Show GPU Overdraw** on device to see it visually.")
            appendLine()
            renderFindingsList(overdrawFindings)
        }
    }

    private fun StringBuilder.renderFindingsList(findings: List<Finding>) {
        findings.forEachIndexed { index, finding ->
            val severityIcon = if (finding.severity == Severity.HIGH) "🔴" else "🟠"
            val link = "[${finding.functionName}](file://${finding.filePath})"
            appendLine("#### ${index + 1}. [${ finding.severity }] ${finding.checkId} — $link")
            appendLine("**Location:** `${finding.filePath}:${finding.lineNumber}`")
            appendLine()
            appendLine("$severityIcon ${finding.message}")
            appendLine()
            appendLine("**Fix:** ${finding.suggestion}")
            appendLine()
        }
    }
}
