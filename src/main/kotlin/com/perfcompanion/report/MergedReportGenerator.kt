package com.perfcompanion.report

import com.perfcompanion.instrumentation.InstrumentationStateService
import com.perfcompanion.model.Finding
import com.perfcompanion.model.PerformanceReport
import com.perfcompanion.model.RiskTier
import com.perfcompanion.model.Severity

object MergedReportGenerator {

    private const val VERY_HIGH_COUNT = 50
    private const val NOTABLE_COUNT = 10

    private data class Row(
        val name: String,
        val filePath: String,
        val lineNumber: Int,
        val tier: RiskTier,
        val score: Int,
        val findings: List<Finding>,
        val measuredCount: Int,
        val insight: InsightKind
    )

    private enum class InsightKind {
        HIDDEN_HOTSPOT,     // high count, zero findings — being forced by a parent
        CONFIRMED_HOTSPOT,  // high count + own findings — findings likely explain it
        NOTABLE_CLEAN,      // moderate count, no findings
        NOTABLE_WITH_ISSUES,// moderate count + findings
        LOW_IMPACT,         // low count this run
        STATIC_ONLY,        // findings but never recomposed in this journey
        CLEAN               // nothing to report
    }

    fun generate(
        staticReport: PerformanceReport?,
        instrumented: List<InstrumentationStateService.InstrumentedFunction>,
        counts: Map<String, Int>
    ): String {
        val rows = buildRows(staticReport, instrumented, counts)
        return render(staticReport?.rootComposable ?: "unknown", rows, staticReport)
    }

    private fun buildRows(
        staticReport: PerformanceReport?,
        instrumented: List<InstrumentationStateService.InstrumentedFunction>,
        counts: Map<String, Int>
    ): List<Row> {
        // Key findings by "filePath:functionName" to avoid silently merging findings from two
        // composables that share a name (overloads or same name in different files).
        // For composables where we have a filePath from the instrumented list, use that.
        // Fall back to name-only for findings where file info is unavailable (shouldn't happen
        // in practice since Finding always records the filePath).
        val findingsByFileAndName: Map<String, List<Finding>> =
            staticReport?.findings?.groupBy { "${it.filePath}::${it.functionName}" }.orEmpty()
        // Also keep a name-only index as a fallback for any composables whose file path
        // didn't survive round-tripping (e.g. scratch files with empty paths).
        val findingsByName: Map<String, List<Finding>> =
            staticReport?.findings?.groupBy { it.functionName }.orEmpty()

        val riskByFileAndName = staticReport?.riskScores
            ?.associateBy { "${it.filePath}::${it.composableName}" }.orEmpty()
        val riskByName = staticReport?.riskScores
            ?.associateBy { it.composableName }.orEmpty()

        return instrumented.map { fn ->
            val measured = counts[fn.logTag] ?: 0
            // Prefer the precise file+name key; fall back to name-only.
            val fileKey = "${fn.filePath}::${fn.name}"
            val findings = findingsByFileAndName[fileKey]
                ?: findingsByName[fn.name].orEmpty()
            val riskScore = riskByFileAndName[fileKey] ?: riskByName[fn.name]
            val tier = riskScore?.tier ?: RiskTier.MINIMAL
            val score = riskScore?.score ?: 0
            val hasFindings = findings.isNotEmpty()
            val insight = when {
                measured >= VERY_HIGH_COUNT && !hasFindings -> InsightKind.HIDDEN_HOTSPOT
                measured >= VERY_HIGH_COUNT && hasFindings  -> InsightKind.CONFIRMED_HOTSPOT
                measured in NOTABLE_COUNT until VERY_HIGH_COUNT && !hasFindings -> InsightKind.NOTABLE_CLEAN
                measured in NOTABLE_COUNT until VERY_HIGH_COUNT && hasFindings  -> InsightKind.NOTABLE_WITH_ISSUES
                measured in 1 until NOTABLE_COUNT -> InsightKind.LOW_IMPACT
                measured == 0 && hasFindings -> InsightKind.STATIC_ONLY
                else -> InsightKind.CLEAN
            }
            Row(fn.name, fn.filePath, fn.lineNumber, tier, score, findings, measured, insight)
        }.sortedByDescending { it.measuredCount }
    }

