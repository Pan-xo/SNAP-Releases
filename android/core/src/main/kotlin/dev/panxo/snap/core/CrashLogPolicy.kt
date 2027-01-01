package dev.panxo.snap.core

/** Whitelisted crash details. NEVER serialize exception messages, URLs, paths,
 * torrent names, access tokens, or the raw logcat into support reports. */
object CrashLogPolicy {
    private val stagePattern = Regex("[A-Z][A-Z0-9_]{0,47}")

    fun stage(value: String): String {
        require(stagePattern.matches(value)) { "Crash stage must be a fixed event code" }
        return value
    }

    fun throwableSummary(error: Throwable): String {
        val causes = mutableListOf<String>()
        val frames = mutableListOf<String>()
        var current: Throwable? = error
        repeat(4) {
            val cause = current ?: return@repeat
            causes += (cause.javaClass.name.take(150))
            cause.stackTrace.asSequence()
                .filter { it.className.startsWith("dev.panxo.snap.") }
                .take(8)
                .forEach { frame ->
                    // Class and method identifiers only: no source-file paths,
                    // line contents or exception messages.
                    frames += "${frame.className.take(150)}#${frame.methodName.take(80)}"
                }
            current = cause.cause
        }
        return buildString {
            append("Exceptions: ")
            appendLine(causes.joinToString(" -> "))
            appendLine("SNAP code frames:")
            if (frames.isEmpty()) appendLine("(none)") else frames.take(16).forEach { appendLine(it) }
        }.take(3600)
    }
}
