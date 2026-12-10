package com.onyx.browser.automation.headless

import android.webkit.JavascriptInterface
import kotlinx.coroutines.CompletableDeferred

/**
 * Per-runner async JS bridge. Deliberately separate from AutomationEngine's
 * AutomationAsyncBridge so many headless runners never share pending-call maps.
 * JS side: HeadlessAsync.resolve(callId, value)
 */
class HeadlessAsyncBridge {
    val pending = java.util.concurrent.ConcurrentHashMap<String, CompletableDeferred<String>>()

    @JavascriptInterface
    fun resolve(callId: String, result: String?) {
        pending.remove(callId)?.complete(result ?: "{}")
    }
}
