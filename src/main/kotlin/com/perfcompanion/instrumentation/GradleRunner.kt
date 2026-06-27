package com.perfcompanion.instrumentation

import java.io.File

object GradleRunner {

    data class GradleResult(val success: Boolean, val output: String)

    fun runTask(projectDir: File, taskName: String): GradleResult {
        val isWindows = System.getProperty("os.name").lowercase().contains("win")
        val gradlewName = if (isWindows) "gradlew.bat" else "gradlew"
        val gradlew = File(projectDir, gradlewName)
        val command = if (gradlew.exists()) listOf(gradlew.absolutePath, taskName) else listOf("gradle", taskName)

        return try {
            val process = ProcessBuilder(command)
                .directory(projectDir)
                .redirectErrorStream(true)
                .start()
            val output = process.inputStream.bufferedReader().readText()
            val exitCode = process.waitFor()
            GradleResult(success = exitCode == 0, output = output)
        } catch (ex: Exception) {
            GradleResult(success = false, output = ex.message ?: "Unknown error launching Gradle")
        }
    }
}
