package com.onyx.browser.nativebridge

import android.content.Context
import android.util.Log
import com.onyx.browser.data.preferences.BrowserPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

object AdBlockEngine {
    private const val TAG = "AdBlockEngine"
    private const val BINARY_CACHE_FILE = "onyx_filters.bin"
    private const val DEFAULT_ASSET_RULES = "easylist_rules.txt"
    private const val BRAVE_RESOURCES_ASSET = "brave-resources.json"

    private const val FALLBACK_MAGIC_HEADER = "ONYX_KT_FALLBACK_V1\n"

    private var isNativeLoaded = false
    private var appContext: Context? = null

    @Volatile
    private var fallbackBlockedDomains: Set<String> = emptySet()

    @Volatile
    private var fallbackGenericCss: String = ""

    init {
        try {
            System.loadLibrary("adblock_bridge")
            isNativeLoaded = true
            Log.i(TAG, "Successfully loaded native library libadblock_bridge.so")
        } catch (_: Throwable) {
            Log.i(TAG, "Native library libadblock_bridge.so not present; using Kotlin filter fallback")
            isNativeLoaded = false
        }
    }

    fun isNativeAvailable(): Boolean = isNativeLoaded

    const val RESOURCE_TYPE_OTHER = 0
    const val RESOURCE_TYPE_SCRIPT = 1
    const val RESOURCE_TYPE_IMAGE = 2
    const val RESOURCE_TYPE_STYLESHEET = 3
    const val RESOURCE_TYPE_SUB_FRAME = 4
    const val RESOURCE_TYPE_XHR = 5
    const val RESOURCE_TYPE_MEDIA = 6
    const val RESOURCE_TYPE_MAIN_FRAME = 7
    const val RESOURCE_TYPE_FONT = 8
    const val RESOURCE_TYPE_PING = 9
    const val RESOURCE_TYPE_WEBSOCKET = 10
    const val RESOURCE_TYPE_OBJECT = 11
    const val RESOURCE_TYPE_POPUP = 12

    data class RequestResult(
        val shouldBlock: Boolean,
        val redirectData: String? = null,
        val rewrittenUrl: String? = null
    )

    data class CosmeticPayload(
        val rawCss: String,
        val scriptletJs: String,
        val generichide: Boolean,
        val exceptionsJson: String,
        val proceduralRules: List<String>
    ) {
        companion object {
            val EMPTY = CosmeticPayload(
                rawCss = "",
                scriptletJs = "",
                generichide = false,
                exceptionsJson = "[]",
                proceduralRules = emptyList()
            )
        }
    }

    private const val MAX_DECISION_CACHE_SIZE = 8192
    private val requestDecisionCache = object : android.util.LruCache<String, RequestResult>(MAX_DECISION_CACHE_SIZE) {}
    private val checkUrlCache = object : android.util.LruCache<String, Boolean>(4096) {}
    private val cosmeticPayloadCache = object : android.util.LruCache<String, CosmeticPayload>(128) {}

    fun clearDecisionCache() {
        requestDecisionCache.evictAll()
        checkUrlCache.evictAll()
        cosmeticPayloadCache.evictAll()
        exceptionsCache.evictAll()
        genericHideCache.evictAll()
    }

    private external fun initEngine(data: ByteArray): Boolean
    private external fun initFromRules(rules: String): ByteArray?
    private external fun loadResources(resourcesJson: String): Boolean
    private external fun checkUrl(url: String, sourceUrl: String, resourceType: String): Boolean
    private external fun checkRequestNative(url: String, sourceUrl: String, resourceType: Int, method: String): String?
    private external fun getCspDirectivesNative(url: String, sourceUrl: String, resourceType: Int, method: String): String?
    private external fun getCosmeticResources(url: String): String?
    private external fun getHiddenClassIdSelectors(classesJson: String, idsJson: String, exceptionsJson: String): String?
    private external fun serializeEngine(): ByteArray?
    private external fun isEngineInitialized(): Boolean

    fun initCompiledEngine(data: ByteArray): Boolean {
        if (data.isEmpty()) return false
        val headerBytes = FALLBACK_MAGIC_HEADER.toByteArray(Charsets.UTF_8)
        val isFallbackCache = data.size >= headerBytes.size &&
            data.copyOfRange(0, headerBytes.size).contentEquals(headerBytes)

        if (!isNativeLoaded) {
            return if (isFallbackCache) {
                parseFallbackCacheBytes(data, headerBytes.size)
            } else {
                false
            }
        }

        if (isFallbackCache) {
            return false
        }
        return try {
            initEngine(data)
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to initialize native engine from binary cache: ${t.message}")
            false
        }
    }

