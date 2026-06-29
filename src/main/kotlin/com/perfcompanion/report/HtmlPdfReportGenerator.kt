package com.perfcompanion.report

import com.perfcompanion.instrumentation.InstrumentationStateService
import com.perfcompanion.instrumentation.OverdrawScreenCapture
import com.perfcompanion.model.Finding
import com.perfcompanion.model.PerformanceReport
import com.perfcompanion.model.RiskTier
import com.perfcompanion.model.Severity
import java.util.Base64
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Generates a self-contained HTML file with embedded SVG charts and full data tables.
 * Open in any browser → Ctrl+P (or Cmd+P) → Save as PDF.
 *
 * Works with whatever data is available — static-only, combined, overdraw captures, or all.
 * Gracefully hides sections for data that isn't present.
 *
 * Data sources assembled in one report:
 *   1. Static analysis + recomposition counts  (from Inject + Start/Stop capture)
 *   2. One section per Capture Overdraw Screenshot run (can be multiple composables)
 */
object HtmlPdfReportGenerator {

    fun generate(
        staticReport: PerformanceReport?,
        instrumented: List<InstrumentationStateService.InstrumentedFunction>,
        counts: Map<String, Int>,
        overdrawCaptures: List<InstrumentationStateService.OverdrawCaptureReport> = emptyList(),
        staticRecompositionReports: List<InstrumentationStateService.StaticRecompositionReport> = emptyList(),
        overdrawRiskReports: List<InstrumentationStateService.OverdrawRiskReport> = emptyList()
    ): String {
        val rootName = staticReport?.rootComposable
            ?: staticRecompositionReports.firstOrNull()?.report?.rootComposable
            ?: overdrawRiskReports.firstOrNull()?.rootComposable
            ?: overdrawCaptures.firstOrNull()?.composableName
            ?: "Composable"
        val hasCounts = instrumented.isNotEmpty()

        val perfFindings = staticReport?.findings?.filter { !it.checkId.startsWith("OVERDRAW") } ?: emptyList()
        val overdrawFindings = staticReport?.findings?.filter { it.checkId.startsWith("OVERDRAW") } ?: emptyList()

        val topRows = buildTopRows(staticReport, instrumented, counts)
        val maxCount = topRows.maxOfOrNull { it.count } ?: 1

        return buildString {
            appendLine(htmlHead(rootName))
            appendLine("<body>")
            appendLine(header(rootName, staticReport, overdrawCaptures, staticRecompositionReports, overdrawRiskReports))
            appendLine(summaryCards(staticReport, instrumented, counts, overdrawCaptures, staticRecompositionReports, overdrawRiskReports))

            // ── Static Recomposition Analysis sections (from Analyze Composable Perf) ──
            if (staticRecompositionReports.isNotEmpty()) {
                appendLine(staticRecompositionReportsDivider(staticRecompositionReports.size))
                staticRecompositionReports.forEachIndexed { idx, r ->
                    appendLine(staticRecompositionSection(r, idx + 1, staticRecompositionReports.size))
                }
            }

            // ── Overdraw Risk Analysis sections (from Analyze Overdraw Risks) ──
            if (overdrawRiskReports.isNotEmpty()) {
                appendLine(overdrawRiskReportsDivider(overdrawRiskReports.size))
                overdrawRiskReports.forEachIndexed { idx, r ->
                    appendLine(overdrawRiskSection(r, idx + 1, overdrawRiskReports.size))
                }
            }

            if (hasCounts) appendLine(recompositionChart(topRows, maxCount))
            // Static overdraw section (from static analysis via Inject flow, not screenshot captures)
            if (overdrawFindings.isNotEmpty()) appendLine(staticOverdrawSection(overdrawFindings))
            appendLine(riskGaugeSection(staticReport))
            appendLine(findingsSection(perfFindings, overdrawFindings, instrumented, counts))
            // One rich section per Capture Overdraw Screenshot run
            if (overdrawCaptures.isNotEmpty()) {
                appendLine(overdrawCapturesSectionDivider(overdrawCaptures.size))
                overdrawCaptures.forEachIndexed { idx, capture ->
                    appendLine(overdrawCaptureSection(capture, idx + 1, overdrawCaptures.size))
                }
            }
            appendLine(footerSection())
            appendLine("</body></html>")
        }
    }

    // ── Data model ────────────────────────────────────────────────────────────────────

    private data class ChartRow(
        val name: String,
        val filePath: String,
        val displayLabel: String,   // name only, or "Name (File.kt)" when a name collision exists
        val count: Int,
        val tier: RiskTier,
        val hasFindings: Boolean
    )

    private fun buildTopRows(
        staticReport: PerformanceReport?,
        instrumented: List<InstrumentationStateService.InstrumentedFunction>,
        counts: Map<String, Int>
    ): List<ChartRow> {
        // Key by filePath::name so same-named composables in different files never collide.
        val riskByKey     = staticReport?.riskScores?.associateBy { "${it.filePath}::${it.composableName}" } ?: emptyMap()
        val findingsByKey = staticReport?.findings?.groupBy { "${it.filePath}::${it.functionName}" } ?: emptyMap()

        // Detect name collisions so we can append the filename as a disambiguator in chart labels.
        val nameCount = instrumented.groupingBy { it.name }.eachCount()

        return instrumented
            .map { fn ->
                val key = "${fn.filePath}::${fn.name}"
                val displayLabel = if ((nameCount[fn.name] ?: 0) > 1) {
                    val fileName = fn.filePath.substringAfterLast('/').substringAfterLast('\\')
                    "${fn.name} ($fileName)"
                } else {
                    fn.name
                }
                ChartRow(
                    name         = fn.name,
                    filePath     = fn.filePath,
                    displayLabel = displayLabel,
                    count        = counts[fn.logTag] ?: 0,
                    tier         = riskByKey[key]?.tier ?: RiskTier.MINIMAL,
                    hasFindings  = !findingsByKey[key].isNullOrEmpty()
                )
            }
            .sortedByDescending { it.count }
            .take(15)
    }

