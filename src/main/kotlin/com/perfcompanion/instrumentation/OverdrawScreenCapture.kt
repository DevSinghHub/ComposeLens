package com.perfcompanion.instrumentation

import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import javax.imageio.ImageIO

/**
 * Runtime overdraw capture: enables Android's GPU overdraw visualization, screenshots the
 * device, and produces a combined analysis from two independent data sources:
 *
 *   Source A — pixel color analysis of the overdraw screenshot.
 *     Android's HWUI recolors each pixel by how many times it was drawn in a single frame.
 *     This is a visual heuristic — useful for spotting problem areas but subject to color
 *     profile variation across devices and display pipelines.
 *
 *   Source B — gfxinfo layer data via `adb shell dumpsys gfxinfo <package>`.
 *     This reads actual HWUI layer records: how many View/Compose layers exist, whether
 *     hardware layers are being used correctly, and total layer depth. This is independent
 *     of the screenshot and is not affected by display color profiles.
 *
 * Enable/disable ADB commands (same as Developer Options toggle internally):
 *   adb shell setprop debug.hwui.overdraw show
 *   adb shell service call activity 1599295570
 *
 *   adb shell setprop debug.hwui.overdraw false
 *   adb shell service call activity 1599295570
 *
 * Overdraw color tiers (fixed ARGB values, baked into HWUI renderer since API 16):
 *   True color  = 1× draw  (no overdraw)
 *   Blue        = 2× draws (1× overdraw  — acceptable)
 *   Green       = 3× draws (2× overdraw  — worth investigating)
 *   Light red   = 4× draws (3× overdraw  — problematic)
 *   Dark red    = 5×+ draws (4×+ overdraw — fix this)
 */
object OverdrawScreenCapture {

    // ── Data models ───────────────────────────────────────────────────────────────────

    data class OverdrawAnalysis(
        val totalPixels: Int,
        val nonePixels: Int,
        val bluePixels: Int,
        val greenPixels: Int,
        val lightRedPixels: Int,
        val darkRedPixels: Int,
        val weightedScore: Double,
        val screenshotPngBytes: ByteArray,
        /** How confident we are in the pixel classification (0.0–1.0). Drops on narrow color spread. */
        val pixelConfidence: Double
    ) {
        val nonePercent: Double     get() = percent(nonePixels)
        val bluePercent: Double     get() = percent(bluePixels)
        val greenPercent: Double    get() = percent(greenPixels)
        val lightRedPercent: Double get() = percent(lightRedPixels)
        val darkRedPercent: Double  get() = percent(darkRedPixels)

        /** Pixels that were positively matched to an overdraw tier (not "true color"). */
        val classifiedOverdrawPercent: Double
            get() = percent(bluePixels + greenPixels + lightRedPixels + darkRedPixels)

        val grade: String get() = when {
            weightedScore < 0.1  -> "Excellent"
            weightedScore < 0.3  -> "Good"
            weightedScore < 0.6  -> "Fair"
            weightedScore < 1.0  -> "Poor"
            else                 -> "Critical"
        }

        private fun percent(count: Int): Double =
            if (totalPixels == 0) 0.0 else count.toDouble() / totalPixels * 100.0
    }

    /**
     * A single HWUI layer record parsed from `dumpsys gfxinfo`.
     */
    data class LayerRecord(
        val name: String,
        /** Nesting depth — 0 = root, 1 = direct child, etc. Approximated from indentation. */
        val depth: Int,
        /** True if this layer is backed by a hardware layer (View.LAYER_TYPE_HARDWARE / Compose graphicsLayer). */
        val isHardwareLayer: Boolean,
        /** True if this layer was flagged dirty (needs repaint) in the captured frame. */
        val isDirty: Boolean
    )

    /**
     * Aggregated result from `dumpsys gfxinfo <package>`.
     */
    data class GfxLayerAnalysis(
        val packageName: String,
        val totalLayers: Int,
        val hardwareLayers: Int,
        val dirtyLayers: Int,
        val maxDepth: Int,
        val layers: List<LayerRecord>,
        /** Raw gfxinfo output, included in the report for transparency. */
        val rawOutput: String
    ) {
        val layerDepthRisk: String get() = when {
            maxDepth >= 6  -> "Critical"
            maxDepth >= 4  -> "High"
            maxDepth >= 3  -> "Medium"
            else           -> "Low"
        }
        val dirtyLayerRatio: Double
            get() = if (totalLayers == 0) 0.0 else dirtyLayers.toDouble() / totalLayers
    }

    // ── Enable / disable overdraw visualization ───────────────────────────────────────

    /**
     * Enables GPU overdraw visualization on the device.
     * Steps:
     *   1. setprop debug.hwui.overdraw show
     *   2. service call activity 1599295570  (notifies activity manager to propagate the prop)
     */
    fun enableOverdrawVisualization(adbPath: String, deviceSerial: String?): Boolean {
        val exit = runAdb(adbPath, deviceSerial, "shell", "setprop", "debug.hwui.overdraw", "show")
        if (exit != 0) return false
        notifyActivityManager(adbPath, deviceSerial)
        Thread.sleep(600)
        return true
    }

