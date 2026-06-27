package com.perfcompanion.instrumentation

import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtPsiFactory
import org.jetbrains.kotlin.resolve.ImportPath

/**
 * Inserts `SideEffect { println("$tag recomposed") }` as the first statement of a composable's
 * body, adding the `SideEffect` import if the file doesn't already have it.
 *
 * Why println instead of android.util.Log:
 * - `println` maps to `System.out.println` on the JVM. Android routes System.out to logcat as
 *   tag "System.out" at INFO level.
 * - ProGuard/R8 never strips `println` — it's a standard JVM call, not an Android-specific API.
 *   ProGuard rules that strip `Log.d`/`Log.i`/`Log.v` have zero effect on println.
 * - Works identically on debug, profile, and fully minified release builds.
 * - Logcat output: `I/System.out: RECOMP_<name>_<hash> recomposed`
 *   Our capture regex `RECOMP_[A-Za-z0-9_]+` still matches this correctly.
 *
 * Revert doesn't need to special-case removing the SideEffect import: RevertInstrumentationAction
 * restores the whole file from a pre-injection snapshot, so any changes go away completely.
 */
object SideEffectInjector {

    private const val SIDE_EFFECT_FQ_NAME = "androidx.compose.runtime.SideEffect"
    private const val SIDE_EFFECT_PACKAGE = "androidx.compose.runtime"

    fun inject(function: KtNamedFunction, logTag: String) {
        val body = function.bodyBlockExpression ?: return
        val lBrace = body.lBrace ?: return
        val factory = KtPsiFactory(function.project)

        val sideEffect = factory.createExpression(
            "SideEffect { println(\"$logTag recomposed\") }"
        )
        val inserted = body.addAfter(sideEffect, lBrace)
        body.addAfter(factory.createNewLine(), inserted)

        (function.containingFile as? KtFile)?.let { ensureSideEffectImport(it) }
    }

    private fun ensureSideEffectImport(file: KtFile) {
        val alreadyCovered = file.importDirectives.any { directive ->
            directive.importedFqName?.asString() == SIDE_EFFECT_FQ_NAME ||
                (directive.isAllUnder && directive.importedFqName?.asString() == SIDE_EFFECT_PACKAGE)
        }
        if (alreadyCovered) return

        val factory = KtPsiFactory(file.project)
        val newImport = factory.createImportDirective(ImportPath(FqName(SIDE_EFFECT_FQ_NAME), isAllUnder = false))

        val importList = file.importList
        if (importList != null) {
            importList.add(newImport)
        } else {
            val anchor = file.packageDirective ?: file.firstChild
            file.addAfter(newImport, anchor)
        }
    }
}
