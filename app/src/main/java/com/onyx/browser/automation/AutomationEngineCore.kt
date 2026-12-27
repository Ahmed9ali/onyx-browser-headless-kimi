package com.onyx.browser.automation

import android.content.Context
import android.webkit.WebView
import android.os.Handler
import android.os.Looper

/**
 * Adapter for background sessions. AutomationEngine currently owns process-wide mutable execution state,
 * so AutomationSessionManager must admit only one running session at a time.
 */
class AutomationEngineCore {
    interface SessionListener {
        fun onStatus(text: String)
        fun onStep(index: Int, total: Int, label: String)
        fun onProgress(done: Int, total: Int)
        fun onFinished(state: AutomationState, message: String)
    }

    private var webView: WebView? = null
    private var listener: SessionListener? = null
    private var finished = false
    private var lastStatus = ""
    private val mainHandler = Handler(Looper.getMainLooper())

    fun runOwnedSession(
        context: Context,
        webView: WebView,
        config: AutomationConfig,
        listener: SessionListener,
    ) {
        this.webView = webView
        this.listener = listener
        finished = false
        lastStatus = ""
        AutomationEngine.init(context)
        AutomationEngine.onOwnedSessionStatusChanged = { text ->
            if (text.isNotBlank()) { lastStatus = text; this.listener?.onStatus(text) }
        }
        AutomationEngine.onOwnedSessionProgressChanged = { done, total ->
            this.listener?.onProgress(done, total)
        }
        AutomationEngine.onOwnedSessionStateChanged = { state ->
            when (state) {
                AutomationState.COMPLETED,
                AutomationState.ERROR,
                AutomationState.WAITING_CAPTCHA_HUMAN,
                AutomationState.WAITING_DATA_EXHAUSTED -> finish(state)
                else -> Unit
            }
        }
        AutomationEngine.onAutomationFinished = { _ -> finish(AutomationEngine.hudState) }
        AutomationEngine.attachOwnedSessionWebView(webView)
        AutomationEngine.startAutomation(config, navigateFirstCycle = true)
    }

    private fun finish(state: AutomationState) {
        mainHandler.post {
            if (finished) return@post
            finished = true
            val message = when (state) {
                AutomationState.ERROR -> lastStatus.ifBlank { "The run ended with an error." }
                AutomationState.WAITING_CAPTCHA_HUMAN -> "The site requires a human verification."
                AutomationState.WAITING_DATA_EXHAUSTED -> "No unused data is left in the selected groups."
                else -> ""
            }
            listener?.onFinished(state, message)
        }
    }

    fun releaseSession() {
        AutomationEngine.onOwnedSessionStateChanged = null
        AutomationEngine.onOwnedSessionStatusChanged = null
        AutomationEngine.onOwnedSessionProgressChanged = null
        AutomationEngine.onAutomationFinished = null
        AutomationEngine.stopAutomation()
        AutomationEngine.detachOwnedSessionWebView(webView)
        listener = null
        webView = null
        finished = true
    }
}
