package com.perfcompanion.actions

import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.service
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.perfcompanion.instrumentation.AdbLocator
import com.perfcompanion.instrumentation.CapturePreferences
import com.perfcompanion.instrumentation.GradleRunner
import com.perfcompanion.instrumentation.InstrumentationStateService
import com.perfcompanion.instrumentation.LogcatCapture
import java.io.File

class StartPerformanceCaptureAction : AnAction() {

    private enum class RunMode { MANUAL, GRADLE }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val state = project.service<InstrumentationStateService>()

        if (state.isCapturing) {
            Messages.showWarningDialog(
                project,
                "A capture is already in progress. Run 'Stop Capture & Show Report' to end it first.",
                "Capture already active"
            )
            return
        }

        if (!state.isInstrumented) {
            val proceed = Messages.showYesNoDialog(
                project,
                "No instrumentation is active in this session. You can still capture if you " +
                    "injected counters manually or the build already has them.\n\nContinue anyway?",
                "No instrumentation found",
                Messages.getQuestionIcon()
            )
            if (proceed != Messages.YES) return
        }

        // Ask the user how they want to run the app
        val choice = Messages.showDialog(
            project,
            "How do you want to run the app?\n\n" +
                "• Run Manually — the plugin clears logcat and waits; you build and install your\n" +
                "  app yourself. Use this when your project has a custom flavor, CI config, or\n" +
                "  you just prefer to run from Android Studio's Run button.\n\n" +
                "• Use Gradle Task — the plugin runs a Gradle install task for you (e.g.\n" +
                "  installDebug, installIptvDebug), then clears logcat automatically.",
            "Start Performance Capture",
            arrayOf("Run Manually", "Use Gradle Task", "Cancel"),
            0,
            Messages.getQuestionIcon()
        )

        val runMode = when (choice) {
            0 -> RunMode.MANUAL
            1 -> RunMode.GRADLE
            else -> return
        }

        val adbPath = AdbLocator.find()
        if (adbPath == null) {
            Messages.showErrorDialog(
                project,
                "Couldn't find adb. Set ANDROID_HOME or ANDROID_SDK_ROOT, or put adb on your PATH.",
                "adb not found"
            )
            return
        }

        if (runMode == RunMode.GRADLE) {
            startWithGradle(project, state, adbPath)
        } else {
            startManual(project, state, adbPath)
        }
    }

    // ── Manual path ─────────────────────────────────────────────────────────────────

    private fun startManual(project: Project, state: InstrumentationStateService, adbPath: String) {
        ProgressManager.getInstance().run(object : Task.Backgroundable(project, "Starting capture", false) {
            override fun run(indicator: ProgressIndicator) {
                val deviceSerial = pickDevice(project, adbPath) ?: return
                indicator.text = "Clearing logcat on $deviceSerial"
                LogcatCapture.clear(adbPath, deviceSerial)
                state.markCaptureStarted(adbPath, deviceSerial)

                ApplicationManager.getApplication().invokeLater {
                    Messages.showInfoMessage(
                        project,
                        "✅ Logcat cleared on $deviceSerial.\n\n" +
                            "Now:\n" +
                            "  1. Build and run your app yourself\n" +
                            "  2. Perform the journey you want to measure\n" +
                            "  3. Come back and click 'Stop Capture & Show Report'\n\n" +
                            "The plugin injects println(...) — works on debug, profile, and\n" +
                            "release builds. ProGuard/R8 never strips println.",
                        "Capture started — run your app now"
                    )
                }
            }
        })
    }

    // ── Gradle path ──────────────────────────────────────────────────────────────────

    private fun startWithGradle(project: Project, state: InstrumentationStateService, adbPath: String) {
        val basePath = project.basePath?.let(::File)
        if (basePath == null) {
            Messages.showErrorDialog(project, "Could not determine project root.", "Error")
            return
        }

        val defaultTask = CapturePreferences.installTask(project) ?: "installDebug"
        val task = Messages.showInputDialog(
            project,
            "Gradle install task to run:\n(e.g. installDebug, installIptvDebug — this is remembered per project)",
            "Gradle task",
            null,
            defaultTask,
            null
        ) ?: return
        CapturePreferences.setInstallTask(project, task)

        ProgressManager.getInstance().run(object : Task.Backgroundable(project, "Building and installing", true) {
            override fun run(indicator: ProgressIndicator) {
                indicator.text = "Running ./gradlew $task"
                val result = GradleRunner.runTask(basePath, task)
                if (!result.success) {
                    ApplicationManager.getApplication().invokeLater {
                        Messages.showErrorDialog(
                            project,
                            "Build/install failed:\n\n${result.output.takeLast(2000)}",
                            "Gradle task failed"
                        )
                    }
                    return
                }

                val deviceSerial = pickDevice(project, adbPath) ?: return
                indicator.text = "Clearing logcat on $deviceSerial"
                LogcatCapture.clear(adbPath, deviceSerial)
                state.markCaptureStarted(adbPath, deviceSerial)

                ApplicationManager.getApplication().invokeLater {
                    Messages.showInfoMessage(
                        project,
                        "✅ Installed and logcat cleared on $deviceSerial.\n\n" +
                            "Now:\n" +
                            "  1. Open the app on your device\n" +
                            "  2. Perform the journey you want to measure\n" +
                            "  3. Click 'Stop Capture & Show Report'",
                        "Capture started — perform your journey now"
                    )
                }
            }
        })
    }

    // ── Shared helpers ───────────────────────────────────────────────────────────────

    /**
     * Lists connected devices and asks the user to pick one if there are multiple.
     * Returns null (and shows an error) if no device is found.
     */
    private fun pickDevice(project: Project, adbPath: String): String? {
        val devices = LogcatCapture.listDevices(adbPath)
        if (devices.isEmpty()) {
            ApplicationManager.getApplication().invokeLater {
                Messages.showErrorDialog(
                    project,
                    "No device or emulator found via 'adb devices'.\n\nConnect a device or start an emulator and try again.",
                    "No device found"
                )
            }
            return null
        }
        if (devices.size == 1) return devices.first()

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
        return chosen
    }
}
