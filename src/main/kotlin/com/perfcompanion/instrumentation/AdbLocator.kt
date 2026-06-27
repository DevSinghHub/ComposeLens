package com.perfcompanion.instrumentation

import java.io.File

object AdbLocator {

    fun find(): String? {
        for (envVar in listOf("ANDROID_HOME", "ANDROID_SDK_ROOT")) {
            val sdkPath = System.getenv(envVar) ?: continue
            val candidate = File(sdkPath, "platform-tools/adb")
            if (candidate.exists()) return candidate.absolutePath
        }

        val home = System.getProperty("user.home")
        val macDefault = File(home, "Library/Android/sdk/platform-tools/adb")
        if (macDefault.exists()) return macDefault.absolutePath

        val linuxDefault = File(home, "Android/Sdk/platform-tools/adb")
        if (linuxDefault.exists()) return linuxDefault.absolutePath

        return if (isOnPath()) "adb" else null
    }

    private fun isOnPath(): Boolean = try {
        ProcessBuilder("adb", "version").start().waitFor() == 0
    } catch (ex: Exception) {
        false
    }
}