    fun compileRules(rules: String): ByteArray? {
        if (rules.isBlank()) return null
        if (!isNativeLoaded) {
            return compileFallbackRules(rules)
        }
        return try {
            initFromRules(rules)
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to compile rules with native engine; falling back to Kotlin engine: ${t.message}")
            compileFallbackRules(rules)
        }
    }

    private fun compileFallbackRules(rules: String): ByteArray {
        val domains = HashSet<String>(4096)
        val cosmeticSelectors = ArrayList<String>(256)

        for (rawLine in rules.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith('!') || line.startsWith('[') || line.startsWith("@@")) {
                continue
            }
            if (line.startsWith("##")) {
                val selector = line.substring(2).trim()
                if (selector.isNotEmpty() &&
                    !selector.contains(":has(") &&
                    !selector.contains(":has-text(") &&
                    !selector.contains(":style(") &&
                    !selector.startsWith("+js(") &&
                    cosmeticSelectors.size < 400
                ) {
                    cosmeticSelectors.add(selector)
                }
                continue
            }
            if (line.startsWith("||")) {
                val body = line.substring(2)
                val endIdx = body.indexOfFirst { it == '^' || it == '/' || it == '$' || it == '*' }
                val domain = (if (endIdx >= 0) body.substring(0, endIdx) else body).lowercase().trim()
                if (domain.isNotEmpty() &&
                    domain.contains('.') &&
                    !domain.contains('*') &&
                    (endIdx < 0 || body[endIdx] == '^' || (body[endIdx] == '$' && !body.contains("domain=")))
                ) {
                    domains.add(domain)
                }
            }
        }

        fallbackBlockedDomains = domains
        fallbackGenericCss = if (cosmeticSelectors.isNotEmpty()) {
            "${cosmeticSelectors.joinToString(", ")} { display: none !important; }"
        } else {
            ""
        }

