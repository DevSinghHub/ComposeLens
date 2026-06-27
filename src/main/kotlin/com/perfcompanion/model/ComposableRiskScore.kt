package com.perfcompanion.model

enum class RiskTier(val label: String) {
    HIGH("High"),
    MEDIUM("Medium"),
    LOW("Low"),
    MINIMAL("Minimal")
}

/**
 * A heuristic, not a measurement. Derived entirely from this composable's own static findings,
 * weighted by severity. This is a proxy for "worth checking first" — it cannot tell you how
 * many times something actually recomposes. Only a real device run (Inject + Capture) produces
 * an actual count.
 */
data class ComposableRiskScore(
    val composableName: String,
    val filePath: String,
    val lineNumber: Int,
    val score: Int,
    val tier: RiskTier,
    val findingCount: Int
)
