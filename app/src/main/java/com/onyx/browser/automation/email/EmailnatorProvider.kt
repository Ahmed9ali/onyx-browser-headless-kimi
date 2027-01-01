package com.onyx.browser.automation.email

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * Emailnator (https://www.emailnator.com) as a [TemporaryEmailProvider], following the tested Python client:
 * POST /api/generate-email, POST /api/message-list, GET /api/message/{id}. No key, cookie or browser is needed.
 *
 * The site issues a NEW id for the same message on every listing, so the ids handed to callers are built from
 * arrival time, sender and subject; the site's latest id is looked up when a message is read.
 *
 * Gmail inboxes are shared and recycled: only mail that arrives after [createInbox] is ever returned.
 */
class EmailnatorProvider : TemporaryEmailProvider {
    override val displayName = "Emailnator"
    override val attributionUrl = BASE

    private val oldKeys = HashSet<String>()
    /** our stable key -> the site's id from the latest listing */
    private val siteIds = HashMap<String, String>()
    /** site clock minus device clock, and the arrival time (epoch seconds) before which mail is hidden */
    private var clockOffsetMillis = 0L
    private var sinceSeconds = 0L

    override suspend fun createInbox(): TemporaryInbox {
        checkInboxBudget()
        val json = call("POST", "/api/generate-email", JSONObject().put("ids", JSONArray().put(DOT_GMAIL)))
        // "email" is a string; a list is accepted too
        val address = (json.optJSONArray("email")?.optString(0) ?: json.optString("email")).trim()
        if (!address.contains('@')) {
            throw EmailProviderException(EmailErrorKind.BAD_RESPONSE, "Emailnator returned no address.")
        }
        val inbox = TemporaryInbox(address, address, "", "")
        oldKeys.clear()
        siteIds.clear()
        sinceSeconds = (System.currentTimeMillis() + clockOffsetMillis) / 1000L - SKEW_SECONDS
        fetchList(inbox).forEach { oldKeys.add(it.id) }
        recordInbox()
        return inbox
    }

    override suspend fun listMessages(inbox: TemporaryInbox): List<EmailSummary> =
        fetchList(inbox).filter { m ->
            m.id !in oldKeys && (m.receivedAtMillis == 0L || m.receivedAtMillis >= sinceSeconds * 1000L)
        }

    private suspend fun fetchList(inbox: TemporaryInbox): List<EmailSummary> {
        val json = call("POST", "/api/message-list", JSONObject().put("email", inbox.address).put("limit", 20))
        val list = json.optJSONArray("messages") ?: json.optJSONArray("messageData") ?: return emptyList()
        val out = ArrayList<EmailSummary>()
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            val siteId = item.optString("id").ifBlank { item.optString("messageID") }
            // "ADS..." rows are the service's own advertisements
            if (siteId.isBlank() || siteId.startsWith("ADS")) continue
            val from = item.optString("from")
            val subject = item.optString("subject")
            val time = millis(item)
            val key = "$time|$from|$subject"
            siteIds[key] = siteId
            out.add(EmailSummary(id = key, fromAddress = from, subject = subject, intro = "", receivedAtMillis = time))
        }
        return out.sortedByDescending { it.receivedAtMillis }
    }

    override suspend fun readMessage(inbox: TemporaryInbox, id: String): EmailMessage {
        val siteId = siteIds[id]
            ?: throw EmailProviderException(EmailErrorKind.MESSAGE_GONE, "The message is no longer there.")
        val json = call("GET", "/api/message/" + URLEncoder.encode(siteId, "UTF-8").replace("+", "%20"), null)
        val html = json.optString("content")
        if (html.isBlank()) throw EmailProviderException(EmailErrorKind.MESSAGE_GONE, "The message is empty or gone.")
        return EmailMessage(
            id = id,
            fromAddress = json.optString("from"),
            subject = json.optString("subject"),
            receivedAtMillis = millis(json),
            text = "",
            html = html,
        )
    }

    /** Nothing is deleted on the site: on a shared inbox that would remove mail for other people. */
    override suspend fun deleteInbox(inbox: TemporaryInbox) {
        oldKeys.clear()
        siteIds.clear()
    }

    /** Listings carry "timestamp", full messages "date"; both are epoch seconds. */
    private fun millis(o: JSONObject): Long {
        val t = o.optLong("timestamp", 0L).takeIf { it > 0L } ?: o.optLong("date", 0L)
        return if (t < 100_000_000_000L) t * 1000L else t
    }

    /** One JSON request. The site has short hiccups (503, 429, dropped connections), so those are tried again. */
    private suspend fun call(method: String, path: String, body: JSONObject?): JSONObject {
        var attempt = 1
        while (true) {
            try {
                return request(method, path, body)
            } catch (e: EmailProviderException) {
                val transient = e.kind == EmailErrorKind.UNAVAILABLE ||
                    e.kind == EmailErrorKind.RATE_LIMITED || e.kind == EmailErrorKind.NETWORK
                if (!transient || attempt >= MAX_ATTEMPTS) throw e
                delay(attempt * if (e.kind == EmailErrorKind.RATE_LIMITED) 5_000L else 2_000L)
                attempt++
            }
        }
    }

    private suspend fun request(method: String, path: String, body: JSONObject?): JSONObject =
        withContext(Dispatchers.IO) {
            var connection: HttpURLConnection? = null
            try {
                val c = URL(BASE + path).openConnection() as HttpURLConnection
                connection = c
                c.requestMethod = method
                c.connectTimeout = 30_000
                c.readTimeout = 30_000
                c.setRequestProperty("User-Agent", USER_AGENT)
                c.setRequestProperty("Accept", "application/json")
                c.setRequestProperty("Origin", BASE)
                c.setRequestProperty("Referer", "$BASE/")
                if (body != null) {
                    c.doOutput = true
                    c.setRequestProperty("Content-Type", "application/json")
                    c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                }
                val code = c.responseCode
                rememberClock(c.getHeaderField("Date"))
                val stream = if (code < 400) c.inputStream else c.errorStream
                val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
                val json = try { JSONObject(text) } catch (_: JSONException) { null }
                if (code >= 400 || json?.optString("status") == "error") {
                    val why = json?.optString("message").orEmpty().ifBlank { "HTTP $code" }
                    val kind = when (code) {
                        429 -> EmailErrorKind.RATE_LIMITED
                        404 -> EmailErrorKind.MESSAGE_GONE
                        in 500..599 -> EmailErrorKind.UNAVAILABLE
                        else -> EmailErrorKind.REJECTED
                    }
                    throw EmailProviderException(kind, "Emailnator: $why (HTTP $code).")
                }
                json ?: throw EmailProviderException(
                    EmailErrorKind.BAD_RESPONSE, "Emailnator did not answer with data (HTTP $code).",
                )
            } catch (e: IOException) {
                throw EmailProviderException(EmailErrorKind.NETWORK, "Could not reach Emailnator (${e.javaClass.simpleName}).")
            } finally {
                connection?.disconnect()
            }
        }

    private fun rememberClock(date: String?) {
        if (date == null) return
        val server = try {
            SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).parse(date)?.time
        } catch (_: java.text.ParseException) {
            null
        } ?: return
        clockOffsetMillis = server - System.currentTimeMillis()
    }

    private companion object {
        const val BASE = "https://www.emailnator.com"
        /** Address type: 1 = domain, 2 = +Gmail, 3 = .Gmail, 8 = GoogleMail. */
        const val DOT_GMAIL = 3
        const val SKEW_SECONDS = 5L
        const val MAX_ATTEMPTS = 3
        const val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:133.0) Gecko/20100101 Firefox/133.0"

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
