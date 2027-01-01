package com.onyx.browser.automation

import kotlinx.coroutines.CancellationException
import com.onyx.browser.automation.email.EmailVerificationHandler
import com.onyx.browser.automation.email.EmailnatorProvider
import com.onyx.browser.automation.email.OtpResult
import com.onyx.browser.automation.email.VerificationDomainAllowlist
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
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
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

/** The visible browser's engine: the one the HUD, the omnibar and the tabs talk to. */
object AutomationEngine : AutomationEngineInstance()

/**
 * All run state lives in an instance, so each background session owns its own engine (job, WebView, bridges, pause state)
 * and cannot take over, stop or report the result of another run.
 */
open class AutomationEngineInstance {
    private companion object {
        private const val TAG = "AutomationEngine"
        private const val HUD_VIEW_TAG = "ddg_automation_hud_overlay"
        private const val ASYNC_BRIDGE_NAME = "AutomationAsync"
        private const val MAX_WAIT_MS = 300_000L
        private const val PAGE_READY_TIMEOUT_MS = 45_000L   // only a page that is really not ready waits this long
        private const val PAGE_READY_POST_MS = 1_000L
        private const val ASK_ME = "@ask"
        private const val STEP_FAIL_WAIT_MS = 2_500L
        private const val FRAME_PREFIX = "@@frame:"
        private const val FRAME_SUFFIX = "@@"
        private const val PICK_CONFIRM_WAIT_MS = 6_000L
    }

    private val DYNAMIC_FIELDS = setOf("email", "emailmobile", "confirmemail", "phone", "confirmphone", "username", "otp", "country", "countrycode", "dob", "dobyear", "dobmonth", "dobday",
        "fathername", "mothername", "referralcode", "promocode", "idnumber", "passportnumber")

    // Picker-style controls that must always be recorded as Field steps, never as ClickNext.
    private val FORCE_FIELD_TYPES = setOf("country", "countrycode", "currency", "state", "dob", "dobyear", "dobmonth", "dobday")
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
        if (tabWv != null && isReallyVisible(tabWv)) { currentWebView = WeakReference(tabWv); return tabWv }
        val any = knownWebViews.mapNotNull { it.get() }.lastOrNull { isReallyVisible(it) }
        if (any != null) { currentWebView = WeakReference(any); return any }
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

    // ---- a dropdown opened on the previous page (its list can be a page of its own): kept here, not in the page
    // ---- a dropdown SESSION that may outlive the page: the control was tapped, its list may be a page of its own (nerdwallet).
    // The page tells the engine when a session opens / ends; the fresh recorder of the next page asks for it (AutomationBridge.pendingSession).
    private class DdSession(val fid: String, val type: String, val url: String, val css: String, val at: Long)
    @Volatile private var ddSession: DdSession? = null
    fun clearPendingSession() { ddSession = null }
    /** What the fresh page at [url] should continue: the session of the control tapped on ANOTHER page. Back on the opener page it is over. */
    fun pendingSessionJson(url: String): String {
        val s = ddSession ?: return ""
        if (System.currentTimeMillis() - s.at > 45_000L) { ddSession = null; return "" }
        if (s.url == url) { Log.d(TAG, "Session: back on the opener page, over (fid=${s.fid})"); ddSession = null; return "" }
        Log.d(TAG, "Session: handed to the page $url (fid=${s.fid} type=${s.type} opener=${s.url})")
        return JSONObject().put("fid", s.fid).put("type", s.type).put("url", s.url).put("css", s.css).toString()
    }
    // a capture dropped as "same dropdown" speaks for the step it duplicated (its later pick / session events carry the dropped fid)
    private val fidAlias = HashMap<String, String>()
    private fun fidOf(raw: String): String { val f = sanitizeString(raw, 60); return fidAlias[f] ?: f }
    // dropdown-type fields: one control = one step, however often it is opened
    /** How long a failing step is given before it is skipped and the run goes on with the next step. */
    private val DD_TYPES = setOf("country", "countrycode", "state", "city", "currency")
    private val ONCE_PER_PAGE = setOf("country", "countrycode", "currency")
    private val stepPage = HashMap<String, String>()   // step.id -> the page (without #fragment) it was recorded on
    private fun pageKey(u: String): String = u.substringBefore('#')
    private val stepOrigin = HashMap<String, String>()   // step.id -> page origin it was recorded on
    private var lastDdAt = 0L
    private var lastDdBase = ""
    private var lastDdFrame = ""
    private fun originOf(u: String?): String = try { val x = android.net.Uri.parse(u.orEmpty()); (x.scheme ?: "") + "://" + (x.host ?: "") } catch (_: Exception) { "" }

    // ---- "Ask me": a verification code that only exists after the form was submitted
    private var otpContinuation: CancellableContinuation<String?>? = null
    var hudOtpPrompt by mutableStateOf<String?>(null); private set
    private suspend fun awaitOtp(label: String): String? = suspendCancellableCoroutine { c ->
        otpContinuation = c
        hudOtpPrompt = label
        c.invokeOnCancellation { otpContinuation = null; hudOtpPrompt = null }
    }
    fun submitOtp(code: String) {
        val c = otpContinuation ?: return
        otpContinuation = null
        hudOtpPrompt = null
        c.resumeWith(Result.success(code.trim().ifBlank { null }))
    }
    fun cancelOtp() {
        val c = otpContinuation ?: return
        otpContinuation = null
        hudOtpPrompt = null
        c.resumeWith(Result.success(null))
    }

    private val _recordedSteps = MutableLiveData<List<RecordedStep>>(emptyList())
    val recordedSteps: LiveData<List<RecordedStep>> get() = _recordedSteps
    var hudRecordedSteps by mutableStateOf<List<RecordedStep>>(emptyList()); private set
    var hudRecordingPhase by mutableStateOf(RecordingPhase.Capturing); private set
    var hudRecordingPaused by mutableStateOf(false); private set

    /**
     * True while a recording is capturing or a replay is working the page: the keyboard must not come up then. Paused,
     * the save panel, and a replay waiting for the person (captcha, more data) give it back.
     */
    fun keyboardBlocked(): Boolean {
        if (hudMode == HudMode.Recording) return hudRecordingPhase == RecordingPhase.Capturing && !hudRecordingPaused
        if (hudOtpPrompt != null) return false   // the run is asking the person to type the code in the panel
        return when (hudState) {
            AutomationState.NAVIGATING, AutomationState.SCANNING, AutomationState.FILLING, AutomationState.CLICKING_NEXT,
            AutomationState.WAITING_SETTLE, AutomationState.CLEARING_DATA -> true
            else -> false
        }
    }
    var hudRecordingHost by mutableStateOf(""); private set
    var hudRecordingUrl by mutableStateOf(""); private set
    /** True when the page's recorder confirms that a tap made now is recorded. */
    var hudRecorderReady by mutableStateOf(false); private set
    /** The recorder's latest message ("Recorded ...", "Not recorded ..."), shown in the recording panel. */
    var hudRecorderNote by mutableStateOf<RecorderNote?>(null); private set
    private var recorderHeld = false   // start-up still running (frames may be reloaded): not ready yet

    data class RecorderNote(val text: String, val color: String, val at: Long)

    private fun showRecorderNote(text: String, color: String) {
        hudRecorderNote = RecorderNote(text, color, System.currentTimeMillis())
    }

    var hudAvailableScripts by mutableStateOf<List<AutomationScript>>(emptyList()); private set
    var hudSelectedScript by mutableStateOf<AutomationScript?>(null); private set
    var hudSelectedGroups by mutableStateOf<List<String>>(emptyList()); private set
    var hudSelectedDefaultGroup by mutableStateOf(""); private set
    var hudChoosingData by mutableStateOf(false); private set
    var hudRunRepeatCount by mutableIntStateOf(1); private set
    var hudEditingScript by mutableStateOf<AutomationScript?>(null); private set

    private var currentConfig: AutomationConfig? = null
    private var pendingBrowserConfig: AutomationConfig? = null
    private var currentFieldsJson: JSONArray = JSONArray()
    private var currentActionRef: String? = null
    private var currentProfile: ActiveAutomationProfile? = null

    var onAutomationFinished: ((Int) -> Unit)? = null

