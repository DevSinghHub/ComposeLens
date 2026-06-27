package com.perfcompanion.checks

import com.perfcompanion.model.Finding
import com.perfcompanion.model.Severity
import com.perfcompanion.util.lineNumber
import org.jetbrains.kotlin.psi.KtNamedFunction

/**
 * Flags parameters typed as raw List/Map/Set/Array. The Compose compiler can't prove these
 * are stable, so any recomposition of the caller's scope forces this composable to recompose
 * too, even if the actual contents are unchanged.
 *
 * Skips parameters whose type is already a known immutable collection (kotlinx.collections.immutable
 * ImmutableList/ImmutableMap/ImmutableSet/PersistentList etc.), since those are provably stable.
 *
 * V1 note: this is a syntactic check on the type reference text. It will miss type aliases.
 * It cannot detect @Immutable/@Stable on a custom wrapper class — that requires resolved-type
 * checking via the Kotlin Analysis API (a v2 upgrade). It does, however, skip parameters
 * directly annotated @Immutable or @Stable at the call-site, and skips known immutable
 * collection type names.
 */
class UnstableParameterCheck : PerfCheck {
    override val id = "UNSTABLE_PARAMETER"

    private val unstablePrefixes = listOf(
        "List<", "MutableList<", "Array<", "Map<", "MutableMap<", "Set<", "MutableSet<"
    )

    // kotlinx.collections.immutable types and any type starting with "Immutable" or "Persistent"
    // are provably stable — skip them.
    private val knownStablePrefixes = listOf(
        "ImmutableList<", "ImmutableMap<", "ImmutableSet<", "ImmutableCollection<",
        "PersistentList<", "PersistentMap<", "PersistentSet<", "PersistentCollection<"
    )

    // Annotations on a parameter that mean Compose already knows it's stable.
    private val stabilityAnnotations = setOf("Immutable", "Stable")

    override fun analyze(function: KtNamedFunction): List<Finding> {
        val findings = mutableListOf<Finding>()
        for (param in function.valueParameters) {
            val typeText = param.typeReference?.text ?: continue

            // Already a known-stable immutable collection — skip
            if (knownStablePrefixes.any { typeText.startsWith(it) }) continue

            val isUnstable = unstablePrefixes.any { typeText.startsWith(it) }
            if (!isUnstable) continue

            // Parameter is directly annotated @Immutable or @Stable — skip
            val paramAnnotations = param.annotationEntries.mapNotNull { it.shortName?.asString() }
            if (paramAnnotations.any { it in stabilityAnnotations }) continue

            findings += Finding(
                checkId = id,
                severity = Severity.MEDIUM,
                functionName = function.name ?: "unknown",
                filePath = function.containingFile.virtualFile?.path ?: "",
                lineNumber = param.lineNumber(),
                message = "Parameter '${param.name}' has type '$typeText', which Compose treats as " +
                    "unstable. Any recomposition of the caller's scope can force this composable to " +
                    "recompose too, regardless of whether the contents actually changed.",
                suggestion = "Use an immutable collection type (e.g. kotlinx.collections.immutable's " +
                    "ImmutableList<T>) or annotate the containing data class @Immutable / @Stable. " +
                    "If this type comes from a third-party library, wrap it in a @Stable holder class."
            )
        }
        return findings
    }
}
