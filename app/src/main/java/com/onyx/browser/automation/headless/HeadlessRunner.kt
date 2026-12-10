package com.onyx.browser.automation.headless

import android.content.Context
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.webkit.CookieManager
import android.webkit.WebView
import com.onyx.browser.automation.RecordedStep
import com.onyx.browser.automation.StepKind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * One invisible WebView executing one script. Runs the SAME RecordedStep model as the
 * visible automation engine, so recorded scripts work unchanged.
 *
 * NOTE (honest limits):
 *  - All WebViews in the app share one renderer JS thread: "parallel" means concurrent
 *    page loads/network/DOM with interleaved JS, not N truly simultaneous JS threads.
 *  - CookieManager is process-global: use HeadlessRunConfig.isolateCookies (wipe
 *    before/after) or the visible engine for multi-account work on the same site.
 */
class HeadlessRunner(private val appContext: Context) {

    private val bridge = HeadlessAsyncBridge()
    private var executorJs: String? = null
    private var extJs: String? = null
    private var ctx: HeadlessWebViewFactory.Ctx? = null

    private val scope: CoroutineScope = MainScope()

    private val confirmOf = mapOf("confirmemail" to "email", "confirmphone" to "phone", "confirmpassword" to "password")

    suspend fun run(
        request: HeadlessRunRequest,
        onProgress: (HeadlessStepResult) -> Unit,
    ): HeadlessRunResult {
        val cfg = request.config
        val started = System.currentTimeMillis()
        val results = mutableListOf<HeadlessStepResult>()
        val extracted = JSONObject()
        var status = "ok"
        try {
            loadAssetsOnce()
            ensureWebView(cfg)

            var stepIndex = 0
            val steps = request.steps.sortedBy { it.sequenceIndex }
            val loopPass = HashMap<String, Int>()
            var loopJumpTo = -1

            val navigated = goto(request.startUrl, cfg)
            if (!navigated) {
                status = "page-timeout"
                emit(stepIndex, "Navigate", false, "Initial page timeout", results, onProgress)
            }

            while (stepIndex < steps.size && status == "ok") {
                if (loopJumpTo >= 0) { stepIndex = loopJumpTo; loopJumpTo = -1 }
                if (stepIndex >= steps.size) break
                val step = steps[stepIndex]
                val t0 = System.currentTimeMillis()

                val r = executeStep(step, request.data, cfg)
                val dur = System.currentTimeMillis() - t0
                results += HeadlessStepResult(stepIndex, step.kind.name, r.ok, r.status, r.payload, dur)
                onProgress(results.last())
                if (r.extract != null) extracted.put(stepIndex.toString(), r.extract)

                if (!r.ok && r.fatal) { status = "failed"; break }

                when (step.kind) {
                    StepKind.LoopStart -> loopPass[step.id] = 1
                    StepKind.Loop -> {
                        val from = steps.indexOfFirst { it.id == step.loopFromId }
                        val total = step.loopTimes.coerceIn(1, 999)
                        val done = loopPass[step.id] ?: 1
                        if (from >= 0 && done < total) {
                            loopPass[step.id] = done + 1
                            if (step.waitMs > 0) delay(step.waitMs.coerceAtMost(60_000L))
                            for (k in from until stepIndex) {
                                if (steps[k].kind == StepKind.Loop && steps[k].id != step.id) loopPass.remove(steps[k].id)
                            }
                            loopJumpTo = from
                        } else loopPass.remove(step.id)
                    }
                    else -> {}
                }

                stepIndex++
                if (cfg.stepDelayMs > 0) delay(cfg.stepDelayMs)
            }
        } catch (t: Throwable) {
            status = "error: " + t.message
        } finally {
            if (request.config.isolateCookies) wipeCookies()
            withContext(Dispatchers.Main) { HeadlessWebViewFactory.destroy(ctx) }
            ctx = null
        }
        return HeadlessRunResult(
            scriptName = request.scriptName,
            ok = status == "ok",
            status = status,
            steps = results,
            extractedJson = extracted.toString(),
            startedAt = started,
            finishedAt = System.currentTimeMillis(),
        )
    }

    // ------------------------------------------------------------------ steps