    // ── Sections ─────────────────────────────────────────────────────────────────────

    private fun htmlHead(title: String) = """
<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width, initial-scale=1.0">
<title>Compose Perf Report — $title</title>
<style>
  * { box-sizing: border-box; margin: 0; padding: 0; }
  body { font-family: -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, sans-serif;
         background: #f8f9fc; color: #1a1a2e; font-size: 14px; padding: 24px; }
  h1 { font-size: 22px; font-weight: 700; color: #1a1a2e; }
  h2 { font-size: 16px; font-weight: 600; color: #1a1a2e; margin: 24px 0 12px; border-bottom: 2px solid #e2e8f0; padding-bottom: 6px; }
  h3 { font-size: 14px; font-weight: 600; margin: 16px 0 8px; color: #2d3748; }
  h4 { font-size: 13px; font-weight: 600; margin: 12px 0 6px; color: #4a5568; }
  .card { background: #fff; border-radius: 10px; padding: 20px; box-shadow: 0 1px 4px rgba(0,0,0,.08); margin-bottom: 20px; }
  .cards { display: grid; grid-template-columns: repeat(auto-fit, minmax(160px, 1fr)); gap: 14px; margin-bottom: 20px; }
  .stat-card { background: #fff; border-radius: 10px; padding: 18px; text-align: center; box-shadow: 0 1px 4px rgba(0,0,0,.08); }
  .stat-card .num { font-size: 32px; font-weight: 700; line-height: 1; margin-bottom: 6px; }
  .stat-card .label { font-size: 12px; color: #718096; }
  .red { color: #e53e3e; } .orange { color: #dd6b20; } .yellow { color: #d69e2e; } .green { color: #38a169; } .blue { color: #3182ce; }
  table { width: 100%; border-collapse: collapse; font-size: 13px; }
  th { background: #edf2f7; padding: 9px 12px; text-align: left; font-weight: 600; font-size: 12px; color: #4a5568; }
  td { padding: 8px 12px; border-bottom: 1px solid #f0f0f0; vertical-align: top; }
  tr:hover td { background: #f7fafc; }
  .tag { display: inline-block; padding: 2px 8px; border-radius: 4px; font-size: 11px; font-weight: 600; }
  .tag-red { background: #fff5f5; color: #c53030; border: 1px solid #fed7d7; }
  .tag-orange { background: #fffaf0; color: #c05621; border: 1px solid #fbd38d; }
  .tag-yellow { background: #fffff0; color: #975a16; border: 1px solid #faf089; }
  .tag-green { background: #f0fff4; color: #276749; border: 1px solid #c6f6d5; }
  .tag-gray { background: #f7fafc; color: #4a5568; border: 1px solid #e2e8f0; }
  .finding { background: #fff; border-left: 4px solid #e2e8f0; padding: 12px 14px; margin: 8px 0; border-radius: 0 6px 6px 0; }
  .finding.high { border-left-color: #e53e3e; }
  .finding.medium { border-left-color: #dd6b20; }
  .fix { background: #f0fff4; border: 1px solid #c6f6d5; border-radius: 6px; padding: 10px 12px; margin-top: 8px; font-size: 13px; }
  .fix strong { color: #276749; }
  .path { font-family: 'SF Mono', 'Fira Code', monospace; font-size: 11px; color: #718096; word-break: break-all; }
  .note { background: #fffde7; border: 1px solid #ffe082; border-radius: 6px; padding: 10px 14px; font-size: 13px; color: #5f4339; margin: 12px 0; }
  .bar-label { font-family: 'SF Mono', monospace; font-size: 11px; }
  /* Overdraw capture section styling */
  .overdraw-capture-section { page-break-before: always; }
  .overdraw-divider { background: linear-gradient(135deg, #667eea 0%, #764ba2 100%);
                      color: #fff; border-radius: 10px; padding: 20px 24px; margin: 32px 0 20px; }
  .overdraw-divider h2 { color: #fff; border-bottom: 1px solid rgba(255,255,255,0.3); margin: 0 0 8px; }
  .overdraw-divider p { font-size: 13px; opacity: 0.85; margin: 0; }
  .capture-header { background: #2d3748; color: #fff; border-radius: 8px 8px 0 0; padding: 14px 18px;
                    display: flex; justify-content: space-between; align-items: center; }
  .capture-header h3 { color: #fff; margin: 0; font-size: 15px; }
  .capture-header .meta { font-size: 11px; opacity: 0.7; text-align: right; }
  .capture-body { background: #fff; border-radius: 0 0 8px 8px; border: 1px solid #e2e8f0;
                  border-top: none; padding: 16px; margin-bottom: 20px; }
  .pixel-grid { display: grid; grid-template-columns: repeat(5, 1fr); gap: 10px; margin: 12px 0; }
  .pixel-cell { border-radius: 8px; padding: 10px 8px; text-align: center; }
  .pixel-cell .pct { font-size: 18px; font-weight: 700; line-height: 1; }
  .pixel-cell .tier { font-size: 10px; margin-top: 4px; opacity: 0.85; }
  .pixel-none { background: #f0fff4; color: #276749; }
  .pixel-blue { background: #ebf8ff; color: #2b6cb0; }
  .pixel-green { background: #f0fff4; color: #276749; }
  .pixel-lightred { background: #fff5f5; color: #c53030; }
  .pixel-darkred { background: #9b2335; color: #fff; }
  .overdraw-screenshot { max-width: 100%; border-radius: 6px; border: 1px solid #e2e8f0;
                          display: block; margin: 12px auto; }
  .layer-metric { display: inline-flex; align-items: center; gap: 6px;
                  background: #f7fafc; border: 1px solid #e2e8f0;
                  border-radius: 6px; padding: 6px 10px; margin: 4px; font-size: 12px; }
  .layer-metric .val { font-weight: 700; font-size: 16px; }
  @media print {
    body { background: #fff; padding: 0; }
    .card { box-shadow: none; border: 1px solid #e2e8f0; }
    .stat-card { box-shadow: none; border: 1px solid #e2e8f0; }
    .overdraw-capture-section { page-break-before: always; }
  }
</style>
</head>"""

