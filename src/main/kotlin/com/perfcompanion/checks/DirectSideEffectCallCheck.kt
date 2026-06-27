package com.perfcompanion.checks

import com.intellij.psi.util.PsiTreeUtil
import com.perfcompanion.model.Finding
import com.perfcompanion.model.Severity
import com.perfcompanion.util.lineNumber
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtProperty

/**
 * Flags calls that construct a data-layer object directly in the composable body and then call
 * a method on it — i.e., `CatalogApi().fetchTrending()` or `UserRepository().getUser()`.
 * Constructing the object inline is the red flag: it means a new instance is created on every
 * recomposition. A stored/injected reference (`viewModel.load()`, `repository.get()`) is NOT
 * flagged because the receiver object is stable.
 *
 * What changed from V1:
 * - Now requires BOTH a constructor call (the `Suffix()` part) AND a method call on the result.
 *   This means `viewModel.loadUser()` is never flagged — only `UserRepository().getUser()` is.
 * - Safe wrappers (LaunchedEffect, SideEffect, etc.) still suppress the finding.
 * - Assignment suppression: if the result of the suspicious call is assigned to a val/var that
 *   is itself wrapped in remember, we don't flag it (the constructed object is at least stored,
 *   even if not properly remembered — a separate issue).
 *
 * V2 upgrade path: use the Kotlin Analysis API to resolve receiver types and check whether
 * the call site actually constructs a new instance vs. reads a stored field.
 */
class DirectSideEffectCallCheck : PerfCheck {
    override val id = "SIDE_EFFECT_OUTSIDE_HANDLER"

    private val suspiciousSuffixes = listOf("Repository", "Api", "Service", "UseCase", "Client")

    private val safeWrapperNames = setOf(
        "LaunchedEffect", "produceState", "SideEffect", "DisposableEffect",
        "rememberCoroutineScope", "remember", "rememberSaveable"
    )

    override fun analyze(function: KtNamedFunction): List<Finding> {
        val findings = mutableListOf<Finding>()
        val calls = PsiTreeUtil.findChildrenOfType(function, KtCallExpression::class.java)

        for (call in calls) {
            val calleeText = call.calleeExpression?.text ?: continue

            // Only flag when the suspicious name is being CONSTRUCTED inline, e.g. `UserRepository()`.
            // The call must look like a constructor: starts with uppercase and ends with the suffix.
            val looksLikeConstructorCall = suspiciousSuffixes.any { suffix ->
                calleeText.endsWith(suffix) && calleeText.first().isUpperCase()
            }
            if (!looksLikeConstructorCall) continue

            // The constructor call must itself be the receiver of a chained method call:
            // `CatalogApi().fetchTrending()` → the DotQualifiedExpression's receiver is `CatalogApi()`.
            // If it's just `CatalogApi()` alone (not calling any method on it), skip — it might be
            // passed as an argument and we can't confirm it's unsafe without resolution.
            val parentDotExpr = call.parent as? KtDotQualifiedExpression
            val isChainedCall = parentDotExpr != null && parentDotExpr.receiverExpression == call
            if (!isChainedCall) continue

            if (isInsideSafeWrapper(call)) continue

            findings += Finding(
                checkId = id,
                severity = Severity.HIGH,
                functionName = function.name ?: "unknown",
                filePath = function.containingFile.virtualFile?.path ?: "",
                lineNumber = call.lineNumber(),
                message = "'$calleeText()' is constructed directly during composition — a new instance " +
                    "is created on every recomposition. Any method called on it (e.g. .fetchData()) " +
                    "re-fires every time this composable recomposes.",
                suggestion = "Inject the dependency via the ViewModel (hoist the call to a LaunchedEffect, " +
                    "or trigger it from a ViewModel function). If you need a one-time call, use " +
                    "LaunchedEffect(Unit) { $calleeText().yourMethod() } — but the real fix is to " +
                    "not construct data-layer objects inside composable bodies at all."
            )
        }
        return findings
    }

    private fun isInsideSafeWrapper(call: KtCallExpression): Boolean {
        var current: KtExpression? = call
        while (current != null) {
            val parentCall = PsiTreeUtil.getParentOfType(current, KtCallExpression::class.java)
            if (parentCall != null && parentCall.calleeExpression?.text in safeWrapperNames) return true
            current = parentCall
        }
        return false
    }
}
