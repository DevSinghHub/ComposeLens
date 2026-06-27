package com.perfcompanion.model

/**
 * A single performance issue detected by a [com.perfcompanion.checks.PerfCheck].
 */
data class Finding(
    val checkId: String,
    val severity: Severity,
    val functionName: String,
    val filePath: String,
    val lineNumber: Int,
    val message: String,
    val suggestion: String
)
