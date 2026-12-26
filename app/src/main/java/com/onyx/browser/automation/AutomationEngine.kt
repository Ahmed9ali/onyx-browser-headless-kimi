package com.onyx.browser.automation

import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.InputDevice
import android.view.MotionEvent
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import com.onyx.browser.automation.email.EmailVerificationHandler
import com.onyx.browser.automation.email.MailTmProvider
import com.onyx.browser.automation.email.OtpResult
import com.onyx.browser.automation.email.VerificationDomainAllowlist
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.lang.ref.WeakReference
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random

data class AutomationConfig(
    val targetUrl: String,
    val groupNames: List<String>,
    val defaultGroupName: String? = null,
    val mode: String,
    val targetRepeatCount: Int = 1,
    val humanize: Boolean = false,
    val typingDelayMs: Long = 60,
    val fieldDelayMs: Long = 100,
    val settleTimeoutMs: Long = 2000,
    val pauseOnCaptcha: Boolean = true,
    val clearTabBetweenRuns: Boolean = true,
    val script: AutomationScript? = null,
)

enum class AutomationState {
    IDLE, NAVIGATING, SCANNING, FILLING, CLICKING_NEXT, WAITING_SETTLE,
    WAITING_CAPTCHA_HUMAN, WAITING_DATA_EXHAUSTED, CLEARING_DATA, COMPLETED, PAUSED, ERROR,
}

enum class RecordingPhase { Capturing, Saving }

class AutomationAsyncBridge {
    val pending = ConcurrentHashMap<String, CompletableDeferred<String>>()

    @android.webkit.JavascriptInterface
    fun resolve(callId: String, result: String?) {
        pending.remove(callId)?.complete(result ?: "")
    }
}

object AutomationEngine {
    private const val TAG = "AutomationEngine"
    private const val HUD_VIEW_TAG = "ddg_automation_hud_overlay"
    private const val ASYNC_BRIDGE_NAME = "AutomationAsync"
    private const val MAX_WAIT_MS = 300_000L
    private const val PAGE_READY_TIMEOUT_MS = 20_000L
    private const val PAGE_READY_POST_MS = 1_000L

    private val DYNAMIC_FIELDS = setOf("email", "emailmobile", "confirmemail", "phone", "confirmphone", "username", "otp", "country", "countrycode", "dob", "dobyear", "dobmonth", "dobday", "date", "datetime")

    // Picker-style controls that must always be recorded as Field steps, never as ClickNext.
    private val FORCE_FIELD_TYPES = setOf("country", "countrycode", "currency", "state", "dob", "dobyear", "dobmonth", "dobday", "date", "datetime")
    /** Types the recorder knows but FieldTypeMapper may not: they are kept as they are instead of becoming "Assign". */
    private val PASS_THROUGH_TYPES = setOf("website", "company", "choice", "checkbox")

    private var currentWebView: WeakReference<WebView>? = null
    // Every WebView that was ever attached (one per tab). currentWebView can point at a background tab,
    // so anything that must act on what the person is LOOKING at asks visibleWebView().
    private val knownWebViews = mutableListOf<WeakReference<WebView>>()
    private val webViewByTab = mutableMapOf<String, WeakReference<WebView>>()

    private fun isReallyVisible(v: WebView): Boolean = try {
        v.isAttachedToWindow && v.isShown && v.windowVisibility == android.view.View.VISIBLE &&
            v.getGlobalVisibleRect(Rect()) && v.width > 0 && v.height > 0
    } catch (_: Exception) { false }

    private fun visibleWebView(): WebView? {
        knownWebViews.removeAll { it.get() == null }
        val cur = currentWebView?.get()
        if (cur != null && isReallyVisible(cur)) return cur
        val tabWv = activeTabId?.let { webViewByTab[it]?.get() }
        if (tabWv != null && isReallyVisible(tabWv)) {
            if (ownedSessionWebView == null) currentWebView = WeakReference(tabWv)
            return tabWv
        }
        val any = knownWebViews.mapNotNull { it.get() }.lastOrNull { isReallyVisible(it) }
        if (any != null) {
            if (ownedSessionWebView == null) currentWebView = WeakReference(any)
            return any
        }
        return cur ?: tabWv
    }
    private var scannerJs: String? = null
    private var appContext: Context? = null
    private var automationJob: Job? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val asyncBridge = AutomationAsyncBridge()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var recorderScriptHandler: ScriptHandler? = null
    private var executorScriptHandler: ScriptHandler? = null
    private var executorJs: String? = null
    private var lastRecordedAt = 0L

    @Volatile private var isInitialized = false

    private val _detectedFieldCount = MutableLiveData(0)
    val detectedFieldCount: LiveData<Int> get() = _detectedFieldCount
    private val _state = MutableLiveData(AutomationState.IDLE)
    val state: LiveData<AutomationState> get() = _state
    private val _completedCount = MutableLiveData(0)
    val completedCount: LiveData<Int> get() = _completedCount
    private val _totalTargetCount = MutableLiveData(1)
    val totalTargetCount: LiveData<Int> get() = _totalTargetCount
    private val _statusMessage = MutableLiveData("")
    val statusMessage: LiveData<String> get() = _statusMessage
    private val _captchaState = MutableLiveData(false)
    val captchaState: LiveData<Boolean> get() = _captchaState
    private val _dataExhaustedState = MutableLiveData(false)
    val dataExhaustedState: LiveData<Boolean> get() = _dataExhaustedState

    var hudVisible by mutableStateOf(false); private set
    var hudMode by mutableStateOf(HudMode.Hidden); private set
    var hudPositionTop by mutableStateOf(false); private set
    private var activeTabId: String? = null

    var hudState by mutableStateOf(AutomationState.IDLE); private set
    var hudCompleted by mutableIntStateOf(0); private set
    var hudTotal by mutableIntStateOf(1); private set
    var hudStatus by mutableStateOf(""); private set
    var hudGroupName by mutableStateOf(""); private set

    var onShowFireDialog: ((String) -> Unit)? = null
    private var fireDialogContinuation: CancellableContinuation<Unit>? = null

    private val _recordedSteps = MutableLiveData<List<RecordedStep>>(emptyList())
    val recordedSteps: LiveData<List<RecordedStep>> get() = _recordedSteps
    var hudRecordedSteps by mutableStateOf<List<RecordedStep>>(emptyList()); private set
    var hudRecordingPhase by mutableStateOf(RecordingPhase.Capturing); private set
    var hudRecordingPaused by mutableStateOf(false); private set
    var hudRecordingHost by mutableStateOf(""); private set
    var hudRecordingUrl by mutableStateOf(""); private set

    var hudAvailableScripts by mutableStateOf<List<AutomationScript>>(emptyList()); private set
    var hudSelectedScript by mutableStateOf<AutomationScript?>(null); private set
    var hudSelectedGroups by mutableStateOf<List<String>>(emptyList()); private set
    var hudSelectedDefaultGroup by mutableStateOf(""); private set
    var hudRunRepeatCount by mutableIntStateOf(1); private set
    var hudEditingScript by mutableStateOf<AutomationScript?>(null); private set

    private var currentConfig: AutomationConfig? = null
    private var pendingBrowserConfig: AutomationConfig? = null
    private var currentFieldsJson: JSONArray = JSONArray()
    private var currentActionRef: String? = null
    private var currentProfile: ActiveAutomationProfile? = null

    var onAutomationFinished: ((Int) -> Unit)? = null
    /** Session-only callbacks. Background sessions are serialized because this engine owns shared mutable state. */
    internal var onOwnedSessionStateChanged: ((AutomationState) -> Unit)? = null
    internal var onOwnedSessionStatusChanged: ((String) -> Unit)? = null
    internal var onOwnedSessionProgressChanged: ((Int, Int) -> Unit)? = null
    private var previousWebViewBeforeOwnedSession: WeakReference<WebView>? = null
    private var ownedSessionWebView: WebView? = null
    var onDataExhaustedAction: ((String) -> Unit)? = null

    fun getAsyncBridge(): AutomationAsyncBridge = asyncBridge

    fun init(context: Context) {
        if (isInitialized) return
        isInitialized = true
        appContext = context.applicationContext
        VaultRepository.init(context)
        AutomationScriptRepository.init(context)
        hudMode = HudMode.Hidden
        hudVisible = false
        hudRecordingPaused = false
        hudRecordedSteps = emptyList()
        hudRecordingPhase = RecordingPhase.Capturing
        currentWebView = null
    }

    private fun updateState(newState: AutomationState) {
        _state.postValue(newState)
        hudState = newState
        if (newState != AutomationState.IDLE) hudVisible = true
        onOwnedSessionStateChanged?.invoke(newState)
    }

    private fun updateStatus(msg: String) {
        _statusMessage.postValue(msg)
        hudStatus = msg
        onOwnedSessionStatusChanged?.invoke(msg)
        Log.d(TAG, "Status: $msg")
    }

    /** Attach the hidden session WebView without adding the visible recording HUD to it. */
    internal fun attachOwnedSessionWebView(webView: WebView) {
        previousWebViewBeforeOwnedSession = currentWebView
        ownedSessionWebView = webView
        currentWebView = WeakReference(webView)
        try {
            webView.addJavascriptInterface(
                AutomationBridge(
                    tabId = null,
                    onFieldsDetectedCallback = { json, tabId -> onFieldsDetected(json, tabId) },
                    onPageScannedCallback = { _, _ -> },
                    onFillCompletedCallback = { _, _ -> },
                    onStepSettledCallback = { _, _ -> },
                    onElementRecordedCallback = { _, _ -> },
                ),
                "AutomationBridge",
            )
            webView.addJavascriptInterface(asyncBridge, ASYNC_BRIDGE_NAME)
        } catch (e: Exception) {
            Log.e(TAG, "attachOwnedSessionWebView bridge failed: ${e.message}")
        }
    }

    internal fun detachOwnedSessionWebView(webView: WebView?) {
        if (webView != null && currentWebView?.get() === webView) {
            currentWebView = previousWebViewBeforeOwnedSession?.takeIf { it.get() != null }
        }
        previousWebViewBeforeOwnedSession = null
        ownedSessionWebView = null
    }

    private fun updateProgress(done: Int, total: Int) {
        _completedCount.postValue(done)
        _totalTargetCount.postValue(total)
        hudCompleted = done
        hudTotal = total
        onOwnedSessionProgressChanged?.invoke(done, total)
    }

    private fun checkRecorderHealth(webView: WebView) {
        if (hudMode != HudMode.Recording) return
        webView.evaluateJavascript("try { window.__automationRecorderHealth(); } catch(e) { 'error: ' + e.message; }") { res ->
            Log.d(TAG, "Health Check: $res (Kotlin paused=$hudRecordingPaused)")
        }
    }

    fun attachWebView(webView: WebView, tabId: String? = null) {
        Log.d(TAG, "attachWebView tabId=$tabId")
        if (ownedSessionWebView == null) currentWebView = WeakReference(webView)
        knownWebViews.removeAll { it.get() == null || it.get() === webView }
        knownWebViews.add(WeakReference(webView))
        if (tabId != null) { activeTabId = tabId; webViewByTab[tabId] = WeakReference(webView) }

        try {
            val bridge = AutomationBridge(
                tabId = tabId,
                onFieldsDetectedCallback = { json, tid -> onFieldsDetected(json, tid) },
                onPageScannedCallback = { _, _ -> },
                onFillCompletedCallback = { _, _ -> },
                onStepSettledCallback = { _, _ -> },
                onElementRecordedCallback = { json, tid -> onRecorderElementCaptured(json, tid) },
            )
            webView.addJavascriptInterface(bridge, "AutomationBridge")
            webView.addJavascriptInterface(asyncBridge, ASYNC_BRIDGE_NAME)
        } catch (e: Exception) {
            Log.e(TAG, "attachBridge failed: ${e.message}")
        }

        if (ownedSessionWebView == null) mountHudOverlayIfNeeded(webView)

        val config = if (ownedSessionWebView == null) pendingBrowserConfig else null
        if (config != null) {
            pendingBrowserConfig = null
            Log.d(TAG, "attachWebView: consuming pendingBrowserConfig (script=${config.script?.name})")
            startAutomation(config, navigateFirstCycle = false)
        } else if (hudMode == HudMode.Recording) {
            webView.postDelayed({
                loadRecorder()?.let { js ->
                    webView.evaluateJavascript(js) { Log.d(TAG, "Recorder re-injected after attachWebView") }
                    val pauseJs = if (hudRecordingPaused) "try{ window.__automationRecorderPause(); }catch(_){}" else "try{ window.__automationRecorderResume(); }catch(_){}"
                    webView.evaluateJavascript(pauseJs, null)
                    checkRecorderHealth(webView)
                }
            }, 200)
        } else if (hudMode != HudMode.Recording && hudMode != HudMode.Running) {
            webView.evaluateJavascript("try { window.__automationRecorderStop(); } catch(_) {}", null)
        }
    }

    fun detachWebView() {
        Log.d(TAG, "detachWebView")
        if (ownedSessionWebView == null) currentWebView = null
        _detectedFieldCount.postValue(0)
    }

