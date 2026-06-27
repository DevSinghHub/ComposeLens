package com.perfcompanion.instrumentation

/**
 * Holds the device and composable context recorded when overdraw visualization was enabled,
 * so CaptureOverdrawScreenshotAction can use the same device and cross-reference the right
 * static findings without requiring the user to re-select anything.
 */
data class OverdrawCaptureState(
    val adbPath: String,
    val deviceSerial: String?,
    val composableName: String   // the @Composable the user right-clicked — used for report header
                                 // and to scope which static OVERDRAW_* findings to cross-reference
)
