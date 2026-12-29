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
import javax.net.ssl.SSLException
import java.security.SecureRandom
import java.time.Instant

/**
 * Mail.tm (https://docs.mail.tm/) as a [TemporaryEmailProvider].
 *
 * What the documentation says and this class follows:
 *  - no API key; GET /domains, POST /accounts, POST /token, GET /messages, GET /messages/{id}, DELETE /accounts/{id}
 *  - rate limit of 8 queries per second per IP address: calls are spaced and 429 is retried with back-off
 *  - terms: no illegal use, no reselling, no proxying, and a visible link back to mail.tm (see [attributionUrl])
 *
 * Besides that, it refuses to create more than [MAX_INBOXES_PER_HOUR] inboxes per hour in this process. That is a guard for
 * QA runs, on purpose not a bulk-signup tool.
 */
class MailTmProvider : TemporaryEmailProvider {
    private var baseUrl = SERVERS.first()

    override val displayName: String = "Mail.tm"
    override val attributionUrl: String = "https://mail.tm"

    private class Response(val code: Int, val body: String, val retryAfterSeconds: Long?)

    override suspend fun createInbox(): TemporaryInbox {
        checkInboxBudget()
        val domain = pickDomain()

        val address = randomString(12, LOWER_AND_DIGITS) + "@" + domain
        val password = randomString(22, MIXED)
        val created = call("POST", "/accounts", JSONObject().put("address", address).put("password", password))
        if (created.code != 201 && created.code != 200) {
            throw EmailProviderException(EmailErrorKind.REJECTED, "Mail.tm refused to create the inbox (HTTP ${created.code}).")
        }
        val accountId = try { JSONObject(created.body).optString("id") } catch (_: Exception) { "" }

        val tokenResp = call("POST", "/token", JSONObject().put("address", address).put("password", password))
        if (tokenResp.code != 200) throw EmailProviderException(EmailErrorKind.REJECTED, "Mail.tm refused to sign in to the new inbox (HTTP ${tokenResp.code}).")
        val token = try { JSONObject(tokenResp.body).optString("token") } catch (_: Exception) { "" }
        if (token.isBlank()) throw EmailProviderException(EmailErrorKind.BAD_RESPONSE, "Mail.tm sign-in returned no token.")
        recordInbox()
        return TemporaryInbox(address, accountId, password, token)
    }

    /** Tries Mail.tm, then Mail.gw (same software and API). The inbox then stays on the server that answered. */
    private suspend fun pickDomain(): String {
        val problems = ArrayList<String>()
        for (server in SERVERS) {
            baseUrl = server
            val host = server.removePrefix("https://")
            try {
                val reply = call("GET", "/domains?page=1", maxAttempts = 2)
                if (reply.code != 200) {
                    problems.add("$host: HTTP ${reply.code}")
                    continue
                }
                val list = members(reply.body)
                val usable = (0 until list.length()).mapNotNull { list.optJSONObject(it) }
                    .filter { it.optBoolean("isActive", true) && it.optString("domain").isNotBlank() }
                // a public domain if there is one
                val chosen = usable.firstOrNull { !it.optBoolean("isPrivate", false) } ?: usable.firstOrNull()
                if (chosen != null) return chosen.optString("domain")
                problems.add("$host: no active domain in " + reply.body.take(120))
            } catch (e: org.json.JSONException) {
                problems.add("$host: reply was not a domain list")
            } catch (e: EmailProviderException) {
                problems.add("$host: ${e.message}")
            }
        }
        throw EmailProviderException(EmailErrorKind.BAD_RESPONSE, "No mail domain available. " + problems.joinToString("; "))
    }

    override suspend fun listMessages(inbox: TemporaryInbox): List<EmailSummary> {
        val r = call("GET", "/messages?page=1", token = inbox.token)
        when (r.code) {
            200 -> Unit
            401, 404 -> throw EmailProviderException(EmailErrorKind.INBOX_UNAVAILABLE, "The test inbox is no longer available (it may have expired).")
            else -> throw EmailProviderException(EmailErrorKind.REJECTED, "Mail.tm refused the message list (HTTP ${r.code}).")
        }
        return try {
            val arr = members(r.body)
            (0 until arr.length()).map { i ->
                val m = arr.getJSONObject(i)
                EmailSummary(
                    id = m.optString("id"),
                    fromAddress = m.optJSONObject("from")?.optString("address").orEmpty(),
                    subject = m.optString("subject"),
                    intro = m.optString("intro"),
                    receivedAtMillis = parseTime(m.optString("createdAt")),
                )
            }
        } catch (e: Exception) {
            throw EmailProviderException(EmailErrorKind.BAD_RESPONSE, "Mail.tm message list could not be read.")
        }
    }

    override suspend fun readMessage(inbox: TemporaryInbox, id: String): EmailMessage {
        val r = call("GET", "/messages/" + java.net.URLEncoder.encode(id, "UTF-8"), token = inbox.token)
        when (r.code) {
            200 -> Unit
            401 -> throw EmailProviderException(EmailErrorKind.INBOX_UNAVAILABLE, "The test inbox is no longer available (it may have expired).")
            404 -> throw EmailProviderException(EmailErrorKind.MESSAGE_GONE, "The message no longer exists (it may have expired).")
            else -> throw EmailProviderException(EmailErrorKind.REJECTED, "Mail.tm refused to open the message (HTTP ${r.code}).")
        }
        return try {
            val m = JSONObject(r.body)
            val htmlParts = m.optJSONArray("html")
            val html = if (htmlParts != null) (0 until htmlParts.length()).joinToString("\n") { htmlParts.optString(it) } else m.optString("html")
            EmailMessage(
                id = m.optString("id", id),
                fromAddress = m.optJSONObject("from")?.optString("address").orEmpty(),
                subject = m.optString("subject"),
                receivedAtMillis = parseTime(m.optString("createdAt")),
                text = m.optString("text"),
                html = html,
            )
        } catch (e: Exception) {
            throw EmailProviderException(EmailErrorKind.BAD_RESPONSE, "Mail.tm message could not be read.")
        }
    }