    private fun header(
        rootName: String,
        staticReport: PerformanceReport?,
        overdrawCaptures: List<InstrumentationStateService.OverdrawCaptureReport>,
        staticRecompositionReports: List<InstrumentationStateService.StaticRecompositionReport> = emptyList(),
        overdrawRiskReports: List<InstrumentationStateService.OverdrawRiskReport> = emptyList()
    ): String {
        val now = java.time.LocalDateTime.now().toString().take(16).replace("T", " ")
        val subtitle = buildList<String> {
            if (staticRecompositionReports.isNotEmpty()) {
                val names = staticRecompositionReports.map { it.report.rootComposable }.distinct()
                add("Static recomposition analysis: <strong>${names.joinToString(", ")}</strong>")
            }
            if (overdrawRiskReports.isNotEmpty()) {
                val names = overdrawRiskReports.map { it.rootComposable }.distinct()
                add("Overdraw risk analysis: <strong>${names.joinToString(", ")}</strong>")
            }
            if (staticReport != null) add("Inject static analysis: <strong>${staticReport.rootComposable}</strong>")
            if (overdrawCaptures.isNotEmpty()) {
                val names = overdrawCaptures.map { it.composableName }.distinct()
                add("Overdraw captures: <strong>${names.joinToString(", ")}</strong>")
            }
        }.joinToString(" &nbsp;·&nbsp; ")
        return """
<div class="card" style="margin-bottom:20px; display:flex; justify-content:space-between; align-items:center;">
  <div>
    <h1>🔬 Compose Perf Report</h1>
    <p style="color:#718096; margin-top:4px; font-size:13px;">$subtitle</p>
  </div>
  <div style="text-align:right; font-size:12px; color:#a0aec0;">
    <div>Generated: $now</div>
    <div style="margin-top:4px;">Compose Perf Companion</div>
  </div>
</div>"""
    }

    private fun summaryCards(
        staticReport: PerformanceReport?,
        instrumented: List<InstrumentationStateService.InstrumentedFunction>,
        counts: Map<String, Int>,
        overdrawCaptures: List<InstrumentationStateService.OverdrawCaptureReport>,
        staticRecompositionReports: List<InstrumentationStateService.StaticRecompositionReport> = emptyList(),
        overdrawRiskReports: List<InstrumentationStateService.OverdrawRiskReport> = emptyList()
    ): String {
        val totalRecompositions = counts.values.sum()
        val maxRecompositions = counts.values.maxOrNull() ?: 0
        val highFindings = (staticReport?.highCount ?: 0) +
                staticRecompositionReports.sumOf { it.report.highCount } +
                overdrawRiskReports.sumOf { it.highCount }
        val mediumFindings = (staticReport?.mediumCount ?: 0) +
                staticRecompositionReports.sumOf { it.report.mediumCount } +
                overdrawRiskReports.sumOf { it.mediumCount }
        val scannedCount = (staticReport?.composablesScanned?.size ?: instrumented.size) +
                staticRecompositionReports.sumOf { it.report.composablesScanned.size }
        val overdrawCount = (staticReport?.findings?.count { it.checkId.startsWith("OVERDRAW") } ?: 0) +
                overdrawRiskReports.sumOf { it.findings.size }
        val captureCount = overdrawCaptures.size
        val staticRecompCount = staticRecompositionReports.size
        val overdrawRiskCount = overdrawRiskReports.size

        return """
<div class="cards">
  ${if (scannedCount > 0) """
  <div class="stat-card">
    <div class="num ${if (scannedCount > 10) "orange" else "blue"}">$scannedCount</div>
    <div class="label">Composables Scanned</div>
  </div>""" else ""}
  <div class="stat-card">
    <div class="num ${if (highFindings > 0) "red" else "green"}">$highFindings</div>
    <div class="label">High-Severity Issues</div>
  </div>
  <div class="stat-card">
    <div class="num ${if (mediumFindings > 4) "orange" else if (mediumFindings > 0) "yellow" else "green"}">$mediumFindings</div>
    <div class="label">Medium Issues</div>
  </div>
  ${if (totalRecompositions > 0) """
  <div class="stat-card">
    <div class="num ${if (maxRecompositions > 50) "red" else if (maxRecompositions > 10) "orange" else "green"}">$maxRecompositions</div>
    <div class="label">Peak Recompositions</div>
  </div>
  <div class="stat-card">
    <div class="num blue">$totalRecompositions</div>
    <div class="label">Total Recompositions</div>
  </div>""" else ""}
  <div class="stat-card">
    <div class="num ${if (overdrawCount > 0) "orange" else "green"}">$overdrawCount</div>
    <div class="label">Overdraw Risks (static)</div>
  </div>
  ${if (staticRecompCount > 0) """
  <div class="stat-card">
    <div class="num blue">$staticRecompCount</div>
    <div class="label">Static Recomp. Analysis</div>
  </div>""" else ""}
  ${if (overdrawRiskCount > 0) """
  <div class="stat-card">
    <div class="num blue">$overdrawRiskCount</div>
    <div class="label">Overdraw Risk Analysis</div>
  </div>""" else ""}
  ${if (captureCount > 0) """
  <div class="stat-card">
    <div class="num blue">$captureCount</div>
    <div class="label">Overdraw Capture(s)</div>
  </div>""" else ""}
</div>"""
    }


    // ── Static Recomposition Analysis sections ────────────────────────────────────────

    private fun staticRecompositionReportsDivider(count: Int): String {
        val plural = if (count > 1) "s" else ""
        return """
<div class="overdraw-divider" style="background: linear-gradient(135deg, #3182ce 0%, #2c7a7b 100%);">
  <h2>🔬 Static Recomposition Analysis</h2>
  <p>$count static recomposition analysis run${plural} included — unstable parameters, heavy computation, missing keys, and side-effect issues per composable.</p>
</div>"""
    }