    /**
     * Disables GPU overdraw visualization. Always call this after capture even on failure —
     * the device must not be left in overdraw mode.
     */
    fun disableOverdrawVisualization(adbPath: String, deviceSerial: String?): Boolean {
        val exit = runAdb(adbPath, deviceSerial, "shell", "setprop", "debug.hwui.overdraw", "false")
        notifyActivityManager(adbPath, deviceSerial)
        return exit == 0
    }

    private fun notifyActivityManager(adbPath: String, deviceSerial: String?) {
        runAdb(adbPath, deviceSerial, "shell", "service", "call", "activity", "1599295570")
    }

    // ── Screenshot ────────────────────────────────────────────────────────────────────

    /**
     * Captures a raw PNG screenshot via `adb exec-out screencap -p`.
     * Uses exec-out (not shell) to avoid CR/LF corruption of binary data on Windows adb builds.
     */
    fun takeScreenshot(adbPath: String, deviceSerial: String?): ByteArray? = try {
        val cmd = buildAdbCommand(adbPath, deviceSerial, "exec-out", "screencap", "-p")
        val process = ProcessBuilder(cmd).redirectErrorStream(false).start()
        val bytes = process.inputStream.readBytes()
        process.waitFor()
        if (bytes.size < 8) null else bytes
    } catch (ex: Exception) {
        null
    }

    // ── Pixel analysis ────────────────────────────────────────────────────────────────

    /**
     * Analyzes overdraw pixel tiers in a screenshot captured while HWUI overdraw overlay was active.
     *
     * Uses per-channel tolerance of ±30 to handle JPEG re-encoding and display color profile
     * variance. After bucketing, computes a confidence score: if the overwhelming majority of
     * pixels fell into "true color" (none bucket) despite overdraw visualization being active,
     * the color matching may be unreliable on this device — the confidence value surfaces that
     * in the report rather than silently returning a misleadingly good score.
     */
    fun analyzeScreenshot(pngBytes: ByteArray): OverdrawAnalysis? {
        val image: BufferedImage = try {
            ImageIO.read(ByteArrayInputStream(pngBytes)) ?: return null
        } catch (ex: Exception) {
            return null
        }

        val width = image.width
        val height = image.height
        val total = width * height
        if (total == 0) return null

        var none = 0; var blue = 0; var green = 0; var lightRed = 0; var darkRed = 0

        for (y in 0 until height) {
            for (x in 0 until width) {
                val rgb = image.getRGB(x, y)
                val r = (rgb shr 16) and 0xFF
                val g = (rgb shr 8)  and 0xFF
                val b =  rgb         and 0xFF
                when {
                    isOverdrawDarkRed(r, g, b)  -> darkRed++
                    isOverdrawLightRed(r, g, b) -> lightRed++
                    isOverdrawGreen(r, g, b)    -> green++
                    isOverdrawBlue(r, g, b)     -> blue++
                    else                         -> none++
                }
            }
        }

        val score = (blue * 1.0 + green * 2.0 + lightRed * 3.0 + darkRed * 4.0) / total

        // Confidence: if >95% of pixels are "none" and overdraw was supposedly active, the color
        // matching likely failed (unsupported display pipeline, extreme color profile, etc.).
        val classifiedRatio = (blue + green + lightRed + darkRed).toDouble() / total
        val confidence = when {
            classifiedRatio > 0.15 -> 1.0          // healthy spread of overdraw colors detected
            classifiedRatio > 0.05 -> 0.7           // some colors detected but sparse
            else                   -> 0.3           // almost nothing matched — low confidence
        }

        return OverdrawAnalysis(
            totalPixels = total,
            nonePixels = none,
            bluePixels = blue,
            greenPixels = green,
            lightRedPixels = lightRed,
            darkRedPixels = darkRed,
            weightedScore = score,
            screenshotPngBytes = pngBytes,
            pixelConfidence = confidence
        )
    }

    // ── HWUI layer analysis via gfxinfo ───────────────────────────────────────────────

