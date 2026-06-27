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
import com.perfcompanion.instrumentation.AdbLocator
import com.perfcompanion.instrumentation.InstrumentationStateService
import com.perfcompanion.instrumentation.LogcatCapture
import com.perfcompanion.instrumentation.OverdrawScreenCapture
import com.perfcompanion.model.Finding
import com.perfcompanion.model.PerformanceReport
import com.perfcompanion.report.OverdrawScreenshotReportGenerator
import org.jetbrains.kotlin.psi.KtNamedFunction
import java.io.File
import java.nio.file.Files
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * Combined overdraw capture action — one click does everything:
 *
 *   1. Reads the @Composable at the caret and runs a fresh static overdraw analysis
 *      on its full call tree (same checks as Analyze Overdraw Risks).
 *   2. Detects connected device; detects the foreground app package automatically.
 *   3. Prompts the user: "Navigate to the screen that shows <composable name>, then click OK."
 *      This makes it explicit that the screenshot must match what was analyzed. If the user
 *      screenshots a different screen, the mismatch is on them — the report will say so.
 *   4. Enables GPU overdraw visualization:
 *        adb shell setprop debug.hwui.overdraw show
 *        adb shell service call activity 1599295570
 *   5. Takes a screenshot and immediately disables overdraw:
 *        adb shell setprop debug.hwui.overdraw false
 *        adb shell service call activity 1599295570
 *   6. Runs `dumpsys gfxinfo <package>` to get real HWUI layer data (layer count, depth,
 *      hardware layer usage, dirty layer ratio) — independent of screenshot color matching.
 *   7. Generates a combined report: pixel tier analysis + layer depth analysis +
 *      correlated static findings, all in one Markdown document.
 *
 * The device is ALWAYS restored even if any step fails.
 */
class CaptureOverdrawScreenshotAction : AnAction() {

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return

        // ── Step 1: require a composable at the caret ────────────────────────────────
        val editor  = e.getData(CommonDataKeys.EDITOR)
        val psiFile = e.getData(CommonDataKeys.PSI_FILE)

        val composableFn: KtNamedFunction? = if (editor != null && psiFile != null) {
            val element = psiFile.findElementAt(editor.caretModel.offset)
            val fn = PsiTreeUtil.getParentOfType(element, KtNamedFunction::class.java)
            fn?.takeIf { f ->
                f.annotationEntries.any { it.shortName?.asString() == "Composable" }
            }
        } else null

        if (composableFn == null) {
            Messages.showWarningDialog(
                project,
                "Place your caret inside a @Composable function before running this action.\n\n" +
                    "The action needs a composable to run static overdraw analysis against,\n" +
                    "so it can correlate the screenshot results with your code.",
                "No composable selected"
            )
            return
        }

        val composableName = composableFn.name ?: "unknown"

        val adbPath = AdbLocator.find()
        if (adbPath == null) {
            Messages.showErrorDialog(
                project,
                "Couldn't find adb. Set ANDROID_HOME or ANDROID_SDK_ROOT, or put adb on your PATH.",
                "adb not found"
            )
            return
        }

