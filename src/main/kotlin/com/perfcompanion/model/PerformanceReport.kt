package com.perfcompanion.model

data class PerformanceReport(
    val rootComposable: String,
    val composablesScanned: List<String>,
    val findings: List<Finding>,
    val riskScores: List<ComposableRiskScore>,
    val wasTruncated: Boolean = false
) {
    val highCount: Int get() = findings.count { it.severity == Severity.HIGH }
    val mediumCount: Int get() = findings.count { it.severity == Severity.MEDIUM }
    val lowCount: Int get() = findings.count { it.severity == Severity.LOW }
}