        val payload = buildString {
            append(FALLBACK_MAGIC_HEADER)
            append(domains.joinToString("\n"))
        }
        return payload.toByteArray(Charsets.UTF_8)
    }

    private fun parseFallbackCacheBytes(data: ByteArray, offset: Int): Boolean {
        return try {
            val content = String(data, offset, data.size - offset, Charsets.UTF_8)
            val domains = HashSet<String>()
            for (line in content.lineSequence()) {
                val d = line.trim()
                if (d.isNotEmpty()) domains.add(d)
            }
            fallbackBlockedDomains = domains
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun isBlockedByFallback(url: String, sourceUrl: String, resourceType: Int): Boolean {
        if (resourceType == RESOURCE_TYPE_MAIN_FRAME) return false
        val domains = fallbackBlockedDomains
        if (domains.isEmpty()) return false
        val host = extractHost(url) ?: return false
        val sourceHost = extractHost(sourceUrl)
        if (sourceHost != null && (host == sourceHost || host.endsWith(".$sourceHost") || sourceHost.endsWith(".$host"))) {
            return false
        }
        var current = host
        while (true) {
            if (domains.contains(current)) return true
            val dot = current.indexOf('.')
            if (dot < 0) break
            current = current.substring(dot + 1)
            if (!current.contains('.')) break
        }
        return false
    }

    private fun extractHost(url: String): String? {
        if (url.isBlank()) return null
        val schemeEnd = url.indexOf("://")
        val start = if (schemeEnd >= 0) schemeEnd + 3 else 0
        if (start >= url.length) return null
        var end = url.length
        for (i in start until url.length) {
            val c = url[i]
            if (c == '/' || c == '?' || c == '#' || c == ':') {
                end = i
                break
            }
        }
        return if (end > start) url.substring(start, end).lowercase() else null
    }

    suspend fun initialize(context: Context) = withContext(Dispatchers.IO) {
        appContext = context.applicationContext

        try {
            // Pre-load scriptlet/redirect resources (brave-resources.json) into Rust memory first
            // so initEngine() / initFromRules() attaches them on construction without re-serialization.
            loadBraveResources(context)

            val prefs = BrowserPreferences.getInstance(context)
            val currentSig = com.onyx.browser.data.filter.FilterListManager.getCurrentFilterSignature(prefs)
            val isCacheValid = prefs.compiledFilterSignature == currentSig

            val cacheFile = File(context.filesDir, BINARY_CACHE_FILE)
            if (isCacheValid && cacheFile.exists() && cacheFile.length() > 0) {
                val bytes = cacheFile.readBytes()
                val success = initCompiledEngine(bytes)
                if (success) {
                    Log.i(TAG, "AdBlockEngine initialized from serialized binary cache (${bytes.size} bytes)")
                    clearDecisionCache()
                    return@withContext
                } else {
                    Log.w(TAG, "Binary cache format version mismatch. Invalidating cache for full recompile.")
                    cacheFile.delete()
                    prefs.compiledFilterSignature = ""
                }
            } else if (!isCacheValid && cacheFile.exists()) {
                Log.i(TAG, "Filter binary cache signature mismatch or stale. Invalidating cache.")
                cacheFile.delete()
            }

            // Fallback to bundled asset rules for immediate startup protection while FilterListManager merges full lists
            Log.i(TAG, "Initializing AdBlockEngine from bundled rules asset...")
            val assetStream: InputStream = context.assets.open(DEFAULT_ASSET_RULES)
            val rulesText = assetStream.bufferedReader().use { it.readText() }
            val compiledBytes = compileRules(rulesText)
            if (compiledBytes != null && compiledBytes.isNotEmpty()) {
                val tempFile = File(context.filesDir, "$BINARY_CACHE_FILE.tmp")
                try {
                    FileOutputStream(tempFile).use { it.write(compiledBytes) }
                    if (tempFile.exists() && tempFile.length() > 0) {
                        if (cacheFile.exists()) cacheFile.delete()
                        if (!tempFile.renameTo(cacheFile)) {
                            tempFile.copyTo(cacheFile, overwrite = true)
                            tempFile.delete()
                        }
                    }
                } catch (t: Throwable) {
                    Log.e(TAG, "Failed writing base asset binary cache", t)
                    try { tempFile.delete() } catch (_: Exception) {}
                }
                val hasExtraLists = prefs.enabledFilterLists.isNotEmpty() ||
                    prefs.getCustomFilters().any { it.isEnabled } ||
                    prefs.customFilterRules.isNotBlank()
                if (!hasExtraLists) {
                    prefs.compiledFilterSignature = currentSig
                } else {
                    // Leave signature unset so FilterListManager.ensureDefaultFiltersCached compiles all enabled lists
                    prefs.compiledFilterSignature = ""
                }
                Log.i(TAG, "Compiled base asset filter database (${compiledBytes.size} bytes, pendingFullMerge=$hasExtraLists)")
            }

            clearDecisionCache()
        } catch (e: Exception) {
            Log.e(TAG, "Error initializing AdBlockEngine", e)
        }
    }

    /**
     * Loads brave-resources.json into the engine so that +js() scriptlet rules are resolved
     * into actual JS code returned by getCosmeticResources().
     * Without this, injected_script will always be empty and scriptlet-based ad blocking won't work.
     */
    fun loadBraveResources(context: Context) {
        if (!isNativeLoaded) return
        try {
            val json = context.assets.open(BRAVE_RESOURCES_ASSET).bufferedReader().use { it.readText() }
            val success = loadResources(json)
            if (success) {
                Log.i(TAG, "Scriptlet resources (brave-resources.json) loaded successfully")
            } else {
                Log.w(TAG, "Failed to load scriptlet resources from brave-resources.json")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Error loading brave-resources.json: ${t.message}")
        }
    }

    suspend fun updateRulesFromNetwork(context: Context, rulesUrl: String): Boolean = withContext(Dispatchers.IO) {
        return@withContext try {
            val url = URL(rulesUrl)
            val connection = url.openConnection() as HttpURLConnection
            connection.connectTimeout = 15000
            connection.readTimeout = 30000
            connection.requestMethod = "GET"
            connection.connect()

            if (connection.responseCode == HttpURLConnection.HTTP_OK) {
                val rulesText = connection.inputStream.bufferedReader().use { it.readText() }
                val compiledBytes = compileRules(rulesText)
                if (compiledBytes != null && compiledBytes.isNotEmpty()) {
                    val cacheFile = File(context.filesDir, BINARY_CACHE_FILE)
                    val tempFile = File(context.filesDir, "$BINARY_CACHE_FILE.tmp")
                    try {
                        FileOutputStream(tempFile).use { it.write(compiledBytes) }
                        if (tempFile.exists() && tempFile.length() > 0) {
                            if (cacheFile.exists()) cacheFile.delete()
                            if (!tempFile.renameTo(cacheFile)) {
                                tempFile.copyTo(cacheFile, overwrite = true)
                                tempFile.delete()
                            }
                        }
                    } catch (t: Throwable) {
                        Log.e(TAG, "Failed writing updated network binary cache", t)
                        try { tempFile.delete() } catch (_: Exception) {}
                        return@withContext false
                    }
                    BrowserPreferences.getInstance(context).updates.filterLastUpdatedTime = System.currentTimeMillis()
                    Log.i(TAG, "Successfully updated and serialized filter lists (${compiledBytes.size} bytes)")
                    // Reload scriptlet resources after filter update
                    loadBraveResources(context)
                    true
                } else {
                    false
                }
            } else {
                Log.w(TAG, "Failed to download filter rules: HTTP ${connection.responseCode}")
                false
            }
        } catch (e: Exception) {
            Log.e(TAG, "Exception downloading filter rules", e)
            false
        }
    }

    fun checkRequest(url: String, sourceUrl: String, resourceType: Int, method: String = "GET"): RequestResult {
        if (url.isBlank()) return RequestResult(shouldBlock = false)
        val effectiveMethod = if (method.isBlank()) "GET" else method.uppercase()
        val cacheKey = "$effectiveMethod|$resourceType|$url|$sourceUrl"
        requestDecisionCache.get(cacheKey)?.let { return it }

        if (!isNativeLoaded) {
            val blocked = isBlockedByFallback(url, sourceUrl, resourceType)
            val fallbackRes = RequestResult(shouldBlock = blocked)
            requestDecisionCache.put(cacheKey, fallbackRes)
            return fallbackRes
        }

        return try {
            val result = checkRequestNative(url, sourceUrl, resourceType, effectiveMethod)
            val parsedResult = when {
                result == null -> RequestResult(shouldBlock = false)
                result.startsWith("redirect:") -> RequestResult(
                    shouldBlock = true,
                    redirectData = result.removePrefix("redirect:")
                )
                result.startsWith("rewrite:") -> RequestResult(
                    shouldBlock = false,
                    rewrittenUrl = result.removePrefix("rewrite:")
                )
                result == "blocked" -> RequestResult(shouldBlock = true)
                else -> RequestResult(shouldBlock = true)
            }
            requestDecisionCache.put(cacheKey, parsedResult)
            parsedResult
        } catch (t: Throwable) {
            Log.e(TAG, "Error in checkRequestNative", t)
            RequestResult(shouldBlock = false)
        }
    }

    fun checkUrlCached(url: String, sourceUrl: String, resourceType: String): Boolean {
        if (url.isBlank()) return false
        val cacheKey = "$resourceType|$url|$sourceUrl"
        checkUrlCache.get(cacheKey)?.let { return it }
        if (!isNativeLoaded) {
            val res = isBlockedByFallback(url, sourceUrl, RESOURCE_TYPE_OTHER)
            checkUrlCache.put(cacheKey, res)
            return res
        }
        val res = try {
            checkUrl(url, sourceUrl, resourceType)
        } catch (t: Throwable) {
            Log.e(TAG, "Error in checkUrl", t)
            false
        }
        checkUrlCache.put(cacheKey, res)
        return res
    }

    /**
     * Checks if any Content Security Policy (CSP) directives apply to this document/subframe request.
     * Returns null if no directives apply.
     */
    fun getCspDirectives(url: String, sourceUrl: String, resourceType: Int, method: String = "GET"): String? {
        if (!isNativeLoaded || url.isBlank()) return null
        return try {
            val effectiveMethod = if (method.isBlank()) "GET" else method.uppercase()
            getCspDirectivesNative(url, sourceUrl, resourceType, effectiveMethod)?.takeIf { it.isNotBlank() }
        } catch (t: Throwable) {
            Log.e(TAG, "Error in getCspDirectivesNative", t)
            null
        }
    }

    fun shouldBlock(url: String, sourceUrl: String, resourceType: Int, method: String = "GET"): Boolean {
        return checkRequest(url, sourceUrl, resourceType, method).shouldBlock
    }

    /**
     * Evaluates `$removeparam` rules in adblock-rust and returns the cleaned URL if query parameters
     * were stripped and the request itself is not blocked.
     */
    fun getRewrittenUrl(url: String, sourceUrl: String, resourceType: Int, method: String = "GET"): String? {
        if (!isNativeLoaded || url.isBlank() || !url.contains('?')) return null
        val res = checkRequest(url, sourceUrl, resourceType, method)
        if (res.shouldBlock) return null
        val rewritten = res.rewrittenUrl?.takeIf { it.isNotBlank() && it != url } ?: return null
        return if (rewritten.startsWith("http://", ignoreCase = true) ||
            rewritten.startsWith("https://", ignoreCase = true)
        ) {
            rewritten
        } else {
            null
        }
    }

    fun shouldBlock(url: String, sourceUrl: String, resourceType: String, method: String = "GET"): Boolean {
        val typeInt = when (resourceType.lowercase()) {
            "script" -> RESOURCE_TYPE_SCRIPT
            "image" -> RESOURCE_TYPE_IMAGE
            "stylesheet" -> RESOURCE_TYPE_STYLESHEET
            "sub_frame", "subdocument" -> RESOURCE_TYPE_SUB_FRAME
            "xhr", "xmlhttprequest" -> RESOURCE_TYPE_XHR
            "media" -> RESOURCE_TYPE_MEDIA
            "main_frame", "document" -> RESOURCE_TYPE_MAIN_FRAME
            "font" -> RESOURCE_TYPE_FONT
            "ping", "beacon" -> RESOURCE_TYPE_PING
            "websocket" -> RESOURCE_TYPE_WEBSOCKET
            "object" -> RESOURCE_TYPE_OBJECT
            "popup" -> RESOURCE_TYPE_POPUP
            else -> RESOURCE_TYPE_OTHER
        }
        return shouldBlock(url, sourceUrl, typeInt, method)
    }

    /**
     * Fetches and caches all URL-specific cosmetic resources (CSS, promoted :style() rules,
     * scriptlets, generichide, exceptions, and procedural actions) in a single JNI call.
     */
    fun getCosmeticPayload(url: String): CosmeticPayload {
        if (url.isBlank()) return CosmeticPayload.EMPTY
        if (!isNativeLoaded) {
            return if (fallbackGenericCss.isNotEmpty()) {
                CosmeticPayload(
                    rawCss = fallbackGenericCss,
                    scriptletJs = "",
                    generichide = false,
                    exceptionsJson = "[]",
                    proceduralRules = emptyList()
                )
            } else {
                CosmeticPayload.EMPTY
            }
        }
        cosmeticPayloadCache.get(url)?.let { return it }

        return try {
            val json = getCosmeticResources(url)
            if (json.isNullOrEmpty()) {
                cosmeticPayloadCache.put(url, CosmeticPayload.EMPTY)
                return CosmeticPayload.EMPTY
            }
            val obj = JSONObject(json)
            val rawCss = obj.optString("css", "")
            val scriptlet = obj.optString("script", "")
            val generichide = obj.optBoolean("generichide", false)
            val exceptionsJson = obj.optJSONArray("exceptions")?.toString() ?: "[]"
            val procArr = obj.optJSONArray("procedural")
            val procList = if (procArr != null && procArr.length() > 0) {
                ArrayList<String>(procArr.length()).apply {
                    for (i in 0 until procArr.length()) {
                        val item = procArr.optString(i)
                        if (!item.isNullOrBlank()) add(item)
                    }
                }
            } else {
                emptyList()
            }

            val payload = CosmeticPayload(
                rawCss = rawCss,
                scriptletJs = scriptlet,
                generichide = generichide,
                exceptionsJson = exceptionsJson,
                proceduralRules = procList
            )
            cosmeticPayloadCache.put(url, payload)
            exceptionsCache.put(url, exceptionsJson)
            genericHideCache.put(url, generichide)
            payload
        } catch (t: Throwable) {
            Log.e(TAG, "Error parsing getCosmeticResources payload", t)
            CosmeticPayload.EMPTY
        }
    }

    /**
     * Returns procedural filter rules (e.g. :has(), :has-text(), actions) for the given URL.
     */
    fun getProceduralRules(url: String): List<String> {
        if (!isNativeLoaded || url.isBlank()) return emptyList()
        return getCosmeticPayload(url).proceduralRules
    }

    /**
     * Returns cosmetic CSS (hide_selectors + promoted :style() rules) for injection.
     * Returns empty string if none.
     */
    fun getCosmeticCss(url: String): String {
        if (url.isBlank()) return ""
        val css = getCosmeticPayload(url).rawCss
        if (css.isBlank()) return ""
        return sanitizeCosmeticCss(url, css)
    }

    private fun sanitizeCosmeticCss(url: String, rawCss: String): String {
        val lowerUrl = url.lowercase()
        val isYouTube = lowerUrl.contains("youtube.com") || lowerUrl.contains("youtu.be")
        if (!isYouTube) return rawCss

        val ctx = appContext
        if (ctx != null) {
            val prefs = BrowserPreferences.getInstance(ctx)
            val enabled = prefs.enabledFilterLists
            val isYtRecAllowed = enabled.contains("yt_recommendations")
            val isYtDistAllowed = enabled.contains("yt_distractions")
            val isYtShortsAllowed = enabled.contains("yt_shorts")
            // If user has explicitly enabled all relevant YouTube filters, permit the rules
            if (isYtRecAllowed && isYtDistAllowed && isYtShortsAllowed) {
                return rawCss
            }
        }

        // Secondary defense: prevent rogue rules from hiding YouTube's core feed, recommendations,
        // header, search bar, or comments on mobile YouTube unless the specific filter lists are enabled.
        val destructiveSelectors = listOf(
            ".rich-section-content",
            ".ytGridShelfViewModelHost",
            "ytm-topbar-menu-button-renderer",
            ".mobile-topbar-header-content",
            ".mobile-topbar-header-sign-in-button",
            ".pivot-bar-slide-in",
            "ytm-comments-entry-point-header-renderer",
            "ytm-slim-video-metadata-section-renderer",
            ".feed-nudge-wrapper"
        )
        var sanitized = rawCss
        for (sel in destructiveSelectors) {
            if (sanitized.contains(sel)) {
                sanitized = sanitized.replace(Regex("""[^;}]*""" + Regex.escape(sel) + """[^;}]*\{[^}]*\}"""), "")
            }
        }
        return sanitized
    }

    /**
     * Returns scriptlet JS code resolved from +js() cosmetic filter rules for the given URL.
     * This must be injected at document_start before any page scripts run.
     * Returns empty string if no scriptlets apply to this URL.
     */
    fun getScriptletJs(url: String): String {
        if (!isNativeLoaded || url.isBlank()) return ""
        return getCosmeticPayload(url).scriptletJs
    }

    private val exceptionsCache = android.util.LruCache<String, String>(64)
    private val genericHideCache = android.util.LruCache<String, Boolean>(64)

    /**
     * Retrieves exceptions JSON array string for the given URL, caching it.
     */
    fun getExceptionsJson(url: String): String {
        if (!isNativeLoaded || url.isBlank()) return "[]"
        exceptionsCache.get(url)?.let { return it }
        return getCosmeticPayload(url).exceptionsJson
    }

    /**
     * Returns true if generic cosmetic filtering should be suppressed for this URL.
     * Corresponds to the $generichide network filter option.
     */
    fun isGenericHide(url: String): Boolean {
        if (!isNativeLoaded || url.isBlank()) return false
        genericHideCache.get(url)?.let { return it }
        return getCosmeticPayload(url).generichide
    }

    /**
     * Returns matching generic hide CSS selectors for the given classes and IDs, respecting exceptions.
     * - classesJson: JSON array of string class names, e.g. ["ad-box", "banner"]
     * - idsJson: JSON array of string IDs, e.g. ["ad-unit"]
     * - url: Active page URL for retrieving site exceptions and checking $generichide
     * Returns JSON array string of matching CSS selectors, e.g. [".ad-box"]
     */
    fun getHiddenSelectors(classesJson: String, idsJson: String, url: String): String {
        if (!isNativeLoaded) return "[]"
        if (isGenericHide(url)) return "[]"
        return try {
            val exceptionsJson = getExceptionsJson(url)
            getHiddenClassIdSelectors(classesJson, idsJson, exceptionsJson) ?: "[]"
        } catch (t: Throwable) {
            Log.e(TAG, "Error in getHiddenClassIdSelectors", t)
            "[]"
        }
    }
}