    override suspend fun deleteInbox(inbox: TemporaryInbox) {
        if (inbox.accountId.isBlank()) return
        try { call("DELETE", "/accounts/" + java.net.URLEncoder.encode(inbox.accountId, "UTF-8"), token = inbox.token, maxAttempts = 2) } catch (_: Exception) { }
    }

    // ------------------------------------------------------------------ HTTP with spacing and back-off

    private suspend fun call(method: String, path: String, body: JSONObject? = null, token: String? = null, maxAttempts: Int = MAX_ATTEMPTS): Response {
        var attempt = 0
        while (true) {
            throttle()
            val resp: Response? = try {
                request(method, path, body, token)
            } catch (e: IOException) {
                if (attempt >= maxAttempts - 1) throw EmailProviderException(
                    EmailErrorKind.NETWORK,
                    if (e is SSLException) "Could not make a secure connection to Mail.tm (${e.javaClass.simpleName}). A network or DNS filter, or a wrong date / time on the phone, can cause this: try another network."
                    else "Could not reach Mail.tm (${e.javaClass.simpleName}: ${e.message?.take(80)}) after $maxAttempts attempts.",
                )
                null
            }
            if (resp != null) {
                val retry = resp.code == 429 || resp.code in 500..599
                if (!retry) return resp
                if (attempt >= maxAttempts - 1) {
                    throw if (resp.code == 429) EmailProviderException(EmailErrorKind.RATE_LIMITED, "Mail.tm rate limit (8 requests per second per IP) still applied after $maxAttempts attempts.")
                    else EmailProviderException(EmailErrorKind.UNAVAILABLE, "Mail.tm is unavailable (HTTP ${resp.code}) after $maxAttempts attempts.")
                }
            }
            val waitMs = resp?.retryAfterSeconds?.let { it * 1000 } ?: backoffMs(attempt)
            delay(waitMs.coerceIn(250L, MAX_BACKOFF_MS))
            attempt++
        }
    }

    private suspend fun request(method: String, path: String, body: JSONObject?, token: String?): Response = withContext(Dispatchers.IO) {
        val conn = URL(baseUrl + path).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = method
            conn.connectTimeout = 10_000
            conn.readTimeout = 15_000
            conn.setRequestProperty("Accept", "application/json")
            if (token != null) conn.setRequestProperty("Authorization", "Bearer $token")
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            Response(code, text, conn.getHeaderField("Retry-After")?.trim()?.toLongOrNull())
        } finally {
            conn.disconnect()
        }
    }

    /** The list comes as a plain array, or under "hydra:member" (older servers) or "member" (newer ones). */
    private fun members(body: String): JSONArray {
        val t = body.trim()
        if (t.startsWith("[")) return JSONArray(t)
        val o = JSONObject(t)
        return o.optJSONArray("hydra:member") ?: o.optJSONArray("member") ?: JSONArray()
    }

    private fun backoffMs(attempt: Int): Long {
        val base = 500L shl attempt.coerceAtMost(5)
        return base + RANDOM.nextInt(250)
    }

    private fun parseTime(iso: String): Long = try { Instant.parse(iso).toEpochMilli() } catch (_: Exception) { 0L }

    private fun randomString(length: Int, alphabet: String): String =
        buildString(length) { repeat(length) { append(alphabet[RANDOM.nextInt(alphabet.length)]) } }

    companion object {
        private val SERVERS = listOf("https://api.mail.tm", "https://api.mail.gw")
        private const val MAX_ATTEMPTS = 5
        private const val MAX_BACKOFF_MS = 15_000L
        /** Mail.tm allows 8 queries per second per IP: keep clear of that. */
        private const val MIN_SPACING_MS = 150L
        const val MAX_INBOXES_PER_HOUR = 5

        private const val LOWER_AND_DIGITS = "abcdefghijklmnopqrstuvwxyz0123456789"
        private const val MIXED = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        private val RANDOM = SecureRandom()

        // spacing / budget are per process on purpose: the rate limit is per IP address, not per session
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

        internal fun checkInboxBudget() {
            synchronized(budgetLock) {
                val cutoff = System.currentTimeMillis() - 3_600_000L
                while (inboxTimes.isNotEmpty() && inboxTimes.first() < cutoff) inboxTimes.removeFirst()
                if (inboxTimes.size >= MAX_INBOXES_PER_HOUR) {
                    throw EmailProviderException(
                        EmailErrorKind.REJECTED,
                        "At most $MAX_INBOXES_PER_HOUR test inboxes can be created per hour. This feature is for controlled QA runs, not bulk sign-ups.",
                    )
                }
            }
        }

        internal fun recordInbox() {
            synchronized(budgetLock) { inboxTimes.addLast(System.currentTimeMillis()) }
        }
    }
}
