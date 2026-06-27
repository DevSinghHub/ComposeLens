package com.perfcompanion.actions

import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.VirtualFileManager
import com.perfcompanion.instrumentation.InstrumentationStateService
import java.io.File

class RevertInstrumentationAction : AnAction() {

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val state   = project.service<InstrumentationStateService>()

        if (!state.isInstrumented) {
            Messages.showInfoMessage(
                project,
                "Nothing to revert — no active instrumentation in this session.",
                "Compose Perf Companion"
            )
            return
        }

        val repoGitStates = state.currentGitStates()
        val snapshots     = state.currentSnapshots()
        val fdm           = FileDocumentManager.getInstance()
        val statusLines   = mutableListOf<String>()

        for (rs in repoGitStates) {
            val repoDir   = File(rs.repoRoot)
            val patchFile = File(rs.patchPath)
            val repoName  = repoDir.name

            // ── Step 1: reverse-apply our patch to remove the SideEffect logs ─────────
            // `git apply --reverse` removes exactly what we added — no snapshot gymnastics,
            // no index confusion, works across all repos including composite SDK repos.
            var patchReversed = false
            if (patchFile.exists() && patchFile.length() > 0) {
                val reverseExit = git(repoDir, "apply", "--reverse", patchFile.absolutePath)
                if (reverseExit == 0) {
                    patchReversed = true
                } else {
                    // Patch didn't apply cleanly (user may have edited the instrumented files).
                    // Fall back to in-memory snapshot restore for files in this repo.
                    WriteCommandAction.runWriteCommandAction(project) {
                        for ((vf, originalText) in snapshots) {
                            if (vf.path.startsWith(rs.repoRoot)) {
                                fdm.getDocument(vf)?.setText(originalText)
                            }
                        }
                    }
                    fdm.saveAllDocuments()
                    statusLines += "⚠ $repoName: patch reverse failed (file was edited?) — " +
                        "restored from in-memory snapshot instead. Check for leftover log lines."
                }
            } else {
                // No patch file (repo had no changes from our logs — e.g. all files were
                // already at their correct state). Nothing to reverse.
                patchReversed = true
            }

            // ── Step 2: pop the stash to restore the user's original changes ──────────
            // Only pop if a stash was saved for this repo at inject time.
            if (rs.stashRef != null) {
                val popExit = git(repoDir, "stash", "pop")
                val popOk   = popExit == 0
                statusLines += if (patchReversed && popOk)
                    "✓ $repoName: logs removed · your stash (${rs.stashRef}) restored"
                else if (patchReversed && !popOk)
                    "⚠ $repoName: logs removed · stash pop failed — run `git stash pop` manually in $repoName"
                else
                    "⚠ $repoName: used snapshot fallback · stash pop ${if (popOk) "restored your changes" else "failed — run `git stash pop` manually"}"
            } else {
                statusLines += if (patchReversed)
                    "✓ $repoName: logs removed (repo was clean at inject time, nothing to pop)"
                else
                    "⚠ $repoName: used snapshot fallback (repo was clean at inject time)"
            }

            // ── Step 3: delete the patch file ────────────────────────────────────────
            patchFile.delete()
        }

        state.clear()

        // Refresh the VFS so the IDE reflects the restored files immediately
        VirtualFileManager.getInstance().asyncRefresh(null)

        val message = "Revert complete.\n\n" + statusLines.joinToString("\n")
        Messages.showInfoMessage(project, message, "Compose Perf Companion")
    }

    private fun git(workDir: File, vararg args: String): Int = try {
        ProcessBuilder("git", *args).directory(workDir).redirectErrorStream(true).start().waitFor()
    } catch (_: Exception) { -1 }
}
