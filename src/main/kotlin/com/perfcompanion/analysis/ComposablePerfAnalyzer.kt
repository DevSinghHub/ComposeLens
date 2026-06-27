package com.perfcompanion.analysis

import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.psi.util.PsiTreeUtil
import com.perfcompanion.checks.DirectSideEffectCallCheck
import com.perfcompanion.checks.HeavyComputationInBodyCheck
import com.perfcompanion.checks.MissingKeyInLazyListCheck
import com.perfcompanion.checks.OverdrawRiskCheck
import com.perfcompanion.checks.PerfCheck
import com.perfcompanion.checks.UnstableParameterCheck
import com.perfcompanion.model.Finding
import com.perfcompanion.model.PerformanceReport
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtReferenceExpression

class ComposablePerfAnalyzer {

    private val checks: List<PerfCheck> = listOf(
        UnstableParameterCheck(),
        MissingKeyInLazyListCheck(),
        HeavyComputationInBodyCheck(),
        DirectSideEffectCallCheck(),
        OverdrawRiskCheck()
    )

    companion object {
        // Safety valve for very deep/wide call trees. The walk stops here rather than
        // hanging on a pathological case; PerformanceReport.wasTruncated tells the caller.
        private const val MAX_COMPOSABLES = 150
    }

    /**
     * Must run inside a read action — it resolves PSI references across the whole project,
     * not just the current file.
     */
    fun analyze(root: KtNamedFunction, project: Project): PerformanceReport {
        val composables = findReachableComposables(root, project)
        return buildReport(root.name ?: "unknown", composables)
    }

    /**
     * Same scoring logic as [analyze], but takes an already-resolved composables list. Lets
     * the instrumentation actions compute a static report from the exact same reachable set
     * they're about to instrument, without walking the call graph twice.
     */
    fun buildReport(rootName: String, composables: List<KtNamedFunction>): PerformanceReport {
        val findings = mutableListOf<Finding>()
        val riskScores = mutableListOf<com.perfcompanion.model.ComposableRiskScore>()

        for (composable in composables) {
            val composableFindings = checks.flatMap { it.analyze(composable) }
            findings += composableFindings
            riskScores += RecompositionRiskScorer.scoreOne(composable, composableFindings)
        }

        return PerformanceReport(
            rootComposable = rootName,
            composablesScanned = composables.mapNotNull { it.name },
            findings = findings,
            riskScores = riskScores.sortedByDescending { it.score },
            wasTruncated = composables.size >= MAX_COMPOSABLES
        )
    }

    /**
     * Walks the REAL call graph: every call inside the current composable gets its PSI
     * reference resolved to the actual function it points to, wherever that function lives
     * in the project (any module, any file) — not just name-matched within one file.
     *
     * Two guards keep this from running away:
     * - Only resolved targets annotated @Composable get added to the queue.
     * - Only targets that are part of the project's own source content get added — this
     *   is what keeps the walk from descending into Compose/AndroidX library internals
     *   (Box, Column, LazyColumn, etc. all live in library jars, not project content).
     *
     * Public because the instrumentation actions reuse this exact same reachable-set logic —
     * "everything this composable calls" should mean the same thing whether you're generating
     * a static report or deciding what to instrument.
     */
    fun findReachableComposables(root: KtNamedFunction, project: Project): List<KtNamedFunction> {
        val fileIndex = ProjectFileIndex.getInstance(project)
        val visited = LinkedHashSet<KtNamedFunction>()
        val queue = ArrayDeque<KtNamedFunction>()
        queue.add(root)

        while (queue.isNotEmpty() && visited.size < MAX_COMPOSABLES) {
            val current = queue.removeFirst()
            if (!visited.add(current)) continue

            val calls = PsiTreeUtil.findChildrenOfType(current, KtCallExpression::class.java)
            for (call in calls) {
                val target = resolveComposableTarget(call) ?: continue
                val targetFile = target.containingFile?.virtualFile ?: continue
                if (!fileIndex.isInContent(targetFile)) continue
                if (target !in visited) queue.add(target)
            }
        }

        return visited.toList()
    }

    private fun resolveComposableTarget(call: KtCallExpression): KtNamedFunction? {
        val refExpr = call.calleeExpression as? KtReferenceExpression ?: return null
        val resolved = refExpr.references.firstNotNullOfOrNull { it.resolve() }
        val function = resolved as? KtNamedFunction ?: return null
        val isComposable = function.annotationEntries.any { it.shortName?.asString() == "Composable" }
        return function.takeIf { isComposable }
    }
}