        ProgressManager.getInstance().run(object : Task.Backgroundable(
            project, "Capturing overdraw for $composableName", false
        ) {
            override fun run(indicator: ProgressIndicator) {

                // ── Step 2: static analysis on the composable's full call tree ────────
                indicator.text = "Running static overdraw analysis on $composableName"
                val staticReport: PerformanceReport? = runStaticAnalysis(project, composableFn)
                val overdrawFindings: List<Finding> = staticReport
                    ?.findings
                    ?.filter { it.checkId.startsWith("OVERDRAW") }
                    ?: emptyList()

                // ── Step 3: detect device ────────────────────────────────────────────
                indicator.text = "Detecting connected devices"
                val devices = LogcatCapture.listDevices(adbPath)
                if (devices.isEmpty()) {
                    ApplicationManager.getApplication().invokeLater {
                        Messages.showErrorDialog(
                            project,
                            "No device or emulator found via 'adb devices'.\n\nConnect a device or start an emulator and try again.",
                            "No device found"
                        )
                    }
                    return
                }

                val deviceSerial: String? = if (devices.size == 1) {
                    devices.first()
                } else {
                    var chosen: String? = null
                    ApplicationManager.getApplication().invokeAndWait {
                        chosen = Messages.showInputDialog(
                            project,
                            "Multiple devices found:\n${devices.joinToString("\n") { "  • $it" }}\n\nSerial to capture from:",
                            "Choose device",
                            null,
                            devices.first(),
                            null
                        )
                    }
                    chosen ?: return
                }

                // ── Step 4: detect foreground package ────────────────────────────────
                indicator.text = "Detecting foreground app package"
                val detectedPackage = OverdrawScreenCapture.detectForegroundPackage(adbPath, deviceSerial)

                var packageName: String? = detectedPackage
                if (packageName == null) {
                    // Auto-detection failed — ask the user
                    ApplicationManager.getApplication().invokeAndWait {
                        packageName = Messages.showInputDialog(
                            project,
                            "Could not auto-detect the foreground app package.\n\n" +
                                "Enter your app's package name (e.g. com.example.myapp):",
                            "App package name",
                            null,
                            "",
                            null
                        )
                    }
                    if (packageName.isNullOrBlank()) return
                }

                // ── Step 5: prompt user to navigate to the right screen ───────────────
                // This is the explicit hand-off: we tell the user exactly which composable
                // was analyzed and ask them to navigate there. If they screenshot something
                // else, the report will flag the mismatch explicitly.
                var userConfirmed = false
                ApplicationManager.getApplication().invokeAndWait {
                    val choice = Messages.showOkCancelDialog(
                        project,
                        "Static analysis is complete for:\n\n" +
                            "  @Composable  $composableName\n\n" +
                            "Now navigate to the screen in your app that shows '$composableName',\n" +
                            "then click OK to capture the screenshot.\n\n" +
                            "⚠️  The screenshot must show the same screen as the composable you\n" +
                            "    analyzed. If you screenshot a different screen, the static findings\n" +
                            "    in the report will not correspond to what is on screen.",
                        "Navigate to your screen",
                        "Capture now",
                        "Cancel",
                        Messages.getInformationIcon()
                    )
                    userConfirmed = (choice == Messages.OK)
                }
                if (!userConfirmed) return

                // ── Step 6: enable overdraw ──────────────────────────────────────────
                indicator.text = "Enabling GPU overdraw visualization on ${deviceSerial ?: "device"}"
                val enableOk = OverdrawScreenCapture.enableOverdrawVisualization(adbPath, deviceSerial)
                if (!enableOk) {
                    ApplicationManager.getApplication().invokeLater {
                        Messages.showErrorDialog(
                            project,
                            "Failed to enable overdraw visualization on ${deviceSerial ?: "device"}.\n\n" +
                                "Check that the device is connected and Developer Options are enabled.",
                            "Enable failed"
                        )
                    }
                    return
                }

                // ── Step 7: screenshot ────────────────────────────────────────────────
                indicator.text = "Taking screenshot from ${deviceSerial ?: "device"}"
                val pngBytes = OverdrawScreenCapture.takeScreenshot(adbPath, deviceSerial)

                // ── Step 8: ALWAYS disable overdraw immediately ───────────────────────
                indicator.text = "Disabling overdraw visualization"
                val disableOk = OverdrawScreenCapture.disableOverdrawVisualization(adbPath, deviceSerial)

                if (pngBytes == null) {
                    ApplicationManager.getApplication().invokeLater {
                        Messages.showErrorDialog(
                            project,
                            "Screenshot failed — adb screencap returned no data.\n\n" +
                                "Check the device is still connected and unlocked.\n" +
                                (if (!disableOk) "⚠️ Could not disable overdraw visualization — " +
                                    "run manually: adb shell setprop debug.hwui.overdraw false" else ""),
                            "Screenshot failed"
                        )
                    }
                    return
                }

                // ── Step 9: analyze screenshot pixels ────────────────────────────────
                indicator.text = "Analyzing overdraw pixel distribution"
                val pixelAnalysis = OverdrawScreenCapture.analyzeScreenshot(pngBytes)
                if (pixelAnalysis == null) {
                    ApplicationManager.getApplication().invokeLater {
                        Messages.showErrorDialog(
                            project,
                            "Could not decode the screenshot — the PNG data may be corrupted.\n\n" +
                                (if (!disableOk) "⚠️ Could not disable overdraw visualization — " +
                                    "run manually: adb shell setprop debug.hwui.overdraw false" else ""),
                            "Screenshot decode failed"
                        )
                    }
                    return
                }

                // ── Step 10: gfxinfo layer analysis ──────────────────────────────────
                indicator.text = "Fetching HWUI layer data for ${packageName!!}"
                val layerAnalysis = OverdrawScreenCapture.analyzeGfxLayers(
                    adbPath, deviceSerial, packageName!!
                )

                // Save screenshot to temp file for embedding in report
                val screenshotFile: File? = try {
                    val tmp = Files.createTempFile("overdraw-screenshot-", ".png").toFile()
                    tmp.writeBytes(pngBytes)
                    tmp.deleteOnExit()
                    tmp
                } catch (ex: Exception) { null }

                // ── Step 11: generate report ──────────────────────────────────────────
                indicator.text = "Generating report"
                val markdown = OverdrawScreenshotReportGenerator.generate(
                    composableName   = composableName,
                    pixelAnalysis    = pixelAnalysis,
                    layerAnalysis    = layerAnalysis,
                    screenshotFile   = screenshotFile,
                    staticFindings   = overdrawFindings,
                    staticReport     = staticReport,
                    deviceSerial     = deviceSerial,
                    packageName      = packageName!!
                )

                // ── Step 12: persist capture so Generate PDF Report includes it ────────
                // This appends to the session — multiple captures from different composables
                // all get included when the user clicks "Generate PR Report (HTML/PDF)".
                project.service<InstrumentationStateService>().recordOverdrawCaptureReport(
                    InstrumentationStateService.OverdrawCaptureReport(
                        composableName = composableName,
                        pixelAnalysis  = pixelAnalysis,
                        layerAnalysis  = layerAnalysis,
                        staticFindings = overdrawFindings,
                        staticReport   = staticReport,
                        deviceSerial   = deviceSerial,
                        packageName    = packageName!!
                    )
                )

                val timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
                ApplicationManager.getApplication().invokeLater {
                    val file = LightVirtualFile(
                        "overdraw-$composableName-$timestamp.md", markdown
                    )
                    FileEditorManager.getInstance(project).openFile(file, true)

                    if (!disableOk) {
                        Messages.showWarningDialog(
                            project,
                            "Report opened, but overdraw visualization could not be disabled automatically.\n\n" +
                                "Run manually: adb shell setprop debug.hwui.overdraw false",
                            "Manual cleanup needed"
                        )
                    }
                }
            }
        })
    }

    /**
     * Runs a fresh static overdraw analysis on [composableFn] and its full reachable call tree.
     * Must be called from a background thread — schedules the PSI read action internally.
     * Returns null if the read action fails or is cancelled.
     */
    private fun runStaticAnalysis(project: Project, composableFn: KtNamedFunction): PerformanceReport? {
        var report: PerformanceReport? = null
        ApplicationManager.getApplication().runReadAction {
            val analyzer = ComposablePerfAnalyzer()
            val reachable = analyzer.findReachableComposables(composableFn, project)
            report = analyzer.buildReport(composableFn.name ?: "unknown", reachable)
        }
        return report
    }
}
