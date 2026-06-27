package com.perfcompanion.checks

import com.intellij.psi.PsiElement
import com.intellij.psi.util.PsiTreeUtil
import com.perfcompanion.model.Finding
import com.perfcompanion.model.Severity
import com.perfcompanion.util.lineNumber
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtNamedFunction

/**
 * Detects overdraw patterns that are ACTUALLY avoidable — not legitimate uses of background.
 *
 * Key exclusions:
 * - `Spacer(modifier = Modifier.background(...))` is NEVER flagged. A Spacer has no inherent
 *   visual — its background IS its visual content (divider line, separator, colored gap). There
 *   is no layer underneath it to overdraw onto. This is the correct and only way to draw a
 *   colored divider with Spacer, and the fix would be to "remove the background" which would
 *   make the divider invisible — wrong advice.
 * - `Canvas` with a background is also excluded for the same reason: the Canvas draws its own
 *   content, the background is an intentional base layer, not redundant.
 *
 * What IS flagged:
 * 1. OVERDRAW_CHAINED_BACKGROUND — same modifier chain has `.background().background()`.
 *    This means one element draws TWO background layers on itself. The first is always
 *    completely covered by the second = wasted GPU fill.
 * 2. OVERDRAW_MIXED_DRAW_BACKGROUND — same element has BOTH a `background()` modifier AND
 *    a `drawBehind`/`drawWithCache` call. Two mechanisms writing to the same pixel area.
 * 3. OVERDRAW_BACKGROUND_IN_LAZY — background modifier inside a lazy-list item scope
 *    (not on a Spacer). Every visible item multiplies the fill-rate cost.
 */
class OverdrawRiskCheck : PerfCheck {
    override val id = "OVERDRAW"

    private val drawCallNames = setOf("drawBehind", "drawWithCache")
    private val lazyItemCallNames = setOf("items", "itemsIndexed", "item")
    private val skipCallNames = setOf("Spacer", "Canvas")

    override fun analyze(function: KtNamedFunction): List<Finding> {
        val findings = mutableListOf<Finding>()
        val calls = PsiTreeUtil.findChildrenOfType(function, KtCallExpression::class.java)

        // Pattern 1: same modifier chain has .background().background()
        val chainedBackgrounds = calls.filter { call ->
            call.calleeExpression?.text == "background" &&
                !isOnExcludedElement(call) &&
                isReceiverAnotherBackgroundCall(call)
        }
        chainedBackgrounds.forEach { call ->
            findings += Finding(
                checkId = "OVERDRAW_CHAINED_BACKGROUND",
                severity = Severity.HIGH,
                functionName = function.name ?: "unknown",
                filePath = function.containingFile.virtualFile?.path ?: "",
                lineNumber = call.lineNumber(),
                message = "Same modifier chain calls '.background()' twice — the first layer is " +
                    "completely painted over by the second, wasting GPU fill-rate on every frame.",
                suggestion = "Remove the earlier '.background()' call from the chain — only the last " +
                    "one takes visual effect. If both colors serve a purpose, draw them in one " +
                    "call using a Brush (e.g. Brush.verticalGradient) or use a single drawBehind { } block."
            )
        }

        // Pattern 2: background() AND drawBehind/drawWithCache on non-excluded elements
        val backgroundCalls = calls.filter { it.calleeExpression?.text == "background" && !isOnExcludedElement(it) }
        val drawCalls = calls.filter { it.calleeExpression?.text in drawCallNames }
        if (backgroundCalls.isNotEmpty() && drawCalls.isNotEmpty()) {
            findings += Finding(
                checkId = "OVERDRAW_MIXED_DRAW_BACKGROUND",
                severity = Severity.HIGH,
                functionName = function.name ?: "unknown",
                filePath = function.containingFile.virtualFile?.path ?: "",
                lineNumber = backgroundCalls.first().lineNumber(),
                message = "'${function.name}' uses both 'background()' modifier and a custom draw call " +
                    "(${drawCalls.first().calleeExpression?.text}). Both write pixels to the same area — " +
                    "the background layer is drawn first and then the custom draw renders on top of it.",
                suggestion = "Consolidate to one drawing mechanism: for simple solid/gradient fills use " +
                    "'Modifier.background()'; for custom shapes or complex fills replace it with " +
                    "'drawBehind { }' and do everything there."
            )
        }

        // Pattern 3: non-Spacer background inside lazy-list items.
        // Skip any background call already flagged by pattern 1 (chained background) to avoid
        // producing two findings for the same element.
        val lazyItemCalls = calls.filter { it.calleeExpression?.text in lazyItemCallNames }
        if (backgroundCalls.isNotEmpty() && lazyItemCalls.isNotEmpty()) {
            val alreadyFlaggedByChain = chainedBackgrounds.toSet()
            backgroundCalls
                .filter { it !in alreadyFlaggedByChain }
                .forEach { bgCall ->
                    findings += Finding(
                        checkId = "OVERDRAW_BACKGROUND_IN_LAZY",
                        severity = Severity.MEDIUM,
                        functionName = function.name ?: "unknown",
                        filePath = function.containingFile.virtualFile?.path ?: "",
                        lineNumber = bgCall.lineNumber(),
                        message = "A 'background()' modifier is used inside a lazy-list item scope. " +
                            "On a TV screen showing 20 items, this is 20x the fill-rate cost per frame.",
                        suggestion = "If the background is only for selected/focused state (common on TV), " +
                            "apply it conditionally so it only renders on the active item. If it's a " +
                            "permanent item background, check whether the container can provide it instead of each item."
                    )
                }
        }

        return findings
    }

    /**
     * Returns true if this `background()` call is the selector in a dot-qualified expression
     * whose receiver is ALSO a `background()` call — i.e., `.background().background()`.
     *
     * Example PSI structure for `Modifier.background(a).background(b)`:
     *   KtDotQualifiedExpression
     *     receiver: KtDotQualifiedExpression ("Modifier.background(a)")  ← contains "background"
     *     selector: KtCallExpression ("background(b)")                   ← the call we're checking
     */
    private fun isReceiverAnotherBackgroundCall(call: KtCallExpression): Boolean {
        val parent = call.parent as? KtDotQualifiedExpression ?: return false
        val receiverText = parent.receiverExpression.text
        return receiverText.contains(".background(") || receiverText.startsWith("background(")
    }

    /**
     * Returns true if this `background()` call is inside a composable that should never be
     * flagged for overdraw — specifically Spacer and Canvas. Walking up via PSI parent chain
     * and stopping at function/class boundaries.
     *
     * Spacer: its background IS its visual content. There's nothing to overdraw onto.
     * Canvas: drawing surface — backgrounds are intentional base layers.
     */
    private fun isOnExcludedElement(call: KtCallExpression): Boolean {
        var current: PsiElement? = call.parent
        while (current != null) {
            if (current is KtNamedFunction) break
            if (current is KtCallExpression) {
                val callee = current.calleeExpression?.text
                if (callee in skipCallNames) return true
            }
            current = current.parent
        }
        return false
    }
}
