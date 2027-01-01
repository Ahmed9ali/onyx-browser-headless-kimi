package com.onyx.browser.automation.email

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.time.Instant

/**
 * Emailnator (https://www.emailnator.com) as a [TemporaryEmailProvider]: POST /api/generate-email,
 * POST /api/message-list, GET /api/message/{id}.
 *
 * The addresses are Gmail dot variants run by the service, so an inbox is not private and may already hold older mail.
 * Whatever is in it at creation time is remembered and never handed out. Use it for QA of sites you are allowed to test.
 */
class EmailnatorProvider : TemporaryEmailProvider {
    override val displayName = "Emailnator"
    override val attributionUrl = BASE

    private val cookies = LinkedHashMap<String, String>()
    private val oldIds = HashSet<String>()

    private class Response(val code: Int, val body: String)

    override suspend fun createInbox(): TemporaryInbox {
        checkInboxBudget()
        val r = call("POST", "/api/generate-email", JSONObject("""{"ids":[$DOT_GMAIL]}"""), "$BASE/")
        val address = try { JSONObject(r.body).optJSONArray("email")?.optString(0).orEmpty() } catch (_: Exception) { "" }
        if (!address.contains('@')) {
            throw EmailProviderException(EmailErrorKind.BAD_RESPONSE, "Emailnator returned no address.")
        }
        val inbox = TemporaryInbox(address, address, "", "")
        oldIds.clear()
        fetchList(inbox).forEach { oldIds.add(it.id) }
        recordInbox()
        return inbox
    }

    override suspend fun listMessages(inbox: TemporaryInbox): List<EmailSummary> =
        fetchList(inbox).filterNot { it.id in oldIds }

    private suspend fun fetchList(inbox: TemporaryInbox): List<EmailSummary> {
        val body = JSONObject().put("email", inbox.address).put("limit", 20)
        val r = call("POST", "/api/message-list", body, "$BASE/inbox")
        return try {
            val list = JSONObject(r.body).optJSONArray("messageData") ?: return emptyList()
            (0 until list.length()).mapNotNull { list.optJSONObject(it) }
                .map {
                    EmailSummary(
                        id = it.optString("messageID"),
                        fromAddress = it.optString("from"),
                        subject = it.optString("subject"),
                        intro = "",
                        receivedAtMillis = parseTime(it.optString("timestamp")),
                    )
                }
                // "ADS..." entries are the service's own advertisements
                .filter { it.id.isNotBlank() && !it.id.startsWith("ADS") }
                .sortedByDescending { it.receivedAtMillis }
        } catch (e: org.json.JSONException) {
            throw EmailProviderException(EmailErrorKind.BAD_RESPONSE, "Emailnator message list could not be read.")
        }
    }

    override suspend fun readMessage(inbox: TemporaryInbox, id: String): EmailMessage {
        val r = call("GET", "/api/message/" + URLEncoder.encode(id, "UTF-8"), null, "$BASE/inbox")
        return try {
            val m = JSONObject(r.body)
            val html = m.optString("content")
            if (html.isBlank()) throw EmailProviderException(EmailErrorKind.MESSAGE_GONE, "The message is no longer there.")
            EmailMessage(
                id = id,
                fromAddress = m.optString("from"),
                subject = m.optString("subject"),
                receivedAtMillis = parseTime(m.optString("timestamp")),
                text = "",
                html = html,
            )
        } catch (e: org.json.JSONException) {
            throw EmailProviderException(EmailErrorKind.BAD_RESPONSE, "Emailnator message could not be read.")
        }
    }

    /** The service has no delete call: only the local state is dropped. */
    override suspend fun deleteInbox(inbox: TemporaryInbox) {
        oldIds.clear()
        cookies.clear()
    }

