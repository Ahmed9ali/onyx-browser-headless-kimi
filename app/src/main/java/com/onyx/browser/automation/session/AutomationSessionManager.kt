package com.onyx.browser.automation.session

import com.onyx.browser.profiles.ProfileManager
import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.os.Bundle
import android.view.ViewGroup
import android.util.Log
import android.widget.Toast
import com.onyx.browser.automation.AutomationConfig
import com.onyx.browser.automation.AutomationEngine
import com.onyx.browser.automation.HudMode
import com.onyx.browser.automation.AutomationEngineCore
import com.onyx.browser.automation.AutomationScript
import com.onyx.browser.automation.AutomationState
import com.onyx.browser.automation.VaultRepository
import java.lang.ref.WeakReference
import java.util.UUID

/**
 * Starts, queues, stops and retries background (headless) sessions. Each session owns its hidden WebView (with a separate
 * cookie profile where supported), log, and temporary inbox. The current AutomationEngine is process-wide, so execution is
 * deliberately serialized: queued sessions start only after the active session releases the engine. Call from the main thread.
 */
object AutomationSessionManager {
    private const val TAG = "AutomationSessions"
    private const val PREFS = "onyx_automation_sessions"
    private const val KEY_MAX = "max_concurrent"

    val registry = AutomationSessionRegistry()

    private class Live(val script: AutomationScript, val repeat: Int, val profileId: String?) {
        var engine: AutomationEngineCore? = null
        var host: HeadlessExecutionHost? = null
        var stopRequested = false
    }

    private val live = HashMap<String, Live>()
    /** What a finished session ran, so "Retry" can start the same script again as a NEW session. */
    private val history = HashMap<String, Triple<AutomationScript, Int, String?>>()
    private var appContext: Context? = null
    private var concurrencyManager: AutomationConcurrencyManager? = null
    private var topDecor: WeakReference<ViewGroup>? = null
    private var trackingInstalled = false

    private fun activityOf(context: Context): Activity? {
        var c: Context? = context
        while (c is ContextWrapper) { if (c is Activity) return c; c = c.baseContext }
        return null
    }

    private fun currentDecor(): ViewGroup? = topDecor?.get()

