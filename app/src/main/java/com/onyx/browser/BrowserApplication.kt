package com.onyx.browser

import android.app.Application
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewOutcomeReceiver
import androidx.webkit.WebViewStartUpConfig
import androidx.webkit.WebViewStartUpResult
import androidx.webkit.WebViewStartupException
import com.onyx.browser.data.local.AppDatabase
import com.onyx.browser.data.preferences.BrowserPreferences
import com.onyx.browser.di.AppContainer
import com.onyx.browser.di.DefaultAppContainer
import com.onyx.browser.nativebridge.AdBlockEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class BrowserApplication : Application() {

    lateinit var appContainer: AppContainer
        private set

    private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val webViewSubsystemsInitialized = AtomicBoolean(false)

    override fun onCreate() {
        super.onCreate()
        appContainer = DefaultAppContainer(this)

        // Install global uncaught exception logger to surface root causes in logcat
        try {
            val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
                Log.e("OnyxCrash", "Uncaught exception on thread [${thread.name}]: ${throwable.message}", throwable)
                var cause = throwable.cause
                while (cause != null) {
                    Log.e("OnyxCrash", "  Caused by [${cause.javaClass.name}]: ${cause.message}", cause)
                    cause = cause.cause
                }
                defaultHandler?.uncaughtException(thread, throwable)
            }
        } catch (_: Throwable) {}

        // Enable vector drawable support across all API levels
        androidx.appcompat.app.AppCompatDelegate.setCompatVectorFromResourcesEnabled(true)

        // Pre-warm Chromium native runtime asynchronously off main thread
        preWarmChromiumRuntimeAsync()

        // Apply saved theme early in process startup
        try {
            val prefs = BrowserPreferences.getInstance(this)
            prefs.applyTheme()
        } catch (t: Throwable) {
            Log.e("BrowserApplication", "Failed to apply theme in onCreate", t)
        }

        // Finish pending profile deletions before any WebView loads a profile
        com.onyx.browser.profiles.ProfileManager.init(this)

        // Initialize Room Database
        // Remove legacy unencrypted database file (migration to SQLCipher encrypted DB)
        try {
            val oldDb = getDatabasePath("onyx_browser.db")
            if (oldDb.exists()) {
                oldDb.delete()
                getDatabasePath("onyx_browser.db-wal").delete()
                getDatabasePath("onyx_browser.db-shm").delete()
            }
        } catch (_: Exception) {}

        try {
            val database = AppDatabase.getInstance(this)
            // Sessions made for tabs that have since been closed are erased here, out of sight
            val staleCandidates = com.onyx.browser.profiles.ProfileManager.automaticIds()
            if (staleCandidates.isNotEmpty()) {
                kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main).launch {
                    try {
                        val dao = database.tabDao()
                        val ids = (dao.getAllNormalTabs() + dao.getArchivedNormalTabs()).map { it.id }.toSet()
                        com.onyx.browser.profiles.ProfileManager.deleteUnusedTabSessions(ids, staleCandidates)
                    } catch (e: Exception) {
                        Log.w("BrowserApplication", "Tab session clean-up skipped", e)
                    }
                }
            }
        } catch (t: Throwable) {
            Log.e("BrowserApplication", "Failed to initialize AppDatabase in onCreate", t)
        }

        // Check if there was pending data clearance from interrupted exit
        try {
            val prefs = BrowserPreferences.getInstance(this)
            if (prefs.isClearOnExitEnabled && prefs.hasPendingExitClearance) {
                com.onyx.browser.privacy.ClearDataOnExitHelper.clearAllBrowsingDataSync(this)
            }
        } catch (t: Throwable) {
            Log.e("BrowserApplication", "Failed to run clear-on-exit recovery in onCreate", t)
        }

        // Initialize AdBlockEngine in background thread with pre-compiled filters
        applicationScope.launch(Dispatchers.IO) {
            try {
                com.onyx.browser.web.AssetScriptLoader.preloadAll(applicationContext)
            } catch (t: Throwable) {
                Log.w("BrowserApplication", "Failed to preload asset scripts in background", t)
            }
            try {
                com.onyx.browser.data.filter.FilterListManager.autoEnableRegionalListsForLocale(applicationContext)
                AdBlockEngine.initialize(applicationContext)
                com.onyx.browser.data.filter.FilterListManager.ensureDefaultFiltersCached(applicationContext)
            } catch (t: Throwable) {
                Log.e("BrowserApplication", "Failed to initialize AdBlockEngine in background", t)
            }
            try {
                com.onyx.browser.web.LocalFileLoader.cleanupAllPreviews(applicationContext)
            } catch (_: Exception) {}
        }

        // Initialize Incognito tabs notification channel
        try {
            com.onyx.browser.incognito.IncognitoNotificationHelper.initChannel(this)
        } catch (t: Throwable) {
            Log.e("BrowserApplication", "Failed to initialize Incognito notification channel", t)
        }

        // Schedule periodic background filter update worker (24h interval, Wi-Fi only, battery not low)
        try {
            scheduleFilterUpdateWork()
        } catch (t: Throwable) {
            Log.e("BrowserApplication", "Failed to schedule filter update worker", t)
        }
    }

    private fun scheduleFilterUpdateWork() {
        com.onyx.browser.update.UpdateScheduler.scheduleAll(this)
    }

    private fun initWebViewSubsystemsOnce() {
        if (!webViewSubsystemsInitialized.compareAndSet(false, true)) return
        Handler(Looper.getMainLooper()).post {
            // Initialize ServiceWorker ad/tracker interception
            try {
                com.onyx.browser.web.adblock.AdBlockServiceWorkerHelper.initialize(this)
            } catch (t: Throwable) {
                Log.e("BrowserApplication", "Failed to initialize ServiceWorker interception", t)
            }

            // Enable Chromium WebView remote debugging via chrome://inspect or edge://inspect over USB (Prerelease/Debug builds)
            if (BuildConfig.DEBUG || BuildConfig.IS_PRERELEASE) {
                try {
                    android.webkit.WebView.setWebContentsDebuggingEnabled(true)
                } catch (t: Throwable) {
                    Log.e("BrowserApplication", "Failed to enable WebContentsDebugging", t)
                }
            }

            // Initialize Google Safe Browsing for phishing/malware interstitial pages
            try {
                if (androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.START_SAFE_BROWSING)) {
                    androidx.webkit.WebViewCompat.startSafeBrowsing(this) { success ->
                        Log.d("BrowserApplication", "Safe Browsing initialized: $success")
                    }
                }
            } catch (t: Throwable) {
                Log.e("BrowserApplication", "Failed to initialize Safe Browsing", t)
            }
        }
    }

    /**
     * Pre-warms the Chromium runtime (libwebviewchromium.so, V8 JavaScript engine, and GPU sandbox)
     * asynchronously on a background worker thread via [WebViewCompat.startUpWebView].
     * Eliminates the 200–400ms main-thread hitch during initial cold launch.
     */
    private fun preWarmChromiumRuntimeAsync() {
        try {
            val backgroundExecutor = Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "OnyxChromiumPreWarm").apply { priority = Thread.NORM_PRIORITY - 1 }
            }
            val startUpConfig = WebViewStartUpConfig.Builder(backgroundExecutor)
                .setShouldRunUiThreadStartUpTasks(true)
                .build()
            WebViewCompat.startUpWebView(
                this,
                startUpConfig,
                object : WebViewOutcomeReceiver<WebViewStartUpResult, WebViewStartupException> {
                    override fun onResult(result: WebViewStartUpResult) {
                        Log.i("BrowserApplication", "Chromium runtime pre-warmed successfully off main thread")
                        initWebViewSubsystemsOnce()
                    }

                    override fun onError(error: WebViewStartupException) {
                        Log.w("BrowserApplication", "Chromium runtime async pre-warm completed with fallback: ${error.message}")
                        initWebViewSubsystemsOnce()
                    }
                }
            )
        } catch (t: Throwable) {
            Log.w("BrowserApplication", "Chromium async pre-warm not available on this device: ${t.message}")
            initWebViewSubsystemsOnce()
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        try {
            when {
                level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
                level >= android.content.ComponentCallbacks2.TRIM_MEMORY_COMPLETE -> {
                    AdBlockEngine.clearDecisionCache()
                    com.onyx.browser.web.adblock.AdBlockDomainManager.clearCache()
                    com.onyx.browser.ui.browser.TabCoordinator.activeInstance?.onTrimMemory(level)
                }
                level >= android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ||
                level >= android.content.ComponentCallbacks2.TRIM_MEMORY_MODERATE -> {
                    AdBlockEngine.clearDecisionCache()
                    com.onyx.browser.web.adblock.AdBlockDomainManager.clearCache()
                    com.onyx.browser.ui.browser.TabCoordinator.activeInstance?.onTrimMemory(level)
                }
            }
        } catch (t: Throwable) {
            Log.e("BrowserApplication", "Error during onTrimMemory", t)
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        try {
            AdBlockEngine.clearDecisionCache()
            com.onyx.browser.web.adblock.AdBlockDomainManager.clearCache()
            com.onyx.browser.ui.browser.TabCoordinator.activeInstance?.onTrimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_COMPLETE)
        } catch (t: Throwable) {
            Log.e("BrowserApplication", "Error during onLowMemory", t)
        }
    }
}

typealias OnyxApplication = BrowserApplication

