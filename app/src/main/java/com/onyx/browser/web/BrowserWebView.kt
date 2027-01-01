package com.onyx.browser.web

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.net.Uri
import android.os.Build
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.webkit.Profile
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.onyx.browser.web.adblock.AdBlockDocumentStart
import com.onyx.browser.web.bridge.BlobBridge
import com.onyx.browser.web.bridge.ChallengeFrameGuard
import com.onyx.browser.web.bridge.ChromeEnvironmentBridge
import com.onyx.browser.web.bridge.FormBridge
import com.onyx.browser.web.bridge.NotificationBridge
import com.onyx.browser.web.bridge.ShadowRootTracker
import com.onyx.browser.web.bridge.PasskeyWebAuthnBridge
import com.onyx.browser.web.bridge.RegexFindBridge
import com.onyx.browser.web.bridge.ShieldBridge
import com.onyx.browser.web.bridge.TouchBridge
import com.onyx.browser.web.bridge.WebGLCompatibilityBridge
import com.onyx.browser.web.error.SyntheticNavigationState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

@SuppressLint("SetJavaScriptEnabled")
class BrowserWebView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
    initialIncognito: Boolean = false,
    val browserProfile: com.onyx.browser.profiles.BrowserProfile? = null
) : WebView(context, attrs, defStyleAttr) {

    @Volatile var isDestroyed: Boolean = false
        private set

    private val webViewScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    var tabId: String = ""
    var isIncognito: Boolean = false
    var pendingSslHandler: android.webkit.SslErrorHandler? = null
    var currentSyntheticState: SyntheticNavigationState? = null
    var lastFailingUrl: String? = null
    var isLoadingSyntheticPage: Boolean = false
    @Volatile var isPopupPendingDisplay: Boolean = false
    @Volatile var isPopupTab: Boolean = false
    @Volatile var lastOAuthInteractionTimestamp: Long = 0L
    private val _pageBlockedCount = java.util.concurrent.atomic.AtomicInteger(0)
    var pageBlockedCount: Int
        get() = _pageBlockedCount.get()
        set(value) { _pageBlockedCount.set(value) }

    fun incrementPageBlockedCount(): Int = _pageBlockedCount.incrementAndGet()

    // ---- Automation (recorder / executor bridge) ----
    private fun createAutomationBridge(): com.onyx.browser.automation.AutomationBridge {
        val engine = com.onyx.browser.automation.AutomationEngine
        return com.onyx.browser.automation.AutomationBridge(
            tabId = tabId.ifBlank { null },
            onFieldsDetectedCallback = { json, id -> engine.onFieldsDetected(json, id) },
            onPageScannedCallback = { _, _ -> },
            onFillCompletedCallback = { _, _ -> },
            onStepSettledCallback = { _, _ -> },
            onElementRecordedCallback = { json, id -> engine.onRecorderElementCaptured(json, id) },
        )
    }

    /** (Re)registers the automation JS bridges. Safe to call repeatedly; uses the current [tabId]. */
    fun registerAutomationBridges() {
        if (isDestroyed) return
        try {
            addJavascriptInterface(createAutomationBridge(), "AutomationBridge")
            addJavascriptInterface(
                com.onyx.browser.automation.AutomationEngine.getAsyncBridge(),
                "AutomationAsync"
            )
        } catch (_: Throwable) {}
    }

    private fun loadAutomationRecorderAsset(): String? = try {
        context.assets.open("automation/automation_dropdown.js").bufferedReader().use { it.readText() } + "\n;\n" +
            context.assets.open("automation/automation_recorder.js").bufferedReader().use { it.readText() }
    } catch (_: Exception) {
        null
    }

    /** Called from the WebViewClient after a page finishes loading. */
    fun onAutomationPageFinished() {
        if (isDestroyed) return
        try {
            val engine = com.onyx.browser.automation.AutomationEngine
            engine.init(context.applicationContext)
            engine.attachWebView(this, tabId.ifBlank { null })
            engine.injectScanner()
            if (engine.hudMode == com.onyx.browser.automation.HudMode.Recording) {
                loadAutomationRecorderAsset()?.let { evaluateJavascript(it, null) }
            }
        } catch (_: Throwable) {}
    }

    fun isWithinOAuthGracePeriod(): Boolean {
        val elapsed = System.currentTimeMillis() - lastOAuthInteractionTimestamp
        // 10 minutes grace — long enough for Facebook checkpoint/confirmation flows
        return elapsed in 0..600_000L
    }

    @Volatile var pendingMainFrameUrl: String? = null
    @Volatile var currentLoadedUrl: String? = null
    @Volatile var isMainFrameDocumentLoaded: Boolean = false
    @Volatile var hasActiveMediaSubresource: Boolean = false
    @Volatile private var lastAppliedDesktopMode: Boolean? = null
    @Volatile private var lastAppliedScalePercent: Int = -1

    /**
     * Tab-scoped desktop mode state.
     * When true, this tab renders in full desktop mode (desktop UA, desktop client hints,
     * 980px layout viewport, auto overview scale).
     */
    @Volatile
    var isDesktopMode: Boolean = false
        internal set

    /**
     * Tracks whether desktop mode was explicitly toggled on this tab via the menu.
     * If true, this tab respects the user's manual toggle over default site rules.
     */
    @Volatile
    var isDesktopModeExplicitlyToggled: Boolean = false
        internal set
    @Volatile private var lastAppliedSpoofTemplate: String? = null
    
    val touchBridge = TouchBridge()
    var lastTouchX: Float = 0f
        private set
    var lastTouchY: Float = 0f
        private set
    var touchDownX: Float = 0f
        private set
    var touchDownY: Float = 0f
        private set
    @Volatile private var lastTouchTimestamp: Long = 0L
    @Volatile var hasScrolledDuringCurrentTouch: Boolean = false

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                touchDownX = event.x
                touchDownY = event.y
                lastTouchX = event.x
                lastTouchY = event.y
                lastTouchTimestamp = System.currentTimeMillis()
                hasScrolledDuringCurrentTouch = scrollY > 0 || canScrollVertically(-1)
            }
            MotionEvent.ACTION_MOVE -> {
                lastTouchX = event.x
                lastTouchY = event.y
                if (scrollY > 0 || canScrollVertically(-1)) {
                    hasScrolledDuringCurrentTouch = true
                }
            }
        }
        return super.onTouchEvent(event)
    }

    /**
     * Returns true if a user touch event occurred within the last [windowMs] milliseconds.
     * Used as a fallback in onCreateWindow when Blink clears isUserGesture after async
     * promise resolutions (OAuth, payment processors, etc.)
     */
    fun isWithinRecentTouchWindow(windowMs: Long = 1500L): Boolean {
        return (System.currentTimeMillis() - lastTouchTimestamp) <= windowMs
    }

    val regexFindBridge = RegexFindBridge(this) { activeIndex, matchCount ->
        findListener?.invoke(activeIndex, matchCount)
    }

    var onScrollChangedCallback: ((Int, Int, Int, Int) -> Unit)? = null

    override fun onScrollChanged(l: Int, t: Int, oldl: Int, oldt: Int) {
        if (t != oldt || l != oldl || t > 0) {
            hasScrolledDuringCurrentTouch = true
        }
        super.onScrollChanged(l, t, oldl, oldt)
        onScrollChangedCallback?.invoke(l, t, oldl, oldt)
    }

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        // recording / replay: no connection, so a focused field (a tap, or the page's own focus()) raises no keyboard
        if (com.onyx.browser.automation.AutomationEngine.keyboardBlocked()) {
            post {
                (context.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager)
                    ?.hideSoftInputFromWindow(windowToken, 0)
            }
            return null
        }
        val ic = super.onCreateInputConnection(outAttrs)
        if (isIncognito) {
            outAttrs.imeOptions = outAttrs.imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        }
        return ic
    }

    private var findListener: ((Int, Int) -> Unit)? = null

    fun setRegexFindListener(listener: (Int, Int) -> Unit) {
        findListener = listener
    }
    @Volatile var isDevToolsActive: Boolean = false
    @Volatile var isDevToolsExpanded: Boolean = false
    @Volatile var isPageTranslationAuthorized: Boolean = false
    val sessionSslBypasses: MutableSet<String> = mutableSetOf()

    val userScriptManager by lazy { com.onyx.browser.userscript.UserScriptManager.getInstance(context) }
    val userScriptBridge by lazy { com.onyx.browser.userscript.UserScriptBridge(this, userScriptManager) }
    val userScriptMenuCommands = LinkedHashMap<String, String>()
    private var userScriptHandler: androidx.webkit.ScriptHandler? = null

    fun applyUserScripts() {
        if (!androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.DOCUMENT_START_SCRIPT)) return
        try {
            userScriptHandler?.remove()
            userScriptHandler = null
            val script = userScriptManager.buildCombinedScript(isIncognito = isIncognito) ?: return
            userScriptHandler = androidx.webkit.WebViewCompat.addDocumentStartJavaScript(
                this,
                ChallengeFrameGuard.wrap(script),
                setOf("*")
            )
        } catch (e: Throwable) {
            android.util.Log.e("BrowserWebView", "Failed to apply user scripts", e)
        }
    }

    fun registerUserScriptMenuCommand(caption: String, fnId: String) {
        userScriptMenuCommands[caption] = fnId
    }

    fun unregisterUserScriptMenuCommand(fnId: String) {
        userScriptMenuCommands.values.remove(fnId)
    }

    fun invokeUserScriptMenuCommand(fnId: String) {
        val safeFnId = fnId.replace("'", "")
        val js = "try { " +
                "if (window.__onyxGM && window.__onyxGM.invokeMenu) window.__onyxGM.invokeMenu('$safeFnId'); " +
                "if (window.__usRuntime && window.__usRuntime.menuCommands && window.__usRuntime.menuCommands['$safeFnId']) window.__usRuntime.menuCommands['$safeFnId'].onClick(); " +
                "} catch(_) {}"
        evaluateJavascript(js, null)
    }

    fun clearUserScriptState() {
        userScriptBridge.clearTokens()
        userScriptMenuCommands.clear()
    }

    fun clearSyntheticState() {
        currentSyntheticState = null
        pendingSslHandler = null
        lastFailingUrl = null
    }

    override fun reload() {
        val failing = currentSyntheticState?.failingUrl ?: lastFailingUrl
        if (!failing.isNullOrBlank()) {
            clearSyntheticState()
            stopLoading()
            loadUrl(failing)
            return
        }
        val currentUrl = url
        if (currentUrl != null && isSyntheticOrDataUrl(currentUrl)) {
            return
        }
        if (currentUrl != null) {
            pendingMainFrameUrl = currentUrl
            isMainFrameDocumentLoaded = false
            applyUserAgentForUrl(currentUrl)
        }
        super.reload()
    }

    companion object {
        const val INCOGNITO_PROFILE_NAME = "incognito"

        fun isSyntheticOrDataUrl(url: String?): Boolean {
            if (url.isNullOrBlank()) return true
            return url.startsWith("data:", ignoreCase = true) ||
                    url.startsWith("blob:", ignoreCase = true) ||
                    url.startsWith("javascript:", ignoreCase = true) ||
                    url.startsWith("about:", ignoreCase = true) ||
                    url.startsWith("file:///android_asset/", ignoreCase = true) ||
                    url.startsWith("file:///android_res/", ignoreCase = true) ||
                    url.startsWith("https://onyx.browser/", ignoreCase = true) ||
                    url.startsWith("https://appassets.androidplatform.net/", ignoreCase = true)
        }
    }

    /**
     * Scoped profile reference. Returns the incognito profile when in incognito mode,
     * or the default profile / null when in normal mode or multi-profile is unsupported.
     */
    val profile: Profile?
        get() = if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            try {
                WebViewCompat.getProfile(this)
            } catch (_: Throwable) {
                null
            }
        } else null

    /**
     * Scoped CookieManager. Binds to the isolated incognito profile when in incognito mode,
     * or the default profile CookieManager for normal tabs.
     */
    val cookieManager: CookieManager
        get() = boundCookies ?: profile?.cookieManager ?: CookieManager.getInstance()

    /**
     * Scoped WebStorage. Binds to the isolated incognito profile when in incognito mode,
     * or the default WebStorage for normal tabs.
     */
    val webStorage: WebStorage
        get() = boundStorage ?: profile?.webStorage ?: WebStorage.getInstance()

    private fun getBaseUserAgent(prefs: com.onyx.browser.data.preferences.BrowserPreferences): String {
        return UserAgentManager.getUserAgentForTemplate(prefs.userAgentSpoofTemplate, prefs, context)
    }

    private val desktopUserAgent: String
        get() = UserAgentManager.getEffectiveDesktopUserAgent(context)

    // Desktop domains are now persisted globally in BrowserPreferences

    // Looked up once on the main thread: bridge threads cannot query the profile and would get the shared cookies.
    private var boundCookies: CookieManager? = null
    private var boundStorage: WebStorage? = null

    init {
        isIncognito = initialIncognito
        if (initialIncognito && WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            try {
                ProfileStore.getInstance().getOrCreateProfile(INCOGNITO_PROFILE_NAME)
                WebViewCompat.setProfile(this, INCOGNITO_PROFILE_NAME)
            } catch (e: Throwable) {
                android.util.Log.e("BrowserWebView", "Failed to bind incognito profile at init", e)
            }
        }
        // Before anything else touches the view. A failure throws rather than leaking this tab into the normal cookies.
        if (!initialIncognito && browserProfile != null) {
            com.onyx.browser.profiles.ProfileManager.bind(this, browserProfile)
            profile?.let { boundCookies = it.cookieManager; boundStorage = it.webStorage }
        }
        configureSettings()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureSettings() {
        val prefs = com.onyx.browser.data.preferences.BrowserPreferences.getInstance(context)
        with(settings) {
            javaScriptEnabled = prefs.isJavaScriptEnabledGlobal && !prefs.isGlobalScriptBlockingEnabled
            domStorageEnabled = true
            databaseEnabled = true
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = !prefs.isPopupsBlockedGlobal

            // Performance & Rendering (Local Hardware Acceleration & 120Hz Support)
            cacheMode = WebSettings.LOAD_DEFAULT
            setSupportZoom(prefs.isZoomEnabledGlobal)
            builtInZoomControls = prefs.isZoomEnabledGlobal
            displayZoomControls = false
            useWideViewPort = true
            loadWithOverviewMode = true
            
            // Keep offscreenPreRaster disabled to avoid excessive GPU/tile memory in the shared renderer process
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
                offscreenPreRaster = false
            }

            // Multi-process Renderer Priority Policy (keep bound while app is alive to prevent renderer termination)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                try {
                    setRendererPriorityPolicy(RENDERER_PRIORITY_IMPORTANT, false)
                } catch (_: Throwable) {}
            }

            // Local File & Content Access for HTML / Markdown Previews
            allowFileAccess = true
            allowContentAccess = true
            allowFileAccessFromFileURLs = false
            allowUniversalAccessFromFileURLs = false

            // Images
            loadsImagesAutomatically = prefs.isImagesEnabledGlobal
            blockNetworkImage = !prefs.isImagesEnabledGlobal

            // Media & Streaming Support (YouTube, Twitch, Video players)
            mediaPlaybackRequiresUserGesture = prefs.isAutoplayBlockedGlobal

            // Insecure / Mixed Content (Compatibility mode matches Chrome/Brave: blocks active mixed scripts/XHR while permitting passive media)
            mixedContentMode = if (!prefs.isMixedContentBlockedGlobal) {
                WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            } else {
                WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            }

            // Suppress X-Requested-With header to avoid identifying as an embedded WebView to anti-bot systems
            try {
                if (androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST)) {
                    androidx.webkit.WebSettingsCompat.setRequestedWithHeaderOriginAllowList(this, emptySet())
                }
            } catch (_: Throwable) {}
        }

        // GPU Acceleration & Smooth Scrolling (Direct window hardware rasterization)
        setLayerType(android.view.View.LAYER_TYPE_NONE, null)
        isVerticalFadingEdgeEnabled = false
        isHorizontalFadingEdgeEnabled = false
        isScrollbarFadingEnabled = true


        // Apply UA Spoofer, Network-Level Client Hints, and all persisted settings
        settings.userAgentString = browserProfile?.userAgent?.ifBlank { null } ?: getBaseUserAgent(prefs)
        val isGlobalDesktop = prefs.isDesktopMode || prefs.userAgentSpoofTemplate in UserAgentManager.DESKTOP_KEYS
        isDesktopMode = isGlobalDesktop
        isDesktopModeExplicitlyToggled = false
        DesktopModeManager.applyClientHintsMetadata(
            settings = settings,
            isDesktopMode = isGlobalDesktop,
            spoofTemplateKey = prefs.userAgentSpoofTemplate,
            context = context
        )

        applyForceDark()
        syncAutofillSettings()

        // WebAuthn Passkeys bridge
        val activity = findActivity(context)
        if (activity != null) {
            try {
                val coroutineScope = (activity as? LifecycleOwner)?.lifecycleScope ?: webViewScope
                addJavascriptInterface(
                    PasskeyWebAuthnBridge(activity, this, coroutineScope),
                    PasskeyWebAuthnBridge.JS_INTERFACE_NAME
                )
            } catch (_: Exception) {}
        }

        // Media Playback Bridge (for background audio/video and lockscreen mini player)
        try {
            addJavascriptInterface(
                com.onyx.browser.media.MediaPlaybackBridge(context.applicationContext, this),
                "OnyxMediaBridge"
            )
        } catch (_: Exception) {}

        // Universal Error Page Bridge
        try {
            val errorBridge = com.onyx.browser.web.error.WebErrorBridge(this, activity)
            addJavascriptInterface(errorBridge, "WebErrorBridge")
            addJavascriptInterface(errorBridge, "OnyxErrorBridge")
        } catch (_: Exception) {}

        // Blob Downloads Bridge (Modern WebMessageListener with @JavascriptInterface fallback)
        try {
            val bridgeScope = (activity as? LifecycleOwner)?.lifecycleScope ?: webViewScope
            val blobBridge = BlobBridge(context.applicationContext, bridgeScope)
            if (androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.WEB_MESSAGE_LISTENER)) {
                androidx.webkit.WebViewCompat.addWebMessageListener(
                    this,
                    "onyxBlobBridge",
                    setOf("*"),
                    blobBridge.createWebMessageListener()
                )
            } else {
                addJavascriptInterface(blobBridge, "OnyxBlobBridge")
            }
        } catch (_: Exception) {}

        // Form POST capture bridge (Modern WebMessageListener with @JavascriptInterface fallback)
        try {
            val formBridge = FormBridge()
            if (androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.WEB_MESSAGE_LISTENER)) {
                androidx.webkit.WebViewCompat.addWebMessageListener(
                    this,
                    "onyxFormBridge",
                    setOf("*"),
                    formBridge.createWebMessageListener()
                )
            } else {
                addJavascriptInterface(formBridge, FormBridge.INTERFACE_NAME)
            }
        } catch (_: Exception) {}

        // Interactive Elements Touch Bridge (Modern WebMessageListener with @JavascriptInterface fallback)
        try {
            if (androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.WEB_MESSAGE_LISTENER)) {
                androidx.webkit.WebViewCompat.addWebMessageListener(
                    this,
                    "onyxTouchBridge",
                    setOf("*"),
                    touchBridge.createWebMessageListener()
                )
            } else {
                addJavascriptInterface(touchBridge, TouchBridge.INTERFACE_NAME)
            }
        } catch (_: Exception) {}

        // Onyx Shield & AdBlock Whitelist Bridge (synchronous checks at document-start)
        try {
            addJavascriptInterface(
                ShieldBridge(context.applicationContext, java.lang.ref.WeakReference(this)),
                "OnyxShieldBridge"
            )
        } catch (_: Exception) {}

        // Native DOM Translation Bridge (CSP-immune page translation)
        try {
            val translateScope = (activity as? LifecycleOwner)?.lifecycleScope ?: webViewScope
            val translateBridge = com.onyx.browser.web.translate.PageTranslateBridge(this, translateScope)
            addJavascriptInterface(translateBridge, com.onyx.browser.web.translate.PageTranslateBridge.INTERFACE_NAME)
            addJavascriptInterface(translateBridge, "OnyxTranslateBridge")
        } catch (_: Exception) {}

        // W3C Web Notifications Bridge (backed by per-site and global permissions)
        if (activity != null) {
            try {
                val mainAct = activity as? com.onyx.browser.MainActivity
                addJavascriptInterface(
                    NotificationBridge(activity, this) { host, callback ->
                        mainAct?.requestNotificationPermissionForSite(host, callback) ?: callback("denied")
                    },
                    NotificationBridge.BRIDGE_NAME
                )
            } catch (_: Exception) {}
        }

        // Automation bridges
        registerAutomationBridges()

        // Custom Userscript Bridge (Tampermonkey/Violentmonkey GM_* APIs)
        try {
            addJavascriptInterface(userScriptBridge, com.onyx.browser.userscript.UserScriptBridge.JS_INTERFACE_NAME)
        } catch (_: Exception) {}

        // Document-Start Adblock & Anti-Adblock Shields + WebAuthn Passkeys Polyfill + Media Playback
        try {
            if (androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.DOCUMENT_START_SCRIPT)) {
                // Native Chrome environment polyfill (window.chrome, navigator.userAgentData, plugins, bridge masking)
                androidx.webkit.WebViewCompat.addDocumentStartJavaScript(
                    this,
                    ChromeEnvironmentBridge.scriptFor(browserProfile?.fingerprint),
                    setOf("*")
                )
                androidx.webkit.WebViewCompat.addDocumentStartJavaScript(
                    this,
                    AdBlockDocumentStart.SCRIPT,
                    setOf("*")
                )
                androidx.webkit.WebViewCompat.addDocumentStartJavaScript(
                    this,
                    PasskeyWebAuthnBridge.getWebAuthnPolyfillJs(),
                    setOf("*")
                )
                androidx.webkit.WebViewCompat.addDocumentStartJavaScript(
                    this,
                    ChallengeFrameGuard.wrap(ShadowRootTracker.SCRIPT),
                    setOf("*")
                )
                androidx.webkit.WebViewCompat.addDocumentStartJavaScript(
                    this,
                    ChallengeFrameGuard.wrap(NotificationBridge.POLYFILL_SCRIPT),
                    setOf("*")
                )
                androidx.webkit.WebViewCompat.addDocumentStartJavaScript(
                    this,
                    WebGLCompatibilityBridge.SCRIPT,
                    setOf("*")
                )
                androidx.webkit.WebViewCompat.addDocumentStartJavaScript(
                    this,
                    TouchBridge.TOUCH_LISTENER_JS,
                    setOf("*")
                )
                androidx.webkit.WebViewCompat.addDocumentStartJavaScript(
                    this,
                    ChallengeFrameGuard.wrap(FormBridge.SUBMIT_HOOK_SCRIPT),
                    setOf("*")
                )
                // Always inject the media monitor: powers floating video menu pill, media session,
                // PiP video bounds, and OnyxMediaBridge events regardless of background-play setting.
                androidx.webkit.WebViewCompat.addDocumentStartJavaScript(
                    this,
                    MediaPlaybackManager.mediaMonitorScript,
                    setOf("*")
                )
                // Always inject the background playback suppression script at document start:
                // Pre-hooks visibilitychange listeners, ytcfg experiment flags, and unblocks background playback
                androidx.webkit.WebViewCompat.addDocumentStartJavaScript(
                    this,
                    MediaPlaybackManager.backgroundPlaybackScript,
                    setOf("*")
                )
                // Pre-buffer console logs and unhandled errors for DevTools
                androidx.webkit.WebViewCompat.addDocumentStartJavaScript(
                    this,
                    DevToolsManager.consoleBufferScript,
                    setOf("*")
                )
                // Web Speech Synthesis is missing in Android WebView: keep pages that expect it from crashing
                androidx.webkit.WebViewCompat.addDocumentStartJavaScript(
                    this,
                    SpeechCompatBridge.script,
                    setOf("*")
                )
                // Desktop Mode Viewport Scaling & Client Hints spoofing
                androidx.webkit.WebViewCompat.addDocumentStartJavaScript(
                    this,
                    DesktopModeManager.DESKTOP_VIEWPORT_SCRIPT,
                    setOf("*")
                )
                // Native Document-Start Userscript Engine
                applyUserScripts()
            }
        } catch (_: Exception) {}

        isFocusable = true
        isFocusableInTouchMode = true
    }

    private fun findActivity(ctx: Context): Activity? {
        var current: Context? = ctx
        while (current is android.content.ContextWrapper) {
            if (current is Activity) return current
            current = current.baseContext
        }
        return null
    }

    fun setIncognitoMode(incognito: Boolean) {
        val changed = this.isIncognito != incognito
        this.isIncognito = incognito
        if (changed && WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            try {
                val targetProfile = if (incognito) INCOGNITO_PROFILE_NAME else Profile.DEFAULT_PROFILE_NAME
                val currentProfileName = try { WebViewCompat.getProfile(this).name } catch (_: Throwable) { null }
                if (currentProfileName != targetProfile) {
                    if (incognito) {
                        ProfileStore.getInstance().getOrCreateProfile(INCOGNITO_PROFILE_NAME)
                    }
                    WebViewCompat.setProfile(this, targetProfile)
                }
            } catch (e: Throwable) {
                android.util.Log.e("BrowserWebView", "Failed to set profile (incognito=$incognito)", e)
            }
        }
        if (incognito) {
            settings.cacheMode = WebSettings.LOAD_NO_CACHE
            settings.domStorageEnabled = true
            clearHistory()
            clearFormData()
        } else {
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            settings.domStorageEnabled = true
        }
        // Apply cookie & autofill settings AFTER profile is set so profile managers bind properly
        applyCookieSettings()
        syncAutofillSettings()
    }

    fun syncAutofillSettings() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_YES
            }
            settings.saveFormData = !isIncognito
        } catch (_: Exception) {}
    }

    internal fun applyCookieSettings() {
        try {
            val currentUrl = pendingMainFrameUrl?.takeIf { it.isNotBlank() } ?: url ?: ""
            val isStreaming = BrowserWebViewClient.isStreamingOrMediaPage(currentUrl) || hasActiveMediaSubresource
            if (isIncognito) {
                // Incognito: always accept first-party cookies so login works.
                // Enable third-party cookies during active OAuth/auth flows (Facebook, Arkose,
                // checkpoint confirmation), block them when fully outside any auth session.
                cookieManager.setAcceptCookie(true)
                val allow3pIncognito = isPopupTab || isWithinOAuthGracePeriod() || isStreaming
                cookieManager.setAcceptThirdPartyCookies(this, allow3pIncognito)
            } else {
                val prefs = com.onyx.browser.data.preferences.BrowserPreferences.getInstance(context)
                when (prefs.cookieBlockingMode) {
                    com.onyx.browser.data.preferences.BrowserPreferences.COOKIE_BLOCK_ALL -> {
                        cookieManager.setAcceptCookie(false)
                    }
                    com.onyx.browser.data.preferences.BrowserPreferences.COOKIE_BLOCK_THIRD_PARTY -> {
                        cookieManager.setAcceptCookie(true)
                        val allow3p = isPopupTab || isWithinOAuthGracePeriod() || isStreaming
                        cookieManager.setAcceptThirdPartyCookies(this, allow3p)
                    }
                    else -> {
                        cookieManager.setAcceptCookie(true)
                        cookieManager.setAcceptThirdPartyCookies(this, true)
                    }
                }
            }
        } catch (_: Exception) {}
    }

    // ── Professional Tab-Scoped Desktop Mode & Subdomain Resolution ─────────────

    /**
     * Resolves known mobile subdomains to their desktop counterparts when enabling desktop mode.
     */
    fun resolveDesktopUrl(urlString: String): String {
        if (urlString.isBlank() || isSyntheticOrDataUrl(urlString)) return urlString
        return try {
            val uri = android.net.Uri.parse(urlString)
            val host = uri.host?.lowercase() ?: return urlString
            val newHost = when {
                host == "m.facebook.com" || host == "mobile.facebook.com" || host == "touch.facebook.com" -> "www.facebook.com"
                host == "m.youtube.com" -> "www.youtube.com"
                host == "mobile.twitter.com" || host == "m.twitter.com" -> "twitter.com"
                host == "mobile.x.com" || host == "m.x.com" -> "x.com"
                host.endsWith(".m.wikipedia.org") -> host.replace(".m.wikipedia.org", ".wikipedia.org")
                host == "m.wikipedia.org" -> "wikipedia.org"
                host == "m.reddit.com" -> "www.reddit.com"
                host == "m.twitch.tv" -> "www.twitch.tv"
                host == "m.aliexpress.com" -> "www.aliexpress.com"
                host == "m.imdb.com" -> "www.imdb.com"
                host == "m.gsmarena.com" -> "www.gsmarena.com"
                host.startsWith("m.") && host.count { it == '.' } >= 2 -> host.removePrefix("m.")
                else -> host
            }
            if (newHost != host) {
                uri.buildUpon().authority(newHost).build().toString()
            } else {
                urlString
            }
        } catch (_: Exception) {
            urlString
        }
    }

    /**
     * Resolves desktop URLs to their mobile counterparts when disabling desktop mode.
     * Note: Only known services that provide dedicated mobile subdomains are mapped.
     * Arbitrary domains starting with 'www.' are never altered to prevent DNS resolution errors.
     */
    fun resolveMobileUrl(urlString: String): String {
        if (urlString.isBlank() || isSyntheticOrDataUrl(urlString)) return urlString
        return try {
            val uri = android.net.Uri.parse(urlString)
            val host = uri.host?.lowercase() ?: return urlString
            val newHost = when {
                host == "www.youtube.com" || host == "youtube.com" -> "m.youtube.com"
                host == "www.facebook.com" || host == "facebook.com" -> "m.facebook.com"
                host.endsWith(".wikipedia.org") && !host.contains(".m.wikipedia.org") ->
                    host.replace(".wikipedia.org", ".m.wikipedia.org")
                host == "www.reddit.com" || host == "reddit.com" -> "m.reddit.com"
                host == "www.aliexpress.com" || host == "aliexpress.com" -> "m.aliexpress.com"
                host == "www.twitch.tv" || host == "twitch.tv" -> "m.twitch.tv"
                host == "www.imdb.com" || host == "imdb.com" -> "m.imdb.com"
                host == "www.gsmarena.com" || host == "gsmarena.com" -> "m.gsmarena.com"
                else -> host
            }
            if (newHost != host) {
                uri.buildUpon().authority(newHost).build().toString()
            } else {
                urlString
            }
        } catch (_: Exception) {
            urlString
        }
    }

    /**
     * Returns true if desktop mode is active for this tab and current website.
     * Takes into account explicit per-site rules, canonical domain overrides, and tab state.
     */
    fun isDesktopModeEnabledForCurrentPage(): Boolean {
        val targetUrl = url ?: pendingMainFrameUrl ?: ""
        if (targetUrl.isNotBlank() && !isSyntheticOrDataUrl(targetUrl)) {
            val prefs = com.onyx.browser.data.preferences.BrowserPreferences.getInstance(context)
            val key = prefs.getCanonicalDesktopKey(targetUrl)
            if (key.isNotBlank()) {
                val siteState = prefs.getSiteDesktopModeState(key)
                if (siteState == com.onyx.browser.data.preferences.SitePermissionState.ALLOWED) return true
                if (siteState == com.onyx.browser.data.preferences.SitePermissionState.BLOCKED) return false
            }
        }
        return isDesktopMode
    }

    fun isDesktopModeEnabled(): Boolean = isDesktopModeEnabledForCurrentPage()

    /**
     * Toggles desktop mode for this active tab and persists the preference for the canonical domain.
     * Automatically resolves mobile subdomains (e.g. m.youtube.com <-> www.youtube.com).
     */
    fun toggleDesktopMode(pageUrl: String? = null) {
        setDesktopMode(!isDesktopModeEnabledForCurrentPage(), pageUrl)
    }

    /**
     * Sets desktop mode for this active tab and remembers the preference for the website's domain and subdomains.
     */
    fun setDesktopMode(enabled: Boolean, pageUrl: String? = null) {
        val currentUrl = pageUrl?.takeIf { it.isNotBlank() } ?: (url ?: "")
        val targetUrl = if (enabled) resolveDesktopUrl(currentUrl) else resolveMobileUrl(currentUrl)

        val prefs = com.onyx.browser.data.preferences.BrowserPreferences.getInstance(context)
        val key = prefs.getCanonicalDesktopKey(targetUrl).takeIf { it.isNotBlank() }
            ?: prefs.getCanonicalDesktopKey(currentUrl).takeIf { it.isNotBlank() }
        if (key != null) {
            prefs.setDesktopModeForDomain(key, enabled)
        }

        isDesktopMode = enabled
        isDesktopModeExplicitlyToggled = true
        (context as? com.onyx.browser.MainActivity)?.tabManager?.recordTabDesktopMode(tabId, enabled)
        applyUserAgentForUrl(targetUrl, forceRefreshLayout = true)
    }

    /**
     * Backward-compatible toggle method invoked by UI callers.
     */
    fun toggleDesktopModeForPage(pageUrl: String) {
        toggleDesktopMode(pageUrl)
    }

    /**
     * Resets explicit tab toggle override so the tab defers to explicit per-site rules
     * or global default settings (e.g., when the user configures site rules in Site Shield).
     */
    fun resetDesktopModeExplicitOverride() {
        isDesktopModeExplicitlyToggled = false
    }

    fun onSiteSettingsChanged() {
        resetDesktopModeExplicitOverride()
        syncCustomBlockedElementsOnCurrentPage()
        applyUserAgentForUrl(this.url ?: "", forceRefreshLayout = true)
    }

    fun syncCustomBlockedElementsOnCurrentPage() {
        val currentUrl = this.url ?: return
        if (currentUrl.isBlank() || isSyntheticOrDataUrl(currentUrl)) return
        try {
            val prefs = com.onyx.browser.data.preferences.BrowserPreferences.getInstance(context)
            val css = prefs.getCustomBlockedCssForDomain(currentUrl)
            if (css.isNotBlank()) {
                val escaped = org.json.JSONObject.quote(css)
                val js = """
                    (function() {
                        try {
                            window.__onyx_user_custom_css = $escaped;
                            document.querySelectorAll('style[id^="__onyx_user_blocked_"]').forEach(function(el) { el.remove(); });
                            var s = document.getElementById('onyx-user-custom-blocked');
                            if (!s) {
                                s = document.createElement('style');
                                s.id = 'onyx-user-custom-blocked';
                                s.type = 'text/css';
                                (document.head || document.documentElement).appendChild(s);
                            }
                            s.textContent = $escaped;
                        } catch(e) {}
                    })();
                """.trimIndent()
                evaluateJavascript(js, null)
            } else {
                val js = """
                    (function() {
                        try {
                            window.__onyx_user_custom_css = '';
                            var s = document.getElementById('onyx-user-custom-blocked');
                            if (s) s.remove();
                            document.querySelectorAll('style[id^="__onyx_user_blocked_"]').forEach(function(el) { el.remove(); });
                        } catch(e) {}
                    })();
                """.trimIndent()
                evaluateJavascript(js, null)
            }
        } catch (_: Exception) {}
    }

    /**
     * Applies per-site configuration (JavaScript, Images, Pop-ups, Autoplay, Zoom, Mixed Content)
     * based on domain preferences and global fallbacks.
     */
    fun applySiteSettingsForUrl(urlString: String) {
        if (urlString.isBlank() || isSyntheticOrDataUrl(urlString)) return
        val prefs = com.onyx.browser.data.preferences.BrowserPreferences.getInstance(context)
        val domain = prefs.cleanDomain(urlString)
        if (domain.isBlank()) return

        // 1. JavaScript
        val jsPerm = prefs.isWebJavaScriptAllowed(domain)
        val jsGloballyEnabled = prefs.isJavaScriptEnabledGlobal && !prefs.isGlobalScriptBlockingEnabled && !prefs.isScriptBlockingEnabledForDomain(domain)
        val jsAllowed = jsPerm ?: jsGloballyEnabled
        settings.javaScriptEnabled = jsAllowed

        // 2. Images
        val imgPerm = prefs.isWebImagesAllowed(domain)
        val imgGloballyEnabled = prefs.isImagesEnabledGlobal
        val imgAllowed = imgPerm ?: imgGloballyEnabled
        settings.loadsImagesAutomatically = imgAllowed
        settings.blockNetworkImage = !imgAllowed

        // 3. Pop-ups
        val popupPerm = prefs.isWebPopupsAllowed(domain)
        val popupGloballyBlocked = prefs.isPopupsBlockedGlobal
        val popupAllowed = popupPerm ?: !popupGloballyBlocked
        settings.javaScriptCanOpenWindowsAutomatically = popupAllowed

        // 4. Autoplay (mediaPlaybackRequiresUserGesture = !autoplayAllowed)
        val autoPerm = prefs.isWebAutoplayAllowed(domain)
        val autoGloballyBlocked = prefs.isAutoplayBlockedGlobal
        val autoAllowed = autoPerm ?: !autoGloballyBlocked
        settings.mediaPlaybackRequiresUserGesture = !autoAllowed

        // 5. Zoom
        val zoomPerm = prefs.isWebZoomAllowed(domain)
        val zoomGloballyEnabled = prefs.isZoomEnabledGlobal
        val zoomAllowed = zoomPerm ?: zoomGloballyEnabled
        settings.setSupportZoom(zoomAllowed)
        settings.builtInZoomControls = zoomAllowed

        // 6. Insecure / Mixed Content
        val mixedPerm = prefs.isWebMixedContentAllowed(domain)
        val mixedGloballyBlocked = prefs.isMixedContentBlockedGlobal
        settings.mixedContentMode = when (mixedPerm) {
            true -> WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            false -> WebSettings.MIXED_CONTENT_NEVER_ALLOW
            null -> if (!mixedGloballyBlocked) {
                WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            } else {
                WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            }
        }

        // 7. Sound muting — per-site BLOCKED = muted, ALLOWED = unmuted, ASK = follow global
        try {
            val soundPerm = prefs.isWebSoundAllowed(domain)
            val globalMuted = prefs.isSoundMutedGlobal
            val muted = when (soundPerm) {
                false -> true    // site explicitly muted
                true  -> false   // site explicitly unmuted
                null  -> globalMuted
            }
            if (muted) {
                evaluateJavascript("try { document.querySelectorAll('video, audio').forEach(function(m) { m.muted = true; }); } catch(e){}", null)
            }
        } catch (_: Exception) {}

        // 8. Cookies & Autofill
        applyCookieSettings()
        syncAutofillSettings()
    }

    /**
     * Called on every page navigation (from BrowserWebViewClient.onPageStarted).
     * Applies the correct UA (desktop or mobile) for the new URL's domain —
     * this is the core mechanism that makes desktop mode per-domain.
     *
     * We do NOT reload here because this fires as navigation begins; changing the
     * UA before the page loads is sufficient for the server to serve the right version.
     */
    fun applyUserAgentForUrl(urlString: String, forceRefreshLayout: Boolean = false) {
        applySiteSettingsForUrl(urlString)
        val prefs = com.onyx.browser.data.preferences.BrowserPreferences.getInstance(context)
        val key = prefs.getCanonicalDesktopKey(urlString).takeIf { it.isNotBlank() }
        val host = try { android.net.Uri.parse(urlString).host?.lowercase() ?: "" } catch (_: Exception) { "" }
        val isAuthOrMeta = host == "facebook.com" || host.endsWith(".facebook.com") ||
                host == "meta.com" || host.endsWith(".meta.com") ||
                host == "fb.com" || host.endsWith(".fb.com") ||
                host == "fb.me" || host.endsWith(".fb.me") ||
                host == "fbcdn.net" || host.endsWith(".fbcdn.net") ||
                host == "facebook.net" || host.endsWith(".facebook.net") ||
                host == "fbsbx.com" || host.endsWith(".fbsbx.com") ||
                host == "messenger.com" || host.endsWith(".messenger.com") ||
                host == "instagram.com" || host.endsWith(".instagram.com") ||
                host == "cdninstagram.com" || host.endsWith(".cdninstagram.com") ||
                host == "threads.net" || host.endsWith(".threads.net") ||
                host == "accountkit.com" || host.endsWith(".accountkit.com") ||
                host == "accounts.google.com" || host.endsWith(".accounts.google.com") ||
                host == "github.com" || host.endsWith(".github.com") ||
                host == "githubassets.com" || host.endsWith(".githubassets.com") ||
                host == "githubusercontent.com" || host.endsWith(".githubusercontent.com") ||
                host.contains("arkose") || host.contains("funcaptcha") || host.contains("matchkey") ||
                urlString.contains("checkpoint") || urlString.contains("/login") || urlString.contains("/captcha/") ||
                urlString.contains("accounts.google.com") || urlString.contains("oauth")
        if (isAuthOrMeta) {
            lastOAuthInteractionTimestamp = System.currentTimeMillis()
            try {
                cookieManager.setAcceptThirdPartyCookies(this, true)
            } catch (_: Exception) {}
        }

        val siteState = if (key != null) prefs.getSiteDesktopModeState(key) else com.onyx.browser.data.preferences.SitePermissionState.ASK
        val wantsDesktop = when {
            siteState == com.onyx.browser.data.preferences.SitePermissionState.ALLOWED -> true
            siteState == com.onyx.browser.data.preferences.SitePermissionState.BLOCKED -> false
            isDesktopModeExplicitlyToggled -> isDesktopMode
            else -> prefs.isDesktopMode || prefs.userAgentSpoofTemplate in UserAgentManager.DESKTOP_KEYS
        }
        isDesktopMode = wantsDesktop
        
        val targetUa = if (wantsDesktop) {
            if (prefs.userAgentSpoofTemplate in UserAgentManager.DESKTOP_KEYS) {
                getBaseUserAgent(prefs)
            } else {
                desktopUserAgent
            }
        } else {
            if (prefs.userAgentSpoofTemplate in UserAgentManager.DESKTOP_KEYS) {
                UserAgentManager.getEffectiveMobileUserAgent(context)
            } else {
                getBaseUserAgent(prefs)
            }
        }

        val scalePercent = if (wantsDesktop) {
            DesktopModeManager.calculateDesktopScalePercent(context)
        } else {
            0
        }

        val spoofTemplate = prefs.userAgentSpoofTemplate

        if (forceRefreshLayout || scalePercent != lastAppliedScalePercent) {
            setInitialScale(scalePercent)
            lastAppliedScalePercent = scalePercent
        }
        
        settings.useWideViewPort = true
        settings.loadWithOverviewMode = true

        val modeChanged = lastAppliedDesktopMode != null && wantsDesktop != lastAppliedDesktopMode
        val spoofChanged = spoofTemplate != lastAppliedSpoofTemplate

        if (modeChanged || spoofChanged || lastAppliedDesktopMode == null) {
            DesktopModeManager.applyClientHintsMetadata(
                settings = settings,
                isDesktopMode = wantsDesktop,
                spoofTemplateKey = spoofTemplate,
                context = context
            )
            lastAppliedDesktopMode = wantsDesktop
            lastAppliedSpoofTemplate = spoofTemplate
        }
        
        settings.userAgentString = browserProfile?.userAgent?.ifBlank { null } ?: targetUa
        
        if (forceRefreshLayout) {
            val current = this.url
            if (urlString.isNotBlank() && !isSyntheticOrDataUrl(urlString) && current != urlString) {
                try {
                    settings.cacheMode = WebSettings.LOAD_NO_CACHE
                    this.loadUrl(urlString)
                } finally {
                    post {
                        settings.cacheMode = WebSettings.LOAD_DEFAULT
                    }
                }
            } else if (!current.isNullOrBlank() && !isSyntheticOrDataUrl(current)) {
                try {
                    settings.cacheMode = WebSettings.LOAD_NO_CACHE
                    this.reload()
                } finally {
                    post {
                        settings.cacheMode = WebSettings.LOAD_DEFAULT
                    }
                }
            }
        }
    }

    fun applyForceDark() {
        try {
            val prefs = com.onyx.browser.data.preferences.BrowserPreferences.getInstance(context)
            val isEnabled = prefs.isForceDarkModeEnabled
            if (androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.ALGORITHMIC_DARKENING)) {
                androidx.webkit.WebSettingsCompat.setAlgorithmicDarkeningAllowed(settings, isEnabled)
            } else if (androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.FORCE_DARK)) {
                @Suppress("DEPRECATION")
                androidx.webkit.WebSettingsCompat.setForceDark(
                    settings,
                    if (isEnabled) androidx.webkit.WebSettingsCompat.FORCE_DARK_ON else androidx.webkit.WebSettingsCompat.FORCE_DARK_OFF
                )
            }
        } catch (_: Throwable) {}
    }

    fun destroySafely(isRendererDead: Boolean = false) {
        if (isDestroyed) return
        isDestroyed = true
        try {
            if (com.onyx.browser.media.MediaPlaybackBridge.currentPlayingTabId == tabId ||
                com.onyx.browser.media.MediaPlaybackBridge.currentPlayingWebView?.get() == this) {
                com.onyx.browser.media.MediaPlaybackBridge.resetMediaPlayback(context)
            }
            if (!isRendererDead) {
                evaluateJavascript("try { var v = document.querySelectorAll('video, audio'); for(var i=0; i<v.length; i++) { v[i].pause(); v[i].src = ''; } } catch(e){}", null)
                evaluateJavascript("try { " + com.onyx.browser.web.translate.PageTranslateManager.cleanupScript + " } catch(e){}", null)
                stopLoading()
                clearHistory()
            }
            clearUserScriptState()
            userScriptBridge.destroy()
            touchBridge.onDevToolsVisibilityChanged = null
            webViewClient = android.webkit.WebViewClient()
            webChromeClient = null
            (parent as? ViewGroup)?.removeView(this)
            removeAllViews()
            destroy()
        } catch (_: Throwable) {}
        webViewScope.cancel()
    }

    override fun loadUrl(url: String) {
        if (!isSyntheticOrDataUrl(url)) {
            if (url != this.url) hasActiveMediaSubresource = false
            pendingMainFrameUrl = url
            isMainFrameDocumentLoaded = false
            applyUserAgentForUrl(url)
        }
        val prefs = com.onyx.browser.data.preferences.BrowserPreferences.getInstance(context)
        if (prefs.isDoNotTrackEnabled) {
            val headers = mutableMapOf<String, String>()
            headers["DNT"] = "1"
            super.loadUrl(url, headers)
        } else {
            super.loadUrl(url)
        }
    }

    override fun loadUrl(url: String, additionalHttpHeaders: MutableMap<String, String>) {
        if (!isSyntheticOrDataUrl(url)) {
            if (url != this.url) hasActiveMediaSubresource = false
            pendingMainFrameUrl = url
            isMainFrameDocumentLoaded = false
            applyUserAgentForUrl(url)
        }
        val prefs = com.onyx.browser.data.preferences.BrowserPreferences.getInstance(context)
        if (prefs.isDoNotTrackEnabled) {
            additionalHttpHeaders["DNT"] = "1"
        }
        super.loadUrl(url, additionalHttpHeaders)
    }
}

typealias OnyxWebView = BrowserWebView