    private fun staticRecompositionSection(
        entry: InstrumentationStateService.StaticRecompositionReport,
        index: Int,
        total: Int
    ): String = buildString {
        val report = entry.report
        val ts = entry.analyzedAt.toString().take(16).replace("T", " ")
        val perfFindings = report.findings.filter { !it.checkId.startsWith("OVERDRAW") }
        val overdrawFindings = report.findings.filter { it.checkId.startsWith("OVERDRAW") }

        appendLine("""<div class="overdraw-capture-section">""")
        appendLine("""
<div class="capture-header" style="background:#2c5282;">
  <h3>🔬 Analysis $index${if (total > 1) " of $total" else ""} — <code>${report.rootComposable}</code></h3>
  <div class="meta">
    <div>${report.composablesScanned.size} composables scanned</div>
    <div>$ts</div>
  </div>
</div>
<div class="capture-body">""")

        // Summary badges
        appendLine("""
<div style="display:flex; gap:10px; flex-wrap:wrap; margin-bottom:16px;">
  <span class="tag ${if (report.highCount > 0) "tag-red" else "tag-green"}">${report.highCount} HIGH</span>
  <span class="tag ${if (report.mediumCount > 4) "tag-orange" else if (report.mediumCount > 0) "tag-yellow" else "tag-green"}">${report.mediumCount} MEDIUM</span>
  <span class="tag tag-gray">${report.composablesScanned.size} scanned</span>
</div>""")

        // Risk score chart
        val topRisks = report.riskScores.filter { it.score > 0 }.take(8)
        if (topRisks.isNotEmpty()) {
            val maxScore = topRisks.maxOf { it.score }.coerceAtLeast(1)
            val bars = topRisks.mapIndexed { i, risk ->
                val pct = (risk.score.toFloat() / maxScore * 180).roundToInt()
                val color = when (risk.tier) {
                    RiskTier.HIGH    -> "#e53e3e"
                    RiskTier.MEDIUM  -> "#dd6b20"
                    RiskTier.LOW     -> "#d69e2e"
                    RiskTier.MINIMAL -> "#68d391"
                }
                val y = 20 + i * 28
                """
  <text x="140" y="${y + 13}" text-anchor="end" class="bar-label" fill="#4a5568">${risk.composableName.take(18)}</text>
  <rect x="148" y="$y" width="$pct" height="18" fill="$color" rx="3"/>
  <text x="${min(148 + pct + 5, 340)}" y="${y + 13}" class="bar-label" fill="#2d3748">${risk.score}pts / ${risk.tier.label}</text>"""
            }.joinToString("\n")
            val svgH = 20 + topRisks.size * 28 + 10
            appendLine("""
<h4>Risk ranking</h4>
<p style="font-size:12px; color:#718096; margin-bottom:8px;">Score = findings × severity weight (High=3, Medium=1).</p>
<svg width="100%" viewBox="0 0 360 $svgH" style="max-width:540px;">$bars</svg>""")
        }

        if (perfFindings.isNotEmpty() || overdrawFindings.isNotEmpty()) {
            appendLine("<h4>Findings &amp; suggested fixes</h4>")
            val allF = perfFindings + overdrawFindings
            val nameCountF = allF.groupingBy { it.functionName }.eachCount()
            allF.groupBy { "${it.filePath}::${it.functionName}" }.forEach { (_, findings) ->
                val fname = findings.first().functionName
                val fpath = findings.first().filePath
                val disambig = if ((nameCountF[fname] ?: 0) > 1) {
                    val fileName = fpath.substringAfterLast('/').substringAfterLast('\\')
                    " <span style='font-size:11px;font-weight:400;color:#718096;'>· $fileName</span>"
                } else ""
                appendLine("""<h4 style="margin-top:14px;"><code>$fname</code>$disambig</h4>""")
                appendLine("""<p class="path">$fpath</p>""")
                findings.forEach { f ->
                    val sev = if (f.severity == Severity.HIGH) "high" else "medium"
                    val icon = if (f.severity == Severity.HIGH) "🔴" else "🟠"
                    appendLine("""
<div class="finding $sev">
  <div style="font-weight:600; margin-bottom:6px;">$icon ${f.checkId} &nbsp;<span style="color:#718096;font-weight:400;font-size:12px;">line ${f.lineNumber}</span></div>
  <div style="color:#4a5568;">${f.message}</div>
  <div class="fix"><strong>Fix:</strong> ${f.suggestion}</div>
</div>""")
                }
            }
        } else {
            appendLine("""<p style="color:#38a169; margin-top:12px; font-size:13px;">✅ No performance issues detected in <code>${report.rootComposable}</code>'s call tree.</p>""")
        }

        appendLine("</div>") // capture-body
        appendLine("</div>") // section
    }

    // ── Overdraw Risk Analysis sections ───────────────────────────────────────────────

    private fun overdrawRiskReportsDivider(count: Int): String {
        val plural = if (count > 1) "s" else ""
        return """
<div class="overdraw-divider" style="background: linear-gradient(135deg, #dd6b20 0%, #c05621 100%);">
  <h2>🎨 Static Overdraw Risk Analysis</h2>
  <p>$count overdraw risk analysis run${plural} included — chained backgrounds, background + custom draw, and backgrounds inside lazy items.</p>
</div>"""
    }