    fun onPageFinished(webView: WebView) {
        // the page that just finished loading in a visible WebView is the one the person is using
        if (ownedSessionWebView == null && currentWebView?.get() !== webView && isReallyVisible(webView)) currentWebView = WeakReference(webView)
        if (hudMode == HudMode.Recording && hudRecordingPhase == RecordingPhase.Capturing) {
            loadRecorder()?.let { js ->
                webView.evaluateJavascript(js) { Log.d(TAG, "Recorder injected onPageFinished") }
                val pauseJs = if (hudRecordingPaused) "try{ window.__automationRecorderPause(); }catch(_){}" else "try{ window.__automationRecorderResume(); }catch(_){}"
                webView.evaluateJavascript(pauseJs, null)
                checkRecorderHealth(webView)
            }
        }
    }

    fun injectScanner() {
        val webView = currentWebView?.get() ?: return
        val js = scannerJs ?: loadScanner() ?: return
        webView.evaluateJavascript(js) {
            webView.evaluateJavascript("try { if (window.__automationScan) window.__automationScan(); } catch(_) {}", null)
        }
    }

    private fun loadScanner(): String? = try {
        appContext?.assets?.open("automation/automation_scanner.js")?.bufferedReader()?.use { it.readText() }?.also { scannerJs = it }
    } catch (e: Exception) { null }

    fun onFieldsDetected(json: String, tabId: String?) {
        try {
            if (json.contains("\"debug\"")) return
            val arr = JSONArray(json)
            currentFieldsJson = arr
            _detectedFieldCount.postValue(arr.length())
        } catch (e: Exception) { _detectedFieldCount.postValue(0) }
    }

    fun openScriptList() {
        val host = visibleWebView()?.url?.let { AutomationScriptRepository.hostOfUrl(it) } ?: ""
        hudAvailableScripts = AutomationScriptRepository.scriptsForHost(host)
        hudMode = HudMode.ScriptList
    }

    fun openRunSetup(script: AutomationScript) {
        hudSelectedScript = script
        hudSelectedGroups = script.groupNames
        hudSelectedDefaultGroup = script.defaultGroupName
        hudRunRepeatCount = 1
        hudMode = HudMode.RunSetup
    }

    fun updateRunGroups(groups: List<String>) { hudSelectedGroups = groups }
    fun updateRunDefaultGroup(group: String) { hudSelectedDefaultGroup = group }
    fun updateRunRepeat(count: Int) { hudRunRepeatCount = count.coerceIn(1, 999) }

    fun launchScriptFromList(script: AutomationScript, context: Context, repeatCount: Int = 1) {
        Log.d(TAG, "launchScriptFromList: ${script.name}, groups=${script.groupNames}")
        if (script.groupNames.isEmpty()) {
            Toast.makeText(context, "Script has no data assigned. Edit script first.", Toast.LENGTH_LONG).show()
            return
        }

        VaultRepository.init(context)

        val config = AutomationConfig(
            targetUrl = script.url,
            groupNames = script.groupNames,
            defaultGroupName = script.defaultGroupName.takeIf { it.isNotBlank() },
            mode = "series",
            targetRepeatCount = repeatCount.coerceIn(1, 999),
            humanize = script.humanize,
            script = script,
        )

        queueAutomationInBrowserTab(config)

        val browserIntent = Intent(context, com.onyx.browser.MainActivity::class.java).apply {
            data = android.net.Uri.parse(script.url)
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        context.startActivity(browserIntent)

        scope.launch {
            delay(2000)
            val cfg = pendingBrowserConfig ?: return@launch
            if (currentWebView?.get() != null) {
                pendingBrowserConfig = null
                startAutomation(cfg, navigateFirstCycle = false)
            }
        }
    }

    fun openScriptEditor(script: AutomationScript) {
        hudEditingScript = script
        hudMode = HudMode.EditScript
    }

    fun addStepToEditingScript(step: RecordedStep) {
        val current = hudEditingScript ?: return
        val newStep = step.copy(sequenceIndex = current.steps.size + 1)
        hudEditingScript = current.copy(steps = current.steps + newStep)
    }

    fun removeStepFromEditingScript(id: String) {
        val current = hudEditingScript ?: return
        val updatedSteps = current.steps.filterNot { it.id == id }.mapIndexed { i, s -> s.copy(sequenceIndex = i + 1) }
        hudEditingScript = current.copy(steps = updatedSteps)
    }

    fun moveStepTo(id: String, newIndex: Int) {
        val current = hudEditingScript ?: return
        val steps = current.steps.toMutableList()
        val idx = steps.indexOfFirst { it.id == id }
        if (idx == -1 || idx == newIndex) return
        if (newIndex !in steps.indices) return

        val step = steps.removeAt(idx)
        steps.add(newIndex, step)

        val reindexed = steps.mapIndexed { i, s -> s.copy(sequenceIndex = i + 1) }
        hudEditingScript = current.copy(steps = reindexed)
    }

    fun updateWaitStep(id: String, newWaitMs: Long) {
        val current = hudEditingScript ?: return
        val cappedMs = newWaitMs.coerceIn(0L, MAX_WAIT_MS)
        val steps = current.steps.map {
            if (it.id == id) it.copy(waitMs = cappedMs, displayLabel = "Wait ${cappedMs / 1000}s") else it
        }
        hudEditingScript = current.copy(steps = steps)
    }

    fun saveEditingScript() {
        val current = hudEditingScript ?: return
        AutomationScriptRepository.saveScript(current)
        Toast.makeText(appContext, "Script saved", Toast.LENGTH_SHORT).show()
        hudEditingScript = null
        openScriptList()
    }

    fun startSelectedScriptRun() {
        val script = hudSelectedScript ?: return
        if (hudSelectedGroups.isEmpty()) {
            Toast.makeText(appContext, "Select a recurring data group first", Toast.LENGTH_SHORT).show()
            return
        }
        val config = AutomationConfig(
            targetUrl = script.url,
            groupNames = hudSelectedGroups,
            defaultGroupName = hudSelectedDefaultGroup.takeIf { it.isNotBlank() },
            mode = "series",
            targetRepeatCount = hudRunRepeatCount,
            humanize = script.humanize,
            script = script,
        )
        hudMode = HudMode.Running
        hudVisible = true
        currentConfig = config
        hudGroupName = config.groupNames.joinToString(", ")
        updateProgress(0, config.targetRepeatCount)
        updateState(AutomationState.NAVIGATING)
        _captchaState.postValue(false)
        _dataExhaustedState.postValue(false)

        automationJob?.cancel()
        automationJob = scope.launch { runScriptExecution(script, config, navigateFirstCycle = true) }
    }

    fun pauseAutomation() {
        automationJob?.cancel()
        updateState(AutomationState.PAUSED)
        updateStatus("Automation paused.")
        currentWebView?.get()?.evaluateJavascript("try { window.__automation_active = false; } catch(_) {}", null)
    }

    fun resumeAutomation() {
        val script = hudSelectedScript ?: return
        val config = currentConfig ?: return
        updateState(AutomationState.NAVIGATING)
        automationJob?.cancel()
        currentWebView?.get()?.evaluateJavascript("try { window.__automation_active = true; } catch(_) {}", null)
        automationJob = scope.launch {
            if (config.script != null) runScriptExecution(config.script, config, navigateFirstCycle = false)
            else runAutomationLoop(config, navigateFirstCycle = false)
        }
    }

    fun stopAutomation() {
        Log.d(TAG, "stopAutomation")
        automationJob?.cancel()
        removeExecutorScript()
        fireDialogContinuation?.cancel()
        fireDialogContinuation = null
        currentConfig = null
        pendingBrowserConfig = null
        currentProfile = null
        _captchaState.postValue(false)
        _dataExhaustedState.postValue(false)
        updateState(AutomationState.IDLE)
        updateStatus("")
        hudMode = HudMode.Hidden
        hudVisible = false
        currentWebView?.get()?.evaluateJavascript("try { window.__automation_active = false; } catch(_) {}", null)
    }

    fun continueAfterCaptchaResolution() {
        _captchaState.postValue(false)
        resumeAutomation()
    }

    fun handleDataExhaustedChoice(choice: String) {
        val script = hudSelectedScript ?: return
        val config = currentConfig ?: return
        _dataExhaustedState.postValue(false)
        if (choice == "repeat_same") {
            config.groupNames.forEach { VaultRepository.resetUsed(it) }
            updateState(AutomationState.NAVIGATING)
            automationJob?.cancel()
            currentWebView?.get()?.evaluateJavascript("try { window.__automation_active = true; } catch(_) {}", null)
            automationJob = scope.launch {
                if (config.script != null) runScriptExecution(config.script, config, navigateFirstCycle = false)
                else runAutomationLoop(config, navigateFirstCycle = false)
            }
        } else {
            stopAutomation()
            onDataExhaustedAction?.invoke(config.groupNames.firstOrNull() ?: "")
            appContext?.let { ctx ->
                val intent = Intent(ctx, AutomationActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                ctx.startActivity(intent)
            }
        }
    }

    /** [slot] is the data pool of this field: "dob" for the first date of birth on a page, "dob2" for the second... */
    private fun resolveFieldValue(step: RecordedStep, recurringProfile: ActiveAutomationProfile, defaultProfile: ActiveAutomationProfile?, slot: String = ""): String {
        if (step.customValue.isNotBlank()) return step.customValue
        // terms / newsletter / consent boxes carry no data: the step just ticks them
        if (VaultRepository.splitOrdinal(step.fieldType.lowercase()).first.endsWith("checkbox")) return "true"
        // a drop-down with no data type: the option that was picked while recording (a pool named like the field wins)
        if (step.fieldType == "choice") {
            if (step.dataKey.isNotBlank()) {
                val fromData = recurringProfile.fieldByName(step.dataKey) ?: defaultProfile?.fieldByName(step.dataKey)
                if (!fromData.isNullOrBlank()) return fromData
                return step.buttonLabel   // no such data field in the group: fall back to the recorded option
            }
            val byName = recurringProfile.fieldByName(step.name) ?: defaultProfile?.fieldByName(step.name)
            return byName ?: step.buttonLabel
        }
        val looksLike = slot.ifBlank { VaultRepository.slotKey(step.fieldType) }
        val occurrence = 0
        val isDynamic = DYNAMIC_FIELDS.contains(VaultRepository.splitOrdinal(looksLike).first)
        val primary = if (isDynamic) recurringProfile else defaultProfile
        val fallback = if (isDynamic) defaultProfile else recurringProfile
        val v1 = primary?.resolveForField(looksLike, step.name, step.tag, occurrence)
        if (!v1.isNullOrBlank()) return v1
        val v2 = fallback?.resolveForField(looksLike, step.name, step.tag, occurrence)
        if (!v2.isNullOrBlank()) return v2
        // No date of birth in My Data and no default chosen: one adult date for the whole run (day / month / year boxes agree)
        if (VaultRepository.splitOrdinal(looksLike).first.startsWith("dob")) return runDob()
        return ""
    }

    private var generatedDob: String? = null
    private fun runDob(): String = generatedDob ?: run {
        val r = java.util.Random()
        val d = "%02d/%02d/%04d".format(1 + r.nextInt(28), 1 + r.nextInt(12), 1978 + r.nextInt(24))
        generatedDob = d; d
    }

    // ------------------------------------------------------------------------------------------------------------
    // Step execution. The fill / click JavaScript now lives in assets/automation/automation_executor.js (window.__ddgExec).
    // Kotlin only builds a small JSON parameter object, so the same code also runs inside iframes.
    // ------------------------------------------------------------------------------------------------------------

    // A step recorded inside an iframe keeps the frame hostname in front of its CSS selector: "@@frame:host@@css".
    private const val FRAME_PREFIX = "@@frame:"
    private const val FRAME_SUFFIX = "@@"

    private fun frameHostOf(step: RecordedStep): String? {
        val s = step.cssSelector
        if (!s.startsWith(FRAME_PREFIX)) return null
        val end = s.indexOf(FRAME_SUFFIX, FRAME_PREFIX.length)
        if (end < 0) return null
        return s.substring(FRAME_PREFIX.length, end).takeIf { it.isNotBlank() }
    }

    private fun plainCss(step: RecordedStep): String {
        val s = step.cssSelector
        if (!s.startsWith(FRAME_PREFIX)) return s
        val end = s.indexOf(FRAME_SUFFIX, FRAME_PREFIX.length)
        return if (end < 0) s else s.substring(end + FRAME_SUFFIX.length)
    }

    private fun fillParams(step: RecordedStep, value: String, humanize: Boolean, skipOpen: Boolean = false): JSONObject {
        val hints = listOf(step.placeholder, step.ariaLabel, step.displayLabel, step.fieldType)
            .map { it.trim() }.filter { it.isNotBlank() }.distinct()
        return JSONObject().apply {
            put("id", step.domId)
            put("name", step.name)
            put("css", plainCss(step))
            put("xpath", step.xpath)
            put("hints", JSONArray(hints))
            put("wanted", value)
            put("fieldType", step.fieldType.lowercase().replace(Regex("(?<=[a-z])[2-9]$"), ""))   // "dob2" -> "dob"
            put("humanize", humanize)
            put("hudTop", hudPositionTop)
            if (skipOpen) put("skipOpen", true)
        }
    }

    /** Values this run has just entered (newest last): lets a click step find a button that names one of them. */
    private val recentFilled = ArrayList<String>()
    /** values typed this run, per base type ("email" -> [1st, 2nd]): a "confirm ..." box repeats the matching one */
    private val filledByBase = HashMap<String, ArrayList<String>>()
    private val CONFIRM_OF = mapOf("confirmemail" to "email", "confirmphone" to "phone", "confirmpassword" to "password")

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
            put("recent", JSONArray(recentFilled.takeLast(6)))   // what this run just typed or picked: "Use <that country>" buttons
        }
    }