    /** Follows whichever screen of the app is in front, so every hidden page stays attached to a visible window. */
    private fun ensureTracking(app: Application) {
        if (trackingInstalled) return
        trackingInstalled = true
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) {
                val decor = activity.window?.decorView as? ViewGroup ?: return
                topDecor = WeakReference(decor)
                live.values.forEach { it.host?.attachTo(decor) }
            }
            override fun onActivityDestroyed(activity: Activity) {
                val decor = activity.window?.decorView as? ViewGroup ?: return
                live.values.forEach { it.host?.detachIfIn(decor) }
                if (topDecor?.get() === decor) topDecor = null
            }
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
        })
    }

    /** Shows session [id]'s page (scaled by [scale]) inside [container]. */
    fun startWatch(id: String, container: ViewGroup, scale: Float): Boolean = live[id]?.host?.startWatching(container, scale) ?: false

    fun stopWatch(id: String, container: ViewGroup) {
        live[id]?.host?.stopWatching(container, currentDecor())
    }

    private fun concurrency(): AutomationConcurrencyManager {
        concurrencyManager?.let { return it }
        // Without WebView profiles every session would share one cookie jar, so only one may run.
        val saved = appContext?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.getInt(KEY_MAX, AutomationConcurrencyManager.DEFAULT_LIMIT)
        val limit = if (ProfileManager.supported) saved ?: AutomationConcurrencyManager.DEFAULT_LIMIT else 1
        return AutomationConcurrencyManager({ probe() }, limit).also { concurrencyManager = it }
    }

    private fun probe(): AutomationConcurrencyManager.Resources {
        val am = appContext?.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val info = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(info)
        return AutomationConcurrencyManager.Resources(
            availableMemoryMb = info.availMem / (1024 * 1024),
            lowMemory = info.lowMemory,
            lowRamDevice = am?.isLowRamDevice ?: false,
            cpuCores = Runtime.getRuntime().availableProcessors(),
        )
    }

    fun maxConcurrent(context: Context): Int {
        appContext = context.applicationContext
        return concurrency().userLimit
    }

    /** Kept for API compatibility; the singleton engine currently permits one active session. */
    fun setMaxConcurrent(context: Context, value: Int) {
        appContext = context.applicationContext
        val v = if (ProfileManager.supported) value.coerceIn(1, AutomationConcurrencyManager.HARD_MAX) else 1
        concurrency().userLimit = v
        appContext?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()?.putInt(KEY_MAX, v)?.apply()
        while (true) { val next = concurrency().promote() ?: break; launch(next) }
    }

    /** Null = it may run. Two runs in one saved profile would share a login and overwrite each other. */
    private fun profileInUse(profileId: String?): Boolean = profileId != null && live.values.any { it.profileId == profileId }

    fun safeLimit(): Int = concurrency().safeLimit()

    fun start(context: Context, script: AutomationScript, repeatCount: Int, profileId: String? = null): String? {
        appContext = context.applicationContext
        (appContext as? Application)?.let { ensureTracking(it) }
        activityOf(context)?.window?.decorView?.let { topDecor = WeakReference(it as ViewGroup) }
        VaultRepository.init(context)
        ProfileManager.init(context)
        if (profileId != null && ProfileManager.get(profileId) == null) {
            Toast.makeText(context, "That profile no longer exists.", Toast.LENGTH_LONG).show()
            return null
        }
        if (profileInUse(profileId)) {
            Toast.makeText(context, "A background session is already using that profile.", Toast.LENGTH_LONG).show()
            return null
        }
        if (script.groupNames.isEmpty() && AutomationEngine.scriptNeedsData(script)) {
            Toast.makeText(context, "Script has no data assigned. Edit script first.", Toast.LENGTH_LONG).show()
            return null
        }
        val repeat = repeatCount.coerceIn(1, 999)
        val id = "s" + UUID.randomUUID().toString().replace("-", "").take(8)
        val provider = if (script.tempEmail) "Emailnator" else ""
        val logger = registry.add(
            AutomationSessionState(
                sessionId = id, scriptId = script.id, scriptName = script.name, headless = true,
                currentUrl = script.url, totalSteps = script.steps.size, cyclesTotal = repeat, emailProvider = provider,
            ),
        )
        live[id] = Live(script, repeat, profileId)
        history[id] = Triple(script, repeat, profileId)
        logger.log("Queued \"${script.name}\": $repeat run(s), background, ${script.steps.size} steps" + if (provider.isNotEmpty()) ", test inbox via $provider" else "")
        when (val adm = concurrency().request(id)) {
            AutomationConcurrencyManager.Admission.Start -> launch(id)
            is AutomationConcurrencyManager.Admission.Queued -> {
                val why = "Waiting for a free slot (position ${adm.position}; the device allows ${concurrency().safeLimit()} at once)"
                registry.update(id) { it.copy(currentOperation = why) }
                logger.log(why)
            }
        }
        return id
    }

    private fun launch(id: String) {
        val ctx = appContext ?: return
        val lv = live[id] ?: return
        val logger = registry.logger(id)
        val engine = AutomationEngineCore()
        val host = HeadlessExecutionHost(ctx, id)
        lv.engine = engine
        lv.host = host
        try {
            val browserProfile = lv.profileId?.let { ProfileManager.get(it) ?: error("the chosen profile was deleted") }
            val wv = host.create(currentDecor(), browserProfile) { view, kind, message, default, result ->
                engine.onPageDialog(view, kind, message, default, result)
            }
            registry.update(id) { it.copy(status = SessionStatus.RUNNING, startedAtMillis = System.currentTimeMillis(), currentOperation = "Starting") }
            logger?.log("Started " + when {
                browserProfile != null -> "in profile \"${browserProfile.name}\""
                host.profileName != null -> "in a temporary profile"
                else -> "(cookies shared with the browser: this WebView has no profile support)"
            })
            AutomationBackgroundService.sync(ctx, concurrency().runningCount())
            val script = lv.script
            val config = AutomationConfig(
                targetUrl = script.url,
                groupNames = script.groupNames,
                defaultGroupName = script.defaultGroupName.takeIf { it.isNotBlank() },
                mode = "series",
                targetRepeatCount = lv.repeat,
                humanize = script.humanize,
                script = script,
            )
            engine.runOwnedSession(ctx, wv, config, listenerFor(id))
        } catch (e: Exception) {
            Log.e(TAG, "launch failed: ${e.message}", e)
            finish(id, SessionStatus.FAILED, "Could not start the hidden browser: ${e.message}")
        }
    }

    private fun listenerFor(id: String) = object : AutomationEngineCore.SessionListener {
        override fun onStatus(text: String) {
            if (text.isBlank()) return
            registry.logger(id)?.log(text)
            registry.update(id) { it.copy(currentOperation = text) }
        }

        override fun onStep(index: Int, total: Int, label: String) {
            val url = try { live[id]?.host?.webView?.url } catch (_: Exception) { null }
            registry.update(id) {
                it.copy(currentStep = index, totalSteps = total, completedSteps = (index - 1).coerceAtLeast(0), currentUrl = url?.takeIf { u -> u.isNotBlank() } ?: it.currentUrl)
            }
            registry.logger(id)?.log("Step $index/$total: $label")
        }

        override fun onProgress(done: Int, total: Int) {
            registry.update(id) { it.copy(cyclesDone = done, cyclesTotal = total) }
        }

        override fun onFinished(state: AutomationState, message: String) {
            val lv = live[id] ?: return   // already finished or stopped by the user
            when {
                lv.stopRequested -> finish(id, SessionStatus.STOPPED, "")
                state == AutomationState.COMPLETED -> finish(id, SessionStatus.COMPLETED, "")
                state == AutomationState.WAITING_CAPTCHA_HUMAN ->
                    finish(id, SessionStatus.FAILED, "The site asked for a human check (captcha). A background session cannot solve it: run this script visibly.")
                state == AutomationState.WAITING_DATA_EXHAUSTED ->
                    finish(id, SessionStatus.FAILED, "No unused data is left in the selected groups.")
                else -> finish(id, SessionStatus.FAILED, message.ifBlank { "The run ended with an error." })
            }
        }
    }

    private fun finish(id: String, status: SessionStatus, error: String) {
        val lv = live.remove(id) ?: return
        try { lv.engine?.releaseSession() } catch (_: Exception) {}
        try { lv.host?.dispose() } catch (_: Exception) {}
        registry.update(id) {
            it.copy(
                status = status, finishedAtMillis = System.currentTimeMillis(), error = error,
                currentOperation = when (status) { SessionStatus.COMPLETED -> "Finished"; SessionStatus.STOPPED -> "Stopped"; else -> "Failed" },
                completedSteps = if (status == SessionStatus.COMPLETED) it.totalSteps else it.completedSteps,
            )
        }
        registry.logger(id)?.log(when (status) { SessionStatus.COMPLETED -> "Finished"; SessionStatus.STOPPED -> "Stopped by the user"; else -> "Failed: $error" })
        val next = concurrency().release(id)
        appContext?.let { AutomationBackgroundService.sync(it, concurrency().runningCount() + if (next != null) 1 else 0) }
        if (next != null) launch(next)
    }

    /** Stops ONE session (running or queued). Other sessions keep running. */
    fun stop(id: String) {
        val lv = live[id]
        if (lv != null) {
            lv.stopRequested = true
            finish(id, SessionStatus.STOPPED, "")
        }
    }

    /** Starts the same script again as a NEW session; the old entry stays so its log can still be read. Others are not touched. */
    fun retry(context: Context, id: String): String? {
        val (script, repeat, profileId) = history[id] ?: return null
        return start(context, script, repeat, profileId)
    }

    /** Removes a finished session (and its log) from the dashboard. */
    fun remove(id: String): Boolean {
        val removed = registry.remove(id)
        if (removed) history.remove(id)
        return removed
    }
}
