package com.onyx.browser.automation.email

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.SecureRandom

/**
 * 1secMail (https://www.1secmail.com/api) as a [TemporaryEmailProvider]: no account and no token, an inbox is just an address.
 * Actions used: genRandomMailbox, getMessages (login, domain), readMessage (login, domain, id).
 * Anyone who knows an address can read its mail, so use it only for test sign-ups that carry no personal data.
 * The same guard as [MailTmProvider] limits inbox creation per hour (this is for QA runs, not bulk sign-ups).
 */
class OneSecMailProvider : TemporaryEmailProvider {
    override val displayName: String = "1secMail"
    override val attributionUrl: String = "https://www.1secmail.com"

    private class Response(val code: Int, val body: String, val retryAfterSeconds: Long?)

    override suspend fun createInbox(): TemporaryInbox {
        synchronized(budgetLock) {
            val cutoff = System.currentTimeMillis() - 3_600_000L
            while (inboxTimes.isNotEmpty() && inboxTimes.first() < cutoff) inboxTimes.removeFirst()
            if (inboxTimes.size >= MAX_INBOXES_PER_HOUR) {
                throw EmailProviderException(EmailErrorKind.REJECTED, "At most $MAX_INBOXES_PER_HOUR test inboxes can be created per hour. This feature is for controlled QA runs, not bulk sign-ups.")
            }
        }
        val r = call("?action=genRandomMailbox&count=1")
        if (r.code != 200) throw EmailProviderException(EmailErrorKind.REJECTED, "1secMail refused to create an inbox (HTTP ${r.code}).")
        val address = try { JSONArray(r.body.trim()).optString(0) } catch (_: Exception) { "" }
        if (!address.contains("@")) throw EmailProviderException(EmailErrorKind.BAD_RESPONSE, "1secMail returned no usable address.")
        synchronized(budgetLock) { inboxTimes.addLast(System.currentTimeMillis()) }
        return TemporaryInbox(address, address, "", "")
    }

    override suspend fun listMessages(inbox: TemporaryInbox): List<EmailSummary> {
        val (login, domain) = split(inbox)
        val r = call("?action=getMessages&login=${enc(login)}&domain=${enc(domain)}")
        if (r.code != 200) throw EmailProviderException(EmailErrorKind.REJECTED, "1secMail refused the message list (HTTP ${r.code}).")
        return try {
            val arr = JSONArray(r.body.trim())
            (0 until arr.length()).map { i ->
                val m = arr.getJSONObject(i)
                EmailSummary(
                    id = m.optString("id"),
                    fromAddress = m.optString("from"),
                    subject = m.optString("subject"),
                    intro = "",
                    receivedAtMillis = 0L,
                )
            }
        } catch (_: Exception) {
            throw EmailProviderException(EmailErrorKind.BAD_RESPONSE, "1secMail message list could not be read.")
        }
    }

    override suspend fun readMessage(inbox: TemporaryInbox, id: String): EmailMessage {
        val (login, domain) = split(inbox)
        val r = call("?action=readMessage&login=${enc(login)}&domain=${enc(domain)}&id=${enc(id)}")
        if (r.code != 200) throw EmailProviderException(EmailErrorKind.REJECTED, "1secMail refused to open the message (HTTP ${r.code}).")
        val m = try { JSONObject(r.body.trim()) } catch (_: Exception) {
            throw EmailProviderException(EmailErrorKind.MESSAGE_GONE, "The message no longer exists (it may have expired).")
        }
        return EmailMessage(
            id = m.optString("id", id),
            fromAddress = m.optString("from"),
            subject = m.optString("subject"),
            receivedAtMillis = 0L,
            text = m.optString("textBody"),
            html = m.optString("htmlBody").ifBlank { m.optString("body") },
        )
    }

    override suspend fun deleteInbox(inbox: TemporaryInbox) {
        // 1secMail has no delete call: an inbox is only an address, and its messages expire on their own
    }

    private fun split(inbox: TemporaryInbox): Pair<String, String> {
        val parts = inbox.address.split("@", limit = 2)
        return parts[0] to parts.getOrElse(1) { "" }
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    private suspend fun call(query: String): Response {
        var attempt = 0
        while (true) {
            throttle()
            val resp: Response? = try {
                request(query)
            } catch (e: IOException) {
                if (attempt >= MAX_ATTEMPTS - 1) throw EmailProviderException(EmailErrorKind.NETWORK, "Could not reach 1secMail (${e.javaClass.simpleName}) after $MAX_ATTEMPTS attempts.")
                null
            }
            if (resp != null) {
                val retry = resp.code == 429 || resp.code in 500..599
                if (!retry) return resp
                if (attempt >= MAX_ATTEMPTS - 1) {
                    throw if (resp.code == 429) EmailProviderException(EmailErrorKind.RATE_LIMITED, "1secMail rate limit still applied after $MAX_ATTEMPTS attempts.")
                    else EmailProviderException(EmailErrorKind.UNAVAILABLE, "1secMail is unavailable (HTTP ${resp.code}) after $MAX_ATTEMPTS attempts.")
                }
            }
            val waitMs = resp?.retryAfterSeconds?.let { it * 1000 } ?: ((500L shl attempt.coerceAtMost(5)) + RANDOM.nextInt(250))
            delay(waitMs.coerceIn(250L, 15_000L))
            attempt++
        }
    }

    private suspend fun request(query: String): Response = withContext(Dispatchers.IO) {
        val conn = URL(BASE_URL + query).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "GET"
            conn.connectTimeout = 10_000
            conn.readTimeout = 15_000
            conn.setRequestProperty("Accept", "application/json")
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            Response(code, text, conn.getHeaderField("Retry-After")?.trim()?.toLongOrNull())
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        private const val BASE_URL = "https://www.1secmail.com/api/v1/"
        private const val MAX_ATTEMPTS = 4
        private const val MIN_SPACING_MS = 300L
        const val MAX_INBOXES_PER_HOUR = 5
        private val RANDOM = SecureRandom()
        private val spacingLock = Mutex()
        private var lastCallAt = 0L
        private val budgetLock = Any()
        private val inboxTimes = ArrayDeque<Long>()

        private suspend fun throttle() {
            spacingLock.withLock {
                val wait = lastCallAt + MIN_SPACING_MS - System.currentTimeMillis()
                if (wait > 0) delay(wait)
                lastCallAt = System.currentTimeMillis()
            }
        }
    }
}
