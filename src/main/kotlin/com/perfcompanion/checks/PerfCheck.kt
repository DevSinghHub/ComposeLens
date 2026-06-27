package com.perfcompanion.checks

import com.perfcompanion.model.Finding
import org.jetbrains.kotlin.psi.KtNamedFunction

/**
 * One independent static check. Add new checks by implementing this and registering
 * the instance in [com.perfcompanion.analysis.ComposablePerfAnalyzer].
 */
interface PerfCheck {
    val id: String
    fun analyze(function: KtNamedFunction): List<Finding>
}