    private data class StepOut(val ok: Boolean, val status: String, val payload: String, val extract: JSONObject? = null, val fatal: Boolean = true)

    private suspend fun executeStep(step: RecordedStep, data: Map<String, String>, cfg: HeadlessRunConfig): StepOut {
        return when (step.kind) {
            StepKind.Wait -> { delay(step.waitMs.coerceIn(0L, 600_000L)); StepOut(true, "waited ${step.waitMs}ms", "{}") }
            StepKind.CaptchaWait -> {
                delay(cfg.captchaWaitMs)
                if (cfg.autoContinueAfterCaptchaWait) StepOut(true, "captcha-wait auto-continued (${cfg.captchaWaitMs}ms)", "{}")
                else StepOut(false, "captcha-wait", "{}", fatal = true)
            }
            StepKind.DeleteCookies -> { wipeCookies(); StepOut(true, "cookies cleared", "{}") }
            StepKind.LoopStart, StepKind.Loop, StepKind.LoopEnd -> StepOut(true, "loop", "{}")
            StepKind.Field -> runWithRetry(cfg) {
                val res = execStep("fill", fillParams(step, resolveValue(step, data)), frameHostOf(step), cfg)
                StepOut(res.optBoolean("ok"), res.optString("err", "fill ok"), res.toString(), res.takeIf { res.optBoolean("ok") })
            }
            StepKind.ClickNext -> runWithRetry(cfg) {
                val wv = webViewOrThrow()
                val res = execStep("click", clickParams(step), frameHostOf(step), cfg)
                if (res.has("native")) {
                    nativeTap(wv, res.getJSONObject("native"))
                    val settle = execStep("verify", JSONObject(), null, cfg)
                    StepOut(settle.optBoolean("ok"), settle.optString("err", "clicked+verified"), settle.toString(), settle.takeIf { settle.optBoolean("ok") })
                } else StepOut(res.optBoolean("ok"), res.optString("err", "click ok"), res.toString(), res.takeIf { res.optBoolean("ok") })
            }
            StepKind.ExtractText, StepKind.ExtractAll, StepKind.ExtractAttribute,
            StepKind.WaitForSelector, StepKind.WaitForText,
            StepKind.ScrollTo, StepKind.ScrollBottom -> runWithRetry(cfg) {
                val res = execStep(step.kind.name, extParams(step), frameHostOf(step), cfg)
                StepOut(res.optBoolean("ok"), res.optString("err", step.kind.name + " ok"), res.toString(), res.takeIf { res.optBoolean("ok") })
            }
            StepKind.EvalJs -> runWithRetry(cfg) {
                val res = execStep("EvalJs", JSONObject().put("js", step.customValue).put("timeoutMs", if (step.waitMs > 0) step.waitMs else 5000), null, cfg)
                StepOut(res.optBoolean("ok"), res.optString("err", "eval ok"), res.toString(), res.takeIf { res.optBoolean("ok") })
            }
        }
    }

    private suspend fun runWithRetry(cfg: HeadlessRunConfig, block: suspend () -> StepOut): StepOut {
        var last: StepOut? = null
        repeat(cfg.stepRetryCount + 1) { attempt ->
            last = block()
            if (last!!.ok || attempt == cfg.stepRetryCount) return last!!
            delay(400L * (attempt + 1))
        }
        return last!!
    }

    private fun resolveValue(step: RecordedStep, data: Map<String, String>): String {
        if (step.customValue.isNotBlank() && step.kind != StepKind.EvalJs && step.kind != StepKind.WaitForText) return step.customValue
        if (step.dataKey.isNotBlank()) data[step.dataKey]?.let { return it }
        val base = step.fieldType.lowercase().replace(Regex("(?<=[a-z])[2-9]$"), "")
        confirmOf[base]?.let { data[it]?.let { v -> return v } }
        data[step.fieldType]?.let { return it }
        data[base]?.let { return it }
        return step.customValue
    }

    // ------------------------------------------------------- params (mirror engine)

    private fun frameHostOf(step: RecordedStep): String? {
        val s = step.cssSelector
        val p = "@@frame:"
        if (!s.startsWith(p)) return null
        val end = s.indexOf("@@", p.length)
        return if (end < 0) null else s.substring(p.length, end).takeIf { it.isNotBlank() }
    }

