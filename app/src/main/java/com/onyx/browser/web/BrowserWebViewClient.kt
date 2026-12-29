package com.onyx.browser.web

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import com.onyx.browser.data.local.AppDatabase
import com.onyx.browser.data.model.HistoryItem
import com.onyx.browser.data.preferences.BrowserPreferences
import com.onyx.browser.media.MediaPlaybackBridge
import com.onyx.browser.nativebridge.AdBlockEngine
import com.onyx.browser.web.adblock.AdBlockDocumentStart
import com.onyx.browser.web.adblock.AdBlockDomainManager
import com.onyx.browser.web.adblock.DsdHydrationFix
import com.onyx.browser.web.bridge.ChromeEnvironmentBridge
import com.onyx.browser.web.bridge.PasskeyWebAuthnBridge
import com.onyx.browser.web.bridge.TouchBridge
import com.onyx.browser.web.bridge.WebGLCompatibilityBridge
import com.onyx.browser.web.error.SyntheticNavigationState
import com.onyx.browser.web.error.WebErrorHandler
import com.onyx.browser.web.interceptor.AdBlockRequestInterceptor
import com.onyx.browser.web.interceptor.AuthBypassInterceptor
import com.onyx.browser.web.interceptor.HttpsUpgradeInterceptor
import com.onyx.browser.web.interceptor.InterceptRequestContext
import com.onyx.browser.web.interceptor.PrivacyUrlSanitizer
import com.onyx.browser.web.interceptor.RealInterceptorChain
import com.onyx.browser.web.interceptor.RequestInterceptor
import com.onyx.browser.web.navigation.ExternalNavigationHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.ByteArrayInputStream

