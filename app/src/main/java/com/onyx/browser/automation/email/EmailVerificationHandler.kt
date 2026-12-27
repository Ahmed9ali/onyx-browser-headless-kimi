package com.onyx.browser.automation.email

import kotlinx.coroutines.delay

/**
 * One handler per automation run session: it owns that session's inbox, so no other script can read it.
 * Nothing here ever logs a token or password ([TemporaryInbox.toString] hides them, and only the address is written to [log]).
 */
class EmailVerificationHandler(
    private val provider: TemporaryEmailProvider,
    private val allowlist: VerificationDomainAllowlist,
    private val log: (String) -> Unit = {},
) {
    private var inbox: TemporaryInbox? = null
    private var createdAt = 0L
    /** Ids of messages already handed out: a second code box (a second "Request") waits for a NEW message, never the old one. */
    private val consumed = HashSet<String>()

    sealed class LinkResult {
        data class Allowed(val url: String) : LinkResult()
        data class NeedsApproval(val url: String, val reason: String) : LinkResult()
        object None : LinkResult()
    }

    val providerName: String get() = provider.displayName
    val attribution: String get() = provider.attributionUrl
    val address: String? get() = inbox?.address

    /** Creates this session's inbox (once) and returns its address. Throws [EmailProviderException]. */
    suspend fun createInbox(): String {
        check(inbox == null) { "this session already has a test inbox" }
        val created = provider.createInbox()
        inbox = created
        createdAt = System.currentTimeMillis()
        log("Test inbox ${created.address} created with ${provider.displayName}")
        return created.address
    }

    /**
     * Waits for a message that arrived after the inbox was created (and, when given, whose subject or sender contains the filter).
     * Polls with a growing pause (1 s up to 5 s) and stops at [timeoutMs]: no infinite waiting.
     */
    suspend fun awaitMessage(timeoutMs: Long = 90_000L, filter: String? = null): EmailMessage {
        val box = inbox ?: throw IllegalStateException("no test inbox has been created for this session")
        val started = System.currentTimeMillis()
        var pause = 1_000L
        var polls = 0
        while (System.currentTimeMillis() - started < timeoutMs) {
            polls++
            val hit = provider.listMessages(box).firstOrNull { m ->
                m.id !in consumed && (filter.isNullOrBlank() || m.subject.contains(filter, true) || m.fromAddress.contains(filter, true))
            }
            if (hit != null) {
                log("Message \"${hit.subject.take(60)}\" arrived after ${(System.currentTimeMillis() - started) / 1000}s ($polls checks)")
                return try {
                    provider.readMessage(box, hit.id).also { consumed.add(hit.id) }
                } catch (e: EmailProviderException) {
                    if (e.kind == EmailErrorKind.MESSAGE_GONE) consumed.add(hit.id)
                    throw e
                }
            }
            delay(pause)
            pause = (pause + 1_000L).coerceAtMost(5_000L)
        }
        throw EmailProviderException(
            EmailErrorKind.TIMEOUT,
            "No message${if (filter.isNullOrBlank()) "" else " matching \"$filter\""} reached ${box.address} within ${timeoutMs / 1000}s ($polls checks). " +
                "The website may not have sent it, may have sent it to a blocked domain, or it was delayed.",
        )
    }

    fun extractOtp(message: EmailMessage): OtpResult = OtpExtractor.extract(message.subject, message.text, message.html)

    /** First link that is on the allowlist; a link outside it is only reported, never returned as openable. */
    fun extractVerificationLink(message: EmailMessage): LinkResult {
        val links = VerificationLinkExtractor.extract(message.text, message.html)
        if (links.isEmpty()) return LinkResult.None
        val decisions = links.map { allowlist.check(it) }
        decisions.filterIsInstance<VerificationDomainAllowlist.Decision.Allowed>().firstOrNull()?.let { return LinkResult.Allowed(it.url) }
        val first = decisions.first() as VerificationDomainAllowlist.Decision.NeedsApproval
        return LinkResult.NeedsApproval(first.url, first.reason)
    }

    /** Deletes the inbox (where the provider supports it). Call when the run ends, whatever the outcome. */
    suspend fun close() {
        val box = inbox ?: return
        inbox = null
        consumed.clear()
        provider.deleteInbox(box)
        log("Test inbox ${box.address} removed")
    }
}