    private fun overdrawRiskSection(
        entry: InstrumentationStateService.OverdrawRiskReport,
        index: Int,
        total: Int
    ): String = buildString {
        val ts = entry.analyzedAt.toString().take(16).replace("T", " ")
        val totalRisk = entry.highCount * 3 + entry.mediumCount
        val riskPct = min(totalRisk * 10, 100)
        val gaugeColor = when {
            riskPct >= 60 -> "#e53e3e"
            riskPct >= 30 -> "#dd6b20"
            riskPct > 0   -> "#d69e2e"
            else          -> "#38a169"
        }
        val circumference = (2 * Math.PI * 40).roundToInt()
        val dashOffset = circumference - (circumference * riskPct / 100)

        appendLine("""<div class="overdraw-capture-section">""")
        appendLine("""
<div class="capture-header" style="background:#7b341e;">
  <h3>🎨 Overdraw Risk ${index}${if (total > 1) " of ${total}" else ""} — <code>${entry.rootComposable}</code></h3>
  <div class="meta">
    <div>${entry.scannedComposables.size} composables scanned</div>
    <div>${ts}</div>
  </div>
</div>
<div class="capture-body">""")

        appendLine("""
<div style="display:flex; align-items:center; gap:24px; margin-bottom:16px; flex-wrap:wrap;">
  <svg width="100" height="100" viewBox="0 0 100 100">
    <circle cx="50" cy="50" r="40" fill="none" stroke="#edf2f7" stroke-width="10"/>
    <circle cx="50" cy="50" r="40" fill="none" stroke="${gaugeColor}" stroke-width="10"
            stroke-dasharray="${circumference}" stroke-dashoffset="${dashOffset}"
            stroke-linecap="round" transform="rotate(-90 50 50)"/>
    <text x="50" y="45" text-anchor="middle" font-size="18" font-weight="700" fill="${gaugeColor}">${riskPct}%</text>
    <text x="50" y="62" text-anchor="middle" font-size="10" fill="#718096">overdraw risk</text>
  </svg>
  <div>
    <p style="margin-bottom:6px;"><span class="tag tag-red">${entry.highCount} HIGH</span> &nbsp; <span class="tag tag-orange">${entry.mediumCount} MEDIUM</span></p>
    <p style="font-size:13px; color:#4a5568; max-width:400px;">
      Overdraw = GPU renders the same pixel more than once per frame. Use <strong>Developer Options → Show GPU Overdraw</strong> to visualize on device.
    </p>
    <div style="margin-top:8px; font-size:12px; color:#718096;">
      Blue = 1× (ok) &nbsp;|&nbsp; Green = 2× &nbsp;|&nbsp; Light red = 3× &nbsp;|&nbsp; Dark red = 4×+ (fix urgently)
    </div>
  </div>
</div>""")

        if (entry.findings.isEmpty()) {
            appendLine("""<p style="color:#38a169; font-size:13px;">✅ No overdraw patterns detected in <code>${entry.rootComposable}</code>'s call tree.</p>""")
        } else {
            appendLine("""<h4>Findings by composable</h4>""")
            val findingRows = entry.findings.joinToString("\n") { f ->
                val badge = when (f.checkId) {
                    "OVERDRAW_CHAINED_BACKGROUND"    -> "<span class=\'tag tag-red\'>Chained BG</span>"
                    "OVERDRAW_MIXED_DRAW_BACKGROUND" -> "<span class=\'tag tag-orange\'>BG + Draw</span>"
                    "OVERDRAW_BACKGROUND_IN_LAZY"    -> "<span class=\'tag tag-yellow\'>Lazy BG</span>"
                    else                             -> "<span class=\'tag tag-gray\'>${f.checkId}</span>"
                }
                """<tr>
  <td><strong>${f.functionName}</strong><br><span class="path">${f.filePath}:${f.lineNumber}</span></td>
  <td>${badge}</td>
  <td style="font-size:13px;">${f.message}</td>
  <td style="font-size:13px; color:#276749;">${f.suggestion}</td>
</tr>"""
            }
            appendLine("""
<table>
<thead><tr><th>Composable</th><th>Type</th><th>Issue</th><th>Fix</th></tr></thead>
<tbody>${findingRows}</tbody>
</table>
<p class="note" style="margin-top:12px;">⚠️ Static analysis only — use Developer Options → Show GPU Overdraw on device to confirm and measure actual pixel-level overdraw.</p>""")
        }

        appendLine("</div>") // capture-body
        appendLine("</div>") // section
    }

    private fun recompositionChart(rows: List<ChartRow>, maxCount: Int): String {
        if (rows.isEmpty() || maxCount == 0) return ""

        val bars = rows.take(12).mapIndexed { i, row ->
            val pct = (row.count.toFloat() / maxCount * 220).roundToInt()
            val color = when {
                row.count >= 50 && !row.hasFindings -> "#fc8181"
                row.count >= 50 -> "#e53e3e"
                row.count >= 10 -> "#dd6b20"
                else -> "#68d391"
            }
            val label = if (row.displayLabel.length > 22) row.displayLabel.take(20) + "…" else row.displayLabel
            val y = 20 + i * 28
            """
  <g>
    <text x="140" y="${y + 13}" text-anchor="end" class="bar-label" fill="#4a5568">$label</text>
    <rect x="148" y="$y" width="$pct" height="18" fill="$color" rx="3"/>
    <text x="${min(148 + pct + 5, 380)}" y="${y + 13}" class="bar-label" fill="#2d3748">${row.count}</text>
  </g>"""
        }.joinToString("\n")

        val svgHeight = 20 + rows.take(12).size * 28 + 20

        return """
<div class="card">
<h2>Recomposition counts (measured)</h2>
<div class="note">
  🔴 Dark red = high count with own static issues &nbsp;|&nbsp; 🟠 Light red = hidden hotspot (high count, clean code — parent is the culprit) &nbsp;|&nbsp; 🟢 Green = low impact
</div>
<svg width="100%" viewBox="0 0 400 $svgHeight" style="max-width:600px; margin-top:12px;">
$bars
</svg>
</div>"""
    }