open class BrowserWebViewClient(
    private val context: Context,
    private val coroutineScope: CoroutineScope,
    private val onUrlChanged: (String) -> Unit,
    private val onPageFinishedCallback: (String) -> Unit,
    private val onPageCommitVisibleCallback: ((WebView, String) -> Unit)? = null,
    /** Callback for tab-level actions. Replaces the old findMainActivity() context walk. */
    private val tabActionCallback: TabActionCallback? = null
) : WebViewClient() {

    private val upgradedUrls = mutableSetOf<String>()
    private val preferences = BrowserPreferences.getInstance(context)
    private val database = AppDatabase.getInstance(context)
    private val externalNavigationHandler = ExternalNavigationHandler(tabActionCallback)

    var onOpenInAppPrompt: ((intent: Intent, appName: String?, fallback: (() -> Unit)?) -> Unit)?
        get() = externalNavigationHandler.onOpenInAppPrompt
        set(value) {
            externalNavigationHandler.onOpenInAppPrompt = value
        }

    @Volatile
    private var currentPageUrl: String = ""
    @Volatile
    private var pendingMainFrameUrl: String? = null
    @Volatile
    private var isMainFrameDocumentLoaded: Boolean = false

    private fun checkAndBreakRedirectLoop(view: WebView?, url: String, fromPageStart: Boolean = false): Boolean =
        externalNavigationHandler.checkAndBreakRedirectLoop(view, url, fromPageStart = fromPageStart)

    internal fun isMetaDomain(domain: String): Boolean =
        PrivacyUrlSanitizer.isMetaDomain(domain)

    internal fun isCaptchaOrAuthUrl(url: String, domain: String): Boolean =
        PrivacyUrlSanitizer.isCaptchaOrAuthUrl(url, domain)

    /**
     * Returns true if the given domain is a known OAuth/SSO/identity/payment provider that
     * requires third-party cookies for login flows to work correctly.
     */
    internal fun isOAuthOrLoginProvider(domain: String): Boolean =
        PrivacyUrlSanitizer.isOAuthOrLoginProvider(domain)

    internal fun isOAuthOrLoginUrl(url: String): Boolean =
        PrivacyUrlSanitizer.isOAuthOrLoginUrl(url)

    fun isStreamingOrMediaPage(url: String): Boolean = Companion.isStreamingOrMediaPage(url)

    fun isMediaOrStreamingHost(host: String): Boolean = Companion.isMediaOrStreamingHost(host)

    fun isMediaUrl(url: String): Boolean = PrivacyUrlSanitizer.isMediaUrl(url)

    private fun isPopupAd(url: String, onyxWv: BrowserWebView?): Boolean {
        if (!preferences.isAdBlockEnabled) return false
        if (url.isBlank() || url == "about:blank") return false

        val reqDomain = preferences.cleanDomain(url)
        if (reqDomain.isBlank()) return false

        // Determine parent tab, parent URL, and parent domain
        val parentTab = onyxWv?.tabId?.let { tabActionCallback?.getTabById(it)?.parentId }?.let { tabActionCallback?.getTabById(it) }
        val parentUrl = parentTab?.url ?: currentPageUrl
        val parentDomain = preferences.cleanDomain(parentUrl)

        // 1. Check if it is an approved authentication, SSO, payment, or security flow
        val isAuthOrSecurityFlow = isOAuthOrLoginProvider(reqDomain) ||
                isOAuthOrLoginProvider(parentDomain) ||
                isMetaDomain(reqDomain) ||
                isCaptchaOrAuthUrl(url, reqDomain) ||
                isOAuthOrLoginUrl(url) ||
                (onyxWv?.isWithinOAuthGracePeriod() == true)
        if (isAuthOrSecurityFlow) return false

        // 2. Check if it is the same domain or subdomain as the parent tab
        val isSameSite = parentDomain.isNotBlank() && (
                reqDomain == parentDomain ||
                reqDomain.endsWith(".$parentDomain") ||
                parentDomain.endsWith(".$reqDomain")
        )
        if (isSameSite) return false

        // 3. Popunder / betting / redirect heuristics
        if (isBettingOrAdUrl(url, reqDomain)) {
            return true
        }

        // 4. Query Brave adblock native engine for explicit $popup rules
        val effectiveSourceUrl = if (parentUrl.isNotBlank()) parentUrl else currentPageUrl
        if (AdBlockEngine.checkUrlCached(url, effectiveSourceUrl, "popup")) {
            return true
        }

        // 5. If parent tab is a streaming/video/anime media player, ALL non-auth cross-domain popups are clickjacks/ads!
        val isParentStreamingOrMedia = isStreamingOrMediaPage(parentUrl) ||
                isMediaOrStreamingHost(parentDomain) ||
                MediaPlaybackBridge.isVideoAvailableForTab(parentTab?.id)
        if (isParentStreamingOrMedia) {
            return true
        }

        return false
    }

    /**
     * Ordered Chain of Responsibility pipeline for subresource network interception:
     * 1. [HttpsUpgradeInterceptor]: Blocks cleartext HTTP subresources in Strict HTTPS mode (preserving media & LAN/localhost).
     * 2. [AuthBypassInterceptor]: Early pass-through for CAPTCHA challenges, OAuth/SSO providers, active OAuth grace periods, and media streams.
     * 3. [AdBlockRequestInterceptor]: Social tracker blocking, script blocking, CNAME uncloaking, and Rust AdBlockEngine evaluation.
     */
    val requestInterceptors: List<RequestInterceptor> = listOf(
        HttpsUpgradeInterceptor(
            preferences = preferences,
            onBlockedSubresource = { ctx ->
                recordBlockedRequest(ctx.view)
                val requestOrigin = getHeaderCaseInsensitive(ctx.request.requestHeaders, "Origin")
                createBlockedResponse(ctx.resourceType, ctx.requestUrl, requestOrigin)
            }
        ),
        AuthBypassInterceptor(
            preferences = preferences,
            currentPageUrlProvider = { currentPageUrl },
            onBlockedRequest = { v -> recordBlockedRequest(v) }
        ),
        AdBlockRequestInterceptor(
            preferences = preferences,
            currentPageUrlProvider = { currentPageUrl },
            detectResourceTypeInt = { req -> detectResourceTypeInt(req) },
            getRequestOrigin = { req -> getHeaderCaseInsensitive(req.requestHeaders, "Origin") },
            createBlockedResponse = { resType, reqUrl, reqOrigin -> createBlockedResponse(resType, reqUrl, reqOrigin) },
            createSurrogateResponse = { redirect, resType, reqOrigin -> createSurrogateResponse(redirect, resType, reqOrigin) },
            onBlockedRequest = { v -> recordBlockedRequest(v) }
        )
    )

    companion object {
        private val TRANSPARENT_1X1_PNG: ByteArray = byteArrayOf(
            137.toByte(), 80, 78, 71, 13, 10, 26, 10, 0, 0, 0, 13, 73, 72, 68, 82, 0, 0, 0, 1, 0, 0, 0, 1, 8, 4, 0, 0, 0,
            181.toByte(), 28, 12, 2, 0, 0, 0, 11, 73, 68, 65, 84, 120, 218.toByte(), 99, 100, 96, 0, 0, 0, 6, 0, 2, 48,
            129.toByte(), 208.toByte(), 47, 0, 0, 0, 0, 73, 69, 78, 68, 174.toByte(), 66, 96, 130.toByte()
        )
        private val EMPTY_VAST_BYTES: ByteArray =
            "<?xml version=\"1.0\" encoding=\"UTF-8\"?><VAST version=\"3.0\"/>".toByteArray(java.nio.charset.StandardCharsets.UTF_8)
        private val BLOCKED_SUBFRAME_BYTES: ByteArray =
            "<!-- blocked subframe -->".toByteArray(java.nio.charset.StandardCharsets.UTF_8)
        private val BLOCKED_MAIN_FRAME_HTML_BYTES: ByteArray =
            "<!DOCTYPE html><html><head><title>Blocked by Manta Shields</title></head><body></body></html>".toByteArray(java.nio.charset.StandardCharsets.UTF_8)
        private val BLOCKED_STORAGE_ACCESS_BYTES: ByteArray =
            "Access to private app storage is blocked.".toByteArray(java.nio.charset.StandardCharsets.UTF_8)
        private val GSI_STUB_BYTES: ByteArray = """
            window.google = window.google || {};
            window.google.accounts = window.google.accounts || {};
            window.google.accounts.id = {
                initialize: function() {},
                prompt: function() {},
                renderButton: function() {},
                disableAutoSelect: function() {},
                storeCredential: function() {},
                cancel: function() {},
                revoke: function() {}
            };
        """.trimIndent().toByteArray(java.nio.charset.StandardCharsets.UTF_8)

        // Pre-allocated static header maps for zero-allocation fast-paths
        private val WILDCARD_CORS_HEADERS: Map<String, String> = mapOf(
            "Access-Control-Allow-Origin" to "*",
            "Access-Control-Allow-Methods" to "GET, POST, OPTIONS, HEAD",
            "Access-Control-Allow-Headers" to "*",
            "Cache-Control" to "no-store, no-cache, must-revalidate, max-age=0"
        )
        private val EMPTY_403_WILDCARD_HEADERS: Map<String, String> = mapOf(
            "Access-Control-Allow-Origin" to "*",
            "Access-Control-Allow-Methods" to "GET, POST, OPTIONS, HEAD",
            "Access-Control-Allow-Headers" to "*",
            "Cache-Control" to "no-store, no-cache, must-revalidate, max-age=0",
            "Content-Length" to "0"
        )
        private val EMPTY_403_NO_HEADERS: Map<String, String> = mapOf(
            "Content-Length" to "0"
        )
        private val EMPTY_JS_WILDCARD_HEADERS: Map<String, String> = mapOf(
            "Access-Control-Allow-Origin" to "*",
            "Access-Control-Allow-Methods" to "GET, POST, OPTIONS, HEAD",
            "Access-Control-Allow-Headers" to "*",
            "Cache-Control" to "no-store, no-cache, must-revalidate, max-age=0",
            "Content-Type" to "application/javascript; charset=utf-8",
            "Content-Length" to "0"
        )
        private val EMPTY_CSS_WILDCARD_HEADERS: Map<String, String> = mapOf(
            "Access-Control-Allow-Origin" to "*",
            "Access-Control-Allow-Methods" to "GET, POST, OPTIONS, HEAD",
            "Access-Control-Allow-Headers" to "*",
            "Cache-Control" to "no-store, no-cache, must-revalidate, max-age=0",
            "Content-Type" to "text/css; charset=utf-8",
            "Content-Length" to "0"
        )
        private val EMPTY_FONT_WILDCARD_HEADERS: Map<String, String> = mapOf(
            "Access-Control-Allow-Origin" to "*",
            "Access-Control-Allow-Methods" to "GET, POST, OPTIONS, HEAD",
            "Access-Control-Allow-Headers" to "*",
            "Cache-Control" to "no-store, no-cache, must-revalidate, max-age=0",
            "Content-Type" to "font/woff2",
            "Content-Length" to "0"
        )
        private val EMPTY_MEDIA_WILDCARD_HEADERS: Map<String, String> = mapOf(
            "Access-Control-Allow-Origin" to "*",
            "Access-Control-Allow-Methods" to "GET, POST, OPTIONS, HEAD",
            "Access-Control-Allow-Headers" to "*",
            "Cache-Control" to "no-store, no-cache, must-revalidate, max-age=0",
            "Content-Type" to "video/mp4",
            "Content-Length" to "0"
        )
        private val EMPTY_TEXT_WILDCARD_HEADERS: Map<String, String> = mapOf(
            "Access-Control-Allow-Origin" to "*",
            "Access-Control-Allow-Methods" to "GET, POST, OPTIONS, HEAD",
            "Access-Control-Allow-Headers" to "*",
            "Cache-Control" to "no-store, no-cache, must-revalidate, max-age=0",
            "Content-Type" to "text/plain; charset=utf-8",
            "Content-Length" to "0"
        )
        private val EMPTY_PNG_WILDCARD_HEADERS: Map<String, String> = mapOf(
            "Access-Control-Allow-Origin" to "*",
            "Access-Control-Allow-Methods" to "GET, POST, OPTIONS, HEAD",
            "Access-Control-Allow-Headers" to "*",
            "Cache-Control" to "no-store, no-cache, must-revalidate, max-age=0",
            "Content-Type" to "image/png",
            "Content-Length" to TRANSPARENT_1X1_PNG.size.toString()
        )
        private val EMPTY_VAST_WILDCARD_HEADERS: Map<String, String> = mapOf(
            "Access-Control-Allow-Origin" to "*",
            "Access-Control-Allow-Methods" to "GET, POST, OPTIONS, HEAD",
            "Access-Control-Allow-Headers" to "*",
            "Cache-Control" to "no-store, no-cache, must-revalidate, max-age=0",
            "Content-Type" to "text/xml; charset=utf-8",
            "Content-Length" to EMPTY_VAST_BYTES.size.toString()
        )
        private val BLOCKED_SUBFRAME_WILDCARD_HEADERS: Map<String, String> = mapOf(
            "Access-Control-Allow-Origin" to "*",
            "Access-Control-Allow-Methods" to "GET, POST, OPTIONS, HEAD",
            "Access-Control-Allow-Headers" to "*",
            "Cache-Control" to "no-store, no-cache, must-revalidate, max-age=0",
            "Content-Type" to "text/html; charset=utf-8",
            "Content-Length" to BLOCKED_SUBFRAME_BYTES.size.toString()
        )
        private val BLOCKED_MAIN_FRAME_WILDCARD_HEADERS: Map<String, String> = mapOf(
            "Access-Control-Allow-Origin" to "*",
            "Content-Type" to "text/html; charset=utf-8",
            "Content-Length" to BLOCKED_MAIN_FRAME_HTML_BYTES.size.toString()
        )
        private val BLOCKED_STORAGE_ACCESS_HEADERS: Map<String, String> = mapOf(
            "Content-Length" to BLOCKED_STORAGE_ACCESS_BYTES.size.toString()
        )
        private val GSI_STUB_HEADERS: Map<String, String> = mapOf(
            "Access-Control-Allow-Origin" to "*",
            "Content-Type" to "application/javascript; charset=utf-8",
            "Content-Length" to GSI_STUB_BYTES.size.toString()
        )

        fun isStreamingOrMediaPage(url: String): Boolean {
            if (url.isBlank()) return false
            val lower = url.lowercase()
            val host = try { Uri.parse(url).host?.lowercase() ?: "" } catch (_: Exception) { "" }
            val streamingHostKeywords = listOf(
                "anime", "stream", "movie", "video", "watch", "film", "cinema", "player", "embed",
                "tube", "crunchyroll", "funimation", "hidive", "dailymotion", "vimeo", "twitch",
                "bilibili", "animesalt", "aniwatch", "zoro", "9anime", "gogoanime", "kissonline",
                "kickassanime", "hianime", "kaido", "allanime", "flv", "hls", "sflix", "flixtor",
                "soap2day", "hurawatch", "solarmovie", "fmovies", "lookmovie", "bflix", "cineb",
                "cuevana", "pelisplus", "braflix", "pressplay", "doodstream", "rabbitstream",
                "streamff", "vidcloud", "vidplay", "vidsrc", "streamplay", "vload", "uqload",
                "streamhub", "voe.sx", "vidoza", "filelions", "dropload", "streamrapid"
            )
            if (streamingHostKeywords.any { host.contains(it) }) return true
            val streamingPathKeywords = listOf(
                "/episode/", "/watch/", "/series/", "/movie/", "/video/", "/stream/", "/player/", "/embed/", "/play/"
            )
            return streamingPathKeywords.any { lower.contains(it) }
        }

        fun isMediaOrStreamingHost(host: String): Boolean {
            if (host.isBlank()) return false
            val lower = host.lowercase()
            val mediaHostKeywords = listOf(
                "ravok", "abyss", "fireplayer", "jwpcdn", "jwplayer", "jwplatform", "brightcove",
                "wistia", "kaltura", "mux.com", "cloudflarestream", "mediadelivery.net", "b-cdn.net",
                "vdocipher", "sproutvideo", "streamtape", "megacloud", "vidstream", "dood",
                "mixdrop", "mp4upload", "filemoon", "streamwish", "streamhide", "vidmoly",
                "upstream", "cloudstream", "vidsrc", "2embed", "autoembed", "superembed",
                "multiembed", "storage.fireplayer", "fireplayer.stream", "rabbitstream", "vidcloud",
                "vidplay", "doodstream", "dropload", "filelions", "voe.sx", "uqload", "vidoza",
                "hydrax", "lulustream", "vtube", "streamvid", "rumble.com", "odysee.com",
                "bitchute.com", "ok.ru", "vkvideo", "sibnet.ru"
            )
            if (mediaHostKeywords.any { lower.contains(it) }) return true
            if (lower.endsWith(".stream") || lower.endsWith(".video") || lower.endsWith(".watch")) return true
            return false
        }

        fun isBettingOrAdUrl(url: String, domain: String = ""): Boolean {
            if (url.isBlank()) return false
            val cleanDomain = if (domain.isNotBlank()) domain.lowercase() else try { Uri.parse(url).host?.lowercase() ?: "" } catch (_: Exception) { "" }
            val lowerUrl = url.lowercase()

            val bettingKeywords = listOf(
                "1xbet", "betway", "stake.", "dafabet", "bet365", "mostbet", "parimatch", "melbet",
                "cloudbet", "spinbetter", "888casino", "bcgame", "1win", "vulkan", "pin-up", "betwinner",
                "bet9ja", "betfair", "linebet", "megapari", "sportybet", "bwin", "betano", "betsson",
                "caliente", "betclic", "roobet", "rollbit", "duelbits", "gamdom", "csgoroll", "lootbet",
                "ggbet", "casino", "poker", "jackpot", "slot", "betting", "bookmaker", "roulette"
            )
            if (bettingKeywords.any { cleanDomain.contains(it) }) return true

            val adRedirectKeywords = listOf(
                "onclickalgo", "admaven", "monetag", "hilltopads", "propellerads", "clickadu", "exoclick",
                "trafficjunky", "juicyads", "adcash", "popcash", "popads", "adsterra", "trafficfactory",
                "mgid", "realsrv", "zeroredirect", "adf.ly", "ouo.io", "linkvertise", "adnxs", "adkeeper",
                "bidvertiser", "clickaine", "adxprts", "tsyndicate", "yllix", "clksite", "clkmg", "popmyads",
                "adkernel", "revenuehits", "infolinks", "ad-maven", "deloton", "highperformancegate",
                "effectivecpmgate", "whomeverwhomever", "terraclicks", "tubecorp", "adclick", "clickguard",
                "richads", "galaksion", "syndication", "trafficstars", "trafficforce", "adtng", "ero-advertising"
            )
            if (adRedirectKeywords.any { cleanDomain.contains(it) }) return true

            val adParamKeywords = listOf(
                "/click/", "/redirect/", "?af=", "&s2=", "/popunder/", "utm_medium=pop",
                "ref=bet", "affiliate=bet", "tag=casino", "aff_id=", "offer_id=", "sub_id="
            )
            if (adParamKeywords.any { lowerUrl.contains(it) }) return true

            return false
        }

        private const val DOCUMENT_IDLE_DELAY_MS = 500L
    }

    private fun buildCorsHeaders(requestOrigin: String?): Map<String, String> {
        val validOrigin = requestOrigin?.trim()?.takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
        return if (validOrigin != null) {
            mapOf(
                "Access-Control-Allow-Origin" to validOrigin,
                "Access-Control-Allow-Credentials" to "true",
                "Access-Control-Allow-Methods" to "GET, POST, OPTIONS, HEAD",
                "Access-Control-Allow-Headers" to "*",
                "Vary" to "Origin",
                "Cache-Control" to "no-store, no-cache, must-revalidate, max-age=0"
            )
        } else {
            WILDCARD_CORS_HEADERS
        }
    }

    private fun createBlockedResponse(
        resourceType: String,
        requestUrl: String = "",
        requestOrigin: String? = null
    ): WebResourceResponse {
        val corsHeaders = buildCorsHeaders(requestOrigin)
        val isWildcard = (corsHeaders === WILDCARD_CORS_HEADERS)

        // Check if request is an XHR/fetch VAST / VMAP XML ad tag (never <script>, <img>, or <iframe>):
        // return valid empty VAST XML so video players (JWPlayer, VideoJS, IMA SDK, FluidPlayer)
        // immediately skip ads without XML parse errors or credentialed CORS failures.
        val lowerUrl = requestUrl.lowercase()
        val cleanPath = lowerUrl.substringBefore('?').substringBefore('#')
        val isNonXmlAsset = cleanPath.endsWith(".js") || cleanPath.endsWith(".mjs") ||
                cleanPath.endsWith(".css") || cleanPath.endsWith(".html") || cleanPath.endsWith(".htm") ||
                cleanPath.endsWith(".png") || cleanPath.endsWith(".jpg") || cleanPath.endsWith(".jpeg") ||
                cleanPath.endsWith(".gif") || cleanPath.endsWith(".svg") || cleanPath.endsWith(".webp")
        val isXhrOrOther = resourceType == "xmlhttprequest" || resourceType == "xhr" || resourceType == "other"
        val isVastOrVmapTag = isXhrOrOther && !isNonXmlAsset && (
                lowerUrl.contains("vast") || lowerUrl.contains("vmap") ||
                lowerUrl.contains("/pagead/ads?") || lowerUrl.contains("doubleclick.net/gampad/") ||
                lowerUrl.contains("ad-vast") || lowerUrl.contains("spotxchange") ||
                lowerUrl.contains("fwmrm.net/ad/")
        )

        if (isVastOrVmapTag) {
            val headers = if (isWildcard) {
                EMPTY_VAST_WILDCARD_HEADERS
            } else {
                corsHeaders + mapOf(
                    "Content-Type" to "text/xml; charset=utf-8",
                    "Content-Length" to EMPTY_VAST_BYTES.size.toString()
                )
            }
            return WebResourceResponse(
                "text/xml",
                "UTF-8",
                200,
                "OK",
                headers,
                ByteArrayInputStream(EMPTY_VAST_BYTES)
            )
        }

        // Return HTTP 403 Forbidden with permissive CORS headers.
        // In-page fetch() and XMLHttpRequest calls are intercepted by the stealth client proxies
        // in AdBlockDocumentStart (throwing TypeError: net::ERR_BLOCKED_BY_CLIENT / onerror),
        // while DOM subresources (<script>, <img>, <iframe>) receive HTTP 403 and trigger onerror.
        val headers = if (isWildcard) {
            EMPTY_403_WILDCARD_HEADERS
        } else {
            corsHeaders + ("Content-Length" to "0")
        }
        return WebResourceResponse(
            "text/plain",
            "UTF-8",
            403,
            "Blocked by Manta Shields",
            headers,
            EmptyInputStream
        )
    }

    private fun createSurrogateResponse(
        redirectData: String,
        resourceType: String,
        requestOrigin: String? = null
    ): WebResourceResponse? {
        return try {
            val corsHeaders = buildCorsHeaders(requestOrigin)

            if (redirectData.startsWith("data:", ignoreCase = true)) {
                val commaIndex = redirectData.indexOf(',')
                if (commaIndex != -1) {
                    val meta = redirectData.substring(5, commaIndex)
                    val body = redirectData.substring(commaIndex + 1)
                    val isBase64 = meta.contains(";base64", ignoreCase = true)
                    val mimeType = meta.substringBefore(';').ifBlank {
                        when {
                            resourceType == "image" -> "image/png"
                            resourceType == "xml" || redirectData.contains("<VAST") || redirectData.contains("<vmap") -> "text/xml"
                            else -> "application/javascript"
                        }
                    }
                    val bytes = if (isBase64) {
                        Base64.decode(body, Base64.DEFAULT)
                    } else {
                        Uri.decode(body).toByteArray(Charsets.UTF_8)
                    }
                    return WebResourceResponse(
                        mimeType,
                        "UTF-8",
                        200,
                        "OK",
                        corsHeaders + mapOf(
                            "Content-Type" to "$mimeType; charset=utf-8",
                            "Content-Length" to bytes.size.toString()
                        ),
                        ByteArrayInputStream(bytes)
                    )
                }
            }

            val mime = when {
                resourceType == "image" -> "image/png"
                resourceType == "xml" || redirectData.startsWith("<?xml") || redirectData.contains("<VAST") || redirectData.contains("<vmap") -> "text/xml"
                else -> "application/javascript"
            }
            val bytes = redirectData.toByteArray(Charsets.UTF_8)
            WebResourceResponse(
                mime,
                "UTF-8",
                200,
                "OK",
                corsHeaders + mapOf(
                    "Content-Type" to "$mime; charset=utf-8",
                    "Content-Length" to bytes.size.toString()
                ),
                ByteArrayInputStream(bytes)
            )
        } catch (t: Throwable) {
            null
        }
    }

    private fun recordBlockedRequest(view: WebView?) {
        preferences.incrementBlockedRequests()
        (view as? BrowserWebView)?.incrementPageBlockedCount()
    }

    override fun shouldInterceptRequest(
        view: WebView?,
        request: WebResourceRequest?
    ): WebResourceResponse? {
        if (request == null) return null

        val reqUri = request.url ?: return null

        // 0. Secure Local Asset Isolation via WebViewAssetLoader (HTTPS virtual origins)
        val virtualAssetResponse = LocalFileLoader.interceptVirtualAsset(context, reqUri)
        if (virtualAssetResponse != null) {
            return virtualAssetResponse
        }

        return try {
            val url = reqUri.toString()

            // Track current page URL and check main frame document against ad/domain blocklists
            if (request.isForMainFrame) {
                if (!isSyntheticOrDataUrl(url)) {
                    (view as? BrowserWebView)?.hasActiveMediaSubresource = false
                    currentPageUrl = url
                    pendingMainFrameUrl = url
                    (view as? BrowserWebView)?.let {
                        it.pendingMainFrameUrl = url
                    }
                }
                
                // Intercept local files (HTML, MHTML, MHT, Markdown, Plain Text) for main frame
                if (url.startsWith("content://", ignoreCase = true) || url.startsWith("file://", ignoreCase = true)) {
                    // Never intercept android assets or resources
                    if (url.startsWith("file:///android_asset/", ignoreCase = true) || url.startsWith("file:///android_res/", ignoreCase = true)) {
                        return null
                    }
                    val onyxWv = view as? BrowserWebView
                    if (url.startsWith("file://", ignoreCase = true) && LocalFileLoader.isSensitiveOrRestrictedPath(context, url)) {
                        if (!LocalFileLoader.isAuthorizedPreviewForTab(onyxWv?.tabId, url)) {
                            return WebResourceResponse(
                                "text/plain",
                                "UTF-8",
                                403,
                                "Forbidden",
                                BLOCKED_STORAGE_ACCESS_HEADERS,
                                ByteArrayInputStream(BLOCKED_STORAGE_ACCESS_BYTES)
                            )
                        }
                    }
                    val lower = url.lowercase()
                    // CRITICAL: Chromium native Blink MHTML parser handles file:// .mht/.mhtml URLs.
                    // Returning null allows Chromium to parse multipart/related natively without black screens!
                    if (url.startsWith("file://", ignoreCase = true) && (lower.endsWith(".mht") || lower.endsWith(".mhtml"))) {
                        return null
                    }
                    val localResponse = LocalFileLoader.interceptLocalFile(context, url)
                    if (localResponse != null) {
                        return localResponse
                    }
                }

                // Check main frame ad blocking (Domain Blocking / Interstitial Redirection - Brave Parity)
                if (url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)) {
                    val pageDomain = preferences.cleanDomain(currentPageUrl)
                    val reqDomain = preferences.cleanDomain(url)
                    val isWhitelisted = preferences.isDomainWhitelisted(pageDomain) || preferences.isDomainWhitelisted(reqDomain)

                    if (preferences.isAdBlockEnabled && !isWhitelisted) {
                        val onyxWv = view as? BrowserWebView
                        // Only the first navigation of a not-yet-displayed popup is checked as a popup ad.
                        if (onyxWv != null && onyxWv.isPopupPendingDisplay && isPopupAd(url, onyxWv)) {
                            recordBlockedRequest(view)
                            onyxWv.post {
                                val tabId = onyxWv.tabId
                                if (tabId.isNotBlank()) {
                                    tabActionCallback?.closeTab(tabId)
                                }
                            }
                            return WebResourceResponse(
                                "text/html",
                                "UTF-8",
                                403,
                                "Blocked by Manta Shields",
                                BLOCKED_MAIN_FRAME_WILDCARD_HEADERS,
                                ByteArrayInputStream(BLOCKED_MAIN_FRAME_HTML_BYTES)
                            )
                        }
                    }
                }
                
                return null
            }

            // Only process http/https network requests for adblocking; intercept local sub-resources
            if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) {
                if (url.startsWith("file:///android_asset/", ignoreCase = true) || url.startsWith("file:///android_res/", ignoreCase = true)) {
                    return null
                }
                if (url.startsWith("file://", ignoreCase = true) || url.startsWith("content://", ignoreCase = true)) {
                    val onyxWv = view as? BrowserWebView
                    if (url.startsWith("file://", ignoreCase = true) && LocalFileLoader.isSensitiveOrRestrictedPath(context, url)) {
                        if (!LocalFileLoader.isAuthorizedPreviewForTab(onyxWv?.tabId, url)) {
                            return WebResourceResponse("text/plain", "UTF-8", 403, "Forbidden", EMPTY_403_NO_HEADERS, EmptyInputStream)
                        }
                    }
                    return LocalFileLoader.interceptLocalSubResource(context, url)
                }
                return null
            }

            val requestOrigin = getHeaderCaseInsensitive(request.requestHeaders, "Origin")
            val pageUrl = run {
                val headers = request.requestHeaders
                getHeaderCaseInsensitive(headers, "Referer")
                    ?: requestOrigin
                    ?: currentPageUrl.takeIf { it.isNotBlank() }
                    ?: (view as? BrowserWebView)?.url?.takeIf { it.isNotBlank() }
                    ?: (view as? WebView)?.url?.takeIf { it.isNotBlank() }
                    ?: ""
            }

            val pageDomain = preferences.cleanDomain(pageUrl)
            val reqDomain = preferences.cleanDomain(url)
            val resourceType = detectResourceType(request)
            val isThirdParty = PrivacyUrlSanitizer.isThirdPartyDomain(reqDomain, pageDomain)

            val interceptContext = InterceptRequestContext(
                view = view,
                onyxWebView = view as? BrowserWebView,
                request = request,
                requestUrl = url,
                requestHost = reqDomain,
                pageUrl = pageUrl,
                pageHost = pageDomain,
                isMainFrame = request.isForMainFrame,
                resourceType = resourceType,
                isThirdParty = isThirdParty
            )

            RealInterceptorChain(
                interceptors = requestInterceptors,
                index = 0,
                context = interceptContext
            ).proceed(interceptContext)
        } catch (t: Throwable) {
            null
        }
    }

    override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
        val didCrash = detail?.didCrash() ?: false
        android.util.Log.w("BrowserWebViewClient", "WebView render process exited: didCrash=$didCrash")

        try {
            val onyxWv = view as? BrowserWebView
            val tabId = onyxWv?.tabId
            (view?.parent as? android.view.ViewGroup)?.removeView(view)
            if (tabActionCallback != null && !tabId.isNullOrBlank()) {
                // TabCoordinator.handleRendererCrash evicts and calls destroySafely(isRendererDead = true) once
                tabActionCallback.onRendererCrash(tabId)
            } else if (onyxWv != null) {
                onyxWv.destroySafely(isRendererDead = true)
            } else {
                view?.destroy()
            }
        } catch (t: Throwable) {
            android.util.Log.w("BrowserWebViewClient", "Handled onRenderProcessGone cleanup", t)
        }

        // Return true to prevent host application termination by the OS
        return true
    }

    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
        if (request == null) return false
        val uri = request.url ?: return false
        return handleUrlLoading(view, uri, request.isForMainFrame, request.hasGesture(), request.isRedirect)
    }

    @Deprecated("Deprecated in Java", ReplaceWith("handleUrlLoading(view, Uri.parse(url), true)"))
    override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        return handleUrlLoading(view, Uri.parse(url), isForMainFrame = true)
    }

    private fun handleUrlLoading(
        view: WebView?,
        uri: Uri,
        isForMainFrame: Boolean,
        hasGesture: Boolean = true,
        isRedirect: Boolean = false
    ): Boolean {
        return try {
            val url = uri.toString()
            val normalizedUrl = url.trimEnd('/')
            val scheme = uri.scheme?.lowercase() ?: ""

            // ── One-Tap UserScript Web Install Interception ───────────────────────
            if (com.onyx.browser.userscript.UserScriptManager.isUserScriptUrl(url)) {
                findFragmentActivity(view?.context)?.let { act ->
                    view?.post {
                        com.onyx.browser.ui.settings.userscript.InstallUserScriptBottomSheet.show(act.supportFragmentManager, url)
                    }
                    return true
                }
            }

            if (isForMainFrame && url.isNotBlank() && !isSyntheticOrDataUrl(url)) {
                if (checkAndBreakRedirectLoop(view, url)) {
                    return true
                }
                pendingMainFrameUrl = url
                isMainFrameDocumentLoaded = false
                (view as? BrowserWebView)?.let {
                    it.pendingMainFrameUrl = url
                    it.isMainFrameDocumentLoaded = false
                    it.applyUserAgentForUrl(url)
                }
            }

            // ── Tracking URL Cleanup (strip tracking query params) ─────────────────
            val host = uri.host?.lowercase() ?: ""
            val isAuthOrMeta = isMetaDomain(host) || isCaptchaOrAuthUrl(url, host) ||
                    isOAuthOrLoginProvider(host) || isOAuthOrLoginUrl(url) ||
                    host.contains("login") || host.contains("auth") || host.contains("checkpoint")

            if (isAuthOrMeta) {
                (view as? BrowserWebView)?.let { wv ->
                    wv.lastOAuthInteractionTimestamp = System.currentTimeMillis()
                    try {
                        wv.cookieManager.setAcceptCookie(true)
                        wv.cookieManager.setAcceptThirdPartyCookies(view, true)
                    } catch (_: Exception) {}
                }
            }

            if (isForMainFrame && preferences.isAutoRedirectTrackingUrlsEnabled &&
                (scheme == "http" || scheme == "https")) {
                // 1. Always unwrap outbound bounce / link-shim URLs (including l.facebook.com, l.instagram.com,
                //    google.com/url, youtube.com/redirect, out.reddit.com, and Brave debounce.json hosts).
                var cleaned = PrivacyUrlSanitizer.unwrapTrackingRedirect(url)
                val cleanedHost = try { Uri.parse(cleaned).host?.lowercase() ?: host } catch (_: Exception) { host }
                val isGenuineAuthFlow = isCaptchaOrAuthUrl(cleaned, cleanedHost) ||
                        isOAuthOrLoginUrl(cleaned) ||
                        cleanedHost.contains("login") || cleanedHost.contains("auth") || cleanedHost.contains("checkpoint")
                if (!isGenuineAuthFlow) {
                    cleaned = stripTrackingParams(cleaned)
                    if (preferences.isAdBlockEnabled && !preferences.isDomainWhitelisted(cleanedHost)) {
                        val nativeRewrite = AdBlockEngine.getRewrittenUrl(
                            url = cleaned,
                            sourceUrl = currentPageUrl.ifBlank { cleaned },
                            resourceType = AdBlockEngine.RESOURCE_TYPE_MAIN_FRAME
                        )
                        // A query-only rewrite must keep scheme/host/port; never navigate to a mangled origin.
                        if (!nativeRewrite.isNullOrBlank() && PrivacyUrlSanitizer.hasSameOrigin(cleaned, nativeRewrite)) {
                            cleaned = nativeRewrite
                        }
                    }
                }
                if (preferences.isAutoRedirectAmpEnabled) {
                    resolveAmpUrl(cleaned)?.let { ampResolved ->
                        cleaned = ampResolved
                    }
                }
                if (cleaned != url) {
                    externalNavigationHandler.uncountNavigation(url)
                    postMainFrameLoad(view, url, cleaned)
                    return true
                }
            }

            // ── AMP Redirect ───────────────────────────────────────────────────────
            if (isForMainFrame && preferences.isAutoRedirectAmpEnabled &&
                (scheme == "http" || scheme == "https")) {
                val canonical = resolveAmpUrl(url)
                if (canonical != null && canonical != url) {
                    val finalCanonical = if (preferences.isAutoRedirectTrackingUrlsEnabled) {
                        stripTrackingParams(canonical)
                    } else {
                        canonical
                    }
                    externalNavigationHandler.uncountNavigation(url)
                    postMainFrameLoad(view, url, finalCanonical)
                    return true
                }
            }

            // ── HTTPS Upgrade ─────────────────────────────────────────────────────
            val httpsMode = preferences.httpsUpgradeMode
            if (scheme == "http" && isForMainFrame &&
                httpsMode != BrowserPreferences.HTTPS_MODE_DISABLED) {
                if (!upgradedUrls.contains(url) && !upgradedUrls.contains(normalizedUrl)) {
                    upgradedUrls.add(url)
                    upgradedUrls.add(normalizedUrl)
                    val httpsUrl = url.replaceFirst("http://", "https://")
                    externalNavigationHandler.uncountNavigation(url)
                    postMainFrameLoad(view, url, httpsUrl)
                    return true
                }
            }

            // ── Main-frame Ad & Popup Navigation Interception (Brave Parity) ───────
            if (isForMainFrame && (scheme == "http" || scheme == "https")) {
                val pageDomain = preferences.cleanDomain(currentPageUrl)
                val reqDomain = preferences.cleanDomain(url)
                val isWhitelisted = preferences.isDomainWhitelisted(pageDomain) || preferences.isDomainWhitelisted(reqDomain)

                if (preferences.isAdBlockEnabled && !isWhitelisted) {
                    val onyxWv = view as? BrowserWebView
                    // Popup-ad heuristics apply only to the first navigation of a popup window that has
                    // not been shown yet. Once a tab is displayed it behaves like any normal tab.
                    val isPendingPopup = onyxWv?.isPopupPendingDisplay == true

                    if (isPendingPopup && isPopupAd(url, onyxWv)) {
                        preferences.incrementBlockedRequests()
                        onyxWv?.post {
                            val tabId = onyxWv.tabId
                            if (tabId.isNotBlank()) {
                                tabActionCallback?.closeTab(tabId)
                            }
                        }
                        return true // Cancel the ad navigation!
                    }

                    val isAuthOrSecurityFlow = isOAuthOrLoginProvider(reqDomain) ||
                            isOAuthOrLoginProvider(pageDomain) ||
                            isMetaDomain(reqDomain) ||
                            isCaptchaOrAuthUrl(url, reqDomain) ||
                            isOAuthOrLoginUrl(url) ||
                            (onyxWv?.isWithinOAuthGracePeriod() == true)

                    val isCrossDomain = pageDomain.isNotBlank() && reqDomain.isNotBlank() &&
                            reqDomain != pageDomain &&
                            !reqDomain.endsWith(".$pageDomain") &&
                            !pageDomain.endsWith(".$reqDomain")

                    // Same-site navigations are never treated as ads (Brave parity).
                    if (!isAuthOrSecurityFlow && isCrossDomain) {
                        val isParentStreaming = isStreamingOrMediaPage(currentPageUrl) ||
                                isMediaOrStreamingHost(pageDomain) ||
                                MediaPlaybackBridge.isVideoAvailableForTab(onyxWv?.tabId)

                        // 1. Check if adblock engine blocks this main_frame navigation ($document / $popup rules)
                        val blockedByEngine = AdBlockEngine.shouldBlock(url, currentPageUrl, "main_frame") ||
                                AdBlockEngine.checkUrlCached(url, currentPageUrl, "popup")

                        // 2. Check if navigating to a known betting or ad redirect URL
                        val isBettingOrAd = isBettingOrAdUrl(url, reqDomain)
                        val isAdTarget = blockedByEngine || isBettingOrAd

                        // 3. On streaming/media pages, block clickjack redirects to ad/betting domains even on tap
                        val isStreamingClickjack = isParentStreaming && isAdTarget

                        // 4. Script-driven redirects (no user gesture) to ad/betting domains
                        val isScriptAdRedirect = !hasGesture && isAdTarget

                        if (isStreamingClickjack || isScriptAdRedirect) {
                            preferences.incrementBlockedRequests()
                            if (isPendingPopup) {
                                onyxWv?.post {
                                    val tabId = onyxWv.tabId
                                    if (tabId.isNotBlank()) {
                                        tabActionCallback?.closeTab(tabId)
                                    }
                                }
                            }
                            return true // Cancel the ad navigation / clickjack redirect!
                        }
                    }
                }

                // If this is a pending popup window and it's NOT an ad, safely display it!
                if (view is BrowserWebView && view.isPopupPendingDisplay) {
                    val onyxWv = view
                    if (!isPopupAd(url, onyxWv)) {
                        val tabId = onyxWv.tabId
                        val tab = tabActionCallback?.getTabById(tabId)
                        if (tab != null) {
                            tabActionCallback?.displayPopupTab(tab, url)
                        }
                    }
                }
            }

            // Block navigation to sensitive or restricted private app/system filesystem paths
            if (scheme == "file") {
                val onyxWv = view as? BrowserWebView
                if (LocalFileLoader.isSensitiveOrRestrictedPath(context, url)) {
                    if (!LocalFileLoader.isAuthorizedPreviewForTab(onyxWv?.tabId, url)) {
                        return true // Abort navigation!
                    }
                }
            }

            // Handle javascript: pseudo-URLs (e.g. javascript:document.getElementById('102111').submit();)
            // Modern Chromium restricts top-level navigation to javascript: URLs; evaluating directly ensures
            // all script actions, form submissions, and bookmarklets execute reliably without being swallowed.
            if (scheme == "javascript") {
                val rawScript = url.substringAfter("javascript:", "").trim()
                val isVoid = rawScript.isBlank() || rawScript == ";" ||
                        rawScript.equals("void(0)", ignoreCase = true) ||
                        rawScript.equals("void(0);", ignoreCase = true) ||
                        rawScript.equals("void 0", ignoreCase = true) ||
                        rawScript.equals("void 0;", ignoreCase = true)
                if (!isVoid && view != null) {
                    val script = if (rawScript.contains('%')) {
                        try {
                            java.net.URLDecoder.decode(rawScript.replace("+", "%2B"), "UTF-8")
                        } catch (_: Exception) {
                            rawScript
                        }
                    } else {
                        rawScript
                    }
                    view.post {
                        view.evaluateJavascript(script, null)
                    }
                }
                return true
            }

            // Standard web schemes — let WebView handle them normally
            if (!ExternalNavigationHandler.isCustomExternalScheme(scheme)) {
                // If "Open links in app" is enabled, check if there's a specialized app for this HTTP link
                if (isForMainFrame && preferences.isOpenLinksInAppEnabled && (scheme == "http" || scheme == "https")) {
                    if (externalNavigationHandler.consumeBypassUrl(url, normalizedUrl)) {
                        // User chose "Stay in Onyx" for this URL — let WebView proceed directly
                        return false
                    }
                    if (tryOpenAppForHttpLink(view, uri, url)) {
                        val onyxWv = view as? BrowserWebView
                        if (onyxWv != null && onyxWv.isPopupTab && (onyxWv.isPopupPendingDisplay || !onyxWv.canGoBack())) {
                            onyxWv.post {
                                tabActionCallback?.closeTab(onyxWv.tabId)
                            }
                        }
                        return true
                    }
                }
                return false
            }

            // External app URL schemes (tg://, whatsapp://, tel:, mailto:, sms:, geo:, intent:, market:, etc.)
            // Like Chrome/Brave: iframes and scripts without a user gesture may not launch or prompt for apps.
            if (!isForMainFrame && !hasGesture) {
                return true
            }
            val handled = dispatchExternalScheme(view, uri, url, scheme)
            val onyxWv = view as? BrowserWebView
            if (handled && onyxWv != null && onyxWv.isPopupTab && (onyxWv.isPopupPendingDisplay || !onyxWv.canGoBack())) {
                onyxWv.post {
                    tabActionCallback?.closeTab(onyxWv.tabId)
                }
            }
            true
        } catch (t: Throwable) {
            // Never swallow a web navigation because of an internal error: returning true here cancels the
            // load and leaves a blank page with the progress bar running. Only external schemes stay consumed.
            android.util.Log.w("BrowserWebViewClient", "handleUrlLoading failed for ${uri.scheme}", t)
            val s = uri.scheme?.lowercase()
            !(s == "http" || s == "https")
        }
    }

    /**
     * Re-issues a main-frame navigation that shouldOverrideUrlLoading cancelled and replaced
     * (tracking clean-up, AMP, http->https). The post is dropped when the page has meanwhile
     * started another navigation, so a stale replacement can never cancel a newer one.
     */
    private fun postMainFrameLoad(view: WebView?, cancelledUrl: String, replacement: String) {
        if (view == null) return
        view.post {
            val pending = (view as? BrowserWebView)?.pendingMainFrameUrl ?: pendingMainFrameUrl
            if (pending == null || pending == cancelledUrl) {
                view.loadUrl(replacement)
            }
        }
    }

    private fun dispatchExternalScheme(
        view: WebView?,
        uri: Uri,
        url: String,
        scheme: String
    ): Boolean = externalNavigationHandler.dispatchExternalScheme(
        context = context,
        view = view,
        uri = uri,
        url = url,
        scheme = scheme,
        isOpenLinksInAppEnabled = preferences.isOpenLinksInAppEnabled,
        onNavigateFallbackUrl = { fallbackUri -> handleUrlLoading(view, fallbackUri, isForMainFrame = true) }
    )

    private fun handleIntentScheme(view: WebView?, url: String): Boolean =
        externalNavigationHandler.handleIntentScheme(
            context = context,
            view = view,
            url = url,
            isOpenLinksInAppEnabled = preferences.isOpenLinksInAppEnabled,
            onNavigateFallbackUrl = { fallbackUri -> handleUrlLoading(view, fallbackUri, isForMainFrame = true) }
        )

    private fun handleAppNotFoundFallback(view: WebView?, scheme: String, uri: Uri) =
        externalNavigationHandler.handleAppNotFoundFallback(context, view, scheme, uri)

    private fun tryOpenAppForHttpLink(view: WebView?, uri: Uri, url: String): Boolean =
        externalNavigationHandler.tryOpenAppForHttpLink(
            context = context,
            view = view,
            uri = uri,
            url = url,
            isOpenLinksInAppEnabled = preferences.isOpenLinksInAppEnabled
        )

    /**
     * Strip known tracking query parameters from a URL.
     * Returns the cleaned URL, or the original if no params were stripped.
     */
    internal fun stripTrackingParams(url: String): String =
        PrivacyUrlSanitizer.stripTrackingParams(url)

    /**
     * Detect Google AMP URLs and return the canonical URL.
     * Returns null if the URL is not AMP.
     */
    internal fun resolveAmpUrl(url: String): String? =
        PrivacyUrlSanitizer.resolveAmpUrl(url)

    override fun onPageCommitVisible(view: WebView?, url: String?) {
        super.onPageCommitVisible(view, url)
        if (view != null && !url.isNullOrBlank()) {
            onPageCommitVisibleCallback?.invoke(view, url)
        }
        if (url.isNullOrBlank()) return
        val isHttp = url.startsWith("http://") || url.startsWith("https://")
        if (!isHttp) return
        val isWhitelisted = preferences.isDomainWhitelisted(url)

        val pageDomain = preferences.cleanDomain(url)
        val isAuthOrMeta = isMetaDomain(pageDomain) || isCaptchaOrAuthUrl(url, pageDomain) ||
                isOAuthOrLoginProvider(pageDomain) || isOAuthOrLoginUrl(url) ||
                pageDomain.contains("login") || pageDomain.contains("auth") || pageDomain.contains("checkpoint")

        if ((view as? BrowserWebView)?.isDesktopModeEnabledForCurrentPage() == true) {
            DesktopModeManager.enforceDesktopViewport(view)
        }

        if (!isAuthOrMeta) {
            val isAdBlockActiveForPage = preferences.isAdBlockEnabled && !isWhitelisted
            view?.evaluateJavascript("window.__onyxAdBlockEnabled = $isAdBlockActiveForPage;", null)
        }

        if (preferences.isDoNotTrackEnabled && !isAuthOrMeta) {
            val dntJs = """
                (function() {
                    try {
                        Object.defineProperty(navigator, 'doNotTrack', { get: function() { return '1'; }, configurable: true });
                    } catch(e) {}
                })();
            """.trimIndent()
            view?.evaluateJavascript(dntJs, null)
        }

        // Language Fingerprint Protection — never tamper on auth/checkpoint pages
        if (preferences.isFingerprintLangEnabled && !isWhitelisted && !isAuthOrMeta) {
            val langJs = """
                (function() {
                    try {
                        Object.defineProperty(navigator, 'language', { get: function() { return 'en-US'; }, configurable: true });
                        Object.defineProperty(navigator, 'languages', { get: function() { return ['en-US', 'en']; }, configurable: true });
                    } catch(e) {}
                })();
            """.trimIndent()
            view?.evaluateJavascript(langJs, null)
        }

        // "Open in app" banners are handled by the "Mobile app promo blocker" filter list (see
        // BrowserPreferences.isBlockAppBannerEnabled), applied by the cosmetic/procedural engine.
        // Only genuine login/captcha flows are exempt, not whole Meta/OAuth-provider domains.
        val isAuthFlowOnly = isCaptchaOrAuthUrl(url, pageDomain) || isOAuthOrLoginUrl(url) ||
                pageDomain.contains("login") || pageDomain.contains("auth") || pageDomain.contains("checkpoint")

        // Cosmetic element hiding (CSS injection) — never hide containers on auth/checkpoint pages
        if (preferences.isCosmeticFilteringEnabled && preferences.isAdBlockEnabled && !isWhitelisted && !isAuthFlowOnly) {
            try {
                val cosmeticCss = AdBlockEngine.getCosmeticCss(url)
                if (cosmeticCss.isNotBlank()) {
                    injectCosmeticCss(view, cosmeticCss)
                }
            } catch (_: Throwable) {}
        } else if ((isWhitelisted || !preferences.isAdBlockEnabled) && !isAuthOrMeta) {
            val cleanupJs = """
                (function() {
                    try {
                        var c1 = document.getElementById('onyx-universal-cosmetic');
                        if (c1) c1.remove();
                        var c2 = document.getElementById('onyx-adblock-cosmetic');
                        if (c2) c2.remove();
                    } catch(e) {}
                })();
            """.trimIndent()
            view?.evaluateJavascript(cleanupJs, null)
        }

        // User Custom Blocked Elements (per-domain custom cosmetic rules)
        injectOrRemoveCustomBlockedCss(view, url)

        // Fingerprint Protection (JS API spoofing) — completely disabled on auth & security pages
        if (preferences.isFingerprintProtectionEnabled && !isWhitelisted && !isAuthOrMeta) {
            injectFingerprintProtection(view)
        }

        // Passkey / WebAuthn & PasswordCredential support — allow on all auth & login sites (GitHub, Google, Microsoft, etc.), only skip Meta/Facebook internal flows
        val isMetaAuthOnly = isMetaDomain(pageDomain) || isMetaDomain(preferences.cleanDomain(url ?: ""))
        if (!isMetaAuthOnly) {
            view?.evaluateJavascript(PasskeyWebAuthnBridge.getWebAuthnPolyfillJs(), null)
        }

        // Media Monitor & Background Playback — only for non-auth content pages
        if (!isAuthOrMeta) {
            view?.evaluateJavascript(MediaPlaybackManager.mediaMonitorScript, null)
            if (preferences.isBackgroundPlayEnabled) {
                view?.evaluateJavascript(MediaPlaybackManager.backgroundPlaybackScript, null)
            }
        }

        // Re-adjust Desktop Viewport after full page and sub-resources load
        if ((view as? BrowserWebView)?.isDesktopModeEnabledForCurrentPage() == true) {
            DesktopModeManager.enforceDesktopViewport(view)
        }
    }

    private fun isSyntheticOrDataUrl(url: String?): Boolean {
        return BrowserWebView.isSyntheticOrDataUrl(url)
    }

    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
        super.onPageStarted(view, url, favicon)
        if (com.onyx.browser.ui.menu.ElementPickerManager.isPickerActive) {
            com.onyx.browser.ui.menu.ElementPickerManager.resetPickerState()
        }
        val onyxWv = view as? BrowserWebView
        onyxWv?.registerAutomationBridges()
        if (onyxWv?.isLoadingSyntheticPage == true) {
            // This onPageStarted event was triggered by loading the synthetic error page.
            // Reset the flag but preserve currentSyntheticState and lastFailingUrl.
            // Do not run adblock/DOM scripts or clear error state.
            onyxWv.isLoadingSyntheticPage = false
            return
        }

        if (!url.isNullOrBlank()) {
            if (isSyntheticOrDataUrl(url)) {
                // Do not let data: or asset error pages overwrite the active URL or clear synthetic error state!
                return
            }
            if (checkAndBreakRedirectLoop(view, url, fromPageStart = true)) {
                return
            }
            onyxWv?.pageBlockedCount = 0
            val previousUrl = currentPageUrl
            currentPageUrl = url
            pendingMainFrameUrl = url
            isMainFrameDocumentLoaded = false
            onyxWv?.let {
                it.pendingMainFrameUrl = url
                it.currentLoadedUrl = url
                it.isMainFrameDocumentLoaded = false
            }
            if (previousUrl.isNotBlank() && previousUrl != url &&
                com.onyx.browser.media.MediaPlaybackBridge.currentPlayingTabId == onyxWv?.tabId) {
                com.onyx.browser.media.MediaPlaybackBridge.resetMediaPlayback(context)
            }
            onyxWv?.clearSyntheticState()
            onyxWv?.clearUserScriptState()
            onyxWv?.touchBridge?.clear()
            onyxWv?.hasScrolledDuringCurrentTouch = false
            onyxWv?.isDevToolsExpanded = false
            onyxWv?.isPageTranslationAuthorized = false
            onyxWv?.applyUserAgentForUrl(url)
            onUrlChanged(url)

            val pageDomain = preferences.cleanDomain(url)
            val isAuthOrMeta = isMetaDomain(pageDomain) || isCaptchaOrAuthUrl(url, pageDomain) ||
                    isOAuthOrLoginProvider(pageDomain) || isOAuthOrLoginUrl(url) ||
                    pageDomain.contains("login") || pageDomain.contains("auth") || pageDomain.contains("checkpoint")
            val isPopup = onyxWv?.isPopupTab == true || onyxWv?.isPopupPendingDisplay == true ||
                    (tabActionCallback?.getTabById(onyxWv?.tabId ?: "")?.parentId != null)
            val isOAuthCallbackNav = url.contains("code=") || url.contains("state=") ||
                    url.contains("token=") || url.contains("oauth") || url.contains("auth")

            if (isAuthOrMeta) {
                onyxWv?.lastOAuthInteractionTimestamp = System.currentTimeMillis()
                // Authentication and CAPTCHA flows (such as Facebook Arkose Labs FunCaptcha inside an iframe)
                // strictly require cross-site cookies and storage access. Enable 3p cookies unconditionally during auth.
                // This applies to BOTH normal and incognito tabs — Facebook's confirmation/checkpoint flows
                // require 3p cookies regardless of tab mode.
                val activeCm = onyxWv?.cookieManager ?: CookieManager.getInstance()
                try {
                    activeCm.setAcceptCookie(true)
                    activeCm.setAcceptThirdPartyCookies(view, true)
                    activeCm.flush()
                } catch (_: Exception) {}
            } else {
                if (!isPopup && !isOAuthCallbackNav) {
                    onyxWv?.lastOAuthInteractionTimestamp = 0L
                }
                val isWithinGrace = onyxWv?.isWithinOAuthGracePeriod() == true
                val isStreamingPage = isStreamingOrMediaPage(url) || onyxWv?.hasActiveMediaSubresource == true
                val allowThirdPartyCookies = isPopup || isWithinGrace || isStreamingPage ||
                        preferences.cookieBlockingMode == BrowserPreferences.COOKIE_BLOCK_NONE

                // Apply for both normal and incognito tabs — when outside auth/grace period,
                // incognito should restore to its default state (3p blocked)
                val activeCm = onyxWv?.cookieManager ?: CookieManager.getInstance()
                if (allowThirdPartyCookies) {
                    try {
                        activeCm.setAcceptThirdPartyCookies(view, true)
                    } catch (_: Exception) {}
                } else if (onyxWv?.isIncognito == true) {
                    // Incognito outside grace period: block 3p cookies by default
                    try {
                        activeCm.setAcceptThirdPartyCookies(view, false)
                    } catch (_: Exception) {}
                } else if (preferences.cookieBlockingMode == BrowserPreferences.COOKIE_BLOCK_THIRD_PARTY) {
                    // Normal tab: restore third-party blocking only when completely outside any auth session or popup context
                    try {
                        activeCm.setAcceptThirdPartyCookies(view, false)
                    } catch (_: Exception) {}
                }
            }

            // If this is a pending popup window that successfully started navigating to a valid URL, display it ONLY IF IT IS NOT AN AD
            if (onyxWv?.isPopupPendingDisplay == true && url != "about:blank") {
                if (isPopupAd(url, onyxWv)) {
                    recordBlockedRequest(view)
                    val tabId = onyxWv.tabId
                    if (tabId.isNotBlank()) {
                        onyxWv.post {
                            tabActionCallback?.closeTab(tabId)
                        }
                    }
                } else {
                    val tab = tabActionCallback?.getTabById(onyxWv.tabId)
                    if (tab != null) {
                        tabActionCallback?.displayPopupTab(tab, url)
                    }
                }
            }

            if (!isAuthOrMeta) {
                view?.evaluateJavascript(ChromeEnvironmentBridge.scriptFor((view as? BrowserWebView)?.browserProfile?.fingerprint), null)
                val isAdBlockActiveForPage = preferences.isAdBlockEnabled && !preferences.isDomainWhitelisted(url)
                view?.evaluateJavascript("window.__onyxAdBlockEnabled = $isAdBlockActiveForPage;", null)
                if (isAdBlockActiveForPage) {
                    view?.evaluateJavascript(AdBlockDocumentStart.SCRIPT, null)

                    // Inject scriptlets resolved from +js() cosmetic filter rules via brave-resources.json.
                    // These must run before any page scripts to intercept ad-related APIs early.
                    if (preferences.isCosmeticFilteringEnabled && !preferences.isDomainWhitelisted(url)) {
                        try {
                            val scriptletJs = AdBlockEngine.getScriptletJs(url)
                            if (scriptletJs.isNotBlank()) {
                                // Base64-encode the scriptlet to safely embed arbitrary JS code
                                // (prevents breaking due to quotes, template literals, newlines in scriptlet content)
                                val b64 = android.util.Base64.encodeToString(
                                    scriptletJs.toByteArray(Charsets.UTF_8),
                                    android.util.Base64.NO_WRAP
                                )
                                // Decode and execute using Trusted Types indirect eval with fallback to DOM script / Function
                                val wrappedScriptlet = """
                                    (function() {
                                        try {
                                            if (window.__onyx_scriptlets_applied_for === location.href) return;
                                            var _code = atob('$b64');
                                            var _tt = null;
                                            if (window.trustedTypes && typeof window.trustedTypes.createPolicy === 'function') {
                                                try {
                                                    if (!window.__onyx_tt_policy) {
                                                        window.__onyx_tt_policy = window.trustedTypes.createPolicy('onyx-shield-policy', {
                                                            createScript: function(s) { return s; }
                                                        });
                                                    }
                                                    _tt = window.__onyx_tt_policy;
                                                } catch(_) {}
                                            }
                                            var _scriptCode = _tt ? _tt.createScript(_code) : _code;
                                            var _done = false;
                                            try {
                                                (0, eval)(_scriptCode);
                                                _done = true;
                                            } catch(_) {
                                                try {
                                                    (new Function(_code))();
                                                    _done = true;
                                                } catch(__) {}
                                            }
                                            if (!_done) {
                                                var _target = document.head || document.documentElement;
                                                if (_target) {
                                                    var _script = document.createElement('script');
                                                    var _nonceEl = document.querySelector('script[nonce]');
                                                    if (_nonceEl) {
                                                        var _n = _nonceEl.nonce || _nonceEl.getAttribute('nonce');
                                                        if (_n) _script.setAttribute('nonce', _n);
                                                    }
                                                    if (typeof _scriptCode !== 'string') {
                                                        _script.text = _scriptCode;
                                                    } else {
                                                        _script.textContent = _scriptCode;
                                                    }
                                                    _target.appendChild(_script);
                                                    _script.remove();
                                                    _done = true;
                                                }
                                            }
                                            if (_done) {
                                                window.__onyx_scriptlets_applied_for = location.href;
                                            }
                                        } catch(ex) {
                                            /* scriptlet error suppressed */
                                        }
                                    })();
                                """.trimIndent()
                                view?.evaluateJavascript(wrappedScriptlet, null)
                            }
                        } catch (_: Throwable) {}
                    }

                } else {
                    val cleanupJs = """
                        (function() {
                            try {
                                window.__onyx_shields_active = false;
                                window.__onyxAdBlockEnabled = false;
                                var c1 = document.getElementById('onyx-universal-cosmetic');
                                if (c1) c1.remove();
                                var c2 = document.getElementById('onyx-adblock-cosmetic');
                                if (c2) c2.remove();
                            } catch(e) {}
                        })();
                    """.trimIndent()
                    view?.evaluateJavascript(cleanupJs, null)
                }
            }
            val isMetaAuthOnly = isMetaDomain(pageDomain) || isMetaDomain(preferences.cleanDomain(url))
            if (!isMetaAuthOnly) {
                view?.evaluateJavascript(PasskeyWebAuthnBridge.getWebAuthnPolyfillJs(), null)
            }
            if (!isAuthOrMeta) {
                view?.evaluateJavascript(WebGLCompatibilityBridge.SCRIPT, null)
            }
        }
    }

    override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
        super.doUpdateVisitedHistory(view, url, isReload)
        if (!url.isNullOrBlank() && !isSyntheticOrDataUrl(url)) {
            currentPageUrl = url
            onUrlChanged(url)

            val onyxWv = view as? BrowserWebView
            if (onyxWv != null && !onyxWv.isLoadingSyntheticPage) {
                onyxWv.userScriptBridge.updateTargetUrlForAll(url)
            }
        }
    }

    override fun onPageFinished(view: WebView?, url: String?) {
        super.onPageFinished(view, url)
        val onyxWv = view as? BrowserWebView
        if (onyxWv != null && onyxWv.currentSyntheticState == null && !isSyntheticOrDataUrl(url ?: "")) {
            onyxWv.onAutomationPageFinished()
        }
        if (!url.isNullOrBlank()) {
            val isSyntheticError = onyxWv?.currentSyntheticState != null
            val isSyntheticData = isSyntheticOrDataUrl(url)
            val effectiveUrl = if (isSyntheticData || isSyntheticError) {
                onyxWv?.currentSyntheticState?.failingUrl ?: onyxWv?.lastFailingUrl ?: currentPageUrl
            } else {
                currentPageUrl = url
                url
            }
            if (effectiveUrl.isNotBlank() && !isSyntheticOrDataUrl(effectiveUrl)) {
                onPageFinishedCallback(effectiveUrl)
            }
            if (onyxWv?.isPopupPendingDisplay == true && !isSyntheticData && effectiveUrl != "about:blank") {
                if (isPopupAd(effectiveUrl, onyxWv)) {
                    preferences.incrementBlockedRequests()
                    val tabId = onyxWv.tabId
                    if (tabId.isNotBlank()) {
                        onyxWv.post {
                            tabActionCallback?.closeTab(tabId)
                        }
                    }
                } else {
                    val tab = tabActionCallback?.getTabById(onyxWv.tabId)
                    if (tab != null) {
                        tabActionCallback?.displayPopupTab(tab, effectiveUrl)
                    }
                }
            }

            val finishedDomain = preferences.cleanDomain(effectiveUrl)
            val isFinishedAuthFlowOnly = isCaptchaOrAuthUrl(effectiveUrl, finishedDomain) ||
                    isOAuthOrLoginUrl(effectiveUrl) ||
                    finishedDomain.contains("login") || finishedDomain.contains("auth") || finishedDomain.contains("checkpoint")
            val isFinishedAuthOrMeta = isMetaDomain(finishedDomain) ||
                    isOAuthOrLoginProvider(finishedDomain) || isFinishedAuthFlowOnly

            if (!isSyntheticError) {
                injectOrRemoveCustomBlockedCss(view, effectiveUrl)
            }

            if (isFinishedAuthOrMeta) {
                try {
                    val activeCm = (view as? BrowserWebView)?.cookieManager ?: CookieManager.getInstance()
                    activeCm.flush()
                } catch (_: Exception) {}
            }

            // Media Monitor — always inject so OnyxMediaBridge events fire and floating pill works (never on auth/security checkpoints)
            if (!isSyntheticError && !isFinishedAuthOrMeta) {
                view?.evaluateJavascript(MediaPlaybackManager.mediaMonitorScript, null)
            }
            if (preferences.isBackgroundPlayEnabled && !isSyntheticError && !isFinishedAuthOrMeta) {
                view?.evaluateJavascript(MediaPlaybackManager.backgroundPlaybackScript, null)
            }
            if (!isSyntheticError && !isFinishedAuthOrMeta) {
                view?.evaluateJavascript(TouchBridge.TOUCH_LISTENER_JS, null)
                DsdHydrationFix.applyFix(view)
            }

            // DevTools auto-persistence across page navigations
            if (!isSyntheticError && !isFinishedAuthOrMeta && view != null && (onyxWv?.isDevToolsActive == true || preferences.isDevToolsEnabled)) {
                coroutineScope.launch {
                    val isDark = preferences.isDarkMode()
                    DevToolsManager.autoReinjectDevTools(context, view, isDark)
                }
            }

            val isIncognito = onyxWv?.isIncognito ?: false
            if (!isIncognito && !isSyntheticError && !isSyntheticData && url.startsWith("http")) {
                val title = view?.title ?: url
                coroutineScope.launch(Dispatchers.IO) {
                    try {
                        database.historyDao().insertHistory(
                            HistoryItem(
                                url = url,
                                title = title,
                                visitTime = System.currentTimeMillis()
                            )
                        )
                    } catch (_: Exception) {}
                }
            }
            if (!isSyntheticError && !isSyntheticData && (url.startsWith("http://") || url.startsWith("https://"))) {
                onyxWv?.lastFailingUrl = null
                isMainFrameDocumentLoaded = true
                pendingMainFrameUrl = null
                onyxWv?.let {
                    it.currentLoadedUrl = url
                    it.isMainFrameDocumentLoaded = true
                    it.pendingMainFrameUrl = null
                }
            }
        }
    }

    private fun getHeaderCaseInsensitive(headers: Map<String, String>?, name: String): String? {
        if (headers == null || headers.isEmpty()) return null
        val direct = headers[name]
        if (direct != null) return direct
        for ((key, value) in headers) {
            if (key.equals(name, ignoreCase = true)) {
                return value
            }
        }
        return null
    }

    private fun detectResourceType(request: WebResourceRequest): String {
        if (request.isForMainFrame) return "main_frame"

        val headers = request.requestHeaders
        val acceptHeader = getHeaderCaseInsensitive(headers, "Accept")?.lowercase() ?: ""
        val fetchMode = getHeaderCaseInsensitive(headers, "Sec-Fetch-Mode")?.lowercase() ?: ""
        val fetchDest = getHeaderCaseInsensitive(headers, "Sec-Fetch-Dest")?.lowercase() ?: ""
        val reqWith = getHeaderCaseInsensitive(headers, "X-Requested-With")?.lowercase() ?: ""
        val rangeHeader = getHeaderCaseInsensitive(headers, "Range")
        val urlPath = request.url?.path?.lowercase() ?: ""
        val scheme = request.url?.scheme?.lowercase() ?: ""

        if (scheme == "ws" || scheme == "wss" || fetchMode == "websocket") return "websocket"
        if (fetchDest == "iframe" || fetchDest == "frame") return "sub_frame"
        if (fetchDest == "script") return "script"
        if (fetchDest == "image") return "image"
        if (fetchDest == "style") return "stylesheet"
        if (fetchDest == "font") return "font"
        if (fetchDest == "object" || fetchDest == "embed") return "object"
        if (fetchDest == "video" || fetchDest == "audio") return "media"
        if (urlPath.endsWith(".m3u8") || urlPath.endsWith(".ts") || urlPath.endsWith(".m2ts") ||
            urlPath.endsWith(".mpd") || urlPath.endsWith(".m4s") || urlPath.endsWith(".cmfv") ||
            urlPath.endsWith(".cmfa") || urlPath.endsWith(".fmp4") || urlPath.endsWith(".mp4") ||
            urlPath.endsWith(".m4v") || urlPath.endsWith(".webm") || urlPath.endsWith(".mkv") ||
            urlPath.endsWith(".ogv") || urlPath.endsWith(".ogg") || urlPath.endsWith(".mp3") ||
            urlPath.endsWith(".m4a") || urlPath.endsWith(".aac") || urlPath.endsWith(".opus") ||
            urlPath.endsWith(".flac") || urlPath.endsWith(".wav") || urlPath.endsWith(".flv") ||
            acceptHeader.contains("mpegurl") || acceptHeader.contains("dash+xml") ||
            rangeHeader?.startsWith("bytes=", ignoreCase = true) == true
        ) {
            return "media"
        }
        if (getHeaderCaseInsensitive(headers, "Ping-To") != null ||
            urlPath.contains("/ping") || urlPath.contains("/beacon")) {
            return "ping"
        }
        if (fetchDest == "empty" || fetchMode == "cors" || reqWith == "xmlhttprequest") return "xmlhttprequest"

        return when {
            acceptHeader.contains("text/css") || urlPath.endsWith(".css") -> "stylesheet"
            acceptHeader.contains("javascript") || urlPath.endsWith(".js") -> "script"
            acceptHeader.contains("image/") || urlPath.endsWith(".png") ||
                    urlPath.endsWith(".jpg") || urlPath.endsWith(".jpeg") ||
                    urlPath.endsWith(".webp") || urlPath.endsWith(".gif") ||
                    urlPath.endsWith(".svg") || urlPath.endsWith(".ico") -> "image"
            acceptHeader.contains("font/") || urlPath.endsWith(".woff") ||
                    urlPath.endsWith(".woff2") || urlPath.endsWith(".ttf") ||
                    urlPath.endsWith(".otf") -> "font"
            acceptHeader.contains("video/") || acceptHeader.contains("audio/") ||
                    urlPath.endsWith(".mp4") || urlPath.endsWith(".mp3") || urlPath.endsWith(".webm") -> "media"
            acceptHeader.contains("application/json") || acceptHeader.contains("xmlhttprequest") -> "xmlhttprequest"
            acceptHeader.contains("text/html") -> "sub_frame"
            else -> "other"
        }
    }

    private fun detectResourceTypeInt(request: WebResourceRequest): Int {
        if (request.isForMainFrame) return AdBlockEngine.RESOURCE_TYPE_MAIN_FRAME

        val headers = request.requestHeaders
        val acceptHeader = getHeaderCaseInsensitive(headers, "Accept")?.lowercase() ?: ""
        val fetchMode = getHeaderCaseInsensitive(headers, "Sec-Fetch-Mode")?.lowercase() ?: ""
        val fetchDest = getHeaderCaseInsensitive(headers, "Sec-Fetch-Dest")?.lowercase() ?: ""
        val reqWith = getHeaderCaseInsensitive(headers, "X-Requested-With")?.lowercase() ?: ""
        val rangeHeader = getHeaderCaseInsensitive(headers, "Range")
        val urlPath = request.url?.path?.lowercase() ?: ""
        val scheme = request.url?.scheme?.lowercase() ?: ""

        if (scheme == "ws" || scheme == "wss" || fetchMode == "websocket") return AdBlockEngine.RESOURCE_TYPE_WEBSOCKET
        if (fetchDest == "iframe" || fetchDest == "frame") return AdBlockEngine.RESOURCE_TYPE_SUB_FRAME
        if (fetchDest == "script") return AdBlockEngine.RESOURCE_TYPE_SCRIPT
        if (fetchDest == "image") return AdBlockEngine.RESOURCE_TYPE_IMAGE
        if (fetchDest == "style") return AdBlockEngine.RESOURCE_TYPE_STYLESHEET
        if (fetchDest == "font") return AdBlockEngine.RESOURCE_TYPE_FONT
        if (fetchDest == "object" || fetchDest == "embed") return AdBlockEngine.RESOURCE_TYPE_OBJECT
        if (fetchDest == "video" || fetchDest == "audio") return AdBlockEngine.RESOURCE_TYPE_MEDIA
        if (urlPath.endsWith(".m3u8") || urlPath.endsWith(".ts") || urlPath.endsWith(".m2ts") ||
            urlPath.endsWith(".mpd") || urlPath.endsWith(".m4s") || urlPath.endsWith(".cmfv") ||
            urlPath.endsWith(".cmfa") || urlPath.endsWith(".fmp4") || urlPath.endsWith(".mp4") ||
            urlPath.endsWith(".m4v") || urlPath.endsWith(".webm") || urlPath.endsWith(".mkv") ||
            urlPath.endsWith(".ogv") || urlPath.endsWith(".ogg") || urlPath.endsWith(".mp3") ||
            urlPath.endsWith(".m4a") || urlPath.endsWith(".aac") || urlPath.endsWith(".opus") ||
            urlPath.endsWith(".flac") || urlPath.endsWith(".wav") || urlPath.endsWith(".flv") ||
            acceptHeader.contains("mpegurl") || acceptHeader.contains("dash+xml") ||
            rangeHeader?.startsWith("bytes=", ignoreCase = true) == true
        ) {
            return AdBlockEngine.RESOURCE_TYPE_MEDIA
        }
        if (getHeaderCaseInsensitive(headers, "Ping-To") != null ||
            urlPath.contains("/ping") || urlPath.contains("/beacon")) {
            return AdBlockEngine.RESOURCE_TYPE_PING
        }
        if (fetchDest == "empty" || fetchMode == "cors" || reqWith == "xmlhttprequest") return AdBlockEngine.RESOURCE_TYPE_XHR

        return when {
            acceptHeader.contains("text/css") || urlPath.endsWith(".css") -> AdBlockEngine.RESOURCE_TYPE_STYLESHEET
            acceptHeader.contains("javascript") || urlPath.endsWith(".js") -> AdBlockEngine.RESOURCE_TYPE_SCRIPT
            acceptHeader.contains("image/") || urlPath.endsWith(".png") ||
                    urlPath.endsWith(".jpg") || urlPath.endsWith(".jpeg") ||
                    urlPath.endsWith(".webp") || urlPath.endsWith(".gif") ||
                    urlPath.endsWith(".svg") || urlPath.endsWith(".ico") -> AdBlockEngine.RESOURCE_TYPE_IMAGE
            acceptHeader.contains("font/") || urlPath.endsWith(".woff") ||
                    urlPath.endsWith(".woff2") || urlPath.endsWith(".ttf") ||
                    urlPath.endsWith(".otf") -> AdBlockEngine.RESOURCE_TYPE_FONT
            acceptHeader.contains("video/") || acceptHeader.contains("audio/") ||
                    urlPath.endsWith(".mp4") || urlPath.endsWith(".mp3") || urlPath.endsWith(".webm") -> AdBlockEngine.RESOURCE_TYPE_MEDIA
            acceptHeader.contains("application/json") || acceptHeader.contains("xmlhttprequest") -> AdBlockEngine.RESOURCE_TYPE_XHR
            acceptHeader.contains("text/html") -> AdBlockEngine.RESOURCE_TYPE_SUB_FRAME
            else -> AdBlockEngine.RESOURCE_TYPE_OTHER
        }
    }

    private fun injectOrRemoveCustomBlockedCss(view: WebView?, pageUrl: String) {
        try {
            val customBlockedCss = preferences.getCustomBlockedCssForDomain(pageUrl)
            if (customBlockedCss.isNotBlank()) {
                val escapedCss = org.json.JSONObject.quote(customBlockedCss)
                val customJs = """
                    (function() {
                        try {
                            window.__onyx_user_custom_css = $escapedCss;
                            var s = document.getElementById('onyx-user-custom-blocked');
                            if (!s) {
                                s = document.createElement('style');
                                s.id = 'onyx-user-custom-blocked';
                                s.type = 'text/css';
                                (document.head || document.documentElement).appendChild(s);
                            }
                            if (s.textContent !== $escapedCss) {
                                s.textContent = $escapedCss;
                            }
                        } catch(e) {}
                    })();
                """.trimIndent()
                view?.evaluateJavascript(customJs, null)
            } else {
                val removeJs = """
                    (function() {
                        try {
                            window.__onyx_user_custom_css = '';
                            var s = document.getElementById('onyx-user-custom-blocked');
                            if (s) s.remove();
                            document.querySelectorAll('style[id^="__onyx_user_blocked_"]').forEach(function(el) { el.remove(); });
                        } catch(e) {}
                    })();
                """.trimIndent()
                view?.evaluateJavascript(removeJs, null)
            }
        } catch (_: Throwable) {}
    }

    private fun injectCosmeticCss(view: WebView?, css: String) {
        val encodedCss = Base64.encodeToString(css.toByteArray(), Base64.NO_WRAP)
        val js = """
            (function() {
                try {
                    var style = document.getElementById('onyx-adblock-cosmetic');
                    if (!style) {
                        style = document.createElement('style');
                        style.id = 'onyx-adblock-cosmetic';
                        style.type = 'text/css';
                        (document.head || document.documentElement).appendChild(style);
                    }
                    style.textContent = window.atob('$encodedCss');
                } catch (e) {}
            })();
        """.trimIndent()

        view?.post {
            try { view?.evaluateJavascript(js, null) } catch (_: Throwable) {}
        }
    }

    private fun injectFingerprintProtection(view: WebView?) {
        view?.post {
            try { view?.evaluateJavascript(ChromeEnvironmentBridge.scriptFor((view as? BrowserWebView)?.browserProfile?.fingerprint), null) } catch (_: Throwable) {}
        }
    }

    @Volatile
    private var cachedErrorPageTemplate: String? = null

    override fun onReceivedError(
        view: WebView?,
        request: WebResourceRequest?,
        error: android.webkit.WebResourceError?
    ) {
        // Phase 1: Disambiguate sub-resource / adblock drops. Only main-frame failures show error page.
        if (request?.isForMainFrame != true) {
            return
        }

        val url = request.url.toString()
        if (url.startsWith("file:///android_asset/", ignoreCase = true) ||
            url.startsWith("file:///android_res/", ignoreCase = true) ||
            url.startsWith("data:", ignoreCase = true)) return

        val fallbackUrl = url.replaceFirst("https://", "http://")
        val normalizedFallback = fallbackUrl.trimEnd('/')
        // In STRICT mode, do NOT fall back to HTTP — block the page
        if (preferences.httpsUpgradeMode != BrowserPreferences.HTTPS_MODE_STRICT &&
            (upgradedUrls.contains(fallbackUrl) || upgradedUrls.contains(normalizedFallback))) {
            view?.post { view.loadUrl(fallbackUrl) }
            return
        }

        // Immediately stop loading to prevent Chromium's default error page from flashing
        try { view?.stopLoading() } catch (_: Throwable) {}

        val errorDesc = error?.description?.toString() ?: ""
        val errCode = error?.errorCode ?: WebViewClient.ERROR_UNKNOWN
        val onyxError = WebErrorHandler.resolveNetworkError(url, errCode, errorDesc, isNetworkConnected())

        loadCustomErrorPage(view, onyxError)
    }

    override fun onReceivedHttpError(
        view: WebView?,
        request: WebResourceRequest?,
        errorResponse: WebResourceResponse?
    ) {
        // Do NOT override server-returned HTTP error pages (e.g. 403 Forbidden, 404 Not Found, 500).
        // Websites and servers provide their own HTML responses (e.g. biology-school.com 403 Forbidden).
        // Only actual network-level failures (onReceivedError) and SSL errors (onReceivedSslError) show synthetic error pages.
    }

    @Deprecated("Deprecated in Java")
    override fun onReceivedError(
        view: WebView?,
        errorCode: Int,
        description: String?,
        failingUrl: String?
    ) {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.M) {
            val url = failingUrl ?: view?.url ?: return
            if (url.startsWith("file:///android_asset/", ignoreCase = true) ||
                url.startsWith("file:///android_res/", ignoreCase = true) ||
                url.startsWith("data:", ignoreCase = true)) return
            try { view?.stopLoading() } catch (_: Throwable) {}
            val onyxError = WebErrorHandler.resolveNetworkError(url, errorCode, description, isNetworkConnected())
            loadCustomErrorPage(view, onyxError)
        }
    }

    override fun onReceivedSslError(
        view: WebView?,
        handler: android.webkit.SslErrorHandler?,
        error: android.net.http.SslError?
    ) {
        val failingUrl = error?.url?.trim()
        if (failingUrl.isNullOrBlank()) {
            handler?.cancel()
            return
        }

        // Subresource SSL Protection:
        // Do NOT abort the main page navigation or display a full-page SSL error screen
        // if this SSL error originated from a subresource (ad probe, tracking script, image, iframe, fetch).
        // Only main-frame document failures should show the custom SSL error page.
        if (!isMainFrameSslError(view, failingUrl)) {
            handler?.cancel()
            return
        }

        val host = try { Uri.parse(failingUrl).host } catch (_: Exception) { null }

        // Phase 5: Check session-scoped SSL bypass
        if (!host.isNullOrBlank() && (view as? BrowserWebView)?.sessionSslBypasses?.contains(host) == true) {
            handler?.proceed()
            return
        }

        // Store handler in BrowserWebView so WebErrorBridge.proceedSsl() can bypass if user clicks it
        (view as? BrowserWebView)?.pendingSslHandler = handler

        try { view?.stopLoading() } catch (_: Throwable) {}
        val isHsts = preferences.httpsUpgradeMode == BrowserPreferences.HTTPS_MODE_STRICT
        val onyxError = WebErrorHandler.resolveSslError(failingUrl, error, isHstsEnforced = isHsts)
        loadCustomErrorPage(view, onyxError)
    }

    private fun isMainFrameSslError(view: WebView?, failingUrl: String): Boolean {
        val onyxWv = view as? BrowserWebView
        val isDocLoaded = isMainFrameDocumentLoaded || (onyxWv?.isMainFrameDocumentLoaded == true)

        // If the main document has already completed loading, any incoming SSL error
        // is guaranteed to be for a subresource (e.g. ad probe, test suite fetch, tracking pixel, iframe).
        if (isDocLoaded) {
            return false
        }

        val failingUri = try { Uri.parse(failingUrl) } catch (_: Throwable) { null } ?: return false
        val failingHost = failingUri.host?.lowercase() ?: return false

        // Gather all known candidate main-frame URLs
        val candidateMainUrls = listOfNotNull(
            onyxWv?.pendingMainFrameUrl,
            pendingMainFrameUrl,
            currentPageUrl.takeIf { it.isNotBlank() },
            view?.url?.takeIf { !isSyntheticOrDataUrl(it) }
        )

        // If we have no candidate URLs at all (e.g. initial navigation in blank tab),
        // then this error is indeed for the first main-frame request.
        if (candidateMainUrls.isEmpty()) {
            return true
        }

        for (candidate in candidateMainUrls) {
            val candidateUri = try { Uri.parse(candidate) } catch (_: Throwable) { null } ?: continue
            val candidateHost = candidateUri.host?.lowercase() ?: continue

            // If the host matches, verify that it's actually the main document path
            // (not an asset like /ad.js, /pixel.png, etc.)
            if (failingHost == candidateHost) {
                val failingPath = (failingUri.path ?: "").trimEnd('/')
                val candidatePath = (candidateUri.path ?: "").trimEnd('/')
                if (failingPath.equals(candidatePath, ignoreCase = true)) {
                    return true
                }
            }
        }

        // Host does not match any candidate main-frame navigation URL -> subresource
        return false
    }

    private fun isNetworkConnected(): Boolean {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
                val network = cm?.activeNetwork ?: return false
                val caps = cm.getNetworkCapabilities(network) ?: return false
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            } else {
                @Suppress("DEPRECATION")
                cm?.activeNetworkInfo?.isConnected == true
            }
        } catch (_: Throwable) {
            true
        }
    }

    private fun loadCustomErrorPage(view: WebView?, error: SyntheticNavigationState) {
        val onyxWv = view as? BrowserWebView
        onyxWv?.isLoadingSyntheticPage = true
        onyxWv?.lastFailingUrl = error.failingUrl
        onyxWv?.currentSyntheticState = error
        if (error.failingUrl.isNotBlank()) {
            currentPageUrl = error.failingUrl
        }
        val renderAction = Runnable {
            try {
                var template = cachedErrorPageTemplate
                if (template == null) {
                    template = context.assets.open("error_page.html").bufferedReader().use { it.readText() }
                    cachedErrorPageTemplate = template
                }
                val errorJsonB64 = error.toBase64Json()
                val accentHex = try { BrowserPreferences.getInstance(context).accentColorHex } catch (_: Exception) { "#FF5C38" }
                val populatedHtml = template.replace("{{ERROR_JSON_B64}}", errorJsonB64)
                    .replace("#FF5C38", accentHex)
                    .replace("#DC4B64", accentHex)
                val baseUrl = "https://onyx.browser/"
                view?.loadDataWithBaseURL(
                    baseUrl,
                    populatedHtml,
                    "text/html",
                    "UTF-8",
                    if (error.failingUrl.isNotBlank()) error.failingUrl else null
                )
            } catch (_: Throwable) {
                val encodedUrl = Uri.encode(error.failingUrl)
                val encodedErr = Uri.encode(error.errorCodeString)
                val encodedDesc = Uri.encode(error.description)
                view?.post { view.loadUrl("${LocalFileLoader.ASSET_BASE_URL}error_page.html?url=$encodedUrl&error=$encodedErr&desc=$encodedDesc") }
            }
        }

        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            renderAction.run()
        } else {
            view?.post(renderAction)
        }
    }

    private fun findFragmentActivity(context: android.content.Context?): androidx.fragment.app.FragmentActivity? {
        var ctx: android.content.Context? = context
        while (ctx is android.content.ContextWrapper) {
            if (ctx is androidx.fragment.app.FragmentActivity) return ctx
            ctx = ctx.baseContext
        }
        return null
    }
}

typealias OnyxWebViewClient = BrowserWebViewClient