    private fun plainCss(step: RecordedStep): String {
        val s = step.cssSelector
        val p = "@@frame:"
        if (!s.startsWith(p)) return s
        val end = s.indexOf("@@", p.length)
        return if (end < 0) s else s.substring(end + 2)
    }

    private fun fillParams(step: RecordedStep, value: String): JSONObject {
        val hints = listOf(step.placeholder, step.ariaLabel, step.displayLabel, step.fieldType)
            .map { it.trim() }.filter { it.isNotBlank() }.distinct()
        return JSONObject().apply {
            put("id", step.domId)
            put("name", step.name)
            put("css", plainCss(step))
            put("xpath", step.xpath)
            put("hints", JSONArray(hints))
            put("wanted", value)
            put("fieldType", step.fieldType.lowercase().replace(Regex("(?<=[a-z])[2-9]$"), ""))
            put("humanize", false)          // headless: speed over typing theatre
            put("hudTop", false)
        }
    }

    private fun clickParams(step: RecordedStep): JSONObject {
        val labels = listOf(step.buttonLabel, step.displayLabel, step.ariaLabel)
            .map { it.trim() }
            .filter { it.isNotBlank() && !it.equals("Next button", ignoreCase = true) }
            .distinct()
        return JSONObject().apply {
            put("id", step.domId)
            put("name", step.name)
            put("css", plainCss(step))
            put("xpath", step.xpath)
            put("labels", JSONArray(labels))
            put("recent", JSONArray())
        }
    }

    private fun extParams(step: RecordedStep): JSONObject {
        val isXp = step.xpath.isNotBlank()
        return JSONObject().apply {
            put("selector", if (isXp) step.xpath else plainCss(step))
            put("selectorKind", if (isXp) "xpath" else "css")
            put("many", step.kind == StepKind.ExtractAll)
            put("visibleOnly", true)
            when (step.kind) {
                StepKind.ExtractAttribute -> put("attribute", step.customValue.ifBlank { step.dataKey })
                StepKind.WaitForText -> put("text", step.customValue)
                StepKind.WaitForSelector, StepKind.WaitForText -> put("timeoutMs", if (step.waitMs > 0) step.waitMs else 10_000L)
                StepKind.ScrollBottom -> {
                    put("times", step.customValue.toIntOrNull() ?: 1)
                    put("pauseMs", if (step.waitMs > 0) step.waitMs else 400L)
                }
                else -> {}
            }
        }
    }

    // --------------------------------------------------------- webview plumbing

    private suspend fun loadAssetsOnce() = withContext(Dispatchers.IO) {
        if (executorJs == null) executorJs = try {
            appContext.assets.open("automation/automation_executor.js").bufferedReader().use { it.readText() }
        } catch (_: Exception) { null }
        if (extJs == null) extJs = try {
            appContext.assets.open("automation/automation_actions_ext.js").bufferedReader().use { it.readText() }
        } catch (_: Exception) { null }
    }

    private suspend fun ensureWebView(cfg: HeadlessRunConfig) = withContext(Dispatchers.Main) {
        if (ctx != null) return@withContext
        val c = HeadlessWebViewFactory.create(appContext, cfg)
        c.webView.addJavascriptInterface(bridge, "HeadlessAsync")
        if (cfg.isolateCookies) wipeCookies()
        ctx = c
    }

    private suspend fun ensureExecutor(wv: WebView, cfg: HeadlessRunConfig) {
        val state = evaluateJsSuspend(wv, "return (window.__ddgExec && window.__onyxExt) ? 'ok' : 'missing';", 4_000L, cfg)
        if (state.trim('"') == "ok") return
        executorJs?.let { withContext(Dispatchers.Main) { wv.evaluateJavascript(it, null) } }
        delay(200)
        extJs?.let { withContext(Dispatchers.Main) { wv.evaluateJavascript(it, null) } }
        delay(120)
    }

    private suspend fun execStep(kind: String, params: JSONObject, frameHost: String?, cfg: HeadlessRunConfig): JSONObject {
        val wv = webViewOrThrow()
        ensureExecutor(wv, cfg)
        val body = "return await window.__ddgExec.run(${JSONObject.quote(kind)}, $params, ${JSONObject.quote(frameHost ?: "")});"
        return safeJsonObject(evaluateJsSuspend(wv, body, cfg.stepTimeoutMs, cfg))
    }

