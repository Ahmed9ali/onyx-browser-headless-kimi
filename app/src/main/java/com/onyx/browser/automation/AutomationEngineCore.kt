package com.onyx.browser.automation

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.JsResult
import android.webkit.WebView

/** One background session: its own engine instance running on its own hidden WebView. */
class AutomationEngineCore {
    interface SessionListener {
        fun onStatus(text: String)
        fun onStep(index: Int, total: Int, label: String)
        fun onProgress(done: Int, total: Int)
        fun onFinished(state: AutomationState, message: String)
    }

    private val engine = AutomationEngineInstance()
    private var listener: SessionListener? = null
    private var finished = false
    private var lastStatus = ""
    private val mainHandler = Handler(Looper.getMainLooper())

    fun runOwnedSession(context: Context, webView: WebView, config: AutomationConfig, listener: SessionListener) {
        this.listener = listener
        engine.init(context)
        engine.attachHeadless(webView)
        engine.onSessionStatus = { text ->
            if (text.isNotBlank()) {
                lastStatus = text
                this.listener?.onStatus(text)
            }
        }
        engine.onSessionProgress = { done, total -> this.listener?.onProgress(done, total) }
        engine.onSessionState = { state ->
            when (state) {
                AutomationState.COMPLETED,
                AutomationState.ERROR,
                AutomationState.WAITING_CAPTCHA_HUMAN,
                AutomationState.WAITING_DATA_EXHAUSTED -> finish(state)
                else -> Unit
            }
        }
        engine.startAutomation(config, navigateFirstCycle = true)
    }

    /** Answers the page's alert / confirm / prompt the way the recorded step says. */
    fun onPageDialog(webView: WebView?, kind: String, message: String?, defaultValue: String?, result: JsResult?): Boolean =
        engine.onPageDialog(webView, kind, message, defaultValue, result)

    // Posted, so the message the engine sets right after the state change is the one reported.
    private fun finish(state: AutomationState) {
        mainHandler.post {
            if (finished) return@post
            finished = true
            listener?.onFinished(state, if (state == AutomationState.ERROR) lastStatus else "")
        }
    }

    fun releaseSession() {
        finished = true
        engine.onSessionState = null
        engine.onSessionStatus = null
        engine.onSessionProgress = null
        listener = null
        engine.stopAutomation()
    }
}
