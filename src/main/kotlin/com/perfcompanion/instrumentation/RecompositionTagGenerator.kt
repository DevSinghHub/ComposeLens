package com.perfcompanion.instrumentation

import org.jetbrains.kotlin.psi.KtNamedFunction

object RecompositionTagGenerator {

    /**
     * RECOMP_<FunctionName>_<6-char hash of file path + name>, so two composables with the
     * same name in different files (or even the same file, in theory) still get distinct
     * tags when you grep logcat for them.
     */
    fun tagFor(function: KtNamedFunction): String {
        val name = function.name ?: "anonymous"
        val path = function.containingFile?.virtualFile?.path ?: ""
        val hash = Integer.toHexString((path + name).hashCode()).takeLast(6)
        return "RECOMP_${name}_$hash"
    }
}
