package com.onyx.browser.automation.session

import com.onyx.browser.profiles.BrowserProfile
import com.onyx.browser.profiles.ProfileManager
import com.onyx.browser.web.bridge.ChallengeFrameGuard
import com.onyx.browser.web.bridge.ChromeEnvironmentBridge
import com.onyx.browser.web.bridge.ShadowRootTracker
import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature

/**
 * One hidden WebView for one background session.
 *
 * What this is and is not: it is a real Android WebView (full page loading, JavaScript, timers, cookies, redirects, fetch / XHR /
 * WebSockets - nothing is blocked), only without a visible tab. It is NOT a server-side headless Chromium. To keep the page
 * rendering and its timers running at normal speed the WebView is parked at alpha 0 BEHIND the app's content when a screen is
 * available; without one it is only laid out off screen (pages still run, timers can be throttled by Chromium).
 *
 * Cookies and site storage: with a WebView that supports profiles (androidx.webkit MULTI_PROFILE) the session gets its own profile,
 * so its cookies are separate from the browser's and from other sessions' and are deleted at the end. Without profile support all
 * WebViews share one cookie jar and two sessions on the same site can see each other's cookies.
 */
class HeadlessExecutionHost(private val context: Context, sessionId: String) {
    var webView: WebView? = null
        private set
    var profileName: String? = null
        private set
    private var parent: ViewGroup? = null
    private val safeId = "s" + sessionId.lowercase().filter { it.isLetterOrDigit() }.take(16)

    /** Swallows real finger touches (deviceId != 0) so a parked WebView never steals them; the engine's own synthetic taps pass. */
    private class HiddenWebView(context: Context) : WebView(context) {
        override fun dispatchTouchEvent(event: MotionEvent): Boolean = if (event.deviceId != 0) false else super.dispatchTouchEvent(event)
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun create(
        parentView: ViewGroup?,
        browserProfile: BrowserProfile?,
        onDialog: (WebView?, String, String?, String?, JsResult?) -> Boolean,
    ): WebView {
        val app = context.applicationContext
        val wv = HiddenWebView(app)
        if (browserProfile != null) {
            // A saved profile must never fall back to the shared cookies, so a failure here fails the run.
            ProfileManager.bind(wv, browserProfile)
        } else if (ProfileManager.supported) {
            try {
                val name = ProfileManager.temporaryName(safeId)
                ProfileStore.getInstance().getOrCreateProfile(name)
                WebViewCompat.setProfile(wv, name)
                profileName = name
            } catch (e: Exception) {
                Log.w(TAG, "temporary profile not available: ${e.message}")
            }
        }
        with(wv.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            mediaPlaybackRequiresUserGesture = true
            useWideViewPort = true
            loadWithOverviewMode = true
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            browserProfile?.userAgent?.ifBlank { null }?.let { userAgentString = it }
        }
        wv.webViewClient = WebViewClient()
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(wv, ChallengeFrameGuard.wrap(ShadowRootTracker.SCRIPT), setOf("*"))
            browserProfile?.fingerprint?.let {
                WebViewCompat.addDocumentStartJavaScript(wv, ChromeEnvironmentBridge.scriptFor(it), setOf("*"))
            }
        }
        wv.webChromeClient = object : WebChromeClient() {
            // no Activity is available for dialogs: answer them the way a person who dismisses them would
            override fun onJsBeforeUnload(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean { if (!onDialog(view, "unload", message, null, result)) result?.confirm(); return true }
            override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean { if (!onDialog(view, "alert", message, null, result)) result?.confirm(); return true }
            override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean { if (!onDialog(view, "confirm", message, null, result)) result?.cancel(); return true }
            override fun onJsPrompt(view: WebView?, url: String?, message: String?, defaultValue: String?, result: JsPromptResult?): Boolean { if (!onDialog(view, "prompt", message, defaultValue, result)) result?.cancel(); return true }
            override fun onPermissionRequest(request: PermissionRequest?) { request?.deny() }
            override fun onShowFileChooser(webView: WebView?, filePathCallback: ValueCallback<Array<Uri>>?, fileChooserParams: FileChooserParams?): Boolean {
                filePathCallback?.onReceiveValue(null); return true
            }
        }
        wv.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        webView = wv
        attachTo(parentView)
        layoutIfDetached(wv)
        return wv
    }