    /**
     * Runs `adb shell dumpsys gfxinfo <packageName> framestats` and parses the layer section.
     *
     * gfxinfo output includes a "Layers" section listing every HWUI render node and its
     * hardware-layer status. This gives us actual layer depth data independent of pixel colors,
     * making it a reliable second signal for overdraw root-cause analysis.
     *
     * Returns null if gfxinfo is unavailable or the package is not running.
     */
    fun analyzeGfxLayers(adbPath: String, deviceSerial: String?, packageName: String): GfxLayerAnalysis? {
        val raw = try {
            val cmd = buildAdbCommand(adbPath, deviceSerial, "shell", "dumpsys", "gfxinfo", packageName)
            val process = ProcessBuilder(cmd).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().readText()
            process.waitFor()
            output
        } catch (ex: Exception) {
            return null
        }

        if (raw.isBlank() || raw.contains("No process found")) return null

        val layers = parseLayerSection(raw)

        val hardwareCount = layers.count { it.isHardwareLayer }
        val dirtyCount    = layers.count { it.isDirty }
        val maxDepth      = layers.maxOfOrNull { it.depth } ?: 0

        return GfxLayerAnalysis(
            packageName   = packageName,
            totalLayers   = layers.size,
            hardwareLayers = hardwareCount,
            dirtyLayers   = dirtyCount,
            maxDepth      = maxDepth,
            layers        = layers,
            rawOutput     = raw.take(4000)  // cap raw output embedded in report
        )
    }

    /**
     * Parses the layer listing from dumpsys gfxinfo output.
     *
     * Example output lines:
     *   View Hierarchy:
     *     com.example/com.example.MainActivity/0 (hardware layer)
     *       DecorView (dirty)
     *         LinearLayout
     *           ...
     *
     * Indentation depth (2 spaces per level) approximates nesting depth.
     */
    private fun parseLayerSection(raw: String): List<LayerRecord> {
        val layers = mutableListOf<LayerRecord>()
        var inViewHierarchy = false

        for (line in raw.lines()) {
            when {
                line.trimStart().startsWith("View Hierarchy:") -> {
                    inViewHierarchy = true
                    continue
                }
                inViewHierarchy && line.isBlank() -> {
                    inViewHierarchy = false
                    continue
                }
                inViewHierarchy -> {
                    val trimmed = line.trimStart()
                    if (trimmed.isEmpty()) continue

                    val leadingSpaces = line.length - trimmed.length
                    val depth = leadingSpaces / 2

                    val isHardware = trimmed.contains("hardware layer", ignoreCase = true)
                    val isDirty    = trimmed.contains("(dirty)", ignoreCase = true)

                    // Strip annotation suffixes for a clean layer name
                    val name = trimmed
                        .replace(Regex("\\s*\\(hardware layer\\)", RegexOption.IGNORE_CASE), "")
                        .replace(Regex("\\s*\\(dirty\\)", RegexOption.IGNORE_CASE), "")
                        .trim()

                    if (name.isNotEmpty()) {
                        layers += LayerRecord(
                            name = name,
                            depth = depth,
                            isHardwareLayer = isHardware,
                            isDirty = isDirty
                        )
                    }
                }
            }
        }

        return layers
    }

    /**
     * Detects the foreground package name from `adb shell dumpsys window windows`.
     * Returns null if detection fails — caller should prompt user to provide it.
     */
    fun detectForegroundPackage(adbPath: String, deviceSerial: String?): String? {
        val output = try {
            val cmd = buildAdbCommand(adbPath, deviceSerial,
                "shell", "dumpsys", "window", "windows")
            val process = ProcessBuilder(cmd).redirectErrorStream(true).start()
            val text = process.inputStream.bufferedReader().readText()
            process.waitFor()
            text
        } catch (ex: Exception) {
            return null
        }

        // "mCurrentFocus=Window{... com.example.app/com.example.app.MainActivity}"
        val focusRegex = Regex("mCurrentFocus=Window\\{[^}]*\\s+(\\S+)/")
        val match = focusRegex.find(output)
        return match?.groupValues?.get(1)
    }

    // ── Overdraw color matchers ───────────────────────────────────────────────────────
    // Fixed overdraw tier colors baked into HWUI renderer (frameworks/base/libs/hwui).
    // Dark red check must come before light red since both have high R — order matters.

    private const val T = 30  // per-channel tolerance

    private fun isOverdrawBlue(r: Int, g: Int, b: Int)     = r < T && g < T && b > (204 - T)
    private fun isOverdrawGreen(r: Int, g: Int, b: Int)    = r < T && g > (204 - T) && b < T
    private fun isOverdrawLightRed(r: Int, g: Int, b: Int) = r in (150 - T)..(200 + T) && g < T && b < T
    private fun isOverdrawDarkRed(r: Int, g: Int, b: Int)  = r > (200 + T) && g < T && b < T

    // ── ADB helpers ───────────────────────────────────────────────────────────────────

    private fun runAdb(adbPath: String, deviceSerial: String?, vararg args: String): Int = try {
        ProcessBuilder(buildAdbCommand(adbPath, deviceSerial, *args))
            .redirectErrorStream(true).start().waitFor()
    } catch (ex: Exception) { -1 }

    private fun buildAdbCommand(adbPath: String, deviceSerial: String?, vararg args: String): List<String> =
        buildList {
            add(adbPath)
            if (deviceSerial != null) { add("-s"); add(deviceSerial) }
            addAll(args)
        }
}