    private fun render(rootName: String, rows: List<Row>, staticReport: PerformanceReport?): String = buildString {
        appendLine("# Performance report: $rootName")
        appendLine()
        appendLine("Static analysis + measured recomposition counts from the same session, merged.")
        appendLine()

        // ── Key takeaways ──────────────────────────────────────────────────────────────
        val hidden = rows.filter { it.insight == InsightKind.HIDDEN_HOTSPOT }
        val confirmed = rows.filter { it.insight == InsightKind.CONFIRMED_HOTSPOT }
        val staticOnly = rows.filter { it.insight == InsightKind.STATIC_ONLY }

        if (hidden.isNotEmpty() || confirmed.isNotEmpty()) {
            appendLine("## Key takeaways")
            appendLine()
        }

        if (hidden.isNotEmpty()) {
            appendLine("### 🔴 Hidden hotspots — high recomposition, no static findings of their own")
            appendLine()
            appendLine("These composables recompose a lot but have nothing wrong internally. " +
                "Something upstream is triggering them unnecessarily — usually an unstable parameter, " +
                "a missing list key, or unmemoized state passed in from a parent composable.")
            appendLine()
            for (row in hidden) {
                appendLine("**`${row.name}`** — ${row.measuredCount} recompositions")
                val callers = rows.filter { caller ->
                    caller.name != row.name && caller.measuredCount > 0 &&
                        caller.findings.any { it.checkId == "MISSING_LIST_KEY" || it.checkId == "UNSTABLE_PARAMETER" }
                }
                if (callers.isNotEmpty()) {
                    appendLine("Composables above it that have unstable-parameter or missing-key findings:")
                    for (caller in callers) {
                        appendLine("- `${caller.name}` (${caller.findings.size} finding(s), " +
                            "${caller.measuredCount} recompositions) → `${caller.filePath}:${caller.lineNumber}`")
                    }
                } else {
                    appendLine("Look at what calls `${row.name}` for:")
                    appendLine("- Parameters typed as `List<T>` / `Map<K,V>` without `@Stable`/`@Immutable`")
                    appendLine("- `items(...)` / `itemsIndexed(...)` calls without a `key = { ... }` argument")
                    appendLine("- State reads (e.g. `collectAsState()`) happening in a parent scope that recomposes too broadly")
                }
                appendLine()
            }
        }

        if (confirmed.isNotEmpty()) {
            appendLine("### 🔴 Confirmed hotspots — high recomposition, static findings likely explain it")
            appendLine()
            for (row in confirmed) {
                appendLine("**`${row.name}`** — ${row.measuredCount} recompositions, ${row.findings.size} finding(s)")
                appendLine("`${row.filePath}:${row.lineNumber}`")
                appendLine()
                renderFindings(row.findings)
            }
        }

        // ── Summary table ──────────────────────────────────────────────────────────────
        appendLine("## Full breakdown")
        appendLine()
        appendLine("> **Column guide:**")
        appendLine("> - **Composable** — click to open the file in your editor")
        appendLine("> - **Measured** — real recomposition count from logcat during your journey")
        appendLine("> - **Static Risk** — heuristic tier from static analysis (High/Medium/Low/Minimal)")
        appendLine("> - **Findings** — count of static issues in this composable's own code")
        appendLine("> - **Status** — 🔴 Hidden hotspot (high count, clean code — parent is the culprit) | 🔴 Confirmed | 🟠 Notable own issues | 🟡 Look upstream | ⚪ Low impact | ✅ Clean")
        appendLine(">")
        appendLine("> Thresholds: ≥$VERY_HIGH_COUNT recompositions = high, $NOTABLE_COUNT–${VERY_HIGH_COUNT - 1} = notable.")
        appendLine()
        appendLine("| Composable | Measured | Static Risk | Findings | Status |")
        appendLine("|---|---|---|---|---|")
        for (row in rows) {
            val link = "[${row.name}](file://${row.filePath})"
            val status = when (row.insight) {
                InsightKind.HIDDEN_HOTSPOT -> "🔴 Hidden hotspot"
                InsightKind.CONFIRMED_HOTSPOT -> "🔴 Confirmed hotspot"
                InsightKind.NOTABLE_CLEAN -> "🟡 Notable — look upstream"
                InsightKind.NOTABLE_WITH_ISSUES -> "🟠 Notable — own findings"
                InsightKind.LOW_IMPACT -> "⚪ Low impact this run"
                InsightKind.STATIC_ONLY -> "🟡 Static findings, not triggered this run"
                InsightKind.CLEAN -> "✅ Clean"
            }
            appendLine("| $link | ${row.measuredCount} | ${row.tier.label} | ${row.findings.size} | $status |")
        }
        appendLine()

        // ── Per-composable findings + suggestions ─────────────────────────────────────
        val rowsWithFindings = rows.filter { it.findings.isNotEmpty() }
        if (rowsWithFindings.isNotEmpty()) {
            appendLine("## Static findings by composable")
            appendLine()
            appendLine("Listed highest-recomposition-first. These are the specific issues to fix.")
            appendLine()

            for (row in rowsWithFindings) {
                val urgency = if (row.measuredCount >= VERY_HIGH_COUNT) " ← actively recomposing heavily"
                              else if (row.measuredCount >= NOTABLE_COUNT) " ← recomposing notably"
                              else ""
                appendLine("### `${row.name}`$urgency")
                appendLine("`${row.filePath}:${row.lineNumber}`")
                appendLine()
                renderFindings(row.findings)
            }
        }

        // ── Unused findings (static-only composables) ─────────────────────────────────
        if (staticOnly.isNotEmpty()) {
            appendLine("## Findings in composables not triggered this journey")
            appendLine()
            appendLine("These composables have static findings but didn't recompose in this run — " +
                "they may matter in other user flows.")
            appendLine()
            for (row in staticOnly) {
                appendLine("- `${row.name}` — ${row.findings.size} finding(s) at `${row.filePath}:${row.lineNumber}`")
            }
            appendLine()
        }

        // ── File index ────────────────────────────────────────────────────────────────
        appendLine("---")
        appendLine("_File locations_")
        for (row in rows.distinctBy { it.filePath }) {
            appendLine("- `${row.name}` → `${row.filePath}`")
        }
    }

    private fun StringBuilder.renderFindings(findings: List<Finding>) {
        // Group by check type so related findings stack together
        val grouped = findings.groupBy { it.checkId }
        for ((checkId, group) in grouped) {
            val checkLabel = when (checkId) {
                "UNSTABLE_PARAMETER" -> "Unstable parameters"
                "MISSING_LIST_KEY" -> "Missing list key"
                "UNMEMOIZED_COMPUTATION" -> "Unmemoized computation"
                "SIDE_EFFECT_OUTSIDE_HANDLER" -> "Side effect outside handler"
                else -> checkId
            }
            val severityIcon = if (group.first().severity == Severity.HIGH) "🔴" else "🟠"
            appendLine("**$severityIcon $checkLabel** (${group.size} occurrence(s))")
            appendLine()
            for (finding in group) {
                appendLine("- Line ${finding.lineNumber}: ${finding.message}")
            }
            appendLine()
            appendLine("  **Fix:** ${group.first().suggestion}")
            appendLine()
        }
    }
}