    /**
     * No window to park in (app in the background, or started without an Activity): the WebView would stay 0 x 0, the page would get no
     * viewport and every "real tap" fallback (country list, country code, menu / next buttons) would report "outside the WebView".
     * Give it the screen's size by hand so the page lays out and touches have somewhere to land.
     */
    private fun layoutIfDetached(wv: WebView) {
        try {
            if (wv.parent != null && wv.width > 0 && wv.height > 0) return
            val (w, h) = screenSize()
            wv.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
            wv.layout(0, 0, w, h)
        } catch (e: Exception) {
            Log.w(TAG, "manual layout failed: ${e.message}")
        }
    }

    private fun screenSize(): Pair<Int, Int> {
        val dm = context.applicationContext.resources.displayMetrics
        return dm.widthPixels to dm.heightPixels
    }

    /**
     * Parks the WebView (invisible, behind the screen's content) in [newParent], the window the person is looking at. A page only
     * gets a real viewport, layout, timers at full speed and touch input when its WebView is attached to a visible window; a
     * WebView that is only laid out off screen cannot open a dropdown or take a tap. With no window the WebView stays detached.
     * Called again whenever another screen of the app comes to the front.
     */
    fun attachTo(newParent: ViewGroup?) {
        val wv = webView ?: return
        if (watching) return   // the Watch window holds it at the moment
        if (newParent === parent && wv.parent === newParent) return
        try { (wv.parent as? ViewGroup)?.removeView(wv) } catch (_: Exception) {}
        parent = null
        if (newParent == null) { layoutIfDetached(wv); return }
        val (w, h) = screenSize()
        wv.alpha = 0f
        wv.scaleX = 1f
        wv.scaleY = 1f
        try {
            newParent.addView(wv, 0, FrameLayout.LayoutParams(w, h))
            parent = newParent
        } catch (e: Exception) {
            Log.w(TAG, "could not attach the hidden page: ${e.message}")
        }
    }

    /** Called when [decor]'s window goes away: the WebView must not stay in a view tree that is being destroyed. */
    fun detachIfIn(decor: ViewGroup) {
        if (parent === decor && !watching) {
            try { webView?.let { decor.removeView(it) } } catch (_: Exception) {}
            parent = null
        }
    }

    @Volatile private var watching = false

    /**
     * The "Watch" window: the SAME WebView is shown inside [container], scaled down without being re-laid-out, so the page the
     * script is working in stays exactly as it is. Real finger touches never reach it (view only).
     */
    fun startWatching(container: ViewGroup, scale: Float): Boolean {
        val wv = webView ?: return false
        val (w, h) = screenSize()
        try { (wv.parent as? ViewGroup)?.removeView(wv) } catch (_: Exception) {}
        parent = null
        watching = true
        wv.alpha = 1f
        wv.pivotX = 0f
        wv.pivotY = 0f
        wv.scaleX = scale
        wv.scaleY = scale
        container.addView(wv, FrameLayout.LayoutParams(w, h))
        return true
    }

    /** Puts the WebView back behind the screen ([fallbackParent]) when the Watch window closes. */
    fun stopWatching(container: ViewGroup, fallbackParent: ViewGroup?) {
        val wv = webView
        watching = false
        if (wv != null) {
            try { container.removeView(wv) } catch (_: Exception) {}
            attachTo(fallbackParent)
        }
    }

    /** Releases the WebView and deletes the session's cookie profile. Safe to call more than once. */
    fun dispose() {
        val wv = webView ?: return
        webView = null
        if (profileName != null) {
            try {
                val temp = WebViewCompat.getProfile(wv)
                temp.cookieManager.removeAllCookies(null)
                temp.webStorage.deleteAllData()
            } catch (e: Exception) { Log.w(TAG, "temporary profile not cleared: ${e.message}") }
        }
        try { wv.stopLoading() } catch (_: Exception) {}
        try { parent?.removeView(wv) } catch (_: Exception) {}
        parent = null
        try { wv.loadUrl("about:blank") } catch (_: Exception) {}
        try { wv.destroy() } catch (_: Exception) {}
        val name = profileName
        profileName = null
        if (name != null) {
            try { ProfileStore.getInstance().deleteProfile(name) } catch (e: Exception) { Log.w(TAG, "profile $name not deleted: ${e.message}") }
        }
    }

    private companion object { const val TAG = "HeadlessHost" }
}