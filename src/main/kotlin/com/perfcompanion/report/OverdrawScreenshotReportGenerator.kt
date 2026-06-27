package com.perfcompanion.report

import com.perfcompanion.instrumentation.OverdrawScreenCapture
import com.perfcompanion.model.Finding
import com.perfcompanion.model.PerformanceReport
import com.perfcompanion.model.Severity
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64

/**
 * Generates a production-quality overdraw report combining three independent data sources:
 *
 *   1. Static analysis  — AST-level findings from the composable's full call tree.
 *      These tell us WHAT patterns in the code are likely causing overdraw, with exact
 *      line numbers and fix suggestions.
 *
 *   2. Pixel analysis   — Color-bucket breakdown of the overdraw screenshot.
 *      Tells us HOW MUCH overdraw is visible on screen right now. Includes a confidence
 *      rating so the reader knows when to trust this number less.
 *
 *   3. Layer analysis   — HWUI layer depth and dirty-layer counts from dumpsys gfxinfo.
 *      This is independent of screenshot color matching and gives structural insight:
 *      how deep the layer stack is, whether hardware layers are being used, which layers
 *      were dirty in the last frame. This is the most reliable signal.
 *
 * The report is honest about what each source can and cannot tell you. It does not pretend
 * the pixel analysis is precise — it surfaces the confidence score and explains why it might
 * be wrong. The layer analysis section is always shown even when gfxinfo is unavailable
 * (it explains how to get it manually).
 */
object OverdrawScreenshotReportGenerator {