    private fun loadExecutor(): String? = executorJs ?: try {
        appContext?.assets?.open("automation/automation_executor.js")?.bufferedReader()?.use { it.readText() }?.also { executorJs = it }
    } catch (e: Exception) { null }

    /** Registers the executor as a document-start script, so it also exists inside iframes of every page load. */
    private fun installExecutorScript(webView: WebView) {
        val js = loadExecutor() ?: run {
            Log.e(TAG, "automation_executor.js missing from assets/automation/")
            return
        }
        removeExecutorScript()
        try {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                executorScriptHandler = WebViewCompat.addDocumentStartJavaScript(webView, js, setOf("*"))
                Log.d(TAG, "Executor registered as document-start script")
            } else {
                Log.w(TAG, "DOCUMENT_START_SCRIPT not supported; steps inside iframes cannot run")
            }
        } catch (e: Exception) {
            Log.e(TAG, "executor document-start registration failed: ${e.message}")
        }
    }

    private fun removeExecutorScript() {
        try { executorScriptHandler?.remove() } catch (_: Exception) {}
        executorScriptHandler = null
    }

    /** Makes sure window.__ddgExec exists in the top page (a new page load may have wiped it). */
    private suspend fun ensureExecutor(webView: WebView) {
        val state = evaluateJsSuspend(webView, "return window.__ddgExec ? 'ok' : 'missing';", 4_000L)
        if (state.trim('"') == "ok") return
        val js = loadExecutor() ?: run {
            Log.e(TAG, "automation_executor.js missing from assets/automation/")
            return
        }
        withContext(Dispatchers.Main) { webView.evaluateJavascript(js, null) }
        delay(200)
    }

    private suspend fun execStep(webView: WebView, kind: String, params: JSONObject, frameHost: String?): JSONObject {
        ensureExecutor(webView)
        val body = "return await window.__ddgExec.run(${JSONObject.quote(kind)}, $params, ${JSONObject.quote(frameHost ?: "")});"
        val out = safeJsonObject(evaluateJsSuspend(webView, body, 40_000L))
        hideKeyboard(webView)   // a step that focused a text box must never leave the soft keyboard up
        return out
    }

    /**
     * Sends a REAL touch (down + up) to the WebView at a position given in CSS pixels.
     * Pages cannot tell it from a finger, so it works where dispatched JavaScript events are ignored.
     */
    private suspend fun nativeTap(webView: WebView, n: JSONObject): Boolean {
        val density = webView.resources.displayMetrics.density.toDouble()
        val dpr = n.optDouble("dpr", density).takeIf { it > 0.0 } ?: density
        val scale = n.optDouble("vs", 1.0).takeIf { it > 0.0 } ?: 1.0
        val x = ((n.optDouble("x") - n.optDouble("vx", 0.0)) * scale * dpr).toFloat()
        val y = ((n.optDouble("y") - n.optDouble("vy", 0.0)) * scale * dpr).toFloat()
        return withContext(Dispatchers.Main) {
            if (x.isNaN() || y.isNaN() || x < 0f || y < 0f || x > webView.width || y > webView.height) {
                Log.w(TAG, "nativeTap: ($x, $y) is outside the WebView (${webView.width}x${webView.height})")
                false
            } else {
                Log.d(TAG, "nativeTap at ($x, $y) dpr=$dpr scale=$scale")
                val downTime = SystemClock.uptimeMillis()
                val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 0)
                down.source = InputDevice.SOURCE_TOUCHSCREEN
                webView.dispatchTouchEvent(down)
                down.recycle()
                delay(80)
                val up = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x, y, 0)
                up.source = InputDevice.SOURCE_TOUCHSCREEN
                webView.dispatchTouchEvent(up)
                up.recycle()
                hideKeyboard(webView)
                true
            }
        }
    }

    /** A real tap on a text box makes the soft keyboard pop up; while a script runs the keyboard must stay down. */
    private fun hideKeyboard(webView: WebView) {
        try {
            val imm = webView.context.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
            imm?.hideSoftInputFromWindow(webView.windowToken, 0)
            webView.postDelayed({ try { imm?.hideSoftInputFromWindow(webView.windowToken, 0) } catch (_: Exception) {} }, 250)
        } catch (_: Exception) {}
    }

    /** A slow real drag (no fling) from (x, y) to (x, y2), CSS pixels: moves a wheel picker exactly that far. */
    private suspend fun nativeSwipe(webView: WebView, n: JSONObject): Boolean {
        val density = webView.resources.displayMetrics.density.toDouble()
        val dpr = n.optDouble("dpr", density).takeIf { it > 0.0 } ?: density
        val scale = n.optDouble("vs", 1.0).takeIf { it > 0.0 } ?: 1.0
        val x = ((n.optDouble("x") - n.optDouble("vx", 0.0)) * scale * dpr).toFloat()
        val y1 = ((n.optDouble("y") - n.optDouble("vy", 0.0)) * scale * dpr).toFloat()
        val y2 = ((n.optDouble("y2") - n.optDouble("vy", 0.0)) * scale * dpr).toFloat()
        return withContext(Dispatchers.Main) {
            if (x.isNaN() || y1.isNaN() || y2.isNaN() || x < 0f || y1 < 0f || y2 < 0f || x > webView.width || y1 > webView.height || y2 > webView.height) {
                Log.w(TAG, "nativeSwipe: ($x, $y1 -> $y2) is outside the WebView (${webView.width}x${webView.height})")
                false
            } else {
                val downTime = SystemClock.uptimeMillis()
                val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, y1, 0)
                down.source = InputDevice.SOURCE_TOUCHSCREEN
                webView.dispatchTouchEvent(down); down.recycle()
                val steps = 12
                for (i in 1..steps) {
                    delay(22)
                    val yy = y1 + (y2 - y1) * i / steps
                    val mv = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, x, yy, 0)
                    mv.source = InputDevice.SOURCE_TOUCHSCREEN
                    webView.dispatchTouchEvent(mv); mv.recycle()
                }
                delay(200)   // hold still before lifting: no fling
                val up = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x, y2, 0)
                up.source = InputDevice.SOURCE_TOUCHSCREEN
                webView.dispatchTouchEvent(up); up.recycle()
                true
            }
        }
    }

    private val PICKER_BASES = setOf("country", "countrycode", "currency", "state", "choice", "dob", "dobyear", "dobmonth", "dobday")

    /** Looks at the text boxes typed earlier this pass; one that the page emptied meanwhile gets its value again. */
    private suspend fun refillWiped(webView: WebView, steps: List<RecordedStep>, typed: List<Pair<Int, String>>, humanize: Boolean) {
        delay(450)
        for ((i, v) in typed.takeLast(3)) {
            val ps = steps.getOrNull(i) ?: continue
            val cur = execStep(webView, "peek", fillParams(ps, v, false), frameHostOf(ps))
            if (cur.optBoolean("ok", false) && cur.optString("value").isBlank()) {
                Log.d(TAG, "step ${i + 1} (${ps.displayLabel}) was emptied by the page, typing it again")
                runFieldStep(webView, ps, v, humanize)
            }
        }
    }

    /** Types into whatever text field has the focus (after a real tap), the way a keyboard would: used for fields the page cannot reach. */
    private suspend fun nativeType(webView: WebView, text: String): Boolean = withContext(kotlinx.coroutines.Dispatchers.Main) {
        try {
            webView.requestFocus()
            val ic = webView.onCreateInputConnection(android.view.inputmethod.EditorInfo()) ?: return@withContext false
            ic.commitText(text, 1)
            hideKeyboard(webView)
            true
        } catch (e: Exception) {
            Log.w(TAG, "nativeType failed: ${e.message}")
            false
        }
    }

    private suspend fun runFieldStep(webView: WebView, step: RecordedStep, value: String, humanize: Boolean): JSONObject {
        val host = frameHostOf(step)
        var verifyHost = host
        var res = execStep(webView, "fill", fillParams(step, value, humanize), host)

        // 0) A field behind a closed shadow root: page script cannot reach it. Tap its recorded position for real, then type the text natively.
        if (!res.optBoolean("ok", false) && res.optString("stage") == "typeat") {
            val spot = res.optJSONObject("native")
            if (spot != null && nativeTap(webView, spot)) {
                delay(500)
                res = if (nativeType(webView, value)) JSONObject().put("ok", true).put("via", "typed at the recorded position")
                else JSONObject().put("ok", false).put("err", "tapped the field at its recorded position but nothing took the text (no field got the focus)")
            } else {
                res = JSONObject().put("ok", false).put("err", "could not tap the field at its recorded position")
            }
            return res
        }

        // 1) The trigger of a custom list ignored dispatched clicks (the list never opened): tap it for real, then pick.
        if (!res.optBoolean("ok", false) && res.optString("stage") == "open") {
            val trigger = res.optJSONObject("native")
            if (trigger != null && nativeTap(webView, trigger)) {
                delay(700)
                res = execStep(webView, "fill", fillParams(step, value, humanize, skipOpen = true), host)
                if (!res.optBoolean("ok", false) && res.optJSONObject("native") == null && host != null) {
                    // The list may be drawn outside the frame that holds its trigger: look for it in the top page.
                    val top = execStep(webView, "pick", fillParams(step, value, humanize), "")
                    if (top.optBoolean("ok", false) || top.optJSONObject("native") != null) { res = top; verifyHost = null }
                }
            } else {
                res = JSONObject().put("ok", false).put("err", "could not tap the list opener on screen. " + res.optString("err"))
            }
        }

        // 1b) A wheel picker (day / month / year columns) that ignores dispatched clicks: real taps and drags move it,
        //     the page script re-reads the wheel after every move and says what to do next.
        var wheelRounds = 0
        while (!res.optBoolean("ok", false) && res.optString("stage") == "wheel" && wheelRounds < 45) {
            wheelRounds++
            val sw = res.optJSONObject("swipe")
            val tap = res.optJSONObject("native")
            val acted = when {
                sw != null -> nativeSwipe(webView, sw)
                tap != null -> nativeTap(webView, tap)
                else -> false
            }
            if (!acted) break
            delay(150)   // the page script waits for the wheel to settle itself
            res = execStep(webView, "fill", fillParams(step, value, humanize), host)
        }

        // 1c) A long list (country codes) that will not scroll from script: real drags up the list, one page at a time
        var scrollRounds = 0
        while (!res.optBoolean("ok", false) && res.optString("stage") == "scroll" && scrollRounds < 40) {
            scrollRounds++
            val sw = res.optJSONObject("swipe") ?: break
            if (!nativeSwipe(webView, sw)) break
            delay(500)
            res = execStep(webView, "fill", fillParams(step, value, humanize, skipOpen = true), host)
            if (!res.optBoolean("ok", false) && res.optString("stage") != "scroll" && res.optJSONObject("native") == null && host != null) {
                val top = execStep(webView, "pick", fillParams(step, value, humanize), "")
                if (top.optBoolean("ok", false) || top.optJSONObject("native") != null || top.optString("stage") == "scroll") { res = top; verifyHost = null }
            }
        }

        // 2) The page ignored dispatched clicks on the option: tap it for real, then check that the field changed.
        val nativeInfo = res.optJSONObject("native")
        if (!res.optBoolean("ok", false) && nativeInfo != null && res.optString("stage") != "open" && res.optString("stage") != "wheel" && res.optString("stage") != "scroll") {
            if (nativeTap(webView, nativeInfo)) {
                delay(500)
                val verdict = execStep(webView, "verify", JSONObject(), verifyHost)
                // the tap made the page navigate (a menu item): its state is gone with the old document, the click itself succeeded
                res = if (verdict.optBoolean("ok", false)) verdict
                else if (verdict.optString("err") == "nothing to verify") JSONObject().put("ok", true).put("via", "page changed")
                else JSONObject().put("ok", false).put("err", verdict.optString("err").ifBlank { res.optString("err") })
            } else {
                res = JSONObject().put("ok", false).put("err", "option is outside the visible screen, could not tap it. " + res.optString("err"))
            }
        }
        return res
    }

    // ---- temporary e-mail (script toggle "Temporary e-mail (Mail.tm)"): the client and the OTP reader existed, but nothing ever called them ----
    private var testMail: EmailVerificationHandler? = null

    private fun closeTestMail() {
        val old = testMail ?: return
        testMail = null
        CoroutineScope(Dispatchers.IO).launch { try { old.close() } catch (_: Exception) {} }
    }

    /** A new disposable inbox for this run cycle, only when the script asks for it and actually has an e-mail or code box. */
    private suspend fun openTestMail(script: AutomationScript) {
        closeTestMail()
        if (!script.tempEmail) return
        val wanted = script.steps.any {
            val b = VaultRepository.splitOrdinal(it.fieldType).first.lowercase()
            it.kind == StepKind.Field && (b == "otp" || b.startsWith("email"))
        }
        if (!wanted) return
        updateStatus("Creating a temporary e-mail inbox...")
        val handler = EmailVerificationHandler(MailTmProvider(), VerificationDomainAllowlist(emptyList()), { Log.d(TAG, it) })
        try {
            val address = handler.createInbox()
            testMail = handler
            updateStatus("Temporary e-mail: $address")
        } catch (e: Exception) {
            Log.w(TAG, "temporary e-mail failed: ${e.message}")
            updateStatus("Temporary e-mail could not be created: ${e.message}")
        }
    }

    /** The inbox address for an e-mail box, the received code for an "otp" box; null = not a mail field (use the data). */
    private suspend fun testMailValue(step: RecordedStep, base: String): String? {
        val mail = testMail ?: return null
        if (step.customValue.isNotBlank()) return null
        val b = base.lowercase()
        if (b.startsWith("email")) return mail.address
        if (b != "otp") return null
        updateStatus("Waiting for the code in ${mail.address}...")
        return try {
            when (val found = mail.extractOtp(mail.awaitMessage(90_000L))) {
                is OtpResult.Found -> found.code
                else -> { updateStatus("A message arrived, but no single code could be read from it"); "" }
            }
        } catch (e: Exception) {
            updateStatus("No code: ${e.message}")
            ""
        }
    }

    private suspend fun runScriptExecution(
        script: AutomationScript,
        config: AutomationConfig,
        navigateFirstCycle: Boolean = true,
    ) {
        val webView = currentWebView?.get() ?: run {
            Log.e(TAG, "runScriptExecution: webView is null")
            return
        }
        var completed = hudCompleted
        var isFirst = true
        // Steps recorded inside an iframe need the executor inside that frame: register it, then reload once.
        val needsFrames = script.steps.any { frameHostOf(it) != null }
        installExecutorScript(webView)
        Log.d(TAG, "runScriptExecution: script=${script.name}, steps=${script.steps.size}, target=${config.targetRepeatCount}, navigateFirstCycle=$navigateFirstCycle")

        while (completed < config.targetRepeatCount && scope.isActive) {
            recentFilled.clear()
            filledByBase.clear()
            generatedDob = null
            // fields of the same type on one page (two dates of birth...) each need their own value
            // The 2nd one gets its own data pool: "dob", "dob2", "dob3"...
            val needs = mutableMapOf<String, Int>()
            val slotOf = Array(script.steps.size) { "" }
            val seenOfType = mutableMapOf<String, Int>()
            for ((i, st) in script.steps.withIndex()) {
                if (st.kind != StepKind.Field || st.customValue.isNotBlank()) continue
                val (base, explicit) = VaultRepository.splitOrdinal(st.fieldType)
                if (base.endsWith("checkbox") || base == "choice") continue   // carry no stored data
                val ord = if (explicit > 1) explicit else (seenOfType[base] ?: 0) + 1
                if (explicit <= 1) seenOfType[base] = ord
                val slot = if (ord > 1) base + ord else base
                slotOf[i] = slot
                // day / month / year selects of one date all draw from ONE entry of the "dob" (2nd date: "dob2") pool
                val pool = if (base == "dobyear" || base == "dobmonth" || base == "dobday") "dob" + (if (ord > 1) ord.toString() else "") else slot
                if (!CONFIRM_OF.containsKey(base)) needs[pool] = 1   // a confirm box repeats its e-mail / phone / password: no data of its own
            }
            val firstProfile = VaultRepository.acquireMergedProfile(config.groupNames, config.mode, needs)
            if (firstProfile == null) {
                updateStatus("All selected recurring groups are empty or used.")
                _dataExhaustedState.postValue(true)
                updateState(AutomationState.WAITING_DATA_EXHAUSTED)
                return
            }

            var activeProfile: ActiveAutomationProfile = firstProfile

            val defaultProfile = if (!config.defaultGroupName.isNullOrBlank() && !config.groupNames.contains(config.defaultGroupName)) {
                VaultRepository.acquireMergedProfile(listOf(config.defaultGroupName), "default", needs)
            } else activeProfile

            updateState(AutomationState.NAVIGATING)
            updateStatus("Loading ${script.url}...")
            markDoc(webView)
            val loadedNew = ensureOnUrl(webView, script.url, forceReload = !isFirst || navigateFirstCycle || needsFrames)
            isFirst = false
            if (loadedNew) {
                // wait until the NEW document has replaced the old one before judging "ready"
                var w = 0L
                while (w < 6000L && docAlive(webView)) { delay(200); w += 200 }
            }
            updateStatus("Waiting for the page to finish loading...")
            waitForPageReady(webView)
            ensureExecutor(webView)
            markDoc(webView)

            openTestMail(script)

            var lastError = ""
            var stepIdx = 0
            var segmentStart = 0       // first step since the last navigation: replayed if the page reloads under us
            var reloadRecoveries = 0
            val typedText = ArrayList<Pair<Int, String>>()   // text boxes typed this pass (a country pick may wipe them)
            val loopPass = HashMap<String, Int>()   // loop step id -> passes of its block already done this cycle
            var loopJumpTo = -1

            while (stepIdx < script.steps.size) {
                loopJumpTo = -1
                val step = script.steps[stepIdx]
                if (!scope.isActive) {
                    Log.d(TAG, "runScriptExecution: scope cancelled at step $stepIdx")
                    return
                }
                if (step.kind == StepKind.Field || step.kind == StepKind.ClickNext) {
                    if (!docAlive(webView)) {
                        // the page reloaded / navigated by itself: whatever was typed into the old page is gone
                        updateStatus("Page reloaded, waiting for it...")
                        waitForPageReady(webView)
                        ensureExecutor(webView)
                        markDoc(webView)
                        if (stepIdx > segmentStart && reloadRecoveries < 3) {
                            reloadRecoveries++
                            Log.w(TAG, "Page reloaded mid-run: redoing steps ${segmentStart + 1}..$stepIdx (attempt $reloadRecoveries)")
                            stepIdx = segmentStart
                            continue
                        }
                    } else {
                        // cheap guard: loaded and not changing right now
                        waitForPageReady(webView, quietMs = 350L, maxMs = 8_000L, checkBusy = false)
                    }
                }
                Log.d(TAG, "runScriptExecution: step ${stepIdx + 1}/${script.steps.size} kind=${step.kind} label=${step.displayLabel}")
                lastError = ""

                val stepOk: Boolean = when (step.kind) {
                    StepKind.Field -> {
                        updateState(AutomationState.FILLING)
                        // "Confirm email" types the SAME e-mail as its e-mail box (1st confirm <- 1st e-mail, 2nd confirm <- 2nd e-mail), like confirm password
                        val (stBase, stOrd) = VaultRepository.splitOrdinal(slotOf[stepIdx].ifBlank { step.fieldType })
                        val mirrored = if (step.customValue.isBlank()) CONFIRM_OF[stBase]?.let { src ->
                            filledByBase[src]?.let { l -> l.getOrNull(stOrd - 1) ?: l.lastOrNull() }
                        } else null
                        val fromMail = testMailValue(step, stBase)
                        val valToFill = fromMail ?: mirrored ?: resolveFieldValue(step, activeProfile, defaultProfile, slotOf[stepIdx])
                        updateStatus("Filling ${step.displayLabel}" + (if (slotOf[stepIdx].isNotBlank()) " [${slotOf[stepIdx]}]" else "") + "...")
                        Log.d(TAG, "field step ${stepIdx + 1}: type=${step.fieldType} slot=${slotOf[stepIdx]} value=$valToFill")
                        if (config.humanize) delay(Random.nextLong(500, 3000))

                        val res = runFieldStep(webView, step, valToFill, config.humanize)
                        val ok = res.optBoolean("ok", false)
                        if (!ok) {
                            lastError = res.optString("err").ifBlank { "no result from page (timeout)" }
                            Log.e(TAG, "Field step failed: $lastError")
                        } else if (valToFill.isNotBlank()) {
                            if ((step.tag.equals("input", true) || step.tag.equals("textarea", true)) &&
                                VaultRepository.splitOrdinal(step.fieldType).first !in PICKER_BASES) typedText.add(stepIdx to valToFill)
                            recentFilled.add(valToFill)
                            filledByBase.getOrPut(VaultRepository.splitOrdinal(step.fieldType).first) { ArrayList() }.add(valToFill)
                        }
                        // Old recordings hold a bogus "Country 2" taken from a row of the list that "Country" had just opened: that
                        // row is gone after the pick, so a missing second field of the same kind right after the first is skipped.
                        val dupOfPrevious = !ok && res.optString("err").contains("field not found") && stepIdx > 0 &&
                            script.steps[stepIdx - 1].kind == StepKind.Field &&
                            VaultRepository.splitOrdinal(step.fieldType).let { (b, e) -> e >= 2 && b == VaultRepository.splitOrdinal(script.steps[stepIdx - 1].fieldType).first }
                        if (dupOfPrevious) {
                            Log.w(TAG, "Step ${stepIdx + 1} (${step.fieldType}) not on the page: duplicate of the previous pick, skipped")
                            lastError = ""
                        }
                        // choosing a country code often clears the phone box next to it (Binance): type it again
                        if (ok && VaultRepository.splitOrdinal(step.fieldType).first in PICKER_BASES && typedText.isNotEmpty()) {
                            refillWiped(webView, script.steps, typedText, config.humanize)
                        }
                        ok || dupOfPrevious
                    }

                    StepKind.Wait -> {
                        val safeWait = step.waitMs.coerceIn(0L, MAX_WAIT_MS)
                        updateStatus("Waiting ${safeWait / 1000}s...")
                        delay(safeWait)
                        true
                    }

                    StepKind.DeleteCookies -> {
                        updateState(AutomationState.CLEARING_DATA)
                        updateStatus("Deleting site data...")
                        if (onShowFireDialog != null) {
                            try {
                                suspendCancellableCoroutine<Unit> { cont ->
                                    fireDialogContinuation = cont
                                    onShowFireDialog?.invoke(step.fieldType)
                                }
                            } catch (e: Exception) { Log.e(TAG, "Fire dialog failed: ${e.message}") }
                        }
                        try {
                            // "delete_all" (old scripts) now means the same: wipe THIS site, never every site
                            clearTabData(webView)
                        } catch (e: Exception) { Log.e(TAG, "Clear data failed: ${e.message}") }
                        delay(500)
                        true
                    }

                    StepKind.LoopStart -> {
                        loopPass[step.id] = 1
                        true
                    }

                    StepKind.LoopEnd -> {
                        // matching Start Loop = nearest earlier unmatched one
                        var depth = 0
                        var startIdx = -1
                        for (k in stepIdx - 1 downTo 0) {
                            val kk = script.steps[k].kind
                            if (kk == StepKind.LoopEnd) depth++
                            else if (kk == StepKind.LoopStart) { if (depth == 0) { startIdx = k; break } else depth-- }
                        }
                        if (startIdx >= 0) {
                            val start = script.steps[startIdx]
                            val total = start.loopTimes.coerceIn(1, 999)
                            val done = loopPass[start.id] ?: 1
                            if (done < total) {
                                loopPass[start.id] = done + 1
                                updateStatus("Loop: round ${done + 1} of $total")
                                // every round takes the NEXT entry of each data pool used inside the loop (e-mail 1, then e-mail 2, ...)
                                val pools = mutableSetOf<String>()
                                val bases = mutableSetOf<String>()
                                for (k in startIdx + 1 until stepIdx) {
                                    val st = script.steps[k]
                                    if (st.kind != StepKind.Field) continue
                                    val base = VaultRepository.splitOrdinal(st.fieldType).first
                                    bases.add(base)
                                    if (st.fieldType == "choice" && st.dataKey.isNotBlank()) { pools.add(VaultRepository.normalizeFieldKey(st.dataKey)); continue }
                                    if (st.customValue.isNotBlank() || slotOf[k].isBlank() || CONFIRM_OF.containsKey(base) || base.endsWith("checkbox")) continue
                                    if (!DYNAMIC_FIELDS.contains(base)) continue
                                    val ordN = VaultRepository.splitOrdinal(slotOf[k]).second
                                    pools.add(if (base == "dobyear" || base == "dobmonth" || base == "dobday") "dob" + (if (ordN > 1) ordN.toString() else "") else slotOf[k])
                                }
                                for (b in bases) filledByBase.remove(b)
                                if (pools.isNotEmpty()) {
                                    VaultRepository.markProfileUsed(activeProfile)
                                    val loopGroups = config.groupNames.filter { gn ->
                                        VaultRepository.getGroup(gn)?.let { g -> g.entries.any { !it.used && it.value.isNotBlank() && VaultRepository.effectiveType(it, g.name) in pools } } == true
                                    }
                                    val next = if (loopGroups.isEmpty()) null else VaultRepository.acquireMergedProfile(loopGroups, config.mode, pools.associateWith { 1 })
                                    if (next == null) {
                                        updateStatus("Loop stopped: not enough data for round ${done + 1}.")
                                        _dataExhaustedState.postValue(true)
                                        updateState(AutomationState.WAITING_DATA_EXHAUSTED)
                                        return
                                    }
                                    activeProfile = ActiveAutomationProfile(next.consumed, activeProfile.fields + next.fields, activeProfile.lists + next.lists)
                                }
                                loopJumpTo = startIdx + 1
                            } else {
                                loopPass.remove(start.id)
                            }
                        }
                        true
                    }

                    StepKind.Loop -> {
                        val from = script.steps.indexOfFirst { it.id == step.loopFromId }
                        val to = script.steps.indexOfFirst { it.id == step.loopToId }
                        val total = step.loopTimes.coerceIn(1, 999)
                        val done = loopPass[step.id] ?: 1
                        if (from in 0..to && to < stepIdx && done < total) {
                            loopPass[step.id] = done + 1
                            updateStatus("Loop: pass ${done + 1} of $total (steps ${from + 1}-${to + 1})")
                            if (step.waitMs > 0) delay(step.waitMs.coerceIn(0L, MAX_WAIT_MS))
                            // an outer loop starting again must restart the loops inside it
                            for (k in from until stepIdx) if (script.steps[k].kind == StepKind.Loop && script.steps[k].id != step.id) loopPass.remove(script.steps[k].id)
                            loopJumpTo = from
                        } else {
                            loopPass.remove(step.id)
                        }
                        true
                    }

                    StepKind.CaptchaWait -> {
                        _captchaState.postValue(true)
                        updateState(AutomationState.WAITING_CAPTCHA_HUMAN)
                        return
                    }

                    StepKind.ClickNext -> {
                        updateState(AutomationState.CLICKING_NEXT)
                        updateStatus("Clicking ${step.displayLabel}...")
                        if (config.humanize) delay(Random.nextLong(500, 3000))

                        val res = execStep(webView, "click", clickParams(step), frameHostOf(step))
                        val ok = res.optBoolean("ok", false)
                        if (ok) {
                            Log.d(TAG, "ClickNext '${step.displayLabel}' succeeded via ${res.optString("via").ifBlank { "unknown" }}")
                            updateStatus("Waiting for page...")
                            if (waitAfterClick(webView)) {
                                markDoc(webView)
                                ensureExecutor(webView)
                                segmentStart = stepIdx + 1
                            } else {
                                // the page did not change: did it ignore the dispatched click? then tap for real
                                val chk = execStep(webView, "clickcheck", JSONObject(), frameHostOf(step))
                                val nat = chk.optJSONObject("native")
                                if (!chk.optBoolean("ok", false) && nat != null) {
                                    Log.d(TAG, "ClickNext '${step.displayLabel}': page ignored the click, tapping for real")
                                    if (nativeTap(webView, nat)) {
                                        delay(400)
                                        if (waitAfterClick(webView)) {
                                            markDoc(webView)
                                            ensureExecutor(webView)
                                            segmentStart = stepIdx + 1
                                        }
                                    }
                                }
                            }
                        } else {
                            lastError = res.optString("err").ifBlank { "no result from page (timeout)" }
                            Log.e(TAG, "ClickNext '${step.displayLabel}' failed: $lastError")
                        }
                        ok
                    }
                }

                if (!stepOk) {
                    val msg = ("Failed at step ${stepIdx + 1}: ${step.displayLabel}" +
                        if (lastError.isNotBlank()) " — $lastError" else "").take(160)
                    Log.e(TAG, "runScriptExecution: $msg")
                    updateStatus(msg)
                    updateState(AutomationState.ERROR)
                    removeExecutorScript()
                    return
                }
                stepIdx = if (loopJumpTo >= 0) loopJumpTo else stepIdx + 1
            }

            VaultRepository.markProfileUsed(activeProfile)
            completed++
            hudCompleted = completed
            updateProgress(completed, config.targetRepeatCount)
            Log.d(TAG, "runScriptExecution: cycle complete $completed / ${config.targetRepeatCount}")
            delay(500)
        }

        closeTestMail()
        updateState(AutomationState.COMPLETED)
        updateStatus("Finished $completed / ${config.targetRepeatCount}")
        removeExecutorScript()
        webView.evaluateJavascript("try { window.__automation_active = false; } catch(_) {}", null)
        onAutomationFinished?.invoke(completed)
    }

    private suspend fun runAutomationLoop(config: AutomationConfig, navigateFirstCycle: Boolean) {
        val webView = currentWebView?.get() ?: return
        val targetUri = if (config.targetUrl.startsWith("http")) config.targetUrl else "https://${config.targetUrl}"
        var isFirst = true
        while (hudCompleted < config.targetRepeatCount && scope.isActive) {
            val activeProfile = VaultRepository.acquireMergedProfile(config.groupNames, config.mode)
            if (activeProfile == null) {
                _dataExhaustedState.postValue(true)
                updateState(AutomationState.WAITING_DATA_EXHAUSTED)
                return
            }
            currentProfile = activeProfile

            val defaultProfile = if (!config.defaultGroupName.isNullOrBlank() && !config.groupNames.contains(config.defaultGroupName)) {
                VaultRepository.acquireMergedProfile(listOf(config.defaultGroupName), "default") ?: activeProfile
            } else {
                activeProfile
            }

            if (config.clearTabBetweenRuns && hudCompleted > 0) {
                updateState(AutomationState.CLEARING_DATA)
                updateStatus("Clearing tab data...")
                clearTabData(webView); delay(500)
            }
            updateState(AutomationState.NAVIGATING)
            if (!isFirst || navigateFirstCycle) {
                updateStatus("Loading ${config.targetUrl}...")
                withContext(Dispatchers.Main) { webView.loadUrl(targetUri) }
                delay(500)
            }
            isFirst = false
            waitForPageReady(webView)
            injectScanner(); delay(800)

            var stepSuccess = false
            var counter = 0
            while (counter < 5 && scope.isActive) {
                counter++
                updateState(AutomationState.SCANNING)
                updateStatus("Scanning form fields (Step $counter)...")
                val scanObj = try { JSONObject(evaluateJsSuspend(webView, "return JSON.stringify(await __automationScan());")) } catch (_: Exception) { JSONObject() }
                val fieldsArr = scanObj.optJSONArray("fields") ?: JSONArray()
                if (scanObj.optBoolean("captchaDetected", false) && config.pauseOnCaptcha) {
                    _captchaState.postValue(true); updateState(AutomationState.WAITING_CAPTCHA_HUMAN); return
                }
                currentActionRef = scanObj.optString("actionButtonRef").takeIf { it.isNotBlank() }
                val fillArray = JSONArray()
                for (i in 0 until fieldsArr.length()) {
                    val f = fieldsArr.getJSONObject(i)
                    val looksLike = f.optString("looksLike")
                    val matched = when {
                        looksLike == "termsCheckbox" -> "true"
                        else -> {
                            val canonicalType = VaultRepository.normalizeFieldKey(looksLike)
                            val isDynamic = DYNAMIC_FIELDS.contains(canonicalType)
                            val primary = if (isDynamic) activeProfile else defaultProfile
                            val fallback = if (isDynamic) defaultProfile else activeProfile
                            val v1 = primary?.resolveForField(canonicalType, f.optString("name"), f.optString("tag"))
                            if (!v1.isNullOrBlank()) v1 else fallback?.resolveForField(canonicalType, f.optString("name"), f.optString("tag"))
                        }
                    }
                    if (!matched.isNullOrBlank()) {
                        fillArray.put(JSONObject().apply { put("ref", f.optString("ref")); put("index", f.optInt("index", i)); put("value", matched) })
                    }
                }
                if (fillArray.length() == 0) {
                    if (counter == 1) {
                        delay(1200); injectScanner()
                        val retryObj = try { JSONObject(evaluateJsSuspend(webView, "return JSON.stringify(await __automationScan());")) } catch (_: Exception) { JSONObject() }
                        if ((retryObj.optJSONArray("fields")?.length() ?: 0) > 0) { counter--; continue }
                    }
                    stepSuccess = counter > 1; break
                }
                updateState(AutomationState.FILLING)
                updateStatus("Filling ${fillArray.length()} field(s) (Step $counter)...")
                val fillOpts = JSONObject().apply { put("typingDelayMs", config.typingDelayMs); put("fieldDelayMs", config.fieldDelayMs); put("humanize", config.humanize) }
                evaluateJsSuspend(webView, "return JSON.stringify(await __automationFill(${JSONObject.quote(fillArray.toString())}, ${JSONObject.quote(fillOpts.toString())}));")
                delay(500)
                updateState(AutomationState.CLICKING_NEXT)
                val btnName = scanObj.optString("actionButtonName").ifBlank { "Next / Submit" }
                updateStatus("Clicking '$btnName' & checking next step...")
                val clickOpts = JSONObject().apply { put("actionRef", currentActionRef ?: ""); put("settleTimeoutMs", config.settleTimeoutMs); put("pauseOnCaptcha", config.pauseOnCaptcha) }
                val settle = try { JSONObject(evaluateJsSuspend(webView, "return JSON.stringify(await __automationClickNextAndSettle(${JSONObject.quote(clickOpts.toString())}));")) } catch (_: Exception) { JSONObject() }
                if (settle.optString("verdict") == "captcha_blocked" && config.pauseOnCaptcha) {
                    _captchaState.postValue(true); updateState(AutomationState.WAITING_CAPTCHA_HUMAN); return
                }
                delay(600); waitForPageReady(webView); injectScanner(); delay(500)
                val postNav = try { JSONObject(evaluateJsSuspend(webView, "return JSON.stringify(await __automationScan());")) } catch (_: Exception) { JSONObject() }
                val postFields = postNav.optJSONArray("fields") ?: JSONArray()
                var unfilled = 0
                for (k in 0 until postFields.length()) {
                    val f = postFields.getJSONObject(k)
                    if (f.optString("looksLike", "") != "termsCheckbox" && f.optString("currentValue", "").isBlank()) unfilled++
                }
                if (unfilled > 0 && settle.optString("verdict") != "validation_error" && settle.optString("verdict") != "no_button_found") {
                    updateStatus("Moved to Step ${counter + 1} — continuing...")
                    delay(400)
                } else { stepSuccess = true; break }
            }
            if (stepSuccess) {
                VaultRepository.markProfileUsed(activeProfile)
                updateProgress(hudCompleted + 1, config.targetRepeatCount)
                updateStatus("Completed cycle ${hudCompleted} of ${config.targetRepeatCount}")
            } else {
                updateStatus("No matching fields found.")
                break
            }
            delay(1000)
        }
        updateState(AutomationState.COMPLETED)
        updateStatus("Finished $hudCompleted / ${config.targetRepeatCount} automation(s)!")
        webView.evaluateJavascript("try { window.__automation_active = false; } catch(_) {}", null)
        onAutomationFinished?.invoke(hudCompleted)
    }

    fun queueAutomationInBrowserTab(config: AutomationConfig) {
        currentConfig = config
        pendingBrowserConfig = config
        hudGroupName = config.groupNames.joinToString(", ")
        updateProgress(0, config.targetRepeatCount)
        updateState(AutomationState.NAVIGATING)
        updateStatus("Opening ${config.targetUrl} in browser tab...")
    }

    fun startAutomation(config: AutomationConfig, navigateFirstCycle: Boolean = true) {
        Log.d(TAG, "startAutomation: script=${config.script?.name}, navigateFirstCycle=$navigateFirstCycle")
        currentConfig = config
        hudGroupName = config.groupNames.joinToString(", ")
        updateProgress(0, config.targetRepeatCount)
        updateState(AutomationState.NAVIGATING)
        hudMode = HudMode.Running
        hudVisible = true
        _captchaState.postValue(false)
        _dataExhaustedState.postValue(false)
        val webView = currentWebView?.get()
        if (webView == null) {
            pendingBrowserConfig = config
            updateStatus("Waiting for browser tab...")
            return
        }
        if (webView !== ownedSessionWebView) mountHudOverlayIfNeeded(webView)
        automationJob?.cancel()
        webView.evaluateJavascript("try { window.__automation_active = true; } catch(_) {}", null)
        automationJob = scope.launch {
            val scriptToRun = config.script
            if (scriptToRun != null) {
                runScriptExecution(scriptToRun, config, navigateFirstCycle)
            } else {
                runAutomationLoop(config, navigateFirstCycle)
            }
        }
    }

    private fun clearTabData(webView: WebView) {
        try {
            val url = webView.url.orEmpty()
            if (url.isNotBlank()) {
                val cm = CookieManager.getInstance()
                val host = try { android.net.Uri.parse(url).host.orEmpty() } catch (_: Exception) { "" }
                // the host and every parent domain ("a.b.example.com" -> ".b.example.com", ".example.com"): logins often live on the parent
                val domains = ArrayList<String>()
                var h = host
                while (h.contains('.')) { domains.add(h); domains.add(".$h"); h = h.substringAfter('.') }
                val urls = ArrayList<String>()
                urls.add(url)
                if (host.isNotBlank()) { urls.add("https://$host/"); var hh = host; while (hh.count { it == '.' } >= 1) { urls.add("https://$hh/"); hh = hh.substringAfter('.') } }
                for (u in urls) {
                    cm.getCookie(u)?.split(";")?.forEach { cookie ->
                        val name = cookie.substringBefore("=").trim()
                        if (name.isNotBlank()) {
                            cm.setCookie(u, "$name=; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Max-Age=0; Path=/")
                            for (d in domains) cm.setCookie(u, "$name=; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Max-Age=0; Path=/; Domain=$d")
                        }
                    }
                }
                cm.flush()
                try {
                    val uri = android.net.Uri.parse(url)
                    val origin = uri.scheme + "://" + uri.host + (if (uri.port > 0) ":" + uri.port else "")
                    WebStorage.getInstance().deleteOrigin(origin)
                } catch (_: Exception) {}
            }
            webView.clearCache(true); webView.clearFormData(); webView.clearHistory()
            webView.evaluateJavascript("""
                (function() {
                    try { localStorage.clear(); } catch(_) {}
                    try { sessionStorage.clear(); } catch(_) {}
                    try { document.cookie.split(';').forEach(function(c){ var n=c.split('=')[0].trim(); if(n) document.cookie=n+'=; expires=Thu, 01 Jan 1970 00:00:00 GMT; path=/'; }); } catch(_) {}
                    try { if (window.indexedDB && window.indexedDB.databases) window.indexedDB.databases().then(dbs => dbs.forEach(db => window.indexedDB.deleteDatabase(db.name))); } catch(_) {}
                    try { if (navigator.serviceWorker) navigator.serviceWorker.getRegistrations().then(regs => regs.forEach(r => r.unregister())); } catch(_) {}
                    try { if (window.caches) caches.keys().then(keys => keys.forEach(k => caches.delete(k))); } catch(_) {}
                })();
            """.trimIndent(), null)
        } catch (e: Exception) { Log.e(TAG, "Clear tab err: ${e.message}") }
    }

    private fun clearAllData(webView: WebView) {
        try {
            webView.clearCache(true); webView.clearHistory(); webView.clearFormData()
            CookieManager.getInstance().removeAllCookies(null)
            CookieManager.getInstance().flush()
            WebStorage.getInstance().deleteAllData()
            webView.evaluateJavascript("""
                (function() {
                    try { localStorage.clear(); } catch(_) {}
                    try { sessionStorage.clear(); } catch(_) {}
                })();
            """.trimIndent(), null)
        } catch (e: Exception) { Log.e(TAG, "Clear all err: ${e.message}") }
    }

    fun resolveFireDialogResult() {
        fireDialogContinuation?.resumeWith(Result.success(Unit))
        fireDialogContinuation = null
    }

    private fun normalizeUrl(u: String): String =
        u.trim().substringBefore('#').removePrefix("https://").removePrefix("http://").removePrefix("www.").trimEnd('/').lowercase()

    private suspend fun ensureOnUrl(webView: WebView, targetUrl: String, forceReload: Boolean): Boolean {
        val target = normalizeUrl(targetUrl)
        if (!forceReload) {
            var waited = 0L
            while (waited < 4000L) {
                val cur = normalizeUrl(webView.url.orEmpty())
                if (cur == target || cur.startsWith(target)) {
                    Log.d(TAG, "ensureOnUrl: already on target")
                    return false
                }
                delay(250)
                waited += 250
            }
        }
        Log.d(TAG, "ensureOnUrl: loading $targetUrl")
        webView.loadUrl(if (targetUrl.startsWith("http")) targetUrl else "https://$targetUrl")
        delay(500)
        return true
    }

    /** Returns true when the click navigated / reloaded the page. */
    private suspend fun waitAfterClick(webView: WebView): Boolean {
        var waited = 0L
        while (waited < 2500L) {
            delay(250)
            waited += 250
            if (!docAlive(webView)) {
                waitForPageReady(webView)
                return true
            }
        }
        delay(300)
        return false
    }

    /** Marks the current document; the mark is gone after any navigation / reload. */
    private suspend fun markDoc(webView: WebView) {
        try { evaluateJsSuspend(webView, "window.__ddgNavMark = 1; return 'ok';", 3000L) } catch (_: Exception) {}
    }

    private suspend fun docAlive(webView: WebView): Boolean = try {
        evaluateJsSuspend(webView, "return window.__ddgNavMark ? 'y' : 'n';", 3000L).trim('"') == "y"
    } catch (_: Exception) { false }

    private fun readyProbeJs(quietMs: Long, checkBusy: Boolean): String =
        "var w=window,now=Date.now();" +
        // only real element additions / removals count as "the page is still building"; text tickers, counters,
        // animations and style changes are ignored, so busy pages do not keep us waiting forever
        "if(!w.__ddgMo){w.__ddgLast=now;try{new MutationObserver(function(ms){" +
            "for(var i=0;i<ms.length;i++){var m=ms[i];" +
            "for(var j=0;j<m.addedNodes.length;j++){if(m.addedNodes[j].nodeType===1){w.__ddgLast=Date.now();return;}}" +
            "for(var k=0;k<m.removedNodes.length;k++){if(m.removedNodes[k].nodeType===1){w.__ddgLast=Date.now();return;}}}" +
        "}).observe(document.documentElement,{subtree:true,childList:true});}catch(e){}w.__ddgMo=1;}" +
        // requests still in flight (data for a list, hydration): counted from the first probe on
        "if(!w.__ddgNet){w.__ddgNet={n:0,t:now};try{var _f=w.fetch;if(_f)w.fetch=function(){var o=w.__ddgNet;o.n++;o.t=Date.now();var pr=_f.apply(this,arguments);try{pr.then(function(){o.n=Math.max(0,o.n-1);o.t=Date.now();},function(){o.n=Math.max(0,o.n-1);o.t=Date.now();});}catch(e){o.n=Math.max(0,o.n-1);}return pr;};" +
            "var _x=w.XMLHttpRequest&&w.XMLHttpRequest.prototype.send;if(_x)w.XMLHttpRequest.prototype.send=function(){var o=w.__ddgNet;o.n++;o.t=Date.now();this.addEventListener('loadend',function(){o.n=Math.max(0,o.n-1);o.t=Date.now();});return _x.apply(this,arguments);};}catch(e){}}" +
        "var busy=false;" +
        (if (checkBusy) "try{var _o=w.__ddgNet;if(_o&&_o.n>0&&(now-_o.t)<6000)busy=true;}catch(e){}try{var q=document.querySelectorAll('[aria-busy=\"true\"],[role=progressbar],[class*=spinner i],[class*=loader i],[class*=loading i],[class*=skeleton i]');" +
            "for(var i=0;i<30&&i<q.length&&!busy;i++){var r=q[i].getBoundingClientRect(),cs=getComputedStyle(q[i]);" +
            "if(r.width>24&&r.height>24&&cs.visibility!=='hidden'&&cs.display!=='none'&&cs.opacity!=='0'&&q[i].offsetParent!==null){busy=true;break;}}}catch(e){}" else "") +
        // a blank / not-yet-rendered page (SPA still booting) is NOT ready: wait for real content
        "var content=false;try{var b=document.body;content=!!b&&((b.innerText||'').trim().length>15||!!document.querySelector('input:not([type=hidden]),select,textarea,button'));}catch(e){}" +
        "if(!content)return 'wait';" +
        "if(document.readyState==='loading')return 'wait';" +
        "if(document.readyState!=='complete')return 'interactive';" +
        "if(busy)return 'busy';" +
        "return ((now-w.__ddgLast)>=" + quietMs + ")?'ok':'loaded';"

    /**
     * Waits until the page has really finished: loaded, the DOM has been quiet for [quietMs] and (optionally) no big
     * spinner / skeleton is showing. The old check accepted "interactive" and the previous page's "complete", so
     * fields were filled into a page that was about to be replaced.
     */
    private suspend fun waitForPageReady(
        webView: WebView,
        quietMs: Long = 800L,
        maxMs: Long = PAGE_READY_TIMEOUT_MS,
        checkBusy: Boolean = true,
    ) {
        var waited = 0L
        var loadedSince = 0L   // when the page first had real content AND readyState=complete
        while (waited < maxMs && scope.isActive) {
            val progress = withContext(Dispatchers.Main) { webView.progress }
            val state = try {
                evaluateJsSuspend(webView, "return (function(){" + readyProbeJs(quietMs, checkBusy && waited < 12_000L) + "})();", 2500L).trim('"')
            } catch (_: Exception) { "wait" }
            val now = System.currentTimeMillis()
            if (state == "ok" && progress >= 100) {
                Log.d(TAG, "Page ready: progress=$progress waited=${waited}ms")
                return
            }
            // content is there but readyState never reaches "complete" (a hanging tracker): do not wait for it forever
            if (state == "interactive" && waited >= 5_000L) {
                Log.d(TAG, "Page usable: still interactive, progress=$progress waited=${waited}ms")
                return
            }
            // an almost empty page (image / canvas only) that the browser says is loaded
            if (state == "wait" && progress >= 100 && waited >= 6_000L) {
                Log.d(TAG, "Page usable: loaded but little content, waited=${waited}ms")
                return
            }
            if (state == "ok" || state == "loaded" || state == "busy") {
                if (loadedSince == 0L) loadedSince = now
                // "loaded": content is there but the page keeps changing (ticker / ads): short grace period.
                // "busy": a spinner / skeleton / request is really running: wait longer before giving up.
                // Short graces: every step waits for its own element anyway, so waiting here for ads and trackers only slowed the run down.
                val grace = if (state == "busy") 6_000L else if (progress >= 100) 1_200L else 2_000L
                if (now - loadedSince >= grace) {
                    Log.d(TAG, "Page usable: progress=$progress state=$state waited=${waited}ms (grace ${grace}ms)")
                    return
                }
            } else {
                loadedSince = 0L
            }
            if (waited % 2000L == 0L) Log.d(TAG, "Page loading: progress=$progress state=$state waited=${waited}ms")
            delay(200)
            waited += 200
        }
        Log.w(TAG, "Page ready timeout after ${maxMs}ms; proceeding anyway")
    }

    private suspend fun evaluateJsSuspend(webView: WebView, body: String, timeoutMs: Long = 15_000L): String {
        val callId = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<String>()
        asyncBridge.pending[callId] = deferred
        val wrapped = """
            (function() {
                var __id = ${JSONObject.quote(callId)};
                function __send(v) {
                    try {
                        AutomationAsync.resolve(__id, (typeof v === 'string') ? v : JSON.stringify(v === undefined ? null : v));
                    } catch (e) {}
                }
                try {
                    Promise.resolve((async function() { ${body.trim()} })())
                        .then(__send, function(e) { __send(JSON.stringify({ok:false, err:'js error: ' + (e && e.message ? e.message : e)})); });
                } catch (e) { __send(JSON.stringify({ok:false, err:'js error: ' + e.message})); }
            })();
        """.trimIndent()
        withContext(Dispatchers.Main) { webView.evaluateJavascript(wrapped, null) }
        val result = withTimeoutOrNull(timeoutMs) { deferred.await() }
        asyncBridge.pending.remove(callId)
        if (result == null) {
            Log.w(TAG, "evaluateJsSuspend timed out after ${timeoutMs}ms (page navigating, or AutomationAsync bridge not attached before the page loaded?)")
        }
        return result ?: "{}"
    }

    private fun safeJsonObject(raw: String): JSONObject = try { JSONObject(raw) } catch (_: Exception) { JSONObject() }

    fun setActiveTab(tabId: String) {
        Log.d(TAG, "setActiveTab called: old=$activeTabId new=$tabId mode=$hudMode")
        if (activeTabId == tabId) return
        if (hudMode == HudMode.Menu) { hudMode = HudMode.Hidden; hudVisible = false }
        if (hudMode == HudMode.Recording && activeTabId != null) {
            Log.w(TAG, "setActiveTab: Cancelling recording because tab changed from $activeTabId to $tabId")
            cancelRecording()
            Toast.makeText(appContext, "Recording cancelled", Toast.LENGTH_SHORT).show()
        }
        activeTabId = tabId
        webViewByTab[tabId]?.get()?.let { currentWebView = WeakReference(it) }
        _detectedFieldCount.postValue(0)
    }

    fun clearActiveTab(tabId: String) {
        if (activeTabId != tabId) return
        activeTabId = null
        _detectedFieldCount.postValue(0)
    }

    fun toggleHudPosition() {
        hudPositionTop = !hudPositionTop
        val webView = currentWebView?.get() ?: return
        val parent = webView.parent as? ViewGroup ?: return
        val composeView = parent.findViewWithTag<ComposeView>(HUD_VIEW_TAG) ?: return
        val params = composeView.layoutParams as? FrameLayout.LayoutParams ?: return
        params.gravity = if (hudPositionTop) Gravity.TOP else Gravity.BOTTOM
        composeView.layoutParams = params
        composeView.requestLayout()
    }

    fun onOmnibarBotIconClicked() {
        when (hudMode) {
            HudMode.Recording -> return
            HudMode.Running -> { visibleWebView()?.let { mountHudOverlayIfNeeded(it); hudVisible = true } }
            HudMode.Menu -> { hudMode = HudMode.Hidden; hudVisible = false }
            HudMode.Hidden -> { visibleWebView()?.let { mountHudOverlayIfNeeded(it); hudMode = HudMode.Menu; hudVisible = true } }
            else -> { hudMode = HudMode.Hidden; hudVisible = false }
        }
    }

    fun closeHud() {
        if (hudMode == HudMode.Running) return
        hudMode = HudMode.Hidden
        hudVisible = false
    }

    private fun installRecorder(webView: WebView) {
        val js = loadRecorder() ?: run {
            Log.e(TAG, "automation_recorder.js missing from assets")
            return
        }
        removeRecorderHandler()
        try {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                recorderScriptHandler = WebViewCompat.addDocumentStartJavaScript(webView, js, setOf("*"))
                Log.d(TAG, "Recorder registered as document-start script")
            } else {
                Log.w(TAG, "DOCUMENT_START_SCRIPT not supported; relying on onPageFinished re-injection")
            }
        } catch (e: Exception) {
            Log.e(TAG, "document-start registration failed: ${e.message}")
        }
        webView.evaluateJavascript(js) { Log.d(TAG, "Recorder injected into current page") }
    }

    private fun removeRecorderHandler() {
        try { recorderScriptHandler?.remove() } catch (_: Exception) {}
        recorderScriptHandler = null
    }

    fun startRecording() {
        Log.d(TAG, "startRecording called. Current mode=$hudMode")
        if (hudMode == HudMode.Recording) {
            currentWebView?.get()?.let { installRecorder(it) }
            hudRecordingPaused = false
            startRecorderPoll()
            currentWebView?.get()?.evaluateJavascript("try{ window.__automationRecorderResume(); }catch(_){}", null)
            return
        }
        // the tab the person is looking at: another tab's WebView must never name (or host) the script
        val tabWebView = activeTabId?.let { webViewByTab[it]?.get() }
        val webView = (if (tabWebView != null && isReallyVisible(tabWebView)) tabWebView else null) ?: visibleWebView() ?: run {
            Log.e(TAG, "startRecording: Failed, currentWebView is null")
            return
        }
        currentWebView = WeakReference(webView)
        webView.evaluateJavascript("try { window.__automationRecorderStop(); } catch(_) {}", null)
        webView.evaluateJavascript("try { window.__automation_active = false; } catch(_) {}", null)
        val url = webView.url.orEmpty()
        hudRecordingHost = AutomationScriptRepository.hostOfUrl(url)
        hudRecordingUrl = url
        hudRecordedSteps = emptyList()
        hudRecordingPaused = false
        hudRecordingPhase = RecordingPhase.Capturing
        hudMode = HudMode.Recording
        hudVisible = true
        Log.d(TAG, "startRecording: url=$url, host=$hudRecordingHost")
        installRecorder(webView)
        startRecorderPoll()
        webView.postDelayed({
            if (hudMode == HudMode.Recording && hudRecordingPhase == RecordingPhase.Capturing) {
                loadRecorder()?.let { webView.evaluateJavascript(it) { Log.d(TAG, "Recorder injected (delayed in startRecording)") } }
                checkRecorderHealth(webView)
                reloadFramesForRecorder(webView)
            }
        }, 600)
    }

    /**
     * The recorder reaches iframes through the document-start script, which only applies to frames that load AFTER it is
     * registered. Instead of asking for a full page reload (which would close a login modal), reload only the visible
     * http(s) iframes; the page itself and its modal state stay as they are.
     */
    private fun reloadFramesForRecorder(webView: WebView) {
        webView.evaluateJavascript(
            "(function(){var n=0;try{var fs=document.querySelectorAll('iframe');for(var i=0;i<fs.length;i++){var f=fs[i];var r=f.getBoundingClientRect();var s=f.getAttribute('src')||'';if(r.width>80&&r.height>80&&/^(https?:)?\\/\\//i.test(s)){f.src=f.src;n++;}}}catch(e){}return n;})()"
        ) { v ->
            val n = v?.trim('"')?.toIntOrNull() ?: 0
            if (n > 0 && hudMode == HudMode.Recording) {
                Toast.makeText(appContext, "Attaching to $n embedded frame(s)...", Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun pauseRecording() {
        Log.d(TAG, "pauseRecording called (mode=$hudMode)")
        if (hudMode != HudMode.Recording) return
        hudRecordingPaused = true
        currentWebView?.get()?.evaluateJavascript("try { window.__automationRecorderPause(); } catch(_) {}", null)
    }

    fun resumeRecording() {
        Log.d(TAG, "resumeRecording called (mode=$hudMode)")
        if (hudMode != HudMode.Recording) return
        hudRecordingPaused = false
        currentWebView?.get()?.evaluateJavascript("try { window.__automationRecorderResume(); } catch(_) {}", null)
    }

    fun cancelRecording() {
        Log.d(TAG, "cancelRecording called")
        currentWebView?.get()?.evaluateJavascript("try { window.__automationRecorderStop(); } catch(_) {}", null)
        removeRecorderHandler()
        hudRecordedSteps = emptyList()
        hudRecordingPaused = false
        hudRecordingPhase = RecordingPhase.Capturing
        hudMode = HudMode.Hidden
        hudVisible = false
    }

    private fun sanitizeString(s: String, maxLen: Int): String = try {
        s.filter { c -> !c.isISOControl() || c == '\n' || c == '\t' }.take(maxLen)
    } catch (_: Exception) { "" }

    private fun peekRecorderSeq(json: String): Int = try {
        JSONObject(json).optInt("seq", -1)
    } catch (_: Exception) { -1 }

    /** Tells the page what happened to a captured tap, so the on-screen toast shows the truth. */
    private fun ackRecorder(seq: Int, ok: Boolean, msg: String) {
        if (seq < 0) return
        val webView = currentWebView?.get() ?: return
        val safe = msg.replace("\\", " ").replace("'", " ").replace("\n", " ").replace("\r", " ")
        webView.post {
            webView.evaluateJavascript(
                "try{ if (window.__automationRecorderAck) window.__automationRecorderAck($seq, $ok, '$safe'); }catch(_){}",
                null
            )
        }
    }

    private var recorderPoll: Runnable? = null

    /**
     * Pulls queued taps out of the page with evaluateJavascript. This works even when window.AutomationBridge
     * is not visible to the current document, so recording never needs a page refresh to start.
     */
    private fun startRecorderPoll() {
        stopRecorderPoll()
        val r = object : Runnable {
            override fun run() {
                if (hudMode != HudMode.Recording) { recorderPoll = null; return }
                pollRecorderOnce()
                mainHandler.postDelayed(this, 150)
            }
        }
        recorderPoll = r
        mainHandler.postDelayed(r, 400)
    }

    private fun stopRecorderPoll() {
        recorderPoll?.let { mainHandler.removeCallbacks(it) }
        recorderPoll = null
    }

    private fun pollRecorderOnce() {
        val webView = currentWebView?.get() ?: return
        webView.evaluateJavascript(
            "(function(){try{return window.__automationRecorderDrain ? window.__automationRecorderDrain() : '';}catch(e){return '';}})()"
        ) { raw ->
            try {
                if (raw.isNullOrBlank() || raw == "null") return@evaluateJavascript
                val text = JSONTokener(raw).nextValue() as? String ?: return@evaluateJavascript
                if (text.isBlank()) return@evaluateJavascript
                val arr = JSONArray(text)
                Log.d(TAG, "recorder poll: pulled ${arr.length()} queued tap(s) from the page")
                for (i in 0 until arr.length()) {
                    onRecorderElementCaptured(arr.getJSONObject(i).toString(), activeTabId)
                }
            } catch (e: Exception) {
                Log.w(TAG, "recorder poll parse fail: ${e.message}")
            }
        }
    }

    fun onRecorderElementCaptured(json: String, tabId: String?) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { onRecorderElementCaptured(json, tabId) }
            return
        }
        val seq = peekRecorderSeq(json)

        if (hudMode != HudMode.Recording) {
            Log.w(TAG, "DROPPED tap: mode=$hudMode is not Recording (tabId=$tabId)")
            ackRecorder(seq, false, "mode=$hudMode")
            return
        }
        if (hudRecordingPaused) {
            Log.w(TAG, "DROPPED tap: hudRecordingPaused=true (tabId=$tabId)")
            ackRecorder(seq, false, "recording is paused")
            return
        }

        try {
            val obj = JSONObject(json)
            val kindRaw = obj.optString("kind", "Field")
            // the person picked an option in a recorded drop-down AFTER tapping it: remember what was chosen
            if (kindRaw.equals("update", ignoreCase = true) && obj.optString("op") == "choice") {
                val fh = sanitizeString(obj.optString("frameHost", ""), 120)
                val css = sanitizeString(obj.optString("cssSelector", ""), 500)
                val key = if (fh.isNotBlank()) "$FRAME_PREFIX$fh$FRAME_SUFFIX$css" else css
                val chosen = sanitizeString(obj.optString("chosen", ""), 90)
                // makeChoice: a small list (a few options, no scrolling) was opened and one option picked: whatever the tap was first
                // recorded as (a button, "country code" by mistake...) is a CHOICE that remembers the option
                val makeChoice = obj.optBoolean("makeChoice", false)
                // the unique id the recorder gave this tap: a pick can only ever update the step of the control that was tapped
                val fid = sanitizeString(obj.optString("fid", ""), 60)
                val target = if (fid.isNotBlank()) hudRecordedSteps.lastOrNull { it.fid == fid && (it.kind == StepKind.Field || it.kind == StepKind.ClickNext) }
                else hudRecordedSteps.lastOrNull { it.kind == StepKind.Field && it.fieldType == "choice" && it.cssSelector == key }
                    ?: if (makeChoice) hudRecordedSteps.lastOrNull { (it.kind == StepKind.ClickNext || it.kind == StepKind.Field) && it.cssSelector == key } else null
                if (target == null || chosen.isBlank()) { ackRecorder(seq, false, "no choice step to update"); return }
                hudRecordedSteps = hudRecordedSteps.map {
                    if (it.id != target.id) it
                    else if (it.fieldType == "choice") it.copy(buttonLabel = chosen, displayLabel = sanitizeString(choiceTitle(chosen), 100))
                    else it.copy(kind = StepKind.Field, fieldType = "choice", buttonLabel = chosen, verified = true,
                        displayLabel = sanitizeString(choiceTitle(chosen), 100))
                }
                ackRecorder(seq, true, "choice: $chosen")
                return
            }
            // the control that was recorded as a plain click turned out to open a country / country-code list: it is a Field
            if (kindRaw.equals("update", ignoreCase = true) && obj.optString("op") == "retype") {
                val fh = sanitizeString(obj.optString("frameHost", ""), 120)
                val css = sanitizeString(obj.optString("cssSelector", ""), 500)
                val key = if (fh.isNotBlank()) "$FRAME_PREFIX$fh$FRAME_SUFFIX$css" else css
                val t = FieldTypeMapper.normalizeLooksLike(sanitizeString(obj.optString("fieldType", ""), 50))
                val fidR = sanitizeString(obj.optString("fid", ""), 60)
                val target = if (fidR.isNotBlank()) hudRecordedSteps.lastOrNull { it.fid == fidR && (it.kind == StepKind.ClickNext || it.kind == StepKind.Field) }
                else hudRecordedSteps.lastOrNull { (it.kind == StepKind.ClickNext || it.kind == StepKind.Field) && it.cssSelector == key }
                if (target == null || t.isBlank()) { ackRecorder(seq, false, "no step to retype"); return }
                val sameBefore = hudRecordedSteps.count {
                    it.id != target.id && it.kind == StepKind.Field && VaultRepository.splitOrdinal(it.fieldType).first == VaultRepository.splitOrdinal(t).first
                }
                val ord = sameBefore + 1
                val canon = if (ord in 2..9) t + ord else t
                var lbl = FieldTypeMapper.fieldRowLabel(t, "")
                if (ord in 2..9) lbl = if (lbl.endsWith(" Input")) lbl.removeSuffix(" Input") + " $ord Input" else "$lbl $ord"
                hudRecordedSteps = hudRecordedSteps.map {
                    if (it.id == target.id) it.copy(kind = StepKind.Field, fieldType = canon, displayLabel = sanitizeString(lbl, 100), buttonLabel = "", verified = true) else it
                }
                ackRecorder(seq, true, "retyped as $t")
                return
            }
            val looksLike = sanitizeString(obj.optString("looksLike", ""), 50)

            // Picker-style controls (country, country code, currency, state, DOB parts) are always Fields,
            // even if the page reported them as a click. This prevents "Country/Region" becoming a Next button.
            // what the person corrected before (same site + same box, or the same placeholder text anywhere)
            val learnedType = if (obj.optString("tag").equals("input", true) || obj.optString("tag").equals("textarea", true))
                LearnedTypes.lookup(VaultRepository.learnedPrefs(), currentHost(), obj.optString("name"), obj.optString("domId"), obj.optString("placeholder"), obj.optString("ariaLabel"))
            else null
            val forceField = learnedType != null || FORCE_FIELD_TYPES.contains(looksLike.lowercase())

            val stepKind = if (forceField) {
                StepKind.Field
            } else {
                when (kindRaw.lowercase()) {
                    "clicknext", "click", "button", "link", "submit", "anchor" -> StepKind.ClickNext
                    "wait" -> StepKind.Wait
                    "captchawait" -> StepKind.CaptchaWait
                    else -> StepKind.Field
                }
            }
            val cssSelector = sanitizeString(obj.optString("cssSelector", ""), 500)
            val xpathVal = sanitizeString(obj.optString("xpath", ""), 500)
            val domId = sanitizeString(obj.optString("domId", ""), 100)
            val name = sanitizeString(obj.optString("name", ""), 100)

            if (cssSelector.isBlank() && xpathVal.isBlank() && domId.isBlank() && name.isBlank()) {
                Log.w(TAG, "DROPPED tap: Rejecting step with no identifying selector")
                ackRecorder(seq, false, "no selector")
                return
            }

            // A tap inside an iframe: remember the frame hostname in front of the selector (see FRAME_PREFIX).
            val frameHost = sanitizeString(obj.optString("frameHost", ""), 120)
            if (frameHost.isNotBlank() && obj.optInt("frameDepth", 1) > 1) {
                Log.w(TAG, "step recorded in a nested frame (depth ${obj.optInt("frameDepth")}); replay supports one frame level only")
            }
            val storedCss = if (frameHost.isNotBlank()) "$FRAME_PREFIX$frameHost$FRAME_SUFFIX$cssSelector" else cssSelector

            // the same dropdown opened again (the recorder gives a control one id for the whole recording): still ONE step
            val fidIn = sanitizeString(obj.optString("fid", ""), 60)
            if (fidIn.isNotBlank() && hudRecordedSteps.any { it.fid == fidIn }) {
                Log.d(TAG, "DROPPED tap: same dropdown opened again (fid=$fidIn)")
                ackRecorder(seq, false, "same dropdown")
                return
            }
            val last = hudRecordedSteps.lastOrNull()
            val now = System.currentTimeMillis()
            if (last != null && last.kind == stepKind && last.cssSelector == storedCss &&
                last.xpath == xpathVal && now - lastRecordedAt < 600
            ) {
                Log.d(TAG, "DROPPED tap: Ignoring duplicate recorder event (fast re-click)")
                ackRecorder(seq, false, "duplicate tap")
                return
            }
            val prevRecordedAt = lastRecordedAt
            lastRecordedAt = now

            val basePlain = when {
                stepKind != StepKind.Field -> ""
                learnedType != null -> learnedType
                looksLike.lowercase() in PASS_THROUGH_TYPES -> looksLike.lowercase()
                else -> FieldTypeMapper.normalizeLooksLike(looksLike)
            }
            // The box that repeats the e-mail / phone / password right above it is a CONFIRM box ("Confirm Password"), not "password 2".
            // A real second e-mail / password of the page (its own pair) is still "email 2".
            val plainType = if (basePlain == "email" || basePlain == "phone" || basePlain == "password") {
                val prev = hudRecordedSteps.lastOrNull()?.takeIf { it.kind == StepKind.Field }
                val prevSame = prev != null && VaultRepository.splitOrdinal(prev.fieldType).first == basePlain
                val words = listOf(obj.optString("displayLabel"), obj.optString("placeholder"), obj.optString("ariaLabel"), name).joinToString(" ")
                val saysConfirm = Regex("(confirm|re-?\\s?enter|re-?\\s?type|repeat|verify|again)", RegexOption.IGNORE_CASE).containsMatchIn(words)
                if (saysConfirm || prevSame) "confirm$basePlain" else basePlain
            } else basePlain
            // v39: ONE tap on a country / country-code / currency / state / city picker can reach the recorder twice (the page and its iframe,
            // Zomato): the same picker type again within 4 s is that same tap, never "Country Code 2".
            if (stepKind == StepKind.Field && plainType.lowercase() in setOf("country", "countrycode", "currency", "state", "city") &&
                last != null && last.kind == StepKind.Field && now - prevRecordedAt < 4000 &&
                VaultRepository.splitOrdinal(last.fieldType).first.lowercase() == plainType.lowercase()
            ) {
                Log.d(TAG, "DROPPED tap: the same $plainType picker reported twice")
                ackRecorder(seq, false, "duplicate picker")
                return
            }
            // A second field of the same type on this page becomes "dob2", "email2"...: it has its own data pool.
            val sameBefore = if (plainType.isBlank()) 0 else hudRecordedSteps.count {
                it.kind == StepKind.Field && VaultRepository.splitOrdinal(it.fieldType).first == VaultRepository.splitOrdinal(plainType).first
            }
            val ordinal = sameBefore + 1
            val canonicalType = if (ordinal in 2..9 && plainType != "choice" && plainType != "checkbox") plainType + ordinal else plainType
            val chosenNow = sanitizeString(obj.optString("chosen", ""), 90)
            var rawLabel = when {
                stepKind == StepKind.ClickNext -> obj.optString("buttonLabel", "Next button")
                plainType == "website" -> "Website Input"
                plainType == "company" -> "Company Input"
                plainType == "checkbox" -> FieldTypeMapper.fieldRowLabel("checkbox", obj.optString("displayLabel", "").replace(Regex("[\\s*:]+$"), "").trim())
                plainType == "choice" -> if (chosenNow.isBlank()) "Choose " + choiceLabel(obj, chosenNow) else choiceTitle(chosenNow)
                else -> FieldTypeMapper.fieldRowLabel(plainType, obj.optString("displayLabel", "").replace(Regex("[\\s*:]+$"), "").trim())
            }
            if (ordinal in 2..9 && stepKind == StepKind.Field && plainType != "choice" && plainType != "checkbox") {
                rawLabel = if (rawLabel.endsWith(" Input")) rawLabel.removeSuffix(" Input") + " $ordinal Input" else "$rawLabel $ordinal"
            }
            val displayLabel = sanitizeString(rawLabel, 100)
            val step = RecordedStep(
                fid = sanitizeString(obj.optString("fid", ""), 60),
                sequenceIndex = hudRecordedSteps.size + 1,
                kind = stepKind,
                fieldType = canonicalType,
                displayLabel = displayLabel,
                tag = sanitizeString(obj.optString("tag"), 30),
                domType = sanitizeString(obj.optString("domType"), 30),
                name = name,
                domId = domId,
                placeholder = sanitizeString(obj.optString("placeholder"), 100),
                ariaLabel = sanitizeString(obj.optString("ariaLabel"), 100),
                cssSelector = storedCss,
                xpath = xpathVal,
                index = obj.optInt("index", -1),
                buttonLabel = if (canonicalType == "choice") chosenNow else sanitizeString(obj.optString("buttonLabel"), 100),
                verified = stepKind != StepKind.Field || canonicalType.isNotBlank(),
            )
            // A radio group is ONE decision: tapping Male, then Female, then Other replaces the step instead of adding three.
            if (obj.optString("domType").equals("radio", true) && name.isNotBlank()) {
                val prev = hudRecordedSteps.lastOrNull { it.domType.equals("radio", true) && it.name == name }
                if (prev != null) {
                    val merged = if (prev.kind == StepKind.Field && step.kind == StepKind.Field)
                        step.copy(id = prev.id, sequenceIndex = prev.sequenceIndex, fieldType = prev.fieldType, displayLabel = prev.displayLabel, verified = prev.verified)
                    else step.copy(id = prev.id, sequenceIndex = prev.sequenceIndex)
                    hudRecordedSteps = hudRecordedSteps.map { if (it.id == prev.id) merged else it }
                    ackRecorder(seq, true, "#${prev.sequenceIndex} (same group, updated)")
                    return
                }
            }
            hudRecordedSteps = hudRecordedSteps + step
            Log.d(TAG, "Recorded step #${step.sequenceIndex} kind=$stepKind label=$displayLabel")
            ackRecorder(seq, true, "#${step.sequenceIndex}" + if (frameHost.isNotBlank()) " (in frame)" else "")
        } catch (e: Exception) {
            Log.e(TAG, "onRecorderElementCaptured parse fail: ${e.message}")
            ackRecorder(seq, false, "error: ${e.message}")
        }
    }

    /** "Expertise Beginner Intermediate Expert" (a drop-down's whole text) -> "Expertise". */
    /** "Choose Haryana"; a multi-select keeps its picks as a JSON list ["A","B"] and is shown as "Choose A, B". */
    private fun choiceTitle(chosen: String): String {
        val t = chosen.trim()
        if (t.startsWith("[") && t.endsWith("]")) {
            try {
                val a = org.json.JSONArray(t)
                val names = (0 until a.length()).map { a.optString(it) }.filter { it.isNotBlank() }
                if (names.isNotEmpty()) return "Choose " + names.joinToString(", ")
            } catch (_: Exception) {}
        }
        return "Choose $chosen"
    }

    private fun choiceLabel(obj: JSONObject, chosen: String): String {
        var l = obj.optString("displayLabel", "").replace(Regex("([a-z])([A-Z])"), "$1 $2").replace(Regex("[_-]+"), " ").trim()
        if (chosen.isNotBlank()) {
            val idx = l.indexOf(chosen, ignoreCase = true)
            if (idx > 1) l = l.substring(0, idx).trim()
        }
        if (l.length > 32 || l.isBlank() || l == "Element") {
            l = listOf(obj.optString("ariaLabel"), obj.optString("placeholder"), obj.optString("name").replace(Regex("[_\\-\\[\\]]+"), " "))
                .map { it.trim() }.firstOrNull { it.isNotBlank() && it.length <= 32 } ?: "dropdown"
        }
        return l.take(32)
    }

    fun removeRecordedStep(id: String) {
        if (hudMode != HudMode.Recording) return
        hudRecordedSteps = hudRecordedSteps.filterNot { it.id == id }.mapIndexed { i, s -> s.copy(sequenceIndex = i + 1) }
    }

    private fun currentHost(): String = try { android.net.Uri.parse(currentWebView?.get()?.url.orEmpty()).host.orEmpty() } catch (_: Exception) { "" }

    private fun learnFrom(step: RecordedStep?, type: String) {
        if (step == null || step.kind != StepKind.Field) return
        LearnedTypes.learn(VaultRepository.learnedPrefs(), currentHost(), step.name, step.domId, step.placeholder, step.ariaLabel, type)
    }

    fun assignFieldTypeToStep(id: String, canonicalType: String) {
        if (hudMode != HudMode.Recording) return
        learnFrom(hudRecordedSteps.firstOrNull { it.id == id }, canonicalType)
        hudRecordedSteps = hudRecordedSteps.map { if (it.id == id) it.copy(fieldType = canonicalType, displayLabel = FieldTypeMapper.fieldRowLabel(canonicalType, it.displayLabel), verified = true) else it }
    }

    /**
     * A field that has no data type of its own ("Card Number", "Last 4 SSN"): the person names it. The name becomes the data
     * field to read (a field of that name in the My Data group), or [fixedValue] is typed every time when it is not blank.
     */
    fun assignCustomFieldToStep(id: String, name: String, fixedValue: String) {
        if (hudMode != HudMode.Recording) return
        val shown = sanitizeString(name.trim(), 40)
        val key = shown.lowercase().filter { it.isLetterOrDigit() }.trimEnd { it in '2'..'9' }.ifBlank { return }
        learnFrom(hudRecordedSteps.firstOrNull { it.id == id }, key)
        hudRecordedSteps = hudRecordedSteps.map {
            if (it.id == id) it.copy(fieldType = key, displayLabel = "$shown Input", customValue = sanitizeString(fixedValue, 200), verified = true) else it
        }
    }

    fun stopRecordingAndPromptSave() {
        if (hudRecordedSteps.isEmpty()) { cancelRecording(); return }
        currentWebView?.get()?.evaluateJavascript("try { window.__automationRecorderStop(); } catch(_) {}", null)
        removeRecorderHandler()
        hudRecordingPhase = RecordingPhase.Saving
    }

    fun cancelSaveRecording() {
        hudRecordingPhase = RecordingPhase.Capturing
        currentWebView?.get()?.let { wv -> installRecorder(wv) }
    }

    fun saveRecording(name: String) {
        if (hudRecordingPhase != RecordingPhase.Saving) return
        val ctx = appContext ?: return
        if (hudRecordingHost.isBlank() || hudRecordedSteps.isEmpty()) return
        currentWebView?.get()?.evaluateJavascript("try { window.__automationRecorderStop(); } catch(_) {}", null)
        removeRecorderHandler()
        val finalName = name.trim().ifBlank { "${hudRecordingHost} Script" }
        val script = AutomationScript(
            id = UUID.randomUUID().toString(), url = hudRecordingUrl, host = hudRecordingHost,
            name = finalName, groupNames = emptyList(), humanize = false, createdAt = System.currentTimeMillis(),
            updatedAt = System.currentTimeMillis(), steps = hudRecordedSteps
        )
        AutomationScriptRepository.saveScript(script)
        Toast.makeText(ctx, "Script saved: $finalName", Toast.LENGTH_SHORT).show()
        hudRecordedSteps = emptyList()
        hudRecordingPaused = false
        hudRecordingPhase = RecordingPhase.Capturing
        hudMode = HudMode.Menu
        hudVisible = true
    }

    private fun loadRecorder(): String? = try {
        appContext?.assets?.open("automation/automation_recorder.js")?.bufferedReader()?.use { it.readText() }
    } catch (e: Exception) { null }

    private fun mountHudOverlayIfNeeded(webView: WebView, retry: Int = 0) {
        val parent = webView.parent as? ViewGroup
        if (parent == null) {
            if (retry < 10) {
                Log.w(TAG, "mountHudOverlayIfNeeded: no parent yet (retry=$retry)")
                webView.postDelayed({ mountHudOverlayIfNeeded(webView, retry + 1) }, 100)
            } else {
                Log.e(TAG, "mountHudOverlayIfNeeded: giving up after $retry retries")
            }
            return
        }
        if (parent.findViewWithTag<ComposeView>(HUD_VIEW_TAG) != null) {
            Log.d(TAG, "mountHudOverlayIfNeeded: HUD already mounted")
            return
        }
        Log.d(TAG, "mountHudOverlayIfNeeded: mounting in ${parent::class.java.simpleName}")

        val composeView = ComposeView(webView.context).apply {
            tag = HUD_VIEW_TAG
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
            isClickable = false
            isFocusable = false
            setContent {
                AutomationThemeWrapper(isLightMode = resolveIsLight(context)) {
                    BrowserTabAutomationHud()
                }
            }
        }
        val params = if (parent is FrameLayout) {
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { gravity = if (hudPositionTop) Gravity.TOP else Gravity.BOTTOM }
        } else {
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        parent.addView(composeView, params)

        composeView.bringToFront()
        Log.d(TAG, "mountHudOverlayIfNeeded: HUD mounted and brought to front")
    }
}