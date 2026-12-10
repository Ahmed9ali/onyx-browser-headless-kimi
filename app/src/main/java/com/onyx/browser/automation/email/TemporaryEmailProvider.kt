package com.onyx.browser.automation.email

/**
 * A disposable test inbox service. Implementations must keep every credential inside the [TemporaryInbox] they return:
 * one inbox belongs to exactly one automation run session and is never shared.
 */
interface TemporaryEmailProvider {
    /** Shown in the UI so it is always clear which service is used (and to give the attribution some providers require). */
    val displayName: String
    val attributionUrl: String

    /** Creates a new inbox. Throws [EmailProviderException]. */
    suspend fun createInbox(): TemporaryInbox

    /** Newest first. Throws [EmailProviderException]. */
    suspend fun listMessages(inbox: TemporaryInbox): List<EmailSummary>

    /** Full message including its text and html parts. Throws [EmailProviderException]. */
    suspend fun readMessage(inbox: TemporaryInbox, id: String): EmailMessage

    /** Best effort: removes the inbox at the end of a run. Never throws. */
    suspend fun deleteInbox(inbox: TemporaryInbox)
}

/** Credentials stay private to the provider package; toString never contains them, so logging an inbox is safe. */
class TemporaryInbox internal constructor(
    val address: String,
    internal val accountId: String,
    internal val password: String,
    internal val token: String,
) {
    override fun toString(): String = "TemporaryInbox($address)"
}

data class EmailSummary(
    val id: String,
    val fromAddress: String,
    val subject: String,
    val intro: String,
    val receivedAtMillis: Long,
)

data class EmailMessage(
    val id: String,
    val fromAddress: String,
    val subject: String,
    val receivedAtMillis: Long,
    val text: String,
    val html: String,
)

enum class EmailErrorKind {
    /** HTTP 429 and the retries ran out. */
    RATE_LIMITED,
    /** The service answered 5xx and the retries ran out. */
    UNAVAILABLE,
    /** No connection / timeout and the retries ran out. */
    NETWORK,
    /** The token is no longer accepted or the account is gone (expired inbox). */
    INBOX_UNAVAILABLE,
    /** The message does not exist (any more). */
    MESSAGE_GONE,
    /** The service refused the request (bad address, domain unavailable, per-process inbox limit...). */
    REJECTED,
    /** No message arrived before the timeout. */
    TIMEOUT,
    /** The response could not be understood. */
    BAD_RESPONSE,
}

class EmailProviderException(val kind: EmailErrorKind, message: String) : Exception(message)
