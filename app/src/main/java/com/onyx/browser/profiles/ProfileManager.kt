package com.onyx.browser.profiles

import android.content.Context
import android.content.SharedPreferences
import android.os.LocaleList
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebView
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import java.util.UUID

/**
 * Saved profiles and which tab belongs to which. "No profile" (null) is the normal browser exactly as before.
 * All calls are made on the main thread.
 */
object ProfileManager {
    private const val TAG = "ProfileManager"
    private const val TEMP_PREFIX = "onyx_tmp_"
    private const val KEY_LIST = "profiles"
    private const val KEY_ACTIVE = "active"
    private const val KEY_DELETE = "pending_delete"
    private const val KEY_TAB = "tab_"
    /** Values of the "what do new tabs use" setting besides a profile id. */
    const val MODE_PER_TAB = "per_tab"
    const val MODE_SHARED = "shared"

    private var prefs: SharedPreferences? = null
    private val _profiles = MutableStateFlow<List<BrowserProfile>>(emptyList())
    val profiles: StateFlow<List<BrowserProfile>> = _profiles

    /** The tab on screen, so downloads and "save image" send that tab's cookies. */
    var foregroundTabId: String? = null

    val supported: Boolean
        get() = try { WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) } catch (_: Throwable) { false }

    fun temporaryName(sessionId: String) = TEMP_PREFIX + sessionId

    fun init(context: Context) {
        if (prefs != null) return
        val p = context.applicationContext.getSharedPreferences("onyx_profiles", Context.MODE_PRIVATE)
        prefs = p
        _profiles.value = try {
            val a = JSONArray(p.getString(KEY_LIST, "[]"))
            (0 until a.length()).map { BrowserProfile.fromJson(a.getJSONObject(it)) }
                .map { if (it.automatic) it.copy(fingerprint = null) else it }
        } catch (e: Exception) {
            Log.e(TAG, "profile list unreadable", e)
            emptyList()
        }
        sweep()
    }

    /** A WebView profile can only be deleted before it is loaded, so deletions finish on the next start. */
    private fun sweep() {
        val p = prefs ?: return
        if (!supported) return
        val pending = p.getStringSet(KEY_DELETE, emptySet()).orEmpty()
        val left = HashSet<String>()
        try {
            val store = ProfileStore.getInstance()
            for (name in store.allProfileNames) {
                if (name !in pending && !name.startsWith(TEMP_PREFIX)) continue
                try { store.deleteProfile(name) } catch (e: Exception) { if (name in pending) left.add(name) }
            }
        } catch (e: Throwable) {
            Log.w(TAG, "profile clean-up failed: ${e.message}")
            return
        }
        p.edit().putStringSet(KEY_DELETE, left).apply()
    }

    private fun save(list: List<BrowserProfile>) {
        _profiles.value = list
        prefs?.edit()?.putString(KEY_LIST, JSONArray().apply { list.forEach { put(it.toJson()) } }.toString())?.apply()
    }

    fun get(id: String?): BrowserProfile? = id?.let { wanted -> _profiles.value.firstOrNull { it.id == wanted } }

    fun create(name: String, spoof: Boolean, userAgent: String = "", automatic: Boolean = false): BrowserProfile {
        val locales = LocaleList.getDefault()
        val languages = (0 until locales.size()).flatMap { listOf(locales[it].toLanguageTag(), locales[it].language) }.distinct()
        val profile = BrowserProfile(
            id = UUID.randomUUID().toString().replace("-", "").take(12),
            name = name.trim().ifBlank { "Profile ${_profiles.value.size + 1}" },
            userAgent = userAgent.trim(),
            fingerprint = if (spoof) Fingerprint.random(languages) else null,
            automatic = automatic,
        )
        save(_profiles.value + profile)
        return profile
    }

    fun delete(id: String) {
        val profile = get(id) ?: return
        clearData(id)
        prefs?.let { p ->
            p.edit().putStringSet(KEY_DELETE, p.getStringSet(KEY_DELETE, emptySet()).orEmpty() + profile.webProfileName).apply()
        }
        save(_profiles.value.filter { it.id != id })
    }

    fun clearData(id: String) {
        val profile = get(id) ?: return
        if (!supported) return
        try {
            val web = ProfileStore.getInstance().getOrCreateProfile(profile.webProfileName)
            web.cookieManager.removeAllCookies(null)
            web.cookieManager.flush()
            web.webStorage.deleteAllData()
            web.geolocationPermissions.clearAll()
        } catch (e: Throwable) {
            Log.w(TAG, "could not clear ${profile.name}: ${e.message}")
        }
    }

    /** [MODE_PER_TAB] (default), [MODE_SHARED] = the normal browser cookies, or a saved profile's id. */
    var newTabMode: String
        get() {
            val v = prefs?.getString(KEY_ACTIVE, null)
            return if (v == MODE_SHARED || get(v)?.automatic == false) v!! else MODE_PER_TAB
        }
        set(value) { prefs?.edit()?.putString(KEY_ACTIVE, value)?.apply() }

    /** A tab opened from a tab (link, popup, duplicate) keeps its parent's session; any other new tab follows [newTabMode]. */
    fun assignNewTab(tabId: String, parentId: String?) {
        val id = when {
            !supported -> null
            parentId != null -> profileForTab(parentId)?.id
            newTabMode == MODE_SHARED -> null
            newTabMode == MODE_PER_TAB -> create("Tab session", spoof = false, automatic = true).id
            else -> newTabMode
        }
        if (id != null) prefs?.edit()?.putString(KEY_TAB + tabId, id)?.apply()
    }

    /** Take this before reading the saved tabs, so a tab opened meanwhile cannot lose its new session. */
    fun automaticIds(): Set<String> = _profiles.value.filter { it.automatic }.map { it.id }.toSet()

    /** Erases tab sessions whose tab no longer exists. [liveTabIds] must hold every saved and archived tab. */
    fun deleteUnusedTabSessions(liveTabIds: Set<String>, candidates: Set<String>) {
        val used = liveTabIds.mapNotNull { profileForTab(it)?.id }.toSet()
        (candidates - used).forEach { delete(it) }
    }

    fun setUserAgent(id: String, userAgent: String) {
        save(_profiles.value.map { if (it.id == id) it.copy(userAgent = userAgent) else it })
    }

    fun profileForTab(tabId: String): BrowserProfile? = get(prefs?.getString(KEY_TAB + tabId, null))

    /** Must be the first thing done to a new WebView: the engine refuses a profile change once the view has been used. */
    fun bind(webView: WebView, profile: BrowserProfile) {
        check(supported) { "This Android System WebView has no profile support" }
        ProfileStore.getInstance().getOrCreateProfile(profile.webProfileName)
        WebViewCompat.setProfile(webView, profile.webProfileName)
    }

    fun foregroundCookies(): CookieManager {
        val profile = foregroundTabId?.let { profileForTab(it) }
        if (profile == null || !supported) return CookieManager.getInstance()
        return ProfileStore.getInstance().getOrCreateProfile(profile.webProfileName).cookieManager
    }
}
