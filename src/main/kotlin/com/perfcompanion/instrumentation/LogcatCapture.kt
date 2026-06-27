package com.perfcompanion.instrumentation

object LogcatCapture {

    fun listDevices(adbPath: String): List<String> = try {
        val process = ProcessBuilder(adbPath, "devices").start()
        val text = process.inputStream.bufferedReader().readText()
        process.waitFor()
        text.lines()
            .drop(1) // skip the "List of devices attached" header line
            .mapNotNull { line ->
                val parts = line.trim().split(Regex("\\s+"))
                if (parts.size >= 2 && parts[1] == "device") parts[0] else null
            }
    } catch (ex: Exception) {
        emptyList()
    }

    fun clear(adbPath: String, deviceSerial: String?): Boolean = try {
        ProcessBuilder(adbCommand(adbPath, deviceSerial, "logcat", "-c")).start().waitFor() == 0
    } catch (ex: Exception) {
        false
    }

    /** Dumps the current logcat buffer and returns a count of occurrences per RECOMP_ tag found. */
    fun dumpAndCountRecompositions(adbPath: String, deviceSerial: String?): Map<String, Int> {
        val output = try {
            val process = ProcessBuilder(adbCommand(adbPath, deviceSerial, "logcat", "-d")).start()
            val text = process.inputStream.bufferedReader().readText()
            process.waitFor()
            text
        } catch (ex: Exception) {
            return emptyMap()
        }

        // Anchored to a non-word character (or end of line) so we don't partially match a longer
        // token. e.g. "RECOMP_Foo_abc123" must end at a space/quote/end-of-line, not in the
        // middle of another identifier in the logcat metadata.
        val tagRegex = Regex("(RECOMP_[A-Za-z0-9_]+)(?=[\\s\"'\\r\\n]|\$)", RegexOption.MULTILINE)
        val counts = mutableMapOf<String, Int>()
        tagRegex.findAll(output).forEach { match ->
            val tag = match.groupValues[1]
            counts[tag] = (counts[tag] ?: 0) + 1
        }
        return counts
    }

    private fun adbCommand(adbPath: String, deviceSerial: String?, vararg args: String): List<String> =
        buildList {
            add(adbPath)
            if (deviceSerial != null) {
                add("-s")
                add(deviceSerial)
            }
            addAll(args)
        }
}
