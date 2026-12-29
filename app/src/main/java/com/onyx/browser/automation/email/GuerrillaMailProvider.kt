package com.onyx.browser.automation.email

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Guerrilla Mail's public JSON API. The session token stays inside the [TemporaryInbox]. */
class GuerrillaMailProvider : TemporaryEmailProvider {
    override val displayName = "Guerrilla Mail"
    override val attributionUrl = "https://www.guerrillamail.com"

    override suspend fun createInbox(): TemporaryInbox {
        MailTmProvider.checkInboxBudget()
        val reply = call("get_email_address")
        val address = reply.optString("email_addr")
        val token = reply.optString("sid_token")
        if (address.isBlank() || token.isBlank()) {
            throw EmailProviderException(EmailErrorKind.BAD_RESPONSE, "Guerrilla Mail returned no address.")
        }
        MailTmProvider.recordInbox()
        return TemporaryInbox(address, address, "", token)
    }

    override suspend fun listMessages(inbox: TemporaryInbox): List<EmailSummary> {
        val list = call("check_email", "seq" to "0", "sid_token" to inbox.token).optJSONArray("list") ?: return emptyList()
        return (0 until list.length()).mapNotNull { list.optJSONObject(it) }
            // the service puts its own welcome message in every new inbox
            .filterNot { it.optString("mail_from").substringAfter('@').contains("guerrillamail", ignoreCase = true) }
            .map {
                EmailSummary(
                    id = it.optString("mail_id"),
                    fromAddress = it.optString("mail_from"),
                    subject = it.optString("mail_subject"),
                    intro = it.optString("mail_excerpt"),
                    receivedAtMillis = it.optLong("mail_timestamp") * 1000L,
                )
            }
            .sortedByDescending { it.receivedAtMillis }
    }

    override suspend fun readMessage(inbox: TemporaryInbox, id: String): EmailMessage {
        val m = call("fetch_email", "email_id" to id, "sid_token" to inbox.token)
        val html = m.optString("mail_body")
        if (html.isBlank()) throw EmailProviderException(EmailErrorKind.MESSAGE_GONE, "The message is no longer there.")
        val text = html.replace(Regex("(?is)<(style|script)[^>]*>.*?</\\1>"), " ")
            .replace(Regex("<[^>]+>"), " ").replace("&nbsp;", " ").replace("&amp;", "&")
            .replace(Regex("\\s+"), " ").trim()
        return EmailMessage(id, m.optString("mail_from"), m.optString("mail_subject"), m.optLong("mail_timestamp") * 1000L, text, html)
    }

    override suspend fun deleteInbox(inbox: TemporaryInbox) {
        try {
            call("forget_me", "email_addr" to inbox.address, "sid_token" to inbox.token)
        } catch (_: EmailProviderException) {
        }
    }

    private suspend fun call(function: String, vararg args: Pair<String, String>): JSONObject = withContext(Dispatchers.IO) {
        val query = (listOf("f" to function, "ip" to "127.0.0.1", "agent" to "OnyxBrowser") + args)
            .joinToString("&") { (k, v) -> k + "=" + URLEncoder.encode(v, "UTF-8") }
        var connection: HttpURLConnection? = null
        try {
            val c = URL("https://api.guerrillamail.com/ajax.php?$query").openConnection() as HttpURLConnection
            connection = c
            c.connectTimeout = 15_000
            c.readTimeout = 15_000
            if (c.responseCode != 200) {
                throw EmailProviderException(EmailErrorKind.UNAVAILABLE, "Guerrilla Mail answered HTTP ${c.responseCode}.")
            }
            val body = c.inputStream.bufferedReader().use { it.readText() }
            // fetch_email answers "false" for a missing message, and forget_me answers "true"
            if (body.trimStart().startsWith("{")) JSONObject(body) else JSONObject()
        } catch (e: IOException) {
            throw EmailProviderException(EmailErrorKind.NETWORK, "Could not reach Guerrilla Mail (${e.javaClass.simpleName}).")
        } catch (e: org.json.JSONException) {
            throw EmailProviderException(EmailErrorKind.BAD_RESPONSE, "Guerrilla Mail sent an unreadable reply.")
        } finally {
            connection?.disconnect()
        }
    }
}
