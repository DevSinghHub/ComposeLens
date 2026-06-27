package com.perfcompanion.instrumentation

import com.intellij.openapi.components.Service
import com.intellij.openapi.vfs.VirtualFile
import com.perfcompanion.model.PerformanceReport
import com.perfcompanion.instrumentation.OverdrawScreenCapture

/**
 * Session-scoped state bridging Inject, Start/Stop Capture, Revert, and Overdraw Capture.
 *
 * Inject flow:
 *   1. Auto-stash all dirty changes in every touched repo (stash ref saved here)
 *   2. Write SideEffect logs into source files
 *   3. Generate recompositionLogs.patch from the diff (patch path saved here)
 *
 * Revert flow:
 *   1. git apply --reverse recompositionLogs.patch  → removes our log lines cleanly
 *   2. git stash pop  → restores the user's original changes
 *   3. Delete the patch file
 */
@Service(Service.Level.PROJECT)
class InstrumentationStateService {

    data class InstrumentedFunction(
        val name: String,
        val logTag: String,
        val filePath: String,
        val lineNumber: Int
    )

    /**
     * One entry per git repo touched during injection, carrying everything needed to
     * cleanly undo the stash+patch flow on revert.
     */
    data class RepoGitState(
        val repoRoot: String,
        val stashRef: String?,      // null if repo was clean at inject time (nothing to pop)
        val patchPath: String       // absolute path to recompositionLogs.patch for this repo
    )

    data class OverdrawCaptureReport(
        val composableName: String,
        val pixelAnalysis: OverdrawScreenCapture.OverdrawAnalysis,
        val layerAnalysis: OverdrawScreenCapture.GfxLayerAnalysis?,
        val staticFindings: List<com.perfcompanion.model.Finding>,
        val staticReport: PerformanceReport?,
        val deviceSerial: String?,
        val packageName: String,
        val capturedAt: java.time.LocalDateTime = java.time.LocalDateTime.now()
    )

    private var snapshots: Map<VirtualFile, String> = emptyMap()
    private var instrumented: List<InstrumentedFunction> = emptyList()
    private var staticReport: PerformanceReport? = null
    private var repoGitStates: List<RepoGitState> = emptyList()
    private var capturedCounts: Map<String, Int> = emptyMap()
    private var overdrawCaptureReports: MutableList<OverdrawCaptureReport> = mutableListOf()

    var captureAdbPath: String? = null
        private set
    var captureDeviceSerial: String? = null
        private set

    val isInstrumented: Boolean get() = snapshots.isNotEmpty()
    val isCapturing: Boolean get() = captureAdbPath != null

    fun record(snapshots: Map<VirtualFile, String>, instrumented: List<InstrumentedFunction>) {
        this.snapshots = snapshots
        this.instrumented = instrumented
    }

    fun recordStaticReport(report: PerformanceReport) { staticReport = report }
    fun recordGitState(states: List<RepoGitState>)    { repoGitStates = states }
    fun recordCounts(counts: Map<String, Int>)         { capturedCounts = counts }

    fun recordOverdrawCaptureReport(report: OverdrawCaptureReport) {
        overdrawCaptureReports.add(report)
    }

    fun currentSnapshots(): Map<VirtualFile, String>       = snapshots
    fun currentInstrumented(): List<InstrumentedFunction>  = instrumented
    fun currentStaticReport(): PerformanceReport?          = staticReport
    fun currentGitStates(): List<RepoGitState>             = repoGitStates
    fun currentCounts(): Map<String, Int>                  = capturedCounts
    fun currentOverdrawCaptureReports(): List<OverdrawCaptureReport> = overdrawCaptureReports.toList()

    fun markCaptureStarted(adbPath: String, deviceSerial: String?) {
        captureAdbPath = adbPath
        captureDeviceSerial = deviceSerial
    }

    fun clearCapture() {
        captureAdbPath = null
        captureDeviceSerial = null
    }

    fun clear() {
        snapshots = emptyMap()
        instrumented = emptyList()
        staticReport = null
        repoGitStates = emptyList()
        capturedCounts = emptyMap()
        overdrawCaptureReports = mutableListOf()
        clearCapture()
    }
}
