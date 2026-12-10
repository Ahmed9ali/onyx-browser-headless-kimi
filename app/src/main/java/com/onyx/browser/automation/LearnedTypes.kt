package com.onyx.browser.automation

import android.content.SharedPreferences

/**
 * Remembers what the person told us a field is. When a box was recorded wrong and the person assigned the right type,
 * the same box (same site + same name / id / placeholder / label) is recorded correctly next time, and a box with the same
 * placeholder text on ANY site gets the same type when that site has no answer of its own.
 */
object LearnedTypes {
    private const val PREFIX = "learned:"
    private const val MAX = 400

    private fun norm(s: String) = s.lowercase().filter { it.isLetterOrDigit() }.take(80)

    private fun hostKey(host: String, name: String, id: String, placeholder: String, aria: String): String? {
        val sig = listOf(name, id, placeholder, aria).joinToString("|") { norm(it) }
        if (sig.replace("|", "").isBlank() || host.isBlank()) return null
        return PREFIX + "h:" + host.lowercase().removePrefix("www.") + ":" + sig
    }

    private fun globalKey(placeholder: String, aria: String): String? {
        val t = norm(placeholder.ifBlank { aria })
        return if (t.length >= 5) PREFIX + "g:" + t else null
    }

    fun learn(prefs: SharedPreferences?, host: String, name: String, id: String, placeholder: String, aria: String, type: String) {
        if (prefs == null || type.isBlank()) return
        val ed = prefs.edit()
        hostKey(host, name, id, placeholder, aria)?.let { ed.putString(it, type) }
        globalKey(placeholder, aria)?.let { ed.putString(it, type) }
        // keep the store small
        val all = prefs.all.keys.filter { it.startsWith(PREFIX) }
        if (all.size > MAX) all.take(all.size - MAX).forEach { ed.remove(it) }
        ed.apply()
    }

    fun lookup(prefs: SharedPreferences?, host: String, name: String, id: String, placeholder: String, aria: String): String? {
        if (prefs == null) return null
        hostKey(host, name, id, placeholder, aria)?.let { k -> prefs.getString(k, null)?.let { return it } }
        globalKey(placeholder, aria)?.let { k -> prefs.getString(k, null)?.let { return it } }
        return null
    }
}
