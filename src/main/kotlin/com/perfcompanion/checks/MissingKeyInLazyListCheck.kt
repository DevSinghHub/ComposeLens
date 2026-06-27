package com.perfcompanion.checks

import com.intellij.psi.util.PsiTreeUtil
import com.perfcompanion.model.Finding
import com.perfcompanion.model.Severity
import com.perfcompanion.util.lineNumber
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtNamedFunction

/**
 * Flags items(...)/itemsIndexed(...) calls inside Lazy lists with no `key` argument.
 * Without a stable key, Compose can't track item identity across recomposition, list
 * reordering, or TV-focus restoration — items lose scroll position and focus on updates.
 */
class MissingKeyInLazyListCheck : PerfCheck {
    override val id = "MISSING_LIST_KEY"

    private val targetCallNames = setOf("items", "itemsIndexed")

    override fun analyze(function: KtNamedFunction): List<Finding> {
        val findings = mutableListOf<Finding>()
        val calls = PsiTreeUtil.findChildrenOfType(function, KtCallExpression::class.java)

        for (call in calls) {
            val calleeName = call.calleeExpression?.text ?: continue
            if (calleeName !in targetCallNames) continue

            val hasKeyArg = call.valueArguments.any { arg ->
                arg.getArgumentName()?.asName?.asString() == "key"
            }
            if (hasKeyArg) continue

            findings += Finding(
                checkId = id,
                severity = Severity.HIGH,
                functionName = function.name ?: "unknown",
                filePath = function.containingFile.virtualFile?.path ?: "",
                lineNumber = call.lineNumber(),
                message = "'$calleeName(...)' is called without a 'key' parameter, so Compose can't " +
                    "track item identity across recompositions or list updates.",
                suggestion = "Add key = { item -> item.id } (or another stable unique identifier) to " +
                    "the $calleeName call."
            )
        }
        return findings
    }
}
