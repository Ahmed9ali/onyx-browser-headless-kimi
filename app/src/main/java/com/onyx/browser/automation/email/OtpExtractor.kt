package com.onyx.browser.automation.email

/** Result of looking for a one-time code in an e-mail. Ambiguity is reported, never guessed away. */
sealed class OtpResult {
    data class Found(val code: String, val how: String) : OtpResult()
    /** Several different candidates and nothing that says which one is the code. */
    data class Ambiguous(val candidates: List<String>) : OtpResult()
    object None : OtpResult()
}

/** Pure Kotlin (no Android classes) so it can be unit tested on the JVM. */
object OtpExtractor {
    private val TAGS = Regex("<[^>]*>")
    private val STYLE_SCRIPT = Regex("(?is)<(style|script)[^>]*>.*?</\\1>")
    private val SPACES = Regex("[\\s\\u00A0]+")

    // a keyword close before the digits: "Your verification code is 483920", "OTP: 4839", "code - 123 456"
    private val KEYWORD_BEFORE = Regex(
        "(?i)(?:verification|security|confirmation|one[- ]?time|login|sign[- ]?in|auth(?:entication)?|access)?\\s*" +
            "(?:code|otp|passcode|pin|token)\\b(?:[^0-9A-Za-z]|\\b(?:is|was)\\b){0,40}?(\\d(?:[ -]?\\d){3,7})(?!\\d)",
    )
    // digits first: "483920 is your verification code"
    private val KEYWORD_AFTER = Regex(
        "(?i)(?<!\\d)(\\d(?:[ -]?\\d){3,7})(?!\\d)\\s*(?:is|=)\\s*(?:your|the)\\s+(?:verification|security|confirmation|one[- ]?time|login|sign[- ]?in|auth)",
    )
    private val STANDALONE = Regex("(?<![\\d.,:/+-])(\\d{4,8})(?![\\d.,:/-])")

    fun htmlToText(html: String): String =
        html.replace(STYLE_SCRIPT, " ").replace(TAGS, " ")
            .replace("&nbsp;", " ").replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&#39;", "'").replace("&quot;", "\"")
            .replace(SPACES, " ").trim()

    fun extract(subject: String, text: String, html: String = ""): OtpResult {
        val body = if (text.isNotBlank()) text.replace(SPACES, " ") else htmlToText(html)
        val all = "$subject  $body".trim()

        KEYWORD_BEFORE.find(all)?.let { m -> clean(m.groupValues[1])?.let { return OtpResult.Found(it, "next to the word code/OTP/PIN") } }
        KEYWORD_AFTER.find(all)?.let { m -> clean(m.groupValues[1])?.let { return OtpResult.Found(it, "followed by \"is your verification code\"") } }

        // last resort: a lone number of 4-8 digits that is not a year, with nothing to tell candidates apart
        val candidates = STANDALONE.findAll(all).map { it.groupValues[1] }.filter { !looksLikeYear(it) }.distinct().toList()
        return when (candidates.size) {
            0 -> OtpResult.None
            1 -> OtpResult.Found(candidates[0], "only number of 4-8 digits in the message")
            else -> OtpResult.Ambiguous(candidates.take(5))
        }
    }

    private fun clean(raw: String): String? {
        val digits = raw.filter { it.isDigit() }
        return digits.takeIf { it.length in 4..8 && !looksLikeYear(it) }
    }

    private fun looksLikeYear(s: String): Boolean = s.length == 4 && (s.startsWith("19") || s.startsWith("20"))
}