    /** One request; on a CSRF refusal (401/403/419) the session cookies are fetched once and it is sent again. */
    private suspend fun call(method: String, path: String, body: JSONObject?, referer: String): Response {
        var r = request(method, path, body, referer)
        if (r.code == 401 || r.code == 403 || r.code == 419) {
            request("GET", "/", null, "$BASE/")
            r = request(method, path, body, referer)
        }
        when {
            r.code in 200..299 -> return r
            r.code == 429 -> throw EmailProviderException(EmailErrorKind.RATE_LIMITED, "Emailnator rate limit reached.")
            r.code == 404 -> throw EmailProviderException(EmailErrorKind.MESSAGE_GONE, "Emailnator did not find it (HTTP 404).")
            r.code in 500..599 -> throw EmailProviderException(EmailErrorKind.UNAVAILABLE, "Emailnator is unavailable (HTTP ${r.code}).")
            else -> throw EmailProviderException(EmailErrorKind.REJECTED, "Emailnator refused the request (HTTP ${r.code}).")
        }
    }

    private suspend fun request(method: String, path: String, body: JSONObject?, referer: String): Response =
        withContext(Dispatchers.IO) {
            var connection: HttpURLConnection? = null
            try {
                val c = URL(BASE + path).openConnection() as HttpURLConnection
                connection = c
                c.requestMethod = method
                c.connectTimeout = 15_000
                c.readTimeout = 15_000
                c.setRequestProperty("Accept", if (path == "/") "text/html" else "application/json")
                c.setRequestProperty("Referer", referer)
                c.setRequestProperty("User-Agent", USER_AGENT)
                if (cookies.isNotEmpty()) {
                    c.setRequestProperty("Cookie", cookies.entries.joinToString("; ") { "${it.key}=${it.value}" })
                    cookies["XSRF-TOKEN"]?.let { c.setRequestProperty("X-XSRF-TOKEN", URLDecoder.decode(it, "UTF-8")) }
                }
                if (body != null) {
                    c.doOutput = true
                    c.setRequestProperty("Origin", BASE)
                    c.setRequestProperty("Content-Type", "application/json")
                    c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                }
                val code = c.responseCode
                c.headerFields.entries
                    .filter { it.key.equals("Set-Cookie", ignoreCase = true) }
                    .flatMap { it.value }
                    .forEach { line ->
                        val pair = line.substringBefore(';')
                        if (pair.contains('=')) cookies[pair.substringBefore('=').trim()] = pair.substringAfter('=')
                    }
                val stream = if (code in 200..299) c.inputStream else c.errorStream
                Response(code, stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: "")
            } catch (e: IOException) {
                throw EmailProviderException(EmailErrorKind.NETWORK, "Could not reach Emailnator (${e.javaClass.simpleName}).")
            } finally {
                connection?.disconnect()
            }
        }

    private fun parseTime(value: String): Long {
        value.toLongOrNull()?.let { return if (it < 100_000_000_000L) it * 1000L else it }
        return try { Instant.parse(value).toEpochMilli() } catch (_: Exception) { 0L }
    }

    private companion object {
        const val BASE = "https://www.emailnator.com"
        /** Address type: 1 = domain, 2 = +Gmail, 3 = .Gmail, 8 = GoogleMail. */
        const val DOT_GMAIL = 3
        const val USER_AGENT = "Mozilla/5.0 (Linux; Android 15; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Mobile Safari/537.36"

        // per process on purpose: this is for controlled QA runs, not bulk sign-ups
        const val MAX_INBOXES_PER_HOUR = 5
        private val budgetLock = Any()
        private val inboxTimes = ArrayDeque<Long>()

        fun checkInboxBudget() {
            synchronized(budgetLock) {
                val cutoff = System.currentTimeMillis() - 3_600_000L
                while (inboxTimes.isNotEmpty() && inboxTimes.first() < cutoff) inboxTimes.removeFirst()
                if (inboxTimes.size >= MAX_INBOXES_PER_HOUR) {
                    throw EmailProviderException(EmailErrorKind.REJECTED, "At most $MAX_INBOXES_PER_HOUR test inboxes can be created per hour.")
                }
            }
        }

        fun recordInbox() {
            synchronized(budgetLock) { inboxTimes.addLast(System.currentTimeMillis()) }
        }
    }
}
