package com.perfcompanion.instrumentation

import java.io.File

/**
 * Checks the git state of a working tree before and after instrumentation.
 *
 * "Clean" means no uncommitted changes to TRACKED files — untracked files are ignored.
 * Instrumentation only ever modifies files that already exist and are already tracked, so
 * an untracked file (build output, scratch file, etc.) can't interfere and shouldn't block.
 */
object GitSafetyGuard {

    data class GitCheckResult(val isGitRepo: Boolean, val isClean: Boolean, val message: String)

    fun checkWorkingTree(projectDir: File): GitCheckResult {
        if (!File(projectDir, ".git").exists()) {
            return GitCheckResult(
                isGitRepo = false,
                isClean = false,
                message = "No .git directory found at ${projectDir.path}. Instrumentation requires git " +
                    "so changes can be verified and safely reverted."
            )
        }
        if (isClean(projectDir)) {
            return GitCheckResult(isGitRepo = true, isClean = true, message = "Working tree is clean.")
        }
        return GitCheckResult(
            isGitRepo = true, isClean = false,
            message = "Tracked files have uncommitted changes. Commit or stash them first — " +
                "instrumentation needs a clean baseline so a revert can be verified against it. " +
                "(Untracked files are fine and don't block this.)"
        )
    }

    /**
     * Returns true if there are no uncommitted changes to files git already tracks.
     * Returns false on error (git not found, not a repo, etc.) — callers should check
     * [checkWorkingTree] first to distinguish "dirty" from "not a git repo".
     */
    fun isClean(projectDir: File): Boolean {
        // Guard: don't call git diff on a directory that isn't a git repo — git will walk up
        // the filesystem looking for a .git ancestor and may find one we didn't intend.
        if (!File(projectDir, ".git").exists()) return false

        val unstaged = runGit(projectDir, "diff", "--name-only") ?: return false
        val staged = runGit(projectDir, "diff", "--cached", "--name-only") ?: return false
        return unstaged.isBlank() && staged.isBlank()
    }

    /**
     * Runs a git command and returns stdout on success (exit 0), or null on failure.
     * stderr is merged into stdout so failures aren't silently discarded.
     */
    private fun runGit(workDir: File, vararg args: String): String? = try {
        val process = ProcessBuilder("git", *args)
            .directory(workDir)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().readText()
        val exitCode = process.waitFor()
        if (exitCode == 0) output else null
    } catch (ex: Exception) {
        null
    }
}
