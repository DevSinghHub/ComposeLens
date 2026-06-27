package com.perfcompanion.util

import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement

/**
 * 1-indexed line number for this element, for use in report output.
 * Falls back to -1 if the containing document isn't available.
 */
fun PsiElement.lineNumber(): Int {
    val document = PsiDocumentManager.getInstance(project).getDocument(containingFile) ?: return -1
    return document.getLineNumber(textOffset) + 1
}