    private fun staticOverdrawSection(findings: List<Finding>): String {
        if (findings.isEmpty()) return ""

        val high = findings.count { it.severity == Severity.HIGH }
        val medium = findings.count { it.severity == Severity.MEDIUM }
        val totalRisk = high * 3 + medium
        val riskPct = min(totalRisk * 10, 100)

        val gaugeColor = when {
            riskPct >= 60 -> "#e53e3e"
            riskPct >= 30 -> "#dd6b20"
            riskPct > 0 -> "#d69e2e"
            else -> "#38a169"
        }
        val circumference = (2 * Math.PI * 40).roundToInt()
        val dashOffset = circumference - (circumference * riskPct / 100)

        val findingRows = findings.joinToString("\n") { f ->
            val badge = when (f.checkId) {
                "OVERDRAW_CHAINED_BACKGROUND" -> "<span class='tag tag-red'>Chained BG</span>"
                "OVERDRAW_MIXED_DRAW_BACKGROUND" -> "<span class='tag tag-orange'>BG + Draw</span>"
                "OVERDRAW_BACKGROUND_IN_LAZY" -> "<span class='tag tag-yellow'>Lazy BG</span>"
                else -> "<span class='tag tag-gray'>${f.checkId}</span>"
            }
            """<tr>
  <td><strong>${f.functionName}</strong><br><span class="path">${f.filePath}:${f.lineNumber}</span></td>
  <td>$badge</td>
  <td style="font-size:13px;">${f.message}</td>
  <td style="font-size:13px; color:#276749;">${f.suggestion}</td>
</tr>"""
        }

        return """
<div class="card">
<h2>Overdraw risk analysis (static)</h2>
<div style="display:flex; align-items:center; gap:24px; margin-bottom:16px;">
  <svg width="100" height="100" viewBox="0 0 100 100">
    <circle cx="50" cy="50" r="40" fill="none" stroke="#edf2f7" stroke-width="10"/>
    <circle cx="50" cy="50" r="40" fill="none" stroke="$gaugeColor" stroke-width="10"
            stroke-dasharray="$circumference" stroke-dashoffset="$dashOffset"
            stroke-linecap="round" transform="rotate(-90 50 50)"/>
    <text x="50" y="45" text-anchor="middle" font-size="18" font-weight="700" fill="$gaugeColor">$riskPct%</text>
    <text x="50" y="62" text-anchor="middle" font-size="10" fill="#718096">overdraw risk</text>
  </svg>
  <div>
    <p style="margin-bottom:6px;"><span class="tag tag-red">$high HIGH</span> &nbsp; <span class="tag tag-orange">$medium MEDIUM</span></p>
    <p style="font-size:13px; color:#4a5568; max-width:400px;">
      Overdraw = GPU renders the same pixel more than once per frame. On Android TV (large screen, fixed GPU), this is a primary cause of jank. Use <strong>Developer Options → Show GPU Overdraw</strong> to visualize on device.
    </p>
    <div style="margin-top:8px; font-size:12px; color:#718096;">
      Blue = 1x (ok) &nbsp;|&nbsp; Green = 2x &nbsp;|&nbsp; Light red = 3x &nbsp;|&nbsp; Dark red = 4x+ (fix urgently)
    </div>
  </div>
</div>
<table>
<thead><tr><th>Composable</th><th>Type</th><th>Issue</th><th>Fix</th></tr></thead>
<tbody>$findingRows</tbody>
</table>
</div>"""
    }

    private fun riskGaugeSection(staticReport: PerformanceReport?): String {
        if (staticReport == null) return ""
        val topRisks = staticReport.riskScores.filter { it.score > 0 }.take(8)
        if (topRisks.isEmpty()) return "<div class='card'><h2>Risk summary</h2><p style='color:#38a169; padding:12px 0;'>✅ No static performance issues detected.</p></div>"

        val maxScore = topRisks.maxOf { it.score }.coerceAtLeast(1)
        val bars = topRisks.mapIndexed { i, risk ->
            val pct = (risk.score.toFloat() / maxScore * 180).roundToInt()
            val color = when (risk.tier) {
                RiskTier.HIGH -> "#e53e3e"
                RiskTier.MEDIUM -> "#dd6b20"
                RiskTier.LOW -> "#d69e2e"
                RiskTier.MINIMAL -> "#68d391"
            }
            val y = 20 + i * 28
            """
  <text x="140" y="${y + 13}" text-anchor="end" class="bar-label" fill="#4a5568">${risk.composableName.take(18)}</text>
  <rect x="148" y="$y" width="$pct" height="18" fill="$color" rx="3"/>
  <text x="${min(148 + pct + 5, 340)}" y="${y + 13}" class="bar-label" fill="#2d3748">${risk.score}pts / ${risk.tier.label}</text>"""
        }.joinToString("\n")

        val svgH = 20 + topRisks.size * 28 + 10

        return """
<div class="card">
<h2>Static risk ranking</h2>
<p style="font-size:13px; color:#718096; margin-bottom:12px;">Score = findings × severity weight (High=3, Medium=1). Higher score = worth checking first.</p>
<svg width="100%" viewBox="0 0 360 $svgH" style="max-width:540px;">
$bars
</svg>
</div>"""
    }

    private fun findingsSection(
        perfFindings: List<Finding>,
        overdrawFindings: List<Finding>,
        instrumented: List<InstrumentationStateService.InstrumentedFunction>,
        counts: Map<String, Int>
    ): String = buildString {
        val allFindings = perfFindings + overdrawFindings
        if (allFindings.isEmpty()) return@buildString

        appendLine("<div class='card'>")
        appendLine("<h2>All findings &amp; suggested fixes</h2>")

        // Group by filePath::functionName so same-named composables in different files
        // each get their own section with the correct count and findings.
        val byKey = allFindings.groupBy { "${it.filePath}::${it.functionName}" }

        // Build a lookup from filePath::name -> InstrumentedFunction so count resolution
        // is also file-aware (no name-only fallback that could attach the wrong count).
        val instrumentedByKey = instrumented.associateBy { "${it.filePath}::${it.name}" }

        // Detect name collisions so we know when to show the file path as a subtitle.
        val nameCount = allFindings.groupingBy { it.functionName }.eachCount()

        for ((key, findings) in byKey) {
            val filePath = findings.first().filePath
            val name     = findings.first().functionName
            val fn       = instrumentedByKey[key]
            val count    = fn?.let { counts[it.logTag] } ?: 0
            val countBadge = if (count > 0)
                " &nbsp;<span class='tag ${if (count >= 50) "tag-red" else "tag-orange"}'>$count recompositions measured</span>"
            else ""

            // Show the file path as a sub-label when two composables share a name.
            val fileSubtitle = if ((nameCount[name] ?: 0) > 1) {
                val fileName = filePath.substringAfterLast('/').substringAfterLast('\\')
                " <span style='font-size:11px;font-weight:400;color:#718096;'>· $fileName</span>"
            } else ""

            appendLine("<h3><code>$name</code>$fileSubtitle$countBadge</h3>")
            appendLine("<p class='path'>$filePath</p>")

            for (f in findings) {
                val severity = if (f.severity == Severity.HIGH) "high" else "medium"
                val icon = if (f.severity == Severity.HIGH) "🔴" else "🟠"
                appendLine("""
<div class="finding $severity">
  <div style="font-weight:600; margin-bottom:6px;">$icon ${f.checkId} &nbsp;<span style="color:#718096;font-weight:400;font-size:12px;">line ${f.lineNumber}</span></div>
  <div style="color:#4a5568;">${f.message}</div>
  <div class="fix"><strong>Fix:</strong> ${f.suggestion}</div>
</div>""")
            }
        }
        appendLine("</div>")
    }