    fun generate(
        composableName: String,
        pixelAnalysis: OverdrawScreenCapture.OverdrawAnalysis,
        layerAnalysis: OverdrawScreenCapture.GfxLayerAnalysis?,
        screenshotFile: File?,
        staticFindings: List<Finding>,
        staticReport: PerformanceReport?,
        deviceSerial: String?,
        packageName: String
    ): String = buildString {

        val timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))
        val deviceLabel = deviceSerial ?: "device"

        // ── Header ────────────────────────────────────────────────────────────────────
        appendLine("# Overdraw Report: `$composableName`")
        appendLine()
        appendLine("| | |")
        appendLine("|---|---|")
        appendLine("| **Composable analyzed** | `$composableName` |")
        appendLine("| **Package** | `$packageName` |")
        appendLine("| **Device** | $deviceLabel |")
        appendLine("| **Captured** | $timestamp |")
        appendLine()

        // ── Scope disclaimer ─────────────────────────────────────────────────────────
        appendLine("> **Screenshot scope notice** — The static analysis ran on `$composableName` and its")
        appendLine("> full composable call tree. The screenshot captures the entire device screen.")
        appendLine("> If you navigated to the correct screen before capturing, the pixel measurements")
        appendLine("> reflect that screen. If you captured a different screen, the static findings")
        appendLine("> below will not correspond to what is shown in the screenshot — that is on you,")
        appendLine("> not the tool.")
        appendLine()

        // ── Executive summary ────────────────────────────────────────────────────────
        appendLine("## Summary")
        appendLine()
        val verdict = computeVerdict(pixelAnalysis, layerAnalysis, staticFindings)
        appendLine(verdict.banner)
        appendLine()
        appendLine(verdict.explanation)
        appendLine()

        // ── Source 1: Static analysis ─────────────────────────────────────────────────
        appendLine("---")
        appendLine()
        appendLine("## Source 1 — Static code analysis")
        appendLine()
        appendLine("Analyzed `$composableName` and its full reachable composable call tree.")

        val scannedCount = staticReport?.composablesScanned?.size ?: 0
        if (scannedCount > 0) {
            appendLine("Scanned **$scannedCount composable(s)**" +
                if (staticReport?.wasTruncated == true) " (call tree truncated at 150 — largest subtrees not reached)." else ".")
        }
        appendLine()

        if (staticFindings.isEmpty()) {
            appendLine("✅ **No overdraw patterns detected in code.**")
            appendLine()
            appendLine("The static checks found no chained backgrounds, mixed draw+background modifiers,")
            appendLine("or unconditional backgrounds inside lazy-list items in `$composableName`'s call tree.")
            appendLine("If the pixel analysis or layer analysis still shows overdraw, the source is likely:")
            appendLine("- The window background (set in your theme / `android:windowBackground`) drawing")
            appendLine("  behind an opaque root composable that already fills the screen with its own color.")
            appendLine("- Third-party composables outside the analyzed call tree.")
            appendLine("- System UI bars (status bar, nav bar) contributing pixels to the screenshot.")
        } else {
            val highFindings = staticFindings.filter { it.severity == Severity.HIGH }
            val medFindings  = staticFindings.filter { it.severity == Severity.MEDIUM }

            appendLine("Found **${staticFindings.size} overdraw finding(s)**: " +
                "${highFindings.size} high, ${medFindings.size} medium.")
            appendLine()

            // Group by composable for readability
            val byFunction = staticFindings.groupBy { it.functionName }
            for ((fnName, findings) in byFunction) {
                appendLine("### `$fnName`")
                appendLine()
                for (finding in findings) {
                    val icon = when (finding.severity) {
                        Severity.HIGH   -> "🔴"
                        Severity.MEDIUM -> "🟠"
                        Severity.LOW    -> "🟡"
                    }
                    val label = when (finding.checkId) {
                        "OVERDRAW_CHAINED_BACKGROUND"   -> "Chained backgrounds"
                        "OVERDRAW_MIXED_DRAW_BACKGROUND" -> "Background + custom draw"
                        "OVERDRAW_BACKGROUND_IN_LAZY"   -> "Background inside lazy item"
                        else -> finding.checkId
                    }
                    appendLine("#### $icon $label — line ${finding.lineNumber}")
                    appendLine()
                    appendLine(finding.message)
                    appendLine()
                    appendLine("**Fix:** ${finding.suggestion}")
                    appendLine()
                }
            }
        }

        // ── Source 2: Pixel analysis ──────────────────────────────────────────────────
        appendLine("---")
        appendLine()
        appendLine("## Source 2 — Screenshot pixel analysis")
        appendLine()

        // Confidence caveat — shown prominently when low
        val confidenceLabel = when {
            pixelAnalysis.pixelConfidence >= 0.9 -> "High"
            pixelAnalysis.pixelConfidence >= 0.6 -> "Medium"
            else -> "Low"
        }
        val confidenceIcon = when {
            pixelAnalysis.pixelConfidence >= 0.9 -> "✅"
            pixelAnalysis.pixelConfidence >= 0.6 -> "🟡"
            else -> "⚠️"
        }
        appendLine("**Pixel classification confidence: $confidenceIcon $confidenceLabel** " +
            "(${(pixelAnalysis.pixelConfidence * 100).toInt()}%)")
        appendLine()

        if (pixelAnalysis.pixelConfidence < 0.6) {
            appendLine("> ⚠️ **Low confidence** — only ${
                "%.1f".format(pixelAnalysis.classifiedOverdrawPercent)
            }% of pixels matched the known overdraw color tiers.")
            appendLine("> This typically means the device's display pipeline or color profile shifted")
            appendLine("> the HWUI overlay colors enough that the matcher could not reliably classify them.")
            appendLine("> The pixel scores below may be significantly understated. Treat the layer")
            appendLine("> analysis (Source 3) as the primary signal for this capture.")
            appendLine()
        } else if (pixelAnalysis.pixelConfidence < 0.9) {
            appendLine("> 🟡 **Medium confidence** — ${
                "%.1f".format(pixelAnalysis.classifiedOverdrawPercent)
            }% of pixels matched overdraw tiers. Some pixels near tier boundaries may be")
            appendLine("> misclassified due to display color temperature or anti-aliasing at tier edges.")
            appendLine()
        }

        // Grade banner
        val gradeIcon = when (pixelAnalysis.grade) {
            "Excellent" -> "✅"
            "Good"      -> "🟢"
            "Fair"      -> "🟡"
            "Poor"      -> "🔴"
            else        -> "🔴"
        }
        appendLine("### Overdraw grade: $gradeIcon ${pixelAnalysis.grade}")
        appendLine()
        appendLine("Weighted score: **${"%.3f".format(pixelAnalysis.weightedScore)}**")
        appendLine()
        appendLine("> Score = (blue×1 + green×2 + lightRed×3 + darkRed×4) ÷ totalPixels.")
        appendLine("> Thresholds: <0.1 Excellent · <0.3 Good · <0.6 Fair · <1.0 Poor · ≥1.0 Critical.")
        appendLine()

        appendLine("### Pixel breakdown")
        appendLine()
        appendLine("| Tier | Meaning | Draw passes | Pixels | % of screen | Status |")
        appendLine("|---|---|---|---|---|---|")
        appendLine("| No overdraw | True color | 1× | ${pixelAnalysis.nonePixels} | ${"%.1f".format(pixelAnalysis.nonePercent)}% | ✅ Good |")
        appendLine("| Overdraw 1× | 🔵 Blue | 2× | ${pixelAnalysis.bluePixels} | ${"%.1f".format(pixelAnalysis.bluePercent)}% | ${if (pixelAnalysis.bluePercent > 40) "🟡 Investigate" else "✅ Acceptable"} |")
        appendLine("| Overdraw 2× | 🟢 Green | 3× | ${pixelAnalysis.greenPixels} | ${"%.1f".format(pixelAnalysis.greenPercent)}% | ${if (pixelAnalysis.greenPercent > 15) "🟠 Problematic" else "🟡 Investigate"} |")
        appendLine("| Overdraw 3× | 🔴 Light red | 4× | ${pixelAnalysis.lightRedPixels} | ${"%.1f".format(pixelAnalysis.lightRedPercent)}% | ${if (pixelAnalysis.lightRedPercent > 5) "🔴 Fix this" else "🟠 Concerning"} |")
        appendLine("| Overdraw 4×+ | 🔴 Dark red | 5×+ | ${pixelAnalysis.darkRedPixels} | ${"%.1f".format(pixelAnalysis.darkRedPercent)}% | ${if (pixelAnalysis.darkRedPercent > 1) "🔴 Critical" else if (pixelAnalysis.darkRedPercent > 0) "🔴 Fix this" else "✅ None"} |")
        appendLine()
        appendLine("Total pixels: **${pixelAnalysis.totalPixels}** " +
            "(${pixelAnalysis.screenshotPngBytes.size / 1024} KB PNG)")
        appendLine()

        // Interpretation
        val problemPct = pixelAnalysis.lightRedPercent + pixelAnalysis.darkRedPercent
        val investigatePct = pixelAnalysis.greenPercent
        appendLine("### What the pixels tell us")
        appendLine()
        when {
            problemPct > 20 -> {
                appendLine("🔴 **${"%.1f".format(problemPct)}% of the screen has 3×+ overdraw.** This is the " +
                    "primary thing to fix. Every red pixel means at least 3 GPU draw passes on that area " +
                    "per frame — that is the GPU drawing, then overwriting, then overwriting again.")
                appendLine()
                appendLine("At 4K resolution, 20% red = ~1.6 million wasted pixel fills per frame.")
            }
            investigatePct > 25 -> {
                appendLine("🟡 **${"%.1f".format(investigatePct)}% of the screen has 2× overdraw.** Green " +
                    "areas are worth investigating. Common cause: a container has a background and so does " +
                    "its parent — one of them is redundant.")
            }
            pixelAnalysis.bluePercent > 50 -> {
                appendLine("🔵 **${"%.1f".format(pixelAnalysis.bluePercent)}% of the screen has 1× overdraw.** " +
                    "Blue is generally acceptable — Android's window background causes at least 1× " +
                    "overdraw everywhere by default. If you've set `android:windowBackground=\"@null\"` " +
                    "and still see this much blue, look for a root-level container with a background " +
                    "that isn't needed.")
            }
            else -> {
                appendLine("✅ Overdraw pixel distribution looks healthy. The grade is consistent with " +
                    "normal Android rendering overhead.")
            }
        }
        appendLine()

        // Embed screenshot
        if (screenshotFile != null && screenshotFile.exists()) {
            appendLine("### Screenshot (overdraw visualization active at capture)")
            appendLine()
            appendLine("> Colors show overdraw depth. These are HWUI's fixed overlay colors —")
            appendLine("> they represent draw-pass count, not app colors.")
            appendLine()
            try {
                val base64 = Base64.getEncoder().encodeToString(pixelAnalysis.screenshotPngBytes)
                appendLine("<img src=\"data:image/png;base64,$base64\" alt=\"Overdraw screenshot\" style=\"max-width:100%;\" />")
            } catch (ex: Exception) {
                appendLine("_(Screenshot at `${screenshotFile.absolutePath}` — could not embed inline.)_")
            }
            appendLine()
        }

        // ── Source 3: Layer analysis ──────────────────────────────────────────────────
        appendLine("---")
        appendLine()
        appendLine("## Source 3 — HWUI layer analysis (`dumpsys gfxinfo`)")
        appendLine()
        appendLine("> This data comes directly from Android's rendering system, independent of screenshot")
        appendLine("> color matching. It is the most reliable signal in this report.")
        appendLine()

        if (layerAnalysis == null) {
            appendLine("⚠️ **Layer data unavailable** — `dumpsys gfxinfo` returned no data for `$packageName`.")
            appendLine()
            appendLine("This usually means the app was not in the foreground when gfxinfo ran, or the")
            appendLine("package name was wrong. To get layer data manually:")
            appendLine()
            appendLine("```")
            appendLine("adb shell dumpsys gfxinfo $packageName")
            appendLine("```")
            appendLine()
            appendLine("Look for the **View Hierarchy** section — it lists every HWUI render node,")
            appendLine("which ones are hardware layers, and which were dirty in the last frame.")
        } else {
            val depthIcon = when (layerAnalysis.layerDepthRisk) {
                "Critical" -> "🔴"
                "High"     -> "🔴"
                "Medium"   -> "🟡"
                else       -> "✅"
            }

            appendLine("### Layer metrics")
            appendLine()
            appendLine("| Metric | Value | Assessment |")
            appendLine("|---|---|---|")
            appendLine("| Total layers | **${layerAnalysis.totalLayers}** | ${layerCountAssessment(layerAnalysis.totalLayers)} |")
            appendLine("| Maximum nesting depth | **${layerAnalysis.maxDepth}** | $depthIcon ${layerAnalysis.layerDepthRisk} risk |")
            appendLine("| Hardware layers | **${layerAnalysis.hardwareLayers}** | ${hardwareLayerAssessment(layerAnalysis.hardwareLayers, layerAnalysis.totalLayers)} |")
            appendLine("| Dirty layers (last frame) | **${layerAnalysis.dirtyLayers}** | ${dirtyLayerAssessment(layerAnalysis.dirtyLayerRatio)} |")
            appendLine()

            // Layer depth interpretation
            appendLine("### Layer depth: ${layerAnalysis.layerDepthRisk} risk")
            appendLine()
            when (layerAnalysis.layerDepthRisk) {
                "Critical" -> {
                    appendLine("🔴 **Depth ${layerAnalysis.maxDepth} — critically deep layer stack.** At this depth, the GPU")
                    appendLine("is compositing ${layerAnalysis.maxDepth} layers for pixels in the deepest part of your")
                    appendLine("layout tree. Each layer boundary is an implicit overdraw source. This almost certainly")
                    appendLine("means nested containers each drawing their own background.")
                    appendLine()
                    appendLine("**Root cause pattern:** `Box → Card → Column → Row → Box → Content` — each with a")
                    appendLine("`Modifier.background(...)` or `elevation`. Flatten the nesting or remove intermediate")
                    appendLine("backgrounds that are covered by children.")
                }
                "High" -> {
                    appendLine("🔴 **Depth ${layerAnalysis.maxDepth} — layer stack deeper than recommended.** Consider")
                    appendLine("flattening nested containers. Any container at depth 4+ that has its own background")
                    appendLine("modifier is a candidate for removal.")
                }
                "Medium" -> {
                    appendLine("🟡 **Depth ${layerAnalysis.maxDepth} — moderate layer depth.** Normal for screens with")
                    appendLine("a toolbar + content + card pattern. Review depth-3 layers for unnecessary backgrounds.")
                }
                else -> {
                    appendLine("✅ **Depth ${layerAnalysis.maxDepth} — shallow layer stack.** Layer depth is not a")
                    appendLine("significant overdraw contributor here.")
                }
            }
            appendLine()

            // Hardware layer interpretation
            if (layerAnalysis.hardwareLayers > 0) {
                appendLine("### Hardware layer usage")
                appendLine()
                val hlRatio = layerAnalysis.hardwareLayers.toDouble() / layerAnalysis.totalLayers
                if (hlRatio > 0.5) {
                    appendLine("🟡 **${layerAnalysis.hardwareLayers} of ${layerAnalysis.totalLayers} layers are hardware layers** " +
                        "(${"%.0f".format(hlRatio * 100)}%).")
                    appendLine()
                    appendLine("Hardware layers (`.graphicsLayer { }` with non-default properties, or animations) each")
                    appendLine("occupy an off-screen texture. When a hardware layer's content is static this is fine —")
                    appendLine("but if it is being invalidated every frame (dirty), the off-screen texture is being")
                    appendLine("re-rendered before compositing, adding to fill-rate cost rather than saving it.")
                } else {
                    appendLine("✅ Hardware layer count (${layerAnalysis.hardwareLayers}) is proportionate. No concern.")
                }
                appendLine()
            }

            // Dirty layer interpretation
            if (layerAnalysis.dirtyLayers > 0) {
                appendLine("### Dirty layers")
                appendLine()
                val dirtyRatio = layerAnalysis.dirtyLayerRatio
                if (dirtyRatio > 0.6) {
                    appendLine("🔴 **${layerAnalysis.dirtyLayers} of ${layerAnalysis.totalLayers} layers were dirty in the last frame** " +
                        "(${"%.0f".format(dirtyRatio * 100)}%).")
                    appendLine()
                    appendLine("A high dirty ratio means most layers were invalidated and redrawn in the same frame.")
                    appendLine("For a static screen this should be near zero. High dirty rate on a static screen points")
                    appendLine("to unnecessary recompositions propagating invalidations down the layer tree.")
                } else if (dirtyRatio > 0.3) {
                    appendLine("🟡 **${layerAnalysis.dirtyLayers} of ${layerAnalysis.totalLayers} layers were dirty** " +
                        "(${"%.0f".format(dirtyRatio * 100)}%). Investigate if the screen is static — an animated screen " +
                        "naturally invalidates layers on every frame.")
                } else {
                    appendLine("✅ Dirty layer count is low (${layerAnalysis.dirtyLayers} of ${layerAnalysis.totalLayers}). Normal.")
                }
                appendLine()
            }

            // Layer list (depth-indented)
            if (layerAnalysis.layers.isNotEmpty()) {
                appendLine("### Layer hierarchy")
                appendLine()
                appendLine("```")
                for (layer in layerAnalysis.layers) {
                    val indent = "  ".repeat(layer.depth)
                    val flags = buildString {
                        if (layer.isHardwareLayer) append(" [HW]")
                        if (layer.isDirty)         append(" [dirty]")
                    }
                    appendLine("$indent${layer.name}$flags")
                }
                appendLine("```")
                appendLine()
            }
        }

        // ── Combined fix priority ─────────────────────────────────────────────────────
        appendLine("---")
        appendLine()
        appendLine("## Fix priority")
        appendLine()
        appendLine("Based on all three sources combined, address issues in this order:")
        appendLine()

        val priorities = buildFixPriorities(pixelAnalysis, layerAnalysis, staticFindings)
        priorities.forEachIndexed { idx, priority ->
            appendLine("${idx + 1}. ${priority.icon} **${priority.title}**")
            appendLine("   ${priority.detail}")
            appendLine()
        }

        if (priorities.isEmpty()) {
            appendLine("✅ No significant overdraw issues detected across all three sources.")
            appendLine()
        }

        // ── General fix reference ─────────────────────────────────────────────────────
        appendLine("---")
        appendLine()
        appendLine("## Overdraw fix reference")
        appendLine()
        appendLine("| Pattern | Cause | Fix |")
        appendLine("|---|---|---|")
        appendLine("| Window background + root background | Theme sets `android:windowBackground`, root composable also sets `.background()` | Set `android:windowBackground=\"@null\"` in theme |")
        appendLine("| Chained backgrounds | `.background(A).background(B)` — first layer is immediately painted over | Remove the first `.background()` call |")
        appendLine("| Lazy item backgrounds | Every item in a `LazyColumn/Row` has a background | Apply conditionally (selected/focused only) or move to container |")
        appendLine("| Background + drawBehind | Same element has both — writes pixels twice | Consolidate to one mechanism |")
        appendLine("| Nested opaque containers | `Box → Card → Column`, each with a background | Remove backgrounds from middle containers that are fully covered |")
        appendLine("| High hardware layer count | Excessive `.graphicsLayer {}` usage on static content | Remove `.graphicsLayer` from non-animated composables |")
        appendLine()

        appendLine("---")
        appendLine()
        appendLine("_Generated by Compose Perf Companion · $timestamp")
        appendLine()
        appendLine("_Pixel analysis confidence: ${"%.0f".format(pixelAnalysis.pixelConfidence * 100)}% · " +
            "Layer data: ${if (layerAnalysis != null) "available (${layerAnalysis.totalLayers} layers)" else "unavailable"} · " +
            "Static findings: ${staticFindings.size}_")
    }

    // ── Verdict computation ───────────────────────────────────────────────────────────

    private data class Verdict(val banner: String, val explanation: String)

    private fun computeVerdict(
        pixel: OverdrawScreenCapture.OverdrawAnalysis,
        layers: OverdrawScreenCapture.GfxLayerAnalysis?,
        findings: List<Finding>
    ): Verdict {
        val hasStaticHighFindings = findings.any { it.severity == Severity.HIGH }
        val hasRedPixels = (pixel.lightRedPercent + pixel.darkRedPercent) > 10
        val hasBadLayerDepth = layers != null && layers.maxDepth >= 4
        val hasManyDirtyLayers = layers != null && layers.dirtyLayerRatio > 0.5

        return when {
            hasRedPixels && hasStaticHighFindings && hasBadLayerDepth -> Verdict(
                banner = "### 🔴 Critical — confirmed overdraw from all three sources",
                explanation = "Static analysis found code-level overdraw patterns, the screenshot shows " +
                    "significant red areas (${
                        "%.1f".format(pixel.lightRedPercent + pixel.darkRedPercent)
                    }% of the screen at 3×+ draw passes), and the layer hierarchy is deeper than " +
                    "recommended. All three signals agree — this screen has a real overdraw problem " +
                    "that will impact rendering performance, especially on low-end devices and TVs."
            )
            hasRedPixels && hasStaticHighFindings -> Verdict(
                banner = "### 🔴 High — screenshot and static analysis both indicate overdraw",
                explanation = "Static analysis found ${findings.count { it.severity == Severity.HIGH }} high-severity " +
                    "overdraw pattern(s) in the code, and the screenshot confirms ${
                        "%.1f".format(pixel.lightRedPercent + pixel.darkRedPercent)
                    }% of the screen has 3×+ draw passes. Fix the code patterns first — they are the " +
                    "most likely root cause of what is visible in the screenshot."
            )
            hasStaticHighFindings && hasBadLayerDepth -> Verdict(
                banner = "### 🟠 High — code patterns and layer depth both indicate overdraw risk",
                explanation = "Static analysis found high-severity overdraw patterns and the layer stack " +
                    "reaches depth ${layers!!.maxDepth}. The screenshot pixel data alone may not fully " +
                    "reflect this if the capture confidence is low — trust the static and layer signals."
            )
            hasRedPixels -> Verdict(
                banner = "### 🟠 Medium — screenshot shows overdraw, code looks clean",
                explanation = "The screenshot shows ${
                    "%.1f".format(pixel.lightRedPercent + pixel.darkRedPercent)
                }% red pixels but the static analysis found no overdraw patterns in " +
                    "`${findings.firstOrNull()?.functionName ?: "this composable"}`'s call tree. " +
                    "The likely source is the window background or a composable outside the analyzed tree. " +
                    "Check `android:windowBackground` in your theme first."
            )
            hasStaticHighFindings -> Verdict(
                banner = "### 🟡 Potential — static analysis found issues not yet visible in screenshot",
                explanation = "Static analysis found overdraw patterns in the code. They may not be prominent " +
                    "in the current screenshot (e.g. the problem only manifests with certain data, or the " +
                    "screenshot confidence is low). Fix the static findings — they represent guaranteed " +
                    "wasted GPU work regardless of whether the visual shows it."
            )
            hasBadLayerDepth -> Verdict(
                banner = "### 🟡 Watch — layer stack is deeper than recommended",
                explanation = "The layer hierarchy reaches depth ${layers!!.maxDepth}. No code-level " +
                    "overdraw patterns were found and pixel analysis looks acceptable, but deep layer " +
                    "stacks create composition overhead. Monitor during scroll and animation."
            )
            hasManyDirtyLayers -> Verdict(
                banner = "### 🟡 Watch — high dirty layer ratio suggests unnecessary invalidations",
                explanation = "On a static screen, ${
                    "%.0f".format(layers!!.dirtyLayerRatio * 100)
                }% of layers being dirty indicates the view tree is being invalidated more than necessary. " +
                    "This often pairs with excessive recomposition. Run Inject Recomposition Tracking to investigate."
            )
            pixel.grade == "Excellent" || pixel.grade == "Good" -> Verdict(
                banner = "### ✅ Healthy — no significant overdraw detected",
                explanation = "All three sources look good: no high-severity static findings, pixel " +
                    "analysis grades as ${pixel.grade}, and layer depth is within normal range. " +
                    "Some 1× overdraw (blue) is expected and unavoidable on Android."
            )
            else -> Verdict(
                banner = "### 🟡 Fair — minor overdraw present",
                explanation = "No critical issues found, but there is room for improvement. " +
                    "Review the per-source sections below for specifics."
            )
        }
    }

    // ── Fix priorities ────────────────────────────────────────────────────────────────

    private data class FixPriority(val icon: String, val title: String, val detail: String)

    private fun buildFixPriorities(
        pixel: OverdrawScreenCapture.OverdrawAnalysis,
        layers: OverdrawScreenCapture.GfxLayerAnalysis?,
        findings: List<Finding>
    ): List<FixPriority> {
        val list = mutableListOf<FixPriority>()

        // High static findings first — they have exact line numbers
        findings.filter { it.severity == Severity.HIGH }.groupBy { it.checkId }.forEach { (checkId, group) ->
            val label = when (checkId) {
                "OVERDRAW_CHAINED_BACKGROUND"    -> "Remove chained backgrounds"
                "OVERDRAW_MIXED_DRAW_BACKGROUND" -> "Consolidate background + drawBehind"
                else                              -> checkId
            }
            list += FixPriority(
                icon   = "🔴",
                title  = label,
                detail = "${group.size} occurrence(s) at lines: ${group.map { it.lineNumber }.joinToString(", ")}. " +
                    group.first().suggestion
            )
        }

        // Deep layer stack
        if (layers != null && layers.maxDepth >= 4) {
            list += FixPriority(
                icon   = "🔴",
                title  = "Reduce layer nesting depth (currently ${layers.maxDepth})",
                detail = "Flatten nested containers. Any container at depth ≥ 3 with its own background " +
                    "is a candidate for removal. Target depth ≤ 3 for the main content area."
            )
        }

        // Red pixels
        val redPct = pixel.lightRedPercent + pixel.darkRedPercent
        if (redPct > 10) {
            list += FixPriority(
                icon   = "🔴",
                title  = "Fix 3×+ overdraw areas (${"%.1f".format(redPct)}% of screen)",
                detail = "Check the window background first (`android:windowBackground=\"@null\"` in theme). " +
                    "Then look for containers that have a background but are fully covered by opaque children."
            )
        }

        // Many dirty layers on a static screen
        if (layers != null && layers.dirtyLayerRatio > 0.5) {
            list += FixPriority(
                icon   = "🟠",
                title  = "Reduce unnecessary layer invalidations",
                detail = "${layers.dirtyLayers} of ${layers.totalLayers} layers dirty. On a static screen " +
                    "this likely means unnecessary recompositions. Run Inject Recomposition Tracking to find " +
                    "which composables are triggering re-renders."
            )
        }

        // Medium static findings
        findings.filter { it.severity == Severity.MEDIUM }.groupBy { it.checkId }.forEach { (checkId, group) ->
            list += FixPriority(
                icon   = "🟠",
                title  = when (checkId) {
                    "OVERDRAW_BACKGROUND_IN_LAZY" -> "Conditional backgrounds in lazy list items"
                    else -> checkId
                },
                detail = "${group.size} lazy item background(s) at lines: ${group.map { it.lineNumber }.joinToString(", ")}. " +
                    group.first().suggestion
            )
        }

        // Green pixels with no other issues
        if (pixel.greenPercent > 20 && list.isEmpty()) {
            list += FixPriority(
                icon   = "🟡",
                title  = "Investigate 2× overdraw areas (${"%.1f".format(pixel.greenPercent)}% of screen)",
                detail = "Green pixels mean 2× draw passes. Common cause: a parent container and its child " +
                    "both have backgrounds. One of them is redundant."
            )
        }

        return list
    }

    // ── Assessment helpers ────────────────────────────────────────────────────────────

    private fun layerCountAssessment(count: Int): String = when {
        count > 30 -> "🔴 Very high"
        count > 15 -> "🟡 High"
        count > 8  -> "✅ Normal"
        else       -> "✅ Low"
    }

    private fun hardwareLayerAssessment(hwLayers: Int, total: Int): String {
        if (total == 0) return "N/A"
        val ratio = hwLayers.toDouble() / total
        return when {
            ratio > 0.5 -> "🟡 High ratio — verify none are unnecessarily re-rendering"
            ratio > 0.2 -> "✅ Moderate — check animated layers are using hardware layers correctly"
            else        -> "✅ Low — fine"
        }
    }

    private fun dirtyLayerAssessment(ratio: Double): String = when {
        ratio > 0.6 -> "🔴 Very high — likely unnecessary invalidations"
        ratio > 0.3 -> "🟡 Elevated — investigate if screen is static"
        else        -> "✅ Normal"
    }
}
