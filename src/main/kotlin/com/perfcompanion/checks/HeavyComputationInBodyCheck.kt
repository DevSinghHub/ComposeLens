package com.perfcompanion.checks

import com.intellij.psi.util.PsiTreeUtil
import com.perfcompanion.model.Finding
import com.perfcompanion.model.Severity
import com.perfcompanion.util.lineNumber
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtValueArgumentList

/**
 * Flags calls that look like non-trivial work (sorting, filtering, mapping, regex,
 * JSON decoding) sitting directly in a composable's body with no remember/derivedStateOf
 * wrapper, meaning the work reruns on every single recomposition.
 *
 * Design choices for false-positive reduction:
 * - `map` / `flatMap` / `filter` / `filterNot` are only flagged when the call has a lambda
 *   argument AND the receiver looks like a non-constant collection (i.e. is not an immediate
 *   `listOf(...)` / `setOf(...)` / `mapOf(...)` literal). A one-liner like `listOf(1,2,3).map`
 *   is too cheap to warn on.
 * - `sortedBy`, `groupBy`, `distinctBy` are flagged unconditionally — they imply ordering work
 *   that's always O(n log n) and always worth memoising.
 * - `Regex(...)` / `decodeFromString` / `fromJson` are flagged unconditionally — always expensive.
 *
 * V1 note: this matches on call name only, not resolved call sites.
 * Treat findings as "worth a second look", not an automatic verdict.
 */
class HeavyComputationInBodyCheck : PerfCheck {
    override val id = "UNMEMOIZED_COMPUTATION"

    // Always expensive regardless of input size — flag unconditionally.
    private val unconditionalHeavy = setOf(
        "sortedBy", "sortedByDescending", "sortedWith", "groupBy", "distinctBy",
        "Regex", "decodeFromString", "fromJson"
    )

    // Potentially expensive but only flag when receiver is NOT a trivial literal collection.
    private val conditionalHeavy = setOf("filter", "filterNot", "map", "flatMap")

    // Immediate collection-literal call names — results of these are constants in context.
    private val collectionLiterals = setOf("listOf", "setOf", "mapOf", "emptyList", "emptySet", "emptyMap")

    private val memoWrapperNames = setOf("remember", "rememberSaveable", "derivedStateOf")

    override fun analyze(function: KtNamedFunction): List<Finding> {
        val findings = mutableListOf<Finding>()
        val calls = PsiTreeUtil.findChildrenOfType(function, KtCallExpression::class.java)

        for (call in calls) {
            val calleeName = call.calleeExpression?.text ?: continue

            val shouldFlag = when (calleeName) {
                in unconditionalHeavy -> true
                in conditionalHeavy -> hasLambdaArg(call) && !receiverIsLiteral(call)
                else -> false
            }
            if (!shouldFlag) continue
            if (isWrappedInMemo(call)) continue

            findings += Finding(
                checkId = id,
                severity = Severity.MEDIUM,
                functionName = function.name ?: "unknown",
                filePath = function.containingFile.virtualFile?.path ?: "",
                lineNumber = call.lineNumber(),
                message = "'$calleeName(...)' runs directly in the composable body, so it re-executes " +
                    "on every recomposition instead of only when its inputs change.",
                suggestion = "Wrap the result in remember(key1, key2) { ... } or derivedStateOf { ... } " +
                    "so it's only recalculated when its inputs actually change."
            )
        }
        return findings
    }

    /** True if the call has at least one trailing lambda or lambda-typed argument. */
    private fun hasLambdaArg(call: KtCallExpression): Boolean =
        call.lambdaArguments.isNotEmpty() ||
            call.valueArguments.any { it.getArgumentExpression() != null }

    /**
     * True if the receiver of this call is itself a call to a collection-literal function.
     * e.g. `listOf(1, 2, 3).filter { ... }` — the receiver is `listOf(...)`.
     * Handles dot-qualified expressions: `listOf(a).map { }` — receiver text starts with a literal name.
     */
    private fun receiverIsLiteral(call: KtCallExpression): Boolean {
        val parent = call.parent ?: return false
        // In a dot-qualified expression like `expr.map { }`, the call is the selector.
        // Check if the receiver expression is itself a literal collection call.
        val receiverText = parent.firstChild?.text ?: return false
        return collectionLiterals.any { receiverText.startsWith("$it(") || receiverText == it }
    }

    private fun isWrappedInMemo(call: KtCallExpression): Boolean {
        var current: KtExpression? = call
        while (current != null) {
            val parentCall = PsiTreeUtil.getParentOfType(current, KtCallExpression::class.java)
            if (parentCall != null && parentCall.calleeExpression?.text in memoWrapperNames) return true
            current = parentCall
        }
        return false
    }
}
