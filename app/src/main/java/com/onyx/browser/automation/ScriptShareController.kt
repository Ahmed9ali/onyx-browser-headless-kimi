package com.onyx.browser.automation

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import org.json.JSONObject
import java.util.UUID

/**
 * Hands a recorded script to another person as text, so they can run it without recording it again. Only the script travels
 * (site and steps): never My Data, nor the names of the datasets ticked for it.
 */
object ScriptShareController {
    private const val MARK = "mantaScript"

    fun export(script: AutomationScript): String {
        val json = script.toJson()
        listOf("id", "groupNames", "knownGroups", "defaultGroupName", "createdAt", "updatedAt", "host").forEach { json.remove(it) }
        json.put(MARK, 1)
        return json.toString()
    }

    /** The script inside [text] (words around it, as a chat app may add, are ignored), or null when there is none. */
    fun parse(text: String): AutomationScript? {
        val from = text.indexOf('{')
        val to = text.lastIndexOf('}')
        if (from < 0 || to <= from) return null
        return try {
            val json = JSONObject(text.substring(from, to + 1))
            val url = json.optString("url")
            if (!json.has(MARK) || !(url.startsWith("https://", true) || url.startsWith("http://", true))) return null
            json.remove("id")
            json.remove("groupNames")
            json.remove("knownGroups")
            json.remove("defaultGroupName")
            val script = AutomationScript.fromJson(json)
            if (script.steps.isEmpty()) return null
            // the site shown to the person comes from the address itself, not from what the text claims
            script.copy(id = UUID.randomUUID().toString(), host = AutomationScriptRepository.hostOfUrl(url), name = script.name.take(80).ifBlank { "Shared script" })
        } catch (_: Exception) { null }
    }

    fun share(context: Context, script: AutomationScript) {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, script.name)
            putExtra(Intent.EXTRA_TEXT, export(script))
        }
        try {
            context.startActivity(Intent.createChooser(send, "Share script").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {
            Toast.makeText(context, "No app can share this", Toast.LENGTH_SHORT).show()
        }
    }

    fun fromClipboard(context: Context): AutomationScript? {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return null
        val text = clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString() ?: return null
        return parse(text)
    }
}