    // ── Overdraw capture sections ─────────────────────────────────────────────────────

    private fun overdrawCapturesSectionDivider(count: Int): String {
        val plural = if (count > 1) "s" else ""
        return """
<div class="overdraw-divider">
  <h2>📸 Overdraw Screenshot Capture$plural</h2>
  <p>$count runtime overdraw capture$plural included — pixel analysis, HWUI layer data, and correlated static findings per composable.</p>
</div>"""
    }

    private fun overdrawCaptureSection(
        capture: InstrumentationStateService.OverdrawCaptureReport,
        index: Int,
        total: Int
    ): String = buildString {
        val ts = capture.capturedAt.toString().take(16).replace("T", " ")
        val deviceLabel = capture.deviceSerial ?: "device"

        appendLine("""<div class="overdraw-capture-section">""")
        appendLine("""
<div class="capture-header">
  <h3>📸 Capture $index${if (total > 1) " of $total" else ""} — <code>${capture.composableName}</code></h3>
  <div class="meta">
    <div>${capture.packageName}</div>
    <div>$deviceLabel · $ts</div>
  </div>
</div>
<div class="capture-body">""")

        // ── Overdraw grade badge ──────────────────────────────────────────────────────
        val pixel = capture.pixelAnalysis
        val gradeColor = when (pixel.grade) {
            "Excellent" -> "#38a169"; "Good" -> "#38a169"
            "Fair" -> "#d69e2e"; "Poor" -> "#e53e3e"
            else -> "#e53e3e"
        }
        appendLine("""
<div style="display:flex; align-items:center; gap:16px; margin-bottom:16px; flex-wrap:wrap;">
  ${overdrawGaugeSvg(pixel)}
  <div>
    <div style="font-size:18px; font-weight:700; color:$gradeColor;">${pixel.grade}</div>
    <div style="font-size:12px; color:#718096;">weighted score: ${"%.3f".format(pixel.weightedScore)}</div>
    <div style="margin-top:6px; font-size:12px; color:#718096;">
      Confidence: ${confidenceBadge(pixel.pixelConfidence)}
    </div>
  </div>
  ${if (capture.layerAnalysis != null) layerMetricBadges(capture.layerAnalysis) else ""}
</div>""")

        // ── Pixel breakdown grid ──────────────────────────────────────────────────────
        appendLine("""
<h4>Pixel distribution</h4>
<div class="pixel-grid">
  <div class="pixel-cell pixel-none">
    <div class="pct">${"%.1f".format(pixel.nonePercent)}%</div>
    <div class="tier">✅ No overdraw</div>
  </div>
  <div class="pixel-cell pixel-blue">
    <div class="pct">${"%.1f".format(pixel.bluePercent)}%</div>
    <div class="tier">🔵 1× overdraw</div>
  </div>
  <div class="pixel-cell pixel-green">
    <div class="pct">${"%.1f".format(pixel.greenPercent)}%</div>
    <div class="tier">🟢 2× overdraw</div>
  </div>
  <div class="pixel-cell pixel-lightred">
    <div class="pct">${"%.1f".format(pixel.lightRedPercent)}%</div>
    <div class="tier">🔴 3× overdraw</div>
  </div>
  <div class="pixel-cell pixel-darkred">
    <div class="pct">${"%.1f".format(pixel.darkRedPercent)}%</div>
    <div class="tier">🔴 4×+ overdraw</div>
  </div>
</div>""")

        // ── Embedded screenshot ───────────────────────────────────────────────────────
        try {
            val base64 = Base64.getEncoder().encodeToString(pixel.screenshotPngBytes)
            appendLine("""
<h4>Screenshot (GPU overdraw visualization active at capture)</h4>
<p style="font-size:12px; color:#718096; margin-bottom:6px;">
  Colors show draw-pass count: blue=2×, green=3×, light red=4×, dark red=5×+
</p>
<img src="data:image/png;base64,$base64"
     alt="Overdraw screenshot — ${capture.composableName}"
     class="overdraw-screenshot"/>""")
        } catch (_: Exception) {
            appendLine("""<p class="note">⚠️ Screenshot could not be embedded.</p>""")
        }

        // ── Layer analysis ────────────────────────────────────────────────────────────
        val layer = capture.layerAnalysis
        if (layer != null) {
            val depthColor = when (layer.layerDepthRisk) {
                "Critical", "High" -> "#e53e3e"
                "Medium" -> "#d69e2e"
                else -> "#38a169"
            }
            appendLine("""
<h4>HWUI layer analysis</h4>
<table>
<thead><tr><th>Metric</th><th>Value</th><th>Assessment</th></tr></thead>
<tbody>
  <tr><td>Total layers</td><td><strong>${layer.totalLayers}</strong></td><td>${layerCountLabel(layer.totalLayers)}</td></tr>
  <tr><td>Max nesting depth</td><td><strong style="color:$depthColor;">${layer.maxDepth}</strong></td><td>${layer.layerDepthRisk} risk</td></tr>
  <tr><td>Hardware layers</td><td><strong>${layer.hardwareLayers}</strong></td><td>${hwLayerLabel(layer.hardwareLayers, layer.totalLayers)}</td></tr>
  <tr><td>Dirty layers (last frame)</td><td><strong>${layer.dirtyLayers}</strong></td><td>${dirtyLayerLabel(layer.dirtyLayerRatio)}</td></tr>
</tbody>
</table>""")
        }

        // ── Static findings for this composable ───────────────────────────────────────
        if (capture.staticFindings.isNotEmpty()) {
            appendLine("<h4>Static overdraw findings for <code>${capture.composableName}</code></h4>")
            for (f in capture.staticFindings) {
                val sev = if (f.severity == Severity.HIGH) "high" else "medium"
                val icon = if (f.severity == Severity.HIGH) "🔴" else "🟠"
                val badgeLabel = when (f.checkId) {
                    "OVERDRAW_CHAINED_BACKGROUND"    -> "Chained backgrounds"
                    "OVERDRAW_MIXED_DRAW_BACKGROUND" -> "BG + custom draw"
                    "OVERDRAW_BACKGROUND_IN_LAZY"    -> "Background in lazy item"
                    else                              -> f.checkId
                }
                appendLine("""
<div class="finding $sev">
  <div style="font-weight:600; margin-bottom:4px;">$icon $badgeLabel &nbsp;
    <span style="color:#718096; font-weight:400; font-size:12px;">${f.functionName} · line ${f.lineNumber}</span>
  </div>
  <div style="color:#4a5568; font-size:13px;">${f.message}</div>
  <div class="fix"><strong>Fix:</strong> ${f.suggestion}</div>
</div>""")
            }
        } else {
            appendLine("""<p style="color:#38a169; margin-top:12px; font-size:13px;">✅ No static overdraw patterns found in <code>${capture.composableName}</code>'s call tree.</p>""")
        }

        appendLine("</div>") // capture-body
        appendLine("</div>") // overdraw-capture-section
    }