    private suspend fun evaluateJsSuspend(webView: WebView, body: String, timeoutMs: Long, cfg: HeadlessRunConfig): String {
        val callId = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<String>()
        bridge.pending[callId] = deferred
        val wrapped = """
            (function() {
                var __id = ${JSONObject.quote(callId)};
                function __send(v) {
                    try { HeadlessAsync.resolve(__id, (typeof v === 'string') ? v : JSON.stringify(v === undefined ? null : v)); } catch (e) {}
                }
                try {
                    Promise.resolve((async function() { ${body.trim()} })())
                        .then(__send, function(e) { __send(JSON.stringify({ok:false, err:'js error: ' + (e && e.message ? e.message : e)})); });
                } catch (e) { __send(JSON.stringify({ok:false, err:'js error: ' + e.message})); }
            })();
        """.trimIndent()
        withContext(Dispatchers.Main) { webView.evaluateJavascript(wrapped, null) }
        val result = withTimeoutOrNull(timeoutMs) { deferred.await() }
        bridge.pending.remove(callId)
        return result ?: "{}"
    }

    private suspend fun goto(url: String, cfg: HeadlessRunConfig): Boolean {
        val wv = webViewOrThrow()
        val c = ctx ?: return false
        // fresh signal for this navigation
        val newFinished = CompletableDeferred<Unit>()
        val client = object : android.webkit.WebViewClient() {}
        // reuse the client's channel via JS polling (works across navigations)
        withContext(Dispatchers.Main) { wv.loadUrl(url) }
        val deadline = System.currentTimeMillis() + cfg.pageTimeoutMs
        while (System.currentTimeMillis() < deadline) {
            val ready = evaluateJsSuspend(
                wv,
                "return (document.readyState === 'complete' && !document.querySelector('html.__ddg_loading')) ? 'y':'n';",
                2_500L, cfg,
            ).trim('"')
            if (ready == "y") return true
            delay(250)
        }
        @Suppress("UNUSED_VARIABLE") val unused = client
        @Suppress("UNUSED_VARIABLE") val unused2 = newFinished
        @Suppress("UNUSED_VARIABLE") val unused3 = c
        return false
    }

    private fun webViewOrThrow(): WebView = ctx?.webView ?: throw IllegalStateException("headless webview not created")

    private fun safeJsonObject(raw: String): JSONObject = try { JSONObject(raw) } catch (_: Exception) { JSONObject() }

    private suspend fun wipeCookies() = withContext(Dispatchers.Main) {
        try {
            CookieManager.getInstance().removeAllCookies(null)
            CookieManager.getInstance().flush()
        } catch (_: Throwable) {}
    }

    private suspend fun nativeTap(webView: WebView, n: JSONObject): Boolean = withContext(Dispatchers.Main) {
        val density = webView.resources.displayMetrics.density.toDouble()
        val dpr = n.optDouble("dpr", density).takeIf { it > 0.0 } ?: density
        val scale = n.optDouble("vs", 1.0).takeIf { it > 0.0 } ?: 1.0
        val x = ((n.optDouble("x") - n.optDouble("vx", 0.0)) * scale * dpr).toFloat()
        val y = ((n.optDouble("y") - n.optDouble("vy", 0.0)) * scale * dpr).toFloat()
        if (x.isNaN() || y.isNaN() || x < 0f || y < 0f || x > webView.width || y > webView.height) {
            false
        } else {
            val downTime = SystemClock.uptimeMillis()
            val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 0)
            down.source = InputDevice.SOURCE_TOUCHSCREEN
            webView.dispatchTouchEvent(down); down.recycle()
            delay(80)
            val up = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x, y, 0)
            up.source = InputDevice.SOURCE_TOUCHSCREEN
            webView.dispatchTouchEvent(up); up.recycle()
            true
        }
    }

    private fun emit(index: Int, kind: String, ok: Boolean, status: String, list: MutableList<HeadlessStepResult>, cb: (HeadlessStepResult) -> Unit) {
        val r = HeadlessStepResult(index, kind, ok, status)
        list += r
        cb(r)
    }
}
