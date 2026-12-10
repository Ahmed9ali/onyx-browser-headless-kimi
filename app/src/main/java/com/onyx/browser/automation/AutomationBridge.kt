package com.onyx.browser.automation

import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface

/**
 * JS -> Kotlin bridge for the visible-tab automation flow.
 * The original five callbacks are unchanged; the three new ones are only fired
 * by the new generic actions (extract / eval / step result). Old pages simply
 * never call them.
 */
class AutomationBridge(
    private val tabId: String?,
    private val onFieldsDetectedCallback: (String, String?) -> Unit,
    private val onPageScannedCallback: (String, String?) -> Unit,
    private val onFillCompletedCallback: (String, String?) -> Unit,
    private val onStepSettledCallback: (String, String?) -> Unit,
    private val onElementRecordedCallback: (String, String?) -> Unit,
    private val onExtractionCallback: (String, String?) -> Unit = { _, _ -> },
    private val onEvalResultCallback: (String, String?) -> Unit = { _, _ -> },
    private val onStepResultCallback: (String, String?) -> Unit = { _, _ -> },
) {
    private val handler = Handler(Looper.getMainLooper())

    @JavascriptInterface
    fun onFieldsDetected(json: String) {
        handler.post { onFieldsDetectedCallback(json, tabId) }
    }

    @JavascriptInterface
    fun onPageScanned(json: String) {
        handler.post { onPageScannedCallback(json, tabId) }
    }

    @JavascriptInterface
    fun onFillCompleted(json: String) {
        handler.post { onFillCompletedCallback(json, tabId) }
    }

    @JavascriptInterface
    fun onStepSettled(json: String) {
        handler.post { onStepSettledCallback(json, tabId) }
    }

    @JavascriptInterface
    fun onElementRecorded(json: String) {
        handler.post { onElementRecordedCallback(json, tabId) }
    }

    /** Fired by ExtractText / ExtractAll / ExtractAttribute. */
    @JavascriptInterface
    fun onExtractionResult(json: String) {
        handler.post { onExtractionCallback(json, tabId) }
    }

    /** Fired by EvalJs. */
    @JavascriptInterface
    fun onEvalResult(json: String) {
        handler.post { onEvalResultCallback(json, tabId) }
    }

    /** Generic per-step result (ok / err / timings) for progress UIs and headless collection. */
    @JavascriptInterface
    fun onStepResult(json: String) {
        handler.post { onStepResultCallback(json, tabId) }
    }
}
