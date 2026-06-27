package com.perfcompanion.analysis

import com.perfcompanion.model.ComposableRiskScore
import com.perfcompanion.model.Finding
import com.perfcompanion.model.RiskTier
import com.perfcompanion.model.Severity
import com.perfcompanion.util.lineNumber
import org.jetbrains.kotlin.psi.KtNamedFunction

/**
 * Turns this composable's own static findings into a single risk score, so a call tree can be
 * ranked by "worth checking first" without running the app. Deliberately scoped to ONE
 * KtNamedFunction's findings at a time (passed in directly from the same loop that produced
 * them) rather than grouping a flat findings list by function name afterward — two distinct
 * composables can share a name (e.g. overloads), and name-based grouping would silently merge
 * their scores.
 */
object RecompositionRiskScorer {

    private const val HIGH_WEIGHT = 3
    private const val MEDIUM_WEIGHT = 1

    // LOW severity findings score the same as MEDIUM for now — no current check produces LOW,
    // but the weight is defined so new checks don't silently score 0.
    private const val LOW_WEIGHT = 1

    fun scoreOne(function: KtNamedFunction, findings: List<Finding>): ComposableRiskScore {
        val weighted = findings.sumOf { weightFor(it.severity) }
        return ComposableRiskScore(
            composableName = function.name ?: "unknown",
            filePath = function.containingFile?.virtualFile?.path ?: "",
            lineNumber = function.lineNumber(),
            score = weighted,
            tier = tierFor(weighted),
            findingCount = findings.size
        )
    }

    private fun weightFor(severity: Severity): Int = when (severity) {
        Severity.HIGH -> HIGH_WEIGHT
        Severity.MEDIUM -> MEDIUM_WEIGHT
        Severity.LOW -> LOW_WEIGHT
    }

    private fun tierFor(score: Int): RiskTier = when {
        score >= 5 -> RiskTier.HIGH
        score in 2..4 -> RiskTier.MEDIUM
        score == 1 -> RiskTier.LOW
        else -> RiskTier.MINIMAL
    }
}
