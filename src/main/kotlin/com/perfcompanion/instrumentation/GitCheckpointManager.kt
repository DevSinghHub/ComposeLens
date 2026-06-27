package com.perfcompanion.instrumentation

import java.io.File

/**
 * Utility for locating git repository roots.
 *
 * The inject/revert cycle now uses a stash + patch approach:
 *   Inject  → git stash (user changes) → write logs → git diff > recompositionLogs.patch
 *   Revert  → git apply --reverse recompositionLogs.patch → git stash pop
 *
 * This file is kept for [findGitRoot], which is used during inject to discover every
 * distinct git repo touched by the composable scan (covers composite builds where
 * iptv-home and airtel-unified-sdk are separate .git trees).
 */
object GitCheckpointManager {

    /**
     * Walks up from [file] until it finds a directory containing a `.git` folder.
     * Returns that directory as a canonical [File], or null if none is found.
     *
     * All repo identity comparisons use canonicalPath to avoid false mismatches from
     * symlinks, relative paths, or trailing slashes.
     */
    fun findGitRoot(file: File): File? {
        var current: File? = if (file.isFile) file.parentFile else file
        while (current != null) {
            if (File(current, ".git").exists()) return current.canonicalFile
            current = current.parentFile
        }
        return null
    }
}