    // ── Overdraw gauge SVG ────────────────────────────────────────────────────────────

    private fun overdrawGaugeSvg(pixel: OverdrawScreenCapture.OverdrawAnalysis): String {
        val redPct = (pixel.lightRedPercent + pixel.darkRedPercent).coerceIn(0.0, 100.0)
        val riskPct = redPct.roundToInt().coerceIn(0, 100)
        val gaugeColor = when {
            riskPct >= 20 -> "#e53e3e"
            riskPct >= 5  -> "#dd6b20"
            riskPct > 0   -> "#d69e2e"
            else          -> "#38a169"
        }
        val circumference = (2 * Math.PI * 36).roundToInt()
        val dashOffset = circumference - (circumference * riskPct / 100)
        return """
<svg width="90" height="90" viewBox="0 0 90 90">
  <circle cx="45" cy="45" r="36" fill="none" stroke="#edf2f7" stroke-width="9"/>
  <circle cx="45" cy="45" r="36" fill="none" stroke="$gaugeColor" stroke-width="9"
          stroke-dasharray="$circumference" stroke-dashoffset="$dashOffset"
          stroke-linecap="round" transform="rotate(-90 45 45)"/>
  <text x="45" y="41" text-anchor="middle" font-size="15" font-weight="700" fill="$gaugeColor">$riskPct%</text>
  <text x="45" y="56" text-anchor="middle" font-size="9" fill="#718096">3×+ pixels</text>
</svg>"""
    }

    private fun layerMetricBadges(layer: OverdrawScreenCapture.GfxLayerAnalysis): String {
        val depthColor = when (layer.layerDepthRisk) {
            "Critical", "High" -> "#e53e3e"
            "Medium" -> "#d69e2e"
            else -> "#38a169"
        }
        return """
<div style="display:flex; flex-wrap:wrap; gap:6px; align-items:flex-start;">
  <div class="layer-metric">
    <span class="val">${layer.totalLayers}</span><span>layers</span>
  </div>
  <div class="layer-metric" style="color:$depthColor;">
    <span class="val">${layer.maxDepth}</span><span>max depth</span>
  </div>
  <div class="layer-metric">
    <span class="val">${layer.hardwareLayers}</span><span>hw layers</span>
  </div>
  <div class="layer-metric">
    <span class="val">${layer.dirtyLayers}</span><span>dirty</span>
  </div>
</div>"""
    }

    // ── Assessment helpers ────────────────────────────────────────────────────────────

    private fun confidenceBadge(confidence: Double): String {
        val pct = (confidence * 100).roundToInt()
        val (cls, label) = when {
            confidence >= 0.9 -> "tag-green" to "High ($pct%)"
            confidence >= 0.6 -> "tag-yellow" to "Medium ($pct%)"
            else              -> "tag-red"   to "Low ($pct%)"
        }
        return "<span class='tag $cls'>$label</span>"
    }

    private fun layerCountLabel(count: Int) = when {
        count > 30 -> "🔴 Very high"
        count > 15 -> "🟡 High"
        count > 8  -> "✅ Normal"
        else       -> "✅ Low"
    }

    private fun hwLayerLabel(hw: Int, total: Int): String {
        if (total == 0) return "N/A"
        val ratio = hw.toDouble() / total
        return when {
            ratio > 0.5 -> "🟡 High ratio"
            ratio > 0.2 -> "✅ Moderate"
            else        -> "✅ Low"
        }
    }

    private fun dirtyLayerLabel(ratio: Double) = when {
        ratio > 0.6 -> "🔴 Very high"
        ratio > 0.3 -> "🟡 Elevated"
        else        -> "✅ Normal"
    }

    // ── Footer ────────────────────────────────────────────────────────────────────────

    private fun footerSection() = """
<div style="text-align:center; color:#a0aec0; font-size:12px; margin-top:24px; padding-top:16px; border-top: 1px solid #e2e8f0;">
  Generated by <strong>Compose Perf Companion</strong> · To save as PDF: <strong>Ctrl+P</strong> (or Cmd+P) → Save as PDF
  <br>Static findings are heuristics — verify with Android Profiler and GPU Overdraw for definitive data.
</div>"""
}
