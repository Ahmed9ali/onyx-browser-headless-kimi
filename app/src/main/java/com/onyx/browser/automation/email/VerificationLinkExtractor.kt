package com.onyx.browser.automation.email

/** Pure Kotlin: finds http(s) links in an e-mail and ranks the ones that look like a verification step. */
object VerificationLinkExtractor {
    private val HREF = Regex("(?i)href\\s*=\\s*([\"'])(.*?)\\1")
    private val BARE = Regex("(?i)https?://[^\\s<>\"')\\]]+")
    private val HINT = Regex("(?i)(verify|verification|confirm|activate|activation|validate|token|code=|magic|signin|sign-in|login|continue)")
    private val TRACKING_OR_NOISE = Regex("(?i)(unsubscribe|optout|opt-out|privacy|terms|preferences|\\.(png|jpe?g|gif|svg|css)(\\?|$))")

    /** All distinct http(s) links, best candidates first. */
    fun extract(text: String, html: String = ""): List<String> {
        val out = LinkedHashSet<String>()
        HREF.findAll(html).forEach { add(out, it.groupValues[2]) }
        BARE.findAll(html).forEach { add(out, it.value) }
        BARE.findAll(text).forEach { add(out, it.value) }
        val list = out.toList()
        val preferred = list.filter { HINT.containsMatchIn(it) && !TRACKING_OR_NOISE.containsMatchIn(it) }
        val others = list.filter { it !in preferred && !TRACKING_OR_NOISE.containsMatchIn(it) }
        return preferred + others
    }

    private fun add(out: MutableSet<String>, raw: String) {
        val url = raw.trim().replace("&amp;", "&").trimEnd('.', ',', ';')
        if (url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)) out.add(url)
    }
}
