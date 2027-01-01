package com.onyx.browser.automation

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

/**
 * Hands a recorded script to another person as text, so they can run it without recording it again. Only the script travels
 * (site and steps): never My Data, nor the names of the datasets ticked for it.
 */
object ScriptShareController {
    private const val MARK = "mantaScript"
    private const val MAX_BYTES = 2_000_000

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

    /** Sends the script as a .txt file: chat apps cut long messages short, a file arrives whole. */
    fun share(context: Context, script: AutomationScript) {
        try {
            val folder = File(context.cacheDir, "shared_scripts").apply { mkdirs() }
            folder.listFiles()?.forEach { it.delete() }
            val safe = script.name.replace(Regex("[^\\p{L}\\p{N} ._-]"), " ").replace(Regex("\\s+"), " ").trim().take(50)
            val file = File(folder, "${safe.ifBlank { "script" }}.txt")
            file.writeText(export(script), Charsets.UTF_8)
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                clipData = ClipData.newRawUri(file.name, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(send, "Share script").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {
            Toast.makeText(context, "Could not share this script", Toast.LENGTH_SHORT).show()
        }
    }

    /** The script in a file the person picked, or null: only .txt files, and no larger than a script can be. */
    fun fromFile(context: Context, uri: Uri): AutomationScript? = try {
        val name = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: uri.lastPathSegment.orEmpty()
        if (!name.endsWith(".txt", ignoreCase = true)) null
        else context.contentResolver.openInputStream(uri)?.use { input ->
            val buffer = ByteArray(8192)
            val out = ByteArrayOutputStream()
            var n = input.read(buffer)
            while (n >= 0 && out.size() <= MAX_BYTES) { out.write(buffer, 0, n); n = input.read(buffer) }
            if (out.size() > MAX_BYTES) null else parse(out.toString("UTF-8"))
        }
    } catch (_: Exception) { null }

}
