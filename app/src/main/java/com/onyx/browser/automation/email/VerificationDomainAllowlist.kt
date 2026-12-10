package com.onyx.browser.automation.email

import java.net.URI

/**
 * Domains a verification link may point to. A link outside the list is never opened automatically: the caller gets
 * [Decision.NeedsApproval] and the person has to approve that one link explicitly.
 * Pure Kotlin so it can be unit tested on the JVM.
 */
class VerificationDomainAllowlist(domains: Collection<String>) {
    private val allowed: Set<String> = domains.map { normalize(it) }.filter { it.isNotBlank() }.toSet()

    sealed class Decision {
        data class Allowed(val url: String) : Decision()
        data class NeedsApproval(val url: String, val reason: String) : Decision()
    }

    val isEmpty: Boolean get() = allowed.isEmpty()
    fun domains(): Set<String> = allowed

    fun check(url: String): Decision {
        val uri = try { URI(url.trim()) } catch (_: Exception) { return Decision.NeedsApproval(url, "the link is not a valid URL") }
        val scheme = uri.scheme?.lowercase()
        if (scheme != "https" && scheme != "http") return Decision.NeedsApproval(url, "only http(s) links can be opened")
        if (uri.rawUserInfo != null) return Decision.NeedsApproval(url, "the link contains a user name / password part, which is used to disguise the real host")
        val host = uri.host?.lowercase()?.trimEnd('.') ?: return Decision.NeedsApproval(url, "the link has no host name")
        if (allowed.isEmpty()) return Decision.NeedsApproval(url, "no test domains are configured, so every link needs approval")
        val ok = allowed.any { host == it || host.endsWith(".$it") }
        return if (ok) Decision.Allowed(url) else Decision.NeedsApproval(url, "$host is not on the list of allowed test domains (${allowed.sorted().joinToString(", ")})")
    }

    private fun normalize(raw: String): String =
        raw.trim().lowercase().removePrefix("https://").removePrefix("http://").removePrefix("*.").removePrefix("www.").substringBefore('/').trimEnd('.')
}