    // ---- background sessions (only set on a session's own instance) ----
    internal var headless = false
    internal var onSessionState: ((AutomationState) -> Unit)? = null
    internal var onSessionStatus: ((String) -> Unit)? = null
    internal var onSessionProgress: ((Int, Int) -> Unit)? = null
    private var testMail: EmailVerificationHandler? = null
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
        if (newState == AutomationState.COMPLETED) replayEndedAt = System.currentTimeMillis()
        if (newState != AutomationState.IDLE) hudVisible = true
        onSessionState?.invoke(newState)
    }

    private fun updateStatus(msg: String) {
        _statusMessage.postValue(msg)
        hudStatus = msg
        onSessionStatus?.invoke(msg)
        Log.d(TAG, "Status: $msg")
    }

    private fun updateProgress(done: Int, total: Int) {
        _completedCount.postValue(done)
        _totalTargetCount.postValue(total)
        hudCompleted = done
        hudTotal = total
        onSessionProgress?.invoke(done, total)
    }

    private fun checkRecorderHealth(webView: WebView) {
        if (hudMode != HudMode.Recording) return
        webView.evaluateJavascript("try { window.__automationRecorderHealth(); } catch(e) { 'error: ' + e.message; }") { res ->
            Log.d(TAG, "Health Check: $res (Kotlin paused=$hudRecordingPaused)")
        }
    }

    fun attachWebView(webView: WebView, tabId: String? = null) {
        Log.d(TAG, "attachWebView tabId=$tabId")
        // a tab attached in the background must NOT become the active one (acks, polling and recording follow the active tab)
        if (tabId == null || activeTabId == null || activeTabId == tabId || currentWebView?.get() == null) currentWebView = WeakReference(webView)
        knownWebViews.removeAll { it.get() == null || it.get() === webView }
        knownWebViews.add(WeakReference(webView))
        if (tabId != null) { if (activeTabId == null) activeTabId = tabId; webViewByTab[tabId] = WeakReference(webView) }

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

        mountHudOverlayIfNeeded(webView)

        val config = pendingBrowserConfig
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

    /** Binds this instance to the hidden page of a background session. No HUD, no recorder, no tab tracking. */
    internal fun attachHeadless(webView: WebView) {
        headless = true
        currentWebView = WeakReference(webView)
        webView.addJavascriptInterface(
            AutomationBridge(null, { json, id -> onFieldsDetected(json, id) }, { _, _ -> }, { _, _ -> }, { _, _ -> }, { _, _ -> }),
            "AutomationBridge",
        )
        webView.addJavascriptInterface(asyncBridge, ASYNC_BRIDGE_NAME)
    }

    fun detachWebView() {
        Log.d(TAG, "detachWebView")
        currentWebView = null
        _detectedFieldCount.postValue(0)
    }

    fun onPageFinished(webView: WebView) {
        // the page that just finished loading in a visible WebView is the one the person is using
        if (currentWebView?.get() !== webView && isReallyVisible(webView)) currentWebView = WeakReference(webView)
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

    /**
     * A script saved with no data groups gets the ones its fields need picked and SAVED, so it runs right after it is made,
     * without opening it and pressing Save (the script screen only ticked them on screen).
     */
    private fun withSuggestedGroups(script: AutomationScript, context: Context?): AutomationScript {
        val s = suggestGroupsFor(script, context)
        if (s !== script) AutomationScriptRepository.saveScript(s)
        return s
    }

    /** Picks the data groups a script needs. Pure computation (no saving): it can run off the main thread. */
    private fun suggestGroupsFor(script: AutomationScript, context: Context?): AutomationScript {
        return try {
            if (context != null) VaultRepository.init(context)
            if (VaultRepository.learnedPrefs() == null) return script   // data not loaded yet: nothing can be judged as deleted
            val groups = VaultRepository.getRecurringGroups()
            val picked = if (scriptNeedsData(script)) DataGroupSuggester.complete(script.steps, groups, script.groupNames, script.knownGroups)
                else script.groupNames.filter { name -> groups.any { it.name == name } }
            val default = script.defaultGroupName.takeIf { name -> VaultRepository.getGroup(name) != null }.orEmpty()
            if (picked == script.groupNames && default == script.defaultGroupName) script
            else script.copy(groupNames = picked, defaultGroupName = default, knownGroups = groups.map { it.name })
        } catch (e: Exception) { script }
    }

    fun openRunSetup(script0: AutomationScript) {
        // the screen opens at once; the groups the script needs are picked in the background (it used to freeze the app on big datasets)
        hudSelectedScript = script0
        hudSelectedGroups = script0.groupNames
        hudSelectedDefaultGroup = script0.defaultGroupName
        hudRunRepeatCount = 1
        // said BEFORE the screen shows: it must not claim "no data selected" while the groups are still being picked
        hudChoosingData = script0.groupNames.isEmpty() && scriptNeedsData(script0)
        hudMode = HudMode.RunSetup
        if (scriptNeedsData(script0) || script0.groupNames.isNotEmpty() || script0.defaultGroupName.isNotBlank()) {
            scope.launch {
                val s = withContext(Dispatchers.Default) { suggestGroupsFor(script0, null) }
                if (hudSelectedScript?.id == script0.id && hudSelectedGroups == script0.groupNames) {
                    if (s !== script0) {
                        AutomationScriptRepository.saveScript(s)
                        hudSelectedScript = s
                        hudSelectedGroups = s.groupNames
                        hudSelectedDefaultGroup = s.defaultGroupName
                    }
                    hudChoosingData = false
                }
            }
        }
    }

    /** The data was changed while Setup Run is open (a missing dataset was just made): tick what the script needs now. */
    suspend fun refreshRunSetup() {
        if (hudMode != HudMode.RunSetup || hudChoosingData) return
        val shown = hudSelectedScript ?: return
        if (!scriptNeedsData(shown)) return
        val before = hudSelectedGroups
        val current = if (before == shown.groupNames) shown else shown.copy(groupNames = before)
        val s = withContext(Dispatchers.Default) { suggestGroupsFor(current, null) }
        if (s === current || hudSelectedScript?.id != shown.id || hudSelectedGroups != before) return
        AutomationScriptRepository.saveScript(s)
        hudSelectedScript = s
        hudSelectedGroups = s.groupNames
        if (s.defaultGroupName != current.defaultGroupName) hudSelectedDefaultGroup = s.defaultGroupName   // it was deleted
    }

    fun updateRunGroups(groups: List<String>) { hudSelectedGroups = groups }
    fun updateRunDefaultGroup(group: String) { hudSelectedDefaultGroup = group }
    fun updateRunRepeat(count: Int) { hudRunRepeatCount = count.coerceIn(1, 999) }

    fun launchScriptFromList(script0: AutomationScript, context: Context, repeatCount: Int = 1) {
        scope.launch {
            val picked = withContext(Dispatchers.Default) { suggestGroupsFor(script0, context) }
            if (picked !== script0) AutomationScriptRepository.saveScript(picked)
            launchScriptFromListNow(picked, context, repeatCount)
        }
    }

    private fun launchScriptFromListNow(script: AutomationScript, context: Context, repeatCount: Int) {
        Log.d(TAG, "launchScriptFromList: ${script.name}, groups=${script.groupNames}")
        if (script.groupNames.isEmpty() && scriptNeedsData(script)) {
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

    /**
     * Does running [script] take values from a data group? Only fields without a fixed value do; a script made of choices
     * (a remembered pick), checkboxes, fixed texts and clicks runs without any dataset.
     */
    fun scriptNeedsData(script: AutomationScript): Boolean = script.steps.any { st ->
        if (st.kind != StepKind.Field || st.customValue.isNotBlank()) return@any false
        val base = VaultRepository.splitOrdinal(st.fieldType).first
        !(base.endsWith("checkbox") || base == "choice")
    }

    fun startSelectedScriptRun() {
        val script = hudSelectedScript ?: return
        if (hudSelectedGroups.isEmpty() && scriptNeedsData(script)) {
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
        resumePoint = null
        automationJob = scope.launch { runScriptExecution(script, config, navigateFirstCycle = true) }
    }

    /**
     * Where a paused run stood. Pause cancels the coroutine; Resume continues from the step that was interrupted, with the SAME data
     * entry (it is ticked as used only when the cycle ends) and without reloading the page. Without this, Resume started the script
     * again from step 1 and took the next entry of the dataset.
     */
    private data class ResumePoint(
        val script: AutomationScript,
        val stepIdx: Int,
        val segmentStart: Int,
        val activeProfile: ActiveAutomationProfile,
        val defaultProfile: ActiveAutomationProfile?,
        val typedText: List<Pair<Int, String>>,
        val loopPass: Map<String, Int>,
        val skippedSteps: Int,
        val reloadRecoveries: Int,
    )
    @Volatile private var resumePoint: ResumePoint? = null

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
        val rp = resumePoint?.takeIf { it.script.id == config.script?.id }
        Log.d(TAG, "resumeAutomation: " + (if (rp != null) "continuing at step ${rp.stepIdx + 1}" else "no resume point, starting over"))
        automationJob = scope.launch {
            if (config.script != null) runScriptExecution(config.script, config, navigateFirstCycle = false, resume = rp)
            else runAutomationLoop(config, navigateFirstCycle = false)
        }
    }

    fun stopAutomation() {
        resumePoint = null
        Log.d(TAG, "stopAutomation")
        automationJob?.cancel()
        removeExecutorScript()
        VaultRepository.releaseReservations(this)
        closeTestMail()
        fireDialogContinuation?.cancel()
        fireDialogContinuation = null
        otpContinuation?.cancel(); otpContinuation = null; hudOtpPrompt = null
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
            resumePoint = null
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
        val (dateBase, dateOrdinal) = VaultRepository.splitOrdinal(looksLike)
        val occurrence = 0
        val isDynamic = DYNAMIC_FIELDS.contains(VaultRepository.splitOrdinal(looksLike).first)
        val primary = if (isDynamic) recurringProfile else defaultProfile
        val fallback = if (isDynamic) defaultProfile else recurringProfile
        val v1 = primary?.resolveForField(looksLike, step.name, step.tag, occurrence)
        if (!v1.isNullOrBlank()) return v1
        val v2 = fallback?.resolveForField(looksLike, step.name, step.tag, occurrence)
        if (!v2.isNullOrBlank()) return v2
        // last resort: the "dob" data has fewer values than the page has date boxes, so the first one is used again
        if (dateBase.startsWith("dob") && dateOrdinal > 1) {
            val first = primary?.resolveForField(dateBase, step.name, step.tag, 0)?.takeIf { it.isNotBlank() }
                ?: fallback?.resolveForField(dateBase, step.name, step.tag, 0)
            if (!first.isNullOrBlank()) return first
        }
        // No date of birth in My Data and no default chosen: one adult date for the whole run (day / month / year boxes agree)
        if (VaultRepository.splitOrdinal(looksLike).first.startsWith("dob")) return runDob(VaultRepository.splitOrdinal(looksLike).second)
        if (VaultRepository.splitOrdinal(looksLike).first == "time") return "%02d:%02d".format(java.util.Locale.US, Random.nextInt(9, 19), Random.nextInt(0, 12) * 5)
        return ""
    }

    /** Adds the time from the "time" data to a date, for a "date and time" box. No time data: the page script picks one. */
    private fun withTime(date: String, slot: String, recurring: ActiveAutomationProfile, default: ActiveAutomationProfile?): String {
        if (slot.isBlank() || date.isBlank() || Regex("\\d{1,2}:\\d{2}").containsMatchIn(date)) return date
        val time = listOf(slot, "time").asSequence()
            .mapNotNull { key -> recurring.resolveForField(key) ?: default?.resolveForField(key) }
            .firstOrNull { it.isNotBlank() } ?: return date
        return "$date ${time.trim()}"
    }

    private val RANGE_DATE_WORDS = Regex("\\b(start|end|from|to|check[\\s-]?in|check[\\s-]?out|arrival|departure|begin|finish|until|since|issue|expiry|expiration)\\b", RegexOption.IGNORE_CASE)
    private fun isRangeDateLabel(label: String): Boolean = label.isNotBlank() && RANGE_DATE_WORDS.containsMatchIn(label) &&
        !Regex("birth|dob|born", RegexOption.IGNORE_CASE).containsMatchIn(label)

    // Generated dates of one run, by date number (1 = first date on the page, 2 = second...). The day / month / year
    // boxes of ONE date share its entry; a later date is always a different, later day (start date < end date).
    private val generatedDobs = mutableMapOf<Int, java.time.LocalDate>()
    private fun runDob(ordinal: Int = 1): String {
        val n = if (ordinal > 1) ordinal else 1
        val date = generatedDobs.getOrPut(n) {
            val r = java.util.Random()
            if (n == 1) java.time.LocalDate.of(1978 + r.nextInt(24), 1 + r.nextInt(12), 1 + r.nextInt(28))
            else (generatedDobs[n - 1] ?: runDobDate(n - 1)).plusDays(30L + r.nextInt(300))
        }
        return "%02d/%02d/%04d".format(date.dayOfMonth, date.monthValue, date.year)
    }
    private val BIRTH_WORDS = Regex("birth|\\bdob\\b|born|\\bage\\b|bday", RegexOption.IGNORE_CASE)
    private val OTHER_DATE_WORDS = Regex("target|comparison|compare|appointment|booking|delivery|travel|event|meeting|schedule|reservation|current|today|deadline|due date", RegexOption.IGNORE_CASE)
    /** A date box that is plainly not a date of birth: its own words say what else it is, and none says "birth". */
    private fun isOtherDate(label: String, name: String, domId: String): Boolean {
        val words = "$label $name $domId"
        if (BIRTH_WORDS.containsMatchIn(words)) return false
        return isRangeDateLabel(label) || OTHER_DATE_WORDS.containsMatchIn(words)
    }
    private fun runDobDate(n: Int): java.time.LocalDate {
        runDob(n)
        return generatedDobs.getValue(n)
    }

    // ------------------------------------------------------------------------------------------------------------
    // Step execution. The fill / click JavaScript now lives in assets/automation/automation_executor.js (window.__ddgExec).
    // Kotlin only builds a small JSON parameter object, so the same code also runs inside iframes.
    // ------------------------------------------------------------------------------------------------------------

    // A step recorded inside an iframe keeps the frame hostname in front of its CSS selector: "@@frame:host@@css".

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

    private fun fillParams(step: RecordedStep, value: String, humanize: Boolean, skipOpen: Boolean = false, multiIndex: Int = -1): JSONObject {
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
            if (multiIndex >= 0) put("multiIndex", multiIndex)
        }
    }

    /** Values this run has just entered (newest last): lets a click step find a button that names one of them. */
    private val recentFilled = ArrayList<String>()
    /** values typed this run, per base type ("email" -> [1st, 2nd]): a "confirm ..." box repeats the matching one */
    private val filledByBase = HashMap<String, ArrayList<String>>()
    private val CONFIRM_OF = mapOf("confirmemail" to "email", "confirmphone" to "phone", "confirmpassword" to "password")

    private val PICK_CONFIRM_WORDS = Regex("^(use|keep|switch to|change to)\\s+\\S", RegexOption.IGNORE_CASE)

    /** A button that only confirms the pick made just before it ("Use BANGLADESH"). */
    private fun isPickConfirm(steps: List<RecordedStep>, index: Int): Boolean {
        val before = steps.getOrNull(index - 1) ?: return false
        if (before.kind != StepKind.Field) return false
        val base = VaultRepository.splitOrdinal(before.fieldType).first
        if (base !in PICKER_BASES && base != "choice") return false
        val step = steps[index]
        return listOf(step.buttonLabel, step.displayLabel).any { PICK_CONFIRM_WORDS.containsMatchIn(it.trim()) }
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
            put("recent", JSONArray(recentFilled.takeLast(6)))   // what this run just typed or picked: "Use <that country>" buttons
        }
    }

    private fun loadExecutor(): String? = executorJs ?: try {
        appContext?.assets?.open("automation/automation_executor.js")?.bufferedReader()?.use { it.readText() }?.let { dropdownModule() + "\n;\n" + it }?.also { executorJs = it }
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
        return safeJsonObject(evaluateJsSuspend(webView, body, 40_000L))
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
                true
            }
        }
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

    /** joins the values of a multi-pick choice (must equal SEP in automation_dropdown.js) */
    private val CHOICE_SEP = "\u2016"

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

    /**
     * A picker sheet (Mobiscroll / iOS style: Cancel ... Set) keeps its picks until "Set" is pressed. After the picks of a choice step, press it
     * when such a sheet is on screen. Returns true when a sheet was found (and its confirm button pressed).
     */
    private suspend fun commitPickerSheet(webView: WebView, host: String?): Boolean {
        var res = execStep(webView, "commitSheet", JSONObject(), host)
        if (!res.optBoolean("found", false) && host != null) res = execStep(webView, "commitSheet", JSONObject(), "")
        if (!res.optBoolean("found", false)) return false
        if (!res.optBoolean("ok", false)) {
            val n = res.optJSONObject("native")
            if (n != null) nativeTap(webView, n)
        }
        delay(400)
        return true
    }

    /** A multi-pick choice holds several values joined by [CHOICE_SEP]: each one is picked in turn, the first from an empty selection. */
    private suspend fun runFieldValues(webView: WebView, step: RecordedStep, value: String, humanize: Boolean): JSONObject {
        val isChoice = step.fieldType == "choice"
        if (!value.contains(CHOICE_SEP)) {
            val one = runFieldStep(webView, step, value, humanize)
            // a sheet only takes its picks when "Set" is pressed (the control shows nothing before that, so a failed check is expected)
            if (isChoice && commitPickerSheet(webView, frameHostOf(step))) return JSONObject().put("ok", true).put("via", "picker sheet")
            return gateChoice(webView, step, value, humanize, one)
        }
        val values = value.split(CHOICE_SEP).map { it.trim() }.filter { it.isNotBlank() }
        var last = JSONObject().put("ok", false).put("err", "no value to pick")
        val failed = ArrayList<String>()
        for ((i, v) in values.withIndex()) {
            last = runFieldStep(webView, step, v, humanize, multiIndex = i)
            if (!last.optBoolean("ok", false)) failed.add(v)
            delay(250)
        }
        if (isChoice && commitPickerSheet(webView, frameHostOf(step))) {
            Log.d(TAG, "runFieldValues: picker sheet confirmed (${failed.size} of ${values.size} picks reported a failed check)")
            return JSONObject().put("ok", true).put("via", "picker sheet")
        }
        return if (failed.isEmpty()) JSONObject().put("ok", true)
        else JSONObject().put("ok", false).put("err", "could not pick: " + failed.joinToString(", ") + " (" + last.optString("err") + ")")
    }

    /**
     * "ok" from the page script only says that a click was sent. After a choice step the control is read again: if it still shows something
     * else (the list stayed open, "Select Option" is still there) the pick is tried once more, then made with a real tap on the open list.
     * A control that shows no readable text (or no value that could be compared) keeps the answer the page script gave.
     */
    private suspend fun gateChoice(webView: WebView, step: RecordedStep, value: String, humanize: Boolean, res: JSONObject): JSONObject {
        if (step.fieldType != "choice" || value.isBlank()) return res
        val host = frameHostOf(step)
        if (!res.optBoolean("ok", false)) {
            // a failed pick: write the markup it faced to the log (adb logcat | grep "\[run\] diag"), so the next fix is made from the page and not from a guess
            execStep(webView, "diag", fillParams(step, value, false), host)
            return res
        }
        suspend fun look(): JSONObject { delay(350); return execStep(webView, "shown", fillParams(step, value, false), host) }
        val a = look()
        if (!a.optBoolean("found", false) || a.optBoolean("match", false) || a.optString("text").isBlank()) return res
        Log.w(TAG, "gateChoice: step ${step.displayLabel} reported ok but the control shows \"${a.optString("text")}\" (wanted \"$value\"), trying again")
        execStep(webView, "diag", fillParams(step, value, false), host)
        val again = runFieldStep(webView, step, value, humanize)
        val b = look()
        if (b.optBoolean("match", false)) return JSONObject().put("ok", true).put("via", "second try")
        // the list is left open under the control: pick from it, with a real tap when the page ignores clicks
        val pk = execStep(webView, "pick", fillParams(step, value, humanize), host)
        val n = pk.optJSONObject("native")
        if (n != null) nativeTap(webView, n)
        val c = look()
        if (c.optBoolean("match", false)) return JSONObject().put("ok", true).put("via", "real tap on the open list")
        if (c.optString("text").isBlank() && again.optBoolean("ok", false)) return again
        return JSONObject().put("ok", false).put("err", "the control still shows \"${c.optString("text")}\" after the pick (wanted \"$value\")")
    }

    /** True only when the page answers that the mark is gone: a page that is busy (no answer) has not navigated. */
    private suspend fun leftDocument(webView: WebView): Boolean =
        evaluateJsSuspend(webView, "return window.__ddgNavMark ? 'y' : 'n';", 3000L).trim('"') == "n"

    /**
     * [execStep] for a step that may open another PAGE (a country picker that is a page of its own): the script dies with the old
     * document and would never answer, so the call is given up as soon as the document is gone ({stage: "navigated"}).
     */
    private suspend fun execWatched(webView: WebView, kind: String, params: JSONObject, host: String?): JSONObject = coroutineScope {
        markDoc(webView)
        val call = async { execStep(webView, kind, params, host) }
        while (call.isActive) {
            delay(500)
            if (call.isActive && leftDocument(webView)) {
                call.cancel()
                return@coroutineScope JSONObject().put("ok", false).put("stage", "navigated").put("err", "the page changed")
            }
        }
        call.await()
    }

    /** The control opened its list as a new page: pick the row there, and wait for the form to come back. */
    private suspend fun pickOnListPage(webView: WebView, step: RecordedStep, value: String, humanize: Boolean, multiIndex: Int): JSONObject {
        suspend fun settle() { waitForPageReady(webView); ensureExecutor(webView) }
        settle()
        val params = fillParams(step, value, humanize, multiIndex = multiIndex)
        var res = execWatched(webView, "pick", params, "")
        var rounds = 0
        while (res.optString("stage") == "scroll" && rounds++ < 40) {
            val sw = res.optJSONObject("swipe") ?: break
            if (!nativeSwipe(webView, sw)) break
            delay(500)
            res = execWatched(webView, "pick", params, "")
        }
        var chosen = res.optString("stage") == "navigated" || res.optBoolean("ok", false)
        val n = res.optJSONObject("native")
        if (!chosen && n != null) chosen = nativeTap(webView, n)
        if (!chosen) {
            markDoc(webView)
            return JSONObject().put("ok", false).put("err", "could not pick on the list page: " + res.optString("err"))
        }
        // the row click leads back to the form: give it a moment to start, then wait for it
        var waited = 0L
        while (res.optString("stage") != "navigated" && waited < 2500L && !leftDocument(webView)) { delay(250); waited += 250 }
        settle()
        markDoc(webView)   // this navigation belongs to the step: the run must not treat it as a reload and redo earlier steps
        val now = execStep(webView, "shown", fillParams(step, value, false), frameHostOf(step))
        if (now.optBoolean("found", false) && now.optString("text").isNotBlank() && !now.optBoolean("match", false)) {
            return JSONObject().put("ok", false).put("err", "picked on the list page, but the control shows \"${now.optString("text")}\" (wanted \"$value\")")
        }
        return JSONObject().put("ok", true).put("via", "list page")
    }

    private suspend fun runFieldStep(webView: WebView, step: RecordedStep, value: String, humanize: Boolean, multiIndex: Int = -1): JSONObject {
        val host = frameHostOf(step)
        var verifyHost = host
        val picker = VaultRepository.splitOrdinal(step.fieldType).first.let { it in PICKER_BASES && !it.startsWith("dob") }
        var res = if (picker) execWatched(webView, "fill", fillParams(step, value, humanize, multiIndex = multiIndex), host)
        else execStep(webView, "fill", fillParams(step, value, humanize, multiIndex = multiIndex), host)
        if (picker && !res.optBoolean("ok", false)) {
            // a page change that is only just starting: give it a moment before the page on screen is read as the old one
            if (res.optString("stage") != "navigated") delay(700)
            if (res.optString("stage") == "navigated" || leftDocument(webView)) return pickOnListPage(webView, step, value, humanize, multiIndex)
        }

        // 1) The trigger of a custom list ignored dispatched clicks (the list never opened): tap it for real, then pick.
        if (!res.optBoolean("ok", false) && res.optString("stage") == "open") {
            val trigger = res.optJSONObject("native")
            if (trigger != null && nativeTap(webView, trigger)) {
                delay(700)
                res = execStep(webView, "fill", fillParams(step, value, humanize, skipOpen = true, multiIndex = multiIndex), host)
                if (!res.optBoolean("ok", false) && res.optJSONObject("native") == null && host != null) {
                    // The list may be drawn outside the frame that holds its trigger: look for it in the top page.
                    val top = execStep(webView, "pick", fillParams(step, value, humanize, multiIndex = multiIndex), "")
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
            if (!acted) {
                // say WHICH move the app refused: without the numbers a refused drag and a page that ignores drags look the same
                val m = sw ?: tap
                if (m != null) res.put("err", res.optString("err") + " (refused: x=${m.optInt("x")} y=${m.optInt("y")} to ${m.optInt("y2")}, dpr=${m.optDouble("dpr")}, view ${webView.width}x${webView.height})")
                break
            }
            delay(150)   // the page script waits for the wheel to settle itself
            res = execStep(webView, "fill", fillParams(step, value, humanize, multiIndex = multiIndex), host)
        }

        // 1c) A long list (country codes) that will not scroll from script: real drags up the list, one page at a time
        var scrollRounds = 0
        while (!res.optBoolean("ok", false) && res.optString("stage") == "scroll" && scrollRounds < 40) {
            scrollRounds++
            val sw = res.optJSONObject("swipe") ?: break
            if (!nativeSwipe(webView, sw)) break
            delay(500)
            res = execStep(webView, "fill", fillParams(step, value, humanize, skipOpen = true, multiIndex = multiIndex), host)
            if (!res.optBoolean("ok", false) && res.optString("stage") != "scroll" && res.optJSONObject("native") == null && host != null) {
                val top = execStep(webView, "pick", fillParams(step, value, humanize, multiIndex = multiIndex), "")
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

    /** steps skipped during the current run, shown when it finishes */
    private val runSkipNotes = ArrayList<String>()

    private suspend fun runScriptExecution(
        script: AutomationScript,
        config: AutomationConfig,
        navigateFirstCycle: Boolean = true,
        resume: ResumePoint? = null,
    ) {
        if (resume == null) runSkipNotes.clear()
        var pendingResume = resume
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
            val rp = pendingResume; pendingResume = null
            if (rp == null) {
                recentFilled.clear()
                filledByBase.clear()
                generatedDobs.clear()
            }
            // fields of the same type on one page (two dates of birth...) each need their own value
            // The 2nd one gets its own data pool: "dob", "dob2", "dob3"...
            val needs = mutableMapOf<String, Int>()
            val slotOf = Array(script.steps.size) { "" }
            val seenOfType = mutableMapOf<String, Int>()
            val timeSlotOf = Array(script.steps.size) { "" }   // the time half of a "date and time" box: "time", "time2"...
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
                if (!CONFIRM_OF.containsKey(base) && !(script.tempEmail && (base == "otp" || base.startsWith("email")))) needs[pool] = 1   // a confirm box repeats its e-mail / phone / password: no data of its own
                if (DataGroupSuggester.wantsTime(st)) {
                    val t = (seenOfType["time"] ?: 0) + 1
                    seenOfType["time"] = t
                    timeSlotOf[i] = if (t > 1) "time$t" else "time"
                    needs[timeSlotOf[i]] = 1
                }
            }
            // a script with nothing to type from a dataset (only choices / clicks) runs with an empty profile
            val firstProfile = if (rp != null) rp.activeProfile
            else if (needs.isEmpty()) VaultRepository.acquireMergedProfile(config.groupNames, config.mode, needs, owner = this)
                ?: ActiveAutomationProfile(consumed = emptyMap(), fields = emptyMap())
            else VaultRepository.acquireMergedProfile(config.groupNames, config.mode, needs, owner = this)
            if (firstProfile == null) {
                updateStatus("All selected recurring groups are empty or used.")
                _dataExhaustedState.postValue(true)
                VaultRepository.releaseReservations(this)
                updateState(AutomationState.WAITING_DATA_EXHAUSTED)
                return
            }

            var activeProfile: ActiveAutomationProfile = firstProfile

            val defaultProfile = if (rp != null) rp.defaultProfile
            else if (!config.defaultGroupName.isNullOrBlank() && !config.groupNames.contains(config.defaultGroupName)) {
                VaultRepository.acquireMergedProfile(listOf(config.defaultGroupName), "default", needs)
            } else activeProfile

            updateState(AutomationState.NAVIGATING)
            // Resume: the page is where the run left it; never reload it (the typed values would be lost)
            val loadedNew = if (rp != null) false else {
                updateStatus("Loading ${script.url}...")
                markDoc(webView)
                ensureOnUrl(webView, script.url, forceReload = !isFirst || navigateFirstCycle || needsFrames)
            }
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

            if (script.tempEmail && (rp == null || testMail == null) && !openTestMail(script)) {
                updateState(AutomationState.ERROR)
                VaultRepository.releaseReservations(this)
                return
            }

            var lastError = ""
            var skippedSteps = rp?.skippedSteps ?: 0
            var stepIdx = rp?.stepIdx ?: 0
            var segmentStart = rp?.segmentStart ?: 0       // first step since the last navigation: replayed if the page reloads under us
            var reloadRecoveries = rp?.reloadRecoveries ?: 0
            val typedText = ArrayList<Pair<Int, String>>(rp?.typedText ?: emptyList())   // text boxes typed this pass (a country pick may wipe them)
            val loopPass = HashMap<String, Int>(rp?.loopPass ?: emptyMap())   // loop step id -> passes of its block already done this cycle
            var loopJumpTo = -1

            while (stepIdx < script.steps.size) {
                loopJumpTo = -1
                val step = script.steps[stepIdx]
                dialogAnswer = step.dialogAnswer
                if (!scope.isActive) {
                    Log.d(TAG, "runScriptExecution: scope cancelled at step $stepIdx")
                    return
                }
                // where a Pause would leave us: this step is redone on Resume
                resumePoint = ResumePoint(script, stepIdx, segmentStart, activeProfile, defaultProfile, ArrayList(typedText), HashMap(loopPass), skippedSteps, reloadRecoveries)
                if (step.kind == StepKind.Field || step.kind == StepKind.ClickNext) {
                    if (!docAlive(webView)) {
                        // the page reloaded / navigated by itself: whatever was typed into the old page is gone
                        updateStatus("Page reloaded, waiting for it...")
                        waitForPageReady(webView)
                        ensureExecutor(webView)
                        markDoc(webView)
                        // a page that changes shortly after a click was changed BY the click (a slow redirect): carry on, never click again
                        val byClick = stepIdx > 0 && script.steps[stepIdx - 1].kind == StepKind.ClickNext && System.currentTimeMillis() - lastClickAt < 8_000L
                        if (byClick) segmentStart = stepIdx
                        if (!byClick && stepIdx > segmentStart && reloadRecoveries < 3) {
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
                        // a code step asks the person when it was recorded so, and also when no data holds a code for it (a step whose
                        // type was changed to "OTP" by hand, or an older script): a run must not skip the box in silence
                        val isCode = VaultRepository.splitOrdinal(step.fieldType).first == "otp"
                        val fromMail = testMailValue(step, stBase)
                        if (isCode && fromMail == null && headless && (step.customValue.isBlank() || step.customValue == ASK_ME) &&
                            (step.customValue == ASK_ME || resolveFieldValue(step, activeProfile, defaultProfile, slotOf[stepIdx]).isBlank())) {
                            updateStatus("This step needs a code typed by a person. Run the script visibly.")
                            updateState(AutomationState.ERROR)
                            VaultRepository.releaseReservations(this)
                            return
                        }
                        val asksCode = isCode && fromMail == null && (step.customValue == ASK_ME ||
                            (step.customValue.isBlank() && resolveFieldValue(step, activeProfile, defaultProfile, slotOf[stepIdx]).isBlank()))
                        val valToFill = if (asksCode) {
                            updateStatus("Waiting for the verification code...")
                            Log.d(TAG, "field step ${stepIdx + 1}: asking the person for the verification code")
                            awaitOtp(step.displayLabel) ?: run {
                                updateStatus("No verification code entered: stopped.")
                                stopAutomation()
                                return
                            }
                        } else fromMail ?: mirrored ?: withTime(resolveFieldValue(step, activeProfile, defaultProfile, slotOf[stepIdx]), timeSlotOf[stepIdx], activeProfile, defaultProfile)
                        updateStatus("Filling ${step.displayLabel}" + (if (slotOf[stepIdx].isNotBlank()) " [${slotOf[stepIdx]}]" else "") + "...")
                        Log.d(TAG, "field step ${stepIdx + 1}: type=${step.fieldType} slot=${slotOf[stepIdx]} value=$valToFill")
                        if (config.humanize) delay(Random.nextLong(500, 3000))

                        val res = runFieldValues(webView, step, valToFill, config.humanize)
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
                                    if (timeSlotOf[k].isNotBlank()) pools.add(timeSlotOf[k])
                                    val ordN = VaultRepository.splitOrdinal(slotOf[k]).second
                                    pools.add(if (base == "dobyear" || base == "dobmonth" || base == "dobday") "dob" + (if (ordN > 1) ordN.toString() else "") else slotOf[k])
                                }
                                for (b in bases) filledByBase.remove(b)
                                if (pools.isNotEmpty()) {
                                    VaultRepository.markProfileUsed(activeProfile)
                                    val loopGroups = config.groupNames.filter { gn ->
                                        VaultRepository.getGroup(gn)?.let { g -> g.entries.any { !it.used && it.value.isNotBlank() && VaultRepository.effectiveType(it, g.name) in pools } } == true
                                    }
                                    val next = if (loopGroups.isEmpty()) null else VaultRepository.acquireMergedProfile(loopGroups, config.mode, pools.associateWith { 1 }, owner = this)
                                    if (next == null) {
                                        updateStatus("Loop stopped: not enough data for round ${done + 1}.")
                                        _dataExhaustedState.postValue(true)
                VaultRepository.releaseReservations(this)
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

                    StepKind.RefreshPage -> {
                        updateStatus("Refreshing the page...")
                        markDoc(webView)
                        withContext(Dispatchers.Main) { webView.reload() }
                        // wait until the NEW document has replaced the old one, then until it has loaded
                        var w = 0L
                        while (w < 6000L && docAlive(webView)) { delay(200); w += 200 }
                        waitForPageReady(webView)
                        ensureExecutor(webView)
                        markDoc(webView)
                        segmentStart = stepIdx + 1   // what was typed before the refresh is gone on purpose: never redo it
                        true
                    }

                    StepKind.CaptchaWait -> {
                        resumePoint = resumePoint?.copy(stepIdx = stepIdx + 1)   // after the person solved it: carry on with the NEXT step
                        _captchaState.postValue(true)
                        updateState(AutomationState.WAITING_CAPTCHA_HUMAN)
                        return
                    }

                    StepKind.ClickNext -> {
                        updateState(AutomationState.CLICKING_NEXT)
                        updateStatus("Clicking ${step.displayLabel}...")
                        if (config.humanize) delay(Random.nextLong(500, 3000))

                        // "Use BOTSWANA" after picking a country: the page only asks when the pick CHANGED something. If the site already
                        // had that country, no such button appears and there is nothing to confirm.
                        val onlyIfAsked = isPickConfirm(script.steps, stepIdx)
                        val res = execStep(webView, "click", clickParams(step).apply { if (onlyIfAsked) put("waitMs", PICK_CONFIRM_WAIT_MS) }, frameHostOf(step))
                        val ok = res.optBoolean("ok", false)
                        if (!ok && onlyIfAsked && res.optString("err").contains("click target not found")) {
                            Log.d(TAG, "ClickNext '${step.displayLabel}': the page did not ask to confirm the pick, carrying on")
                        } else if (ok) {
                            Log.d(TAG, "ClickNext '${step.displayLabel}' succeeded via ${res.optString("via").ifBlank { "unknown" }}")
                            updateStatus("Waiting for page...")
                            lastClickAt = System.currentTimeMillis()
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
                        // lastError is only set by a failure that matters: an unasked confirmation is not one
                        ok || (onlyIfAsked && lastError.isBlank())
                    }
                }

                if (!stepOk) {
                    // One step that does not work (a date wheel that never answers, a field the page removed) must not throw away the
                    // steps that would still work: wait a moment, skip it, carry on with the next one.
                    val msg = ("Skipped step ${stepIdx + 1}: ${step.displayLabel}" +
                        if (lastError.isNotBlank()) " — $lastError" else "").take(160)
                    Log.w(TAG, "runScriptExecution: $msg")
                    skippedSteps++
                    runSkipNotes.add("${stepIdx + 1}. ${step.displayLabel}")
                    updateStatus(msg)
                    delay(STEP_FAIL_WAIT_MS)
                }
                stepIdx = if (loopJumpTo >= 0) loopJumpTo else stepIdx + 1
            }

            resumePoint = null
            if (script.openVerifyLink) openVerificationLink(webView, script)
            VaultRepository.markProfileUsed(activeProfile)
            completed++
            hudCompleted = completed
            updateProgress(completed, config.targetRepeatCount)
            Log.d(TAG, "runScriptExecution: cycle complete $completed / ${config.targetRepeatCount} (skipped steps: $skippedSteps)")
            delay(500)
        }

        closeTestMail()
        VaultRepository.releaseReservations(this)
        updateState(AutomationState.COMPLETED)
        updateStatus("Finished $completed / ${config.targetRepeatCount}" +
            if (runSkipNotes.isNotEmpty()) " - skipped ${runSkipNotes.size} step(s): " + runSkipNotes.joinToString("; ").take(160) else "")
        removeExecutorScript()
        webView.evaluateJavascript("try { window.__automation_active = false; } catch(_) {}", null)
        onAutomationFinished?.invoke(completed)
    }

    private suspend fun runAutomationLoop(config: AutomationConfig, navigateFirstCycle: Boolean) {
        val webView = currentWebView?.get() ?: return
        val targetUri = if (config.targetUrl.startsWith("http")) config.targetUrl else "https://${config.targetUrl}"
        var isFirst = true
        while (hudCompleted < config.targetRepeatCount && scope.isActive) {
            val activeProfile = VaultRepository.acquireMergedProfile(config.groupNames, config.mode, owner = this)
            if (activeProfile == null) {
                _dataExhaustedState.postValue(true)
                VaultRepository.releaseReservations(this)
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
        mountHudOverlayIfNeeded(webView)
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

    private fun cookiesOf(webView: WebView): CookieManager =
        if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) WebViewCompat.getProfile(webView).cookieManager
        else CookieManager.getInstance()

    private fun storageOf(webView: WebView): WebStorage =
        if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) WebViewCompat.getProfile(webView).webStorage
        else WebStorage.getInstance()

    // ---- temporary e-mail (Emailnator) ----
    private fun closeTestMail() {
        val old = testMail ?: return
        testMail = null
        CoroutineScope(Dispatchers.IO).launch { try { old.close() } catch (_: Exception) {} }
    }

    /** false = the script needs a mail address and none could be created (service down or hourly limit reached). */
    private suspend fun openTestMail(script: AutomationScript): Boolean {
        closeTestMail()
        val wanted = script.openVerifyLink || script.steps.any {
            val b = VaultRepository.splitOrdinal(it.fieldType).first.lowercase()
            it.kind == StepKind.Field && (b == "otp" || b.startsWith("email"))
        }
        if (!wanted) return true
        updateStatus("Creating a temporary e-mail inbox...")
        val host = script.host.removePrefix("www.")
        val handler = EmailVerificationHandler(EmailnatorProvider(), VerificationDomainAllowlist(listOf(host)), { Log.d(TAG, it) })
        return try {
            val address = handler.createInbox()
            testMail = handler
            updateStatus("Temporary e-mail: $address")
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            updateStatus("Stopped: no temporary e-mail. ${e.message}")
            false
        }
    }

    /** The inbox address for an e-mail box, the received code for an "otp" box; null = not a mail field. */
    private suspend fun testMailValue(step: RecordedStep, base: String): String? {
        val mail = testMail ?: return null
        if (step.customValue.isNotBlank() && step.customValue != ASK_ME) return null
        val b = base.lowercase()
        if (b.startsWith("email")) return mail.address
        if (b != "otp") return null
        updateStatus("Waiting for the code in ${mail.address}...")
        return try {
            (mail.extractOtp(mail.awaitMessage(90_000L)) as? OtpResult.Found)?.code.also {
                if (it == null) updateStatus("A message arrived, but no single code could be read from it")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            updateStatus("No code: ${e.message}")
            null
        }
    }

    /** Opens the link from the verification mail, only when it points at the script's own site. */
    private suspend fun openVerificationLink(webView: WebView, script: AutomationScript) {
        val mail = testMail ?: return
        updateStatus("Waiting for the verification link...")
        try {
            when (val link = mail.extractVerificationLink(mail.awaitMessage(90_000L))) {
                is EmailVerificationHandler.LinkResult.Allowed -> {
                    markDoc(webView)
                    webView.loadUrl(link.url)
                    delay(500)
                    waitForPageReady(webView)
                    updateStatus("Verification link opened")
                }
                is EmailVerificationHandler.LinkResult.NeedsApproval ->
                    updateStatus("Link not opened: it does not point at ${script.host}")
                EmailVerificationHandler.LinkResult.None -> updateStatus("The message has no link")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            updateStatus("No verification link: ${e.message}")
        }
    }

    private fun clearTabData(webView: WebView) {
        try {
            val url = webView.url.orEmpty()
            if (url.isNotBlank()) {
                val cm = cookiesOf(webView)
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
                    storageOf(webView).deleteOrigin(origin)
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
            cookiesOf(webView).removeAllCookies(null)
            cookiesOf(webView).flush()
            storageOf(webView).deleteAllData()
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

    private var lastClickAt = 0L

    /** Nothing is under way after a click: no request running and no element added or removed for half a second. */
    private suspend fun clickSettled(webView: WebView): Boolean {
        if (withContext(Dispatchers.Main) { webView.progress } < 100) return false
        val idle = try {
            evaluateJsSuspend(webView, "var w=window,n=Date.now(),o=w.__ddgNet;if(!o||!w.__ddgMo)return 'n';return ((o.n===0||n-o.t>6000)&&n-w.__ddgLast>500)?'y':'n';", 2000L)
        } catch (_: Exception) { "n" }
        return idle.trim('"') == "y"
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
            // most clicks stay on the page: once nothing is loading or being built, there is nothing to wait for
            if (waited >= 1_000L && clickSettled(webView)) return false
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
        "var busy=false,netBusy=false;" +
        (if (checkBusy) "try{var _o=w.__ddgNet;if(_o&&_o.n>0&&(now-_o.t)<6000){busy=true;netBusy=true;}}catch(e){}try{var q=document.querySelectorAll('[aria-busy=\"true\"],[role=progressbar],[class*=spinner i],[class*=loader i],[class*=loading i],[class*=skeleton i]');" +
            "for(var i=0;i<30&&i<q.length&&!busy;i++){var r=q[i].getBoundingClientRect(),cs=getComputedStyle(q[i]);" +
            "if(r.width>24&&r.height>24&&cs.visibility!=='hidden'&&cs.display!=='none'&&cs.opacity!=='0'&&q[i].offsetParent!==null){busy=true;break;}}}catch(e){}" else "") +
        // a blank / not-yet-rendered page (SPA still booting) is NOT ready: wait for real content
        "var content=false;try{var b=document.body;content=!!b&&((b.innerText||'').trim().length>15||!!document.querySelector('input:not([type=hidden]),select,textarea,button'));}catch(e){}" +
        "if(!content)return 'wait';" +
        "if(document.readyState==='loading')return 'wait';" +
        "if(document.readyState!=='complete')return 'interactive';" +
        // a "loading" element with no request running and nothing changing for 5 s is decoration, not work: do not sit it out
        "if(busy&&(netBusy||(now-w.__ddgLast)<5000))return 'busy';" +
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
                evaluateJsSuspend(webView, "return (function(){" + readyProbeJs(quietMs, checkBusy && waited < 30_000L) + "})();", 2500L).trim('"')
            } catch (_: Exception) { "wait" }
            val now = System.currentTimeMillis()
            if (state == "ok" && progress >= 100) {
                Log.d(TAG, "Page ready: progress=$progress waited=${waited}ms")
                return
            }
            // content is there but readyState never reaches "complete" (a hanging tracker): do not wait for it forever
            if (state == "interactive" && waited >= 8_000L) {
                Log.d(TAG, "Page usable: still interactive, progress=$progress waited=${waited}ms")
                return
            }
            // an almost empty page (image / canvas only) that the browser says is loaded
            if (state == "wait" && progress >= 100 && waited >= 10_000L) {
                Log.d(TAG, "Page usable: loaded but little content, waited=${waited}ms")
                return
            }
            if (state == "ok" || state == "loaded" || state == "busy") {
                if (loadedSince == 0L) loadedSince = now
                // "loaded": content is there but the page keeps changing (ticker / ads): short grace period.
                // "busy": a spinner / skeleton / request is really running: wait much longer before giving up.
                // the quick check between two steps (checkBusy off) does not sit out a page that never stops changing (ads, tickers)
                val grace = if (state == "busy") 25_000L else if (progress >= 100) (if (checkBusy) 2_500L else 700L) else 4_000L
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
        // removed on cancel too: execWatched gives up a call whose document is gone
        val result = try { withTimeoutOrNull(timeoutMs) { deferred.await() } } finally { asyncBridge.pending.remove(callId) }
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
        clearPendingSession(); fidAlias.clear(); stepOrigin.clear(); stepPage.clear(); lastDdBase = ""   // a new recording never inherits a pending dropdown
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
        hudRecorderReady = false
        hudRecorderNote = null
        recorderHeld = true
        hudMode = HudMode.Recording
        hudVisible = true
        Log.d(TAG, "startRecording: url=$url, host=$hudRecordingHost")
        installRecorder(webView)
        startRecorderPoll()
        mainHandler.postDelayed({ recorderHeld = false }, 2500)   // never stay "Starting" if the step below does not run
        webView.postDelayed({
            if (hudMode == HudMode.Recording && hudRecordingPhase == RecordingPhase.Capturing) {
                loadRecorder()?.let { webView.evaluateJavascript(it) { Log.d(TAG, "Recorder injected (delayed in startRecording)") } }
                checkRecorderHealth(webView)
                reloadFramesForRecorder(webView)   // releases the hold once it knows how many frames it restarted
            } else recorderHeld = false
        }, 600)
    }

    /**
     * The recorder reaches iframes through the document-start script, which only applies to frames that load AFTER it is
     * registered. Instead of asking for a full page reload (which would close a login modal), reload only the visible
     * http(s) iframes; the page itself and its modal state stay as they are.
     */
    private fun reloadFramesForRecorder(webView: WebView) {
        webView.evaluateJavascript(
            "(function(){var n=0;try{var fs=document.querySelectorAll('iframe');window.__ddgFramesPending=0;" +
                "var done=function(){if(window.__ddgFramesPending>0)window.__ddgFramesPending--;};" +
                "for(var i=0;i<fs.length;i++){var f=fs[i];var r=f.getBoundingClientRect();var s=f.getAttribute('src')||'';" +
                "if(r.width>80&&r.height>80&&/^(https?:)?\\/\\//i.test(s)){window.__ddgFramesPending++;f.addEventListener('load',done,{once:true});f.src=f.src;n++;}}" +
                "setTimeout(function(){window.__ddgFramesPending=0;},6000);}catch(e){}return n;})()"
        ) { v ->
            recorderHeld = false
            val n = v?.trim('"')?.toIntOrNull() ?: 0
            if (n > 0 && hudMode == HudMode.Recording) showRecorderNote("Attaching to $n embedded frame(s)\u2026", "#2563EB")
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
        clearPendingSession(); fidAlias.clear()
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
    private var ackTab: String? = null   // the tab whose tap is being handled (set by onRecorderElementCaptured, main thread)
    private fun webViewOfTab(tabId: String?): WebView? = tabId?.let { webViewByTab[it]?.get() } ?: activeTabId?.let { webViewByTab[it]?.get() } ?: currentWebView?.get()
    private fun ackRecorder(seq: Int, ok: Boolean, msg: String) {
        if (seq < 0) return
        val webView = webViewOfTab(ackTab) ?: return
        Log.d(TAG, "ack tab=$ackTab seq=$seq ok=$ok msg=$msg")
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
        mainHandler.postDelayed(r, 100)
    }

    private fun stopRecorderPoll() {
        recorderPoll?.let { mainHandler.removeCallbacks(it) }
        recorderPoll = null
    }

    private fun pollRecorderOnce() {
        val pollTab = activeTabId
        val webView = webViewOfTab(pollTab) ?: return
        webView.evaluateJavascript(
            "(function(){try{return window.__automationRecorderStatus ? window.__automationRecorderStatus() : '';}catch(e){return '';}})()"
        ) { raw -> onRecorderStatus(raw) }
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
                    onRecorderElementCaptured(arr.getJSONObject(i).toString(), pollTab)
                }
            } catch (e: Exception) {
                Log.w(TAG, "recorder poll parse fail: ${e.message}")
            }
        }
    }

    private fun onRecorderStatus(raw: String?) {
        if (hudMode != HudMode.Recording) return
        val status = try {
            (JSONTokener(raw.orEmpty()).nextValue() as? String)?.takeIf { it.isNotBlank() }?.let { JSONObject(it) }
        } catch (_: Exception) { null }
        // no status = the page has no recorder yet (a new page is still loading)
        hudRecorderReady = !recorderHeld && status?.optBoolean("ready", false) == true
        val note = status?.optJSONObject("note") ?: return
        val text = sanitizeString(note.optString("t", ""), 140)
        if (text.isNotBlank()) showRecorderNote(text, note.optString("c", ""))
    }

    fun onRecorderElementCaptured(json: String, tabId: String?) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { onRecorderElementCaptured(json, tabId) }
            return
        }
        val seq = peekRecorderSeq(json)
        ackTab = tabId
        Log.d(TAG, "tap received tab=$tabId seq=$seq")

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
            if (kindRaw.equals("session", ignoreCase = true)) {
                val sf = fidOf(obj.optString("fid", ""))
                if (obj.optString("op") == "open") {
                    val u = sanitizeString(obj.optString("url", ""), 300).ifBlank { webViewOfTab(tabId)?.url.orEmpty() }
                    ddSession = DdSession(sf, sanitizeString(obj.optString("type", ""), 30), u, sanitizeString(obj.optString("css", ""), 300), System.currentTimeMillis())
                    Log.d(TAG, "Session: open fid=$sf type=${ddSession?.type} opener=$u tab=$tabId")
                } else if (ddSession?.fid == sf) { Log.d(TAG, "Session: end fid=$sf tab=$tabId"); ddSession = null }
                ackRecorder(seq, true, "pending session")
                return
            }
            // the person picked an option in a recorded drop-down AFTER tapping it: remember what was chosen
            if (kindRaw.equals("update", ignoreCase = true) && obj.optString("op") == "choice") {
                val fh = sanitizeString(obj.optString("frameHost", ""), 120)
                val css = sanitizeString(obj.optString("cssSelector", ""), 500)
                val key = if (fh.isNotBlank()) "$FRAME_PREFIX$fh$FRAME_SUFFIX$css" else css
                val chosen = sanitizeString(obj.optString("chosen", ""), 600)
                // makeChoice: a small list (a few options, no scrolling) was opened and one option picked: whatever the tap was first
                // recorded as (a button, "country code" by mistake...) is a CHOICE that remembers the option
                val makeChoice = obj.optBoolean("makeChoice", false)
                // the unique id the recorder gave this tap: a pick can only ever update the step of the control that was tapped
                val fid = fidOf(obj.optString("fid", ""))
                val target = if (fid.isNotBlank()) hudRecordedSteps.lastOrNull { it.fid == fid && (it.kind == StepKind.Field || it.kind == StepKind.ClickNext) }
                else hudRecordedSteps.lastOrNull { it.kind == StepKind.Field && it.fieldType == "choice" && it.cssSelector == key }
                    ?: if (makeChoice) hudRecordedSteps.lastOrNull { (it.kind == StepKind.ClickNext || it.kind == StepKind.Field) && it.cssSelector == key } else null
                if (target == null || chosen.isBlank()) { ackRecorder(seq, false, "no choice step to update"); return }
                hudRecordedSteps = hudRecordedSteps.map {
                    if (it.id != target.id) it
                    else if (it.fieldType == "choice") it.copy(buttonLabel = chosen)
                    else it.copy(kind = StepKind.Field, fieldType = "choice", buttonLabel = chosen, verified = true,
                        displayLabel = sanitizeString("Choose " + choiceFieldName(it, obj, chosen), 100))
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
                val fidR = fidOf(obj.optString("fid", ""))
                val target = if (fidR.isNotBlank()) hudRecordedSteps.lastOrNull { it.fid == fidR && (it.kind == StepKind.ClickNext || it.kind == StepKind.Field) }
                else hudRecordedSteps.lastOrNull { (it.kind == StepKind.ClickNext || it.kind == StepKind.Field) && it.cssSelector == key }
                if (target == null || t.isBlank()) { ackRecorder(seq, false, "no step to retype"); return }
                val sameBefore = hudRecordedSteps.count {
                    it.id != target.id && it.kind == StepKind.Field && VaultRepository.splitOrdinal(it.fieldType).first == VaultRepository.splitOrdinal(t).first
                }
                val ord = sameBefore + 1
                val canon = if (ord in 2..9) t + ord else t
                var lbl = FieldTypeMapper.stepName(t, "")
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
            lastRecordedAt = now

            val basePlain = when {
                stepKind != StepKind.Field -> ""
                learnedType != null -> learnedType
                looksLike.lowercase() in PASS_THROUGH_TYPES -> looksLike.lowercase()
                else -> FieldTypeMapper.normalizeLooksLike(looksLike)
            }
            // a date box that is not about a birth ("Check-in", "Date and time") is still a date field (dob, dob2...), but keeps the page's words as its name
            val otherDate = basePlain == "dob" && learnedType == null && (isOtherDate(obj.optString("displayLabel", ""), name, domId) ||
                (obj.optString("domType").lowercase() in setOf("datetime-local", "month", "week") && !BIRTH_WORDS.containsMatchIn("${obj.optString("displayLabel", "")} $name $domId")))
            val baseNow = VaultRepository.splitOrdinal(basePlain).first
            val curUrl = webViewOfTab(tabId)?.url.orEmpty()
            // the same dropdown again: same type + same frame + same selector (or same label on the same origin, or within 1.5 s: zomato's flag and +NN are two taps of ONE control)
            if (stepKind == StepKind.Field && baseNow in DD_TYPES) {
                val frameTag = if (frameHost.isNotBlank()) "$FRAME_PREFIX$frameHost$FRAME_SUFFIX" else ""
                fun sameFrame(s: RecordedStep) = if (frameTag.isNotBlank()) s.cssSelector.startsWith(frameTag) else !s.cssSelector.startsWith(FRAME_PREFIX)
                val lbl = obj.optString("displayLabel", "").trim()
                val origin = originOf(curUrl)
                val distinctControl = obj.optBoolean("distinctControl", false)
                val dup = hudRecordedSteps.lastOrNull {
                    it.kind == StepKind.Field && VaultRepository.splitOrdinal(it.fieldType).first == baseNow && sameFrame(it) && (
                        it.cssSelector == storedCss ||
                        // a control the recorder saw as ANOTHER element than the dropdowns recorded before it (a second "Select Country") is
                        // a step of its own: the rules below only fold the taps of ONE control (its flag, arrow, inner box)
                        (!distinctControl && (
                            (lbl.isNotBlank() && origin.isNotBlank() && stepOrigin[it.id] == origin && it.displayLabel.contains(lbl, true)) ||
                            // a country / dial-code / currency picker exists once per page: reopened after its list page, the control shows the last pick
                            (baseNow in ONCE_PER_PAGE && curUrl.isNotBlank() && stepPage[it.id] == pageKey(curUrl)) ||
                            (baseNow == lastDdBase && lastDdFrame == frameTag && now - lastDdAt < 1500L))))
                }
                if (dup != null) {
                    lastDdAt = now; lastDdBase = baseNow; lastDdFrame = frameTag
                    if (fidIn.isNotBlank() && fidIn != dup.fid) fidAlias[fidIn] = dup.fid
                    Log.d(TAG, "DROPPED tap: same dropdown as step #${dup.sequenceIndex} (type=$baseNow css=$storedCss tab=$tabId)")
                    ackRecorder(seq, false, "same dropdown")
                    return
                }
                lastDdAt = now; lastDdBase = baseNow; lastDdFrame = frameTag
            }
            // The box that repeats the e-mail / phone / password right above it is a CONFIRM box ("Confirm Password"), not "password 2".
            // A real second e-mail / password of the page (its own pair) is still "email 2".
            val plainType = if (basePlain == "email" || basePlain == "phone" || basePlain == "password") {
                val prev = hudRecordedSteps.lastOrNull()?.takeIf { it.kind == StepKind.Field }
                val prevSame = prev != null && VaultRepository.splitOrdinal(prev.fieldType).first == basePlain
                val words = listOf(obj.optString("displayLabel"), obj.optString("placeholder"), obj.optString("ariaLabel"), name).joinToString(" ")
                val saysConfirm = Regex("(confirm|re-?\\s?enter|re-?\\s?type|repeat|verify|again)", RegexOption.IGNORE_CASE).containsMatchIn(words)
                // without such words, the box right after one of the same type is a confirm box only when it is that box REPEATED:
                // "Current password" then "New password", or a second phone box with its own caption, are not
                val repeated = prevSame && prev != null && prev.placeholder.trim().equals(obj.optString("placeholder").trim(), true) &&
                    prev.ariaLabel.trim().equals(obj.optString("ariaLabel").trim(), true)
                val tagNow = sanitizeString(obj.optString("frameHost", ""), 120).let { if (it.isNotBlank()) "$FRAME_PREFIX$it$FRAME_SUFFIX" else "" }
                val samePage = prev != null && (if (tagNow.isNotBlank()) prev.cssSelector.startsWith(tagNow) else !prev.cssSelector.startsWith(FRAME_PREFIX))
                val newOrOld = Regex("\\b(new|current|old)\\b", RegexOption.IGNORE_CASE).containsMatchIn(words)
                if (saysConfirm || (repeated && samePage && !newOrOld)) "confirm$basePlain" else basePlain
            } else basePlain
            // A second field of the same type on this page becomes "dob2", "email2"...: it has its own data pool.
            val sameBefore = if (plainType.isBlank()) 0 else hudRecordedSteps.count {
                it.kind == StepKind.Field && VaultRepository.splitOrdinal(it.fieldType).first == VaultRepository.splitOrdinal(plainType).first
            }
            val ordinal = sameBefore + 1
            val canonicalType = if (ordinal in 2..9 && plainType != "choice" && plainType != "checkbox") plainType + ordinal else plainType
            val chosenNow = sanitizeString(obj.optString("chosen", ""), 90)
            // A tick box is named by what the recording DID to it: "Tick: Receive product updates" / "Untick: Receive promotional offers"
            val tickName = if (stepKind == StepKind.Field && obj.has("ticked") &&
                VaultRepository.splitOrdinal(plainType.lowercase()).first.endsWith("checkbox")
            ) tickStepName(obj.optBoolean("ticked", true), obj.optString("displayLabel", "")) else ""
            val pageLabel = obj.optString("displayLabel", "").replace(Regex("[\\s*:]+$"), "").trim()
            var rawLabel = when {
                tickName.isNotBlank() -> tickName
                stepKind == StepKind.ClickNext -> obj.optString("buttonLabel", "Next button")
                plainType == "checkbox" -> FieldTypeMapper.fieldRowLabel("checkbox", pageLabel)
                plainType == "choice" -> "Choose " + choiceLabel(obj, chosenNow)
                // any other date ("Start date", "Check-in", "Target comparison date") is named by the page's own words, not "Date Of Birth"
                otherDate && pageLabel.isNotBlank() -> pageLabel.take(40) + " Input"
                // the step is named by what the box was DETECTED to be; the page's own words only when nothing was detected
                else -> FieldTypeMapper.stepName(plainType, pageLabel)
            }
            if (ordinal in 2..9 && stepKind == StepKind.Field && plainType != "choice" && plainType != "checkbox" && tickName.isBlank() &&
                !(otherDate && pageLabel.isNotBlank()) && !(plainType == "text" && FieldTypeMapper.pageName(pageLabel) != null)) {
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
                // a verification code only exists after the form was submitted: it is asked for during the run
                customValue = when {
                    stepKind == StepKind.Field && canonicalType == "otp" -> ASK_ME
                    // a tick box the recording LEFT UNTICKED (it was ticked and got unticked): the replay unticks it too
                    stepKind == StepKind.Field && VaultRepository.splitOrdinal(canonicalType.lowercase()).first.endsWith("checkbox") &&
                        obj.has("ticked") && !obj.optBoolean("ticked", true) -> "false"
                    else -> ""
                },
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
            stepOrigin[step.id] = originOf(curUrl)
            stepPage[step.id] = pageKey(curUrl)
            hudRecordedSteps = hudRecordedSteps + step
            Log.d(TAG, "Recorded step #${step.sequenceIndex} kind=$stepKind label=$displayLabel")
            ackRecorder(seq, true, "#${step.sequenceIndex}" + if (frameHost.isNotBlank()) " (in frame)" else "")
        } catch (e: Exception) {
            Log.e(TAG, "onRecorderElementCaptured parse fail: ${e.message}")
            ackRecorder(seq, false, "error: ${e.message}")
        }
    }

    /** "Tick: Receive product updates" / "Untick: Receive promotional offers": the label is shortened to about 30 characters with "…". */
    private fun tickStepName(ticked: Boolean, label: String): String {
        val word = if (ticked) "Tick" else "Untick"
        val clean = label.replace(Regex("[\\s*:]+$"), "").replace(Regex("\\s+"), " ").trim()
        if (clean.isBlank() || clean.equals("Element", true) || clean.equals("Checkbox", true)) return "$word checkbox"
        val short = if (clean.length > 30) clean.take(29).trimEnd() + "…" else clean
        return "$word: $short"
    }

    /** The NAME of the field a choice belongs to ("Country", "State"), never the value it currently shows ("India", "Select State"). */
    private fun choiceFieldName(step: RecordedStep, obj: JSONObject, chosen: String): String {
        val base = VaultRepository.splitOrdinal(step.fieldType.lowercase()).first
        val byType = mapOf("country" to "Country", "countrycode" to "Country Code", "state" to "State", "city" to "City", "currency" to "Currency",
            "gender" to "Gender", "dobyear" to "Year", "dobmonth" to "Month", "dobday" to "Day")[base]
        if (byType != null) return byType
        val old = step.displayLabel.removePrefix("Choose ").removeSuffix(" Input").trim()
        fun clean(x: String) = x.replace(Regex("^(select|choose|pick)\\s+", RegexOption.IGNORE_CASE), "").trim()
        val cand = clean(choiceLabel(obj, chosen, true))
        if (cand.isNotBlank() && cand != "dropdown" && !cand.equals(chosen, true)) return cand
        val o = clean(old)
        return if (o.isNotBlank() && !o.equals(chosen, true) && o != "Element" && o != "Button") o else "dropdown"
    }

    /** "Expertise Beginner Intermediate Expert" (a drop-down's whole text) -> "Expertise". */
    private fun choiceLabel(obj: JSONObject, chosen: String, full: Boolean = false): String {
        var l = obj.optString("displayLabel", "").replace(Regex("[▾▼▴▲▸►⌄]"), "").replace(Regex("([a-z])([A-Z])"), "$1 $2").replace(Regex("[_-]+"), " ").trim()
        // "Choose Select your super hero's" -> "Choose super hero's"
        val bare = l.replace(Regex("^(please\\s+)?(select|choose|pick)\\s+((your|the|a|an)\\s+)?", RegexOption.IGNORE_CASE), "")
        if (bare.length >= 3) l = bare.replaceFirstChar { it.uppercase() }
        l = l.replace(Regex("^(ddl|drp|cmb|sel|lst|txt|chk)\\s+", RegexOption.IGNORE_CASE), "").replaceFirstChar { it.uppercase() }
        if (chosen.isNotBlank()) {
            val idx = l.indexOf(chosen, ignoreCase = true)
            if (idx > 1) l = l.substring(0, idx).trim()
        }
        l = l.replace(Regex("[\\s*:?]+$"), "")
        if (full && l.isNotBlank() && l != "Element") return l.take(60)
        if (l.length > 32) {
            // a whole question ("What is your current flying solution?"): shorten it, never swap it for an unrelated attribute ("text")
            val cut = l.take(30).let { c -> if (c.contains(' ')) c.substringBeforeLast(' ') else c }
            l = cut.trim() + "…"
        }
        if (l.isBlank() || l == "Element") {
            l = listOf(obj.optString("ariaLabel"), obj.optString("placeholder"), obj.optString("name").replace(Regex("[_\\-\\[\\]]+"), " "))
                .map { it.trim() }.firstOrNull { it.isNotBlank() && it.length <= 32 } ?: "dropdown"
        }
        return l.take(32)
    }

    fun removeRecordedStep(id: String) {
        if (hudMode != HudMode.Recording) return
        val gone = hudRecordedSteps.firstOrNull { it.id == id }
        hudRecordedSteps = hudRecordedSteps.filterNot { it.id == id }.mapIndexed { i, s -> s.copy(sequenceIndex = i + 1) }
        // the page remembers which fields already are steps (a second tap on one adds nothing): a deleted step must make its field recordable again
        val fids = buildSet {
            gone?.fid?.takeIf { it.isNotBlank() }?.let { add(it) }
            if (gone != null) fidAlias.forEach { (k, v) -> if (v == gone.fid) add(k) }
        }
        fids.forEach { f ->
            currentWebView?.get()?.evaluateJavascript("try { window.__automationRecorderForget(" + JSONObject.quote(f) + "); } catch(_) {}", null)
        }
    }

    private fun currentHost(): String = try { android.net.Uri.parse(currentWebView?.get()?.url.orEmpty()).host.orEmpty() } catch (_: Exception) { "" }

    private fun learnFrom(step: RecordedStep?, type: String) {
        if (step == null || step.kind != StepKind.Field) return
        LearnedTypes.learn(VaultRepository.learnedPrefs(), currentHost(), step.name, step.domId, step.placeholder, step.ariaLabel, type)
    }

    /** The answer the replay gives to the next popup: what was answered at this step while recording ("" = OK). */
    private var dialogAnswer = ""
    private var replayEndedAt = 0L

    /**
     * A JavaScript alert / confirm / prompt / leave-page popup. Returns true when the automation deals with it.
     * Replay: answered at once, as recorded (OK when nothing was recorded), also shortly after the run for popups on a timer.
     * Recording: our own dialog is shown, and the answer is stored on the step that caused it.
     */
    fun onPageDialog(webView: android.webkit.WebView?, kind: String, message: String?, defaultValue: String?, result: android.webkit.JsResult?): Boolean {
        if (result == null) return false
        val replaying = hudState !in setOf(AutomationState.IDLE, AutomationState.PAUSED, AutomationState.COMPLETED, AutomationState.ERROR) ||
            (hudState == AutomationState.COMPLETED && System.currentTimeMillis() - replayEndedAt < 10_000L)
        if (replaying) {
            val answer = if (kind == "unload") "" else dialogAnswer
            Log.d(TAG, "page popup ($kind) answered by the replay: ${answer.ifBlank { "OK" }}")
            when {
                answer == "cancel" -> result.cancel()
                result is android.webkit.JsPromptResult -> result.confirm(if (answer.startsWith("text:")) answer.removePrefix("text:") else defaultValue.orEmpty().ifBlank { "test" })
                else -> result.confirm()
            }
            return true
        }
        val context = webView?.context ?: return false
        if (hudMode != HudMode.Recording || kind == "unload") return false
        return try {
            val input = if (kind == "prompt") android.widget.EditText(context).apply { setText(defaultValue.orEmpty()) } else null
            // The popup stops the page before the tap that opened it has been handed over: that step arrives just after the popup
            // closes, so the answer is stored a moment later, not on the step that happens to be last right now.
            fun answered(value: String) {
                mainHandler.postDelayed({
                    hudRecordedSteps.lastOrNull()?.let { last -> hudRecordedSteps = hudRecordedSteps.map { if (it.id == last.id) it.copy(dialogAnswer = value) else it } }
                }, 800L)
            }
            val builder = android.app.AlertDialog.Builder(context)
                .setMessage(message.orEmpty())
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    if (result is android.webkit.JsPromptResult) {
                        val typed = input?.text?.toString().orEmpty()
                        answered("text:$typed"); result.confirm(typed)
                    } else { answered("ok"); result.confirm() }
                }
                .setOnCancelListener { answered("cancel"); result.cancel() }
            if (input != null) builder.setView(input)
            if (kind != "alert") builder.setNegativeButton(android.R.string.cancel) { _, _ -> answered("cancel"); result.cancel() }
            builder.show()
            true
        } catch (e: Exception) {
            Log.w(TAG, "page popup: could not show our dialog: ${e.message}")
            false
        }
    }

    fun assignFieldTypeToStep(id: String, canonicalType: String) {
        if (hudMode != HudMode.Recording) return
        if (canonicalType == FieldTypeMapper.CLICK_ONLY) {
            // not a field after all (a button recorded as one): a plain tap on the same control
            hudRecordedSteps = hudRecordedSteps.map {
                if (it.id != id) it else {
                    val caption = it.displayLabel.removeSuffix(" Input").trim().ifBlank { "Button" }
                    it.copy(kind = StepKind.ClickNext, fieldType = "", customValue = "", buttonLabel = caption, displayLabel = caption, verified = true)
                }
            }
            return
        }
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
        clearPendingSession(); fidAlias.clear()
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

    /** automation_dropdown.js is the ONE model of "dropdown" shared by the recorder and the executor: it is always loaded first. */
    private fun dropdownModule(): String = try {
        appContext?.assets?.open("automation/automation_dropdown.js")?.bufferedReader()?.use { it.readText() } ?: ""
    } catch (e: Exception) { Log.e(TAG, "automation_dropdown.js missing from assets/automation/"); "" }

    private fun loadRecorder(): String? = try {
        appContext?.assets?.open("automation/automation_recorder.js")?.bufferedReader()?.use { it.readText() }?.let { "window.__automationHudNotes=true;\n" + dropdownModule() + "\n;\n" + it }
    } catch (e: Exception) { null }

    private fun mountHudOverlayIfNeeded(webView: WebView, retry: Int = 0) {
        if (headless) return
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