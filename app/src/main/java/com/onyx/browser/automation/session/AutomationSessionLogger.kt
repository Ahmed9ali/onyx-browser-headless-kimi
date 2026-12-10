package com.onyx.browser.automation.session

/**
 * The log of ONE session (a bounded ring buffer, so a long run cannot fill memory).
 * Secrets are removed before a line is stored: bearer tokens, "token=" / "password=" values and long opaque strings after them.
 */
class AutomationSessionLogger(private val maxLines: Int = 500) {
    private val lines = ArrayDeque<String>()

    @Synchronized
    fun log(message: String, now: Long = System.currentTimeMillis()) {
        if (lines.size >= maxLines) lines.removeFirst()
        lines.addLast("${now}|${redact(message)}")
    }

    /** "epochMillis|message" lines, oldest first. */
    @Synchronized
    fun snapshot(): List<String> = lines.toList()

    @Synchronized
    fun clear() = lines.clear()

    companion object {
        private val BEARER = Regex("(?i)bearer\\s+[A-Za-z0-9._~+/=-]{8,}")
        private val KEY_VALUE = Regex("(?i)(token|password|passwd|secret|authorization|api[_-]?key)(\\s*[=:]\\s*)([^\\s,;&\"']+)")

        fun redact(message: String): String =
            message.replace(BEARER, "Bearer [hidden]").replace(KEY_VALUE) { "${it.groupValues[1]}${it.groupValues[2]}[hidden]" }
    }
}
