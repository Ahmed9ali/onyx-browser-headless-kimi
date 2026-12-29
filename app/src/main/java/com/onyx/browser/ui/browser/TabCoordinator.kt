package com.onyx.browser.ui.browser

import android.app.Activity
import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Parcel
import android.view.PixelCopy
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.WebViewDatabase
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewFeature
import com.onyx.browser.data.local.AppDatabase
import com.onyx.browser.data.model.TabGroupItem
import com.onyx.browser.data.model.TabItem
import com.onyx.browser.web.BrowserWebView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

class TabCoordinator(
    private val context: Context,
    private val coroutineScope: CoroutineScope
) {
    companion object {
        private var _activeInstanceRef: java.lang.ref.WeakReference<TabCoordinator>? = null
        var activeInstance: TabCoordinator?
            get() = _activeInstanceRef?.get()
            set(value) {
                _activeInstanceRef = value?.let { java.lang.ref.WeakReference(it) }
            }

        /**
         * Standalone purge of the isolated incognito profile partition.
         * Can be called safely even when TabManager or MainActivity instance is null.
         */
        fun purgeIncognitoProfileStatic() {
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) return
            try {
                val store = ProfileStore.getInstance()
                val incognitoProfile = store.getProfile(BrowserWebView.INCOGNITO_PROFILE_NAME)
                if (incognitoProfile != null) {
                    try {
                        incognitoProfile.cookieManager.removeAllCookies(null)
                        incognitoProfile.cookieManager.flush()
                    } catch (_: Throwable) {}
                    try {
                        incognitoProfile.webStorage.deleteAllData()
                    } catch (_: Throwable) {}
                    try {
                        store.deleteProfile(BrowserWebView.INCOGNITO_PROFILE_NAME)
                    } catch (e: Throwable) {
                        android.util.Log.w("TabManager", "deleteProfile failed: ${e.message}")
                    }
                }
            } catch (e: Throwable) {
                android.util.Log.e("TabManager", "Error in purgeIncognitoProfileStatic", e)
            }
        }
    }

    private val database = AppDatabase.getInstance(context)

    private val _normalTabs = MutableStateFlow<List<TabItem>>(emptyList())
    val normalTabs: StateFlow<List<TabItem>> = _normalTabs.asStateFlow()

    private val _archivedTabs = MutableStateFlow<List<TabItem>>(emptyList())
    val archivedTabs: StateFlow<List<TabItem>> = _archivedTabs.asStateFlow()

    private val _tabGroups = MutableStateFlow<List<TabGroupItem>>(emptyList())
    val tabGroups: StateFlow<List<TabGroupItem>> = _tabGroups.asStateFlow()

    private val _incognitoTabGroups = MutableStateFlow<List<TabGroupItem>>(emptyList())
    val incognitoTabGroups: StateFlow<List<TabGroupItem>> = _incognitoTabGroups.asStateFlow()

    private val _incognitoTabs = MutableStateFlow<List<TabItem>>(emptyList())
    val incognitoTabs: StateFlow<List<TabItem>> = _incognitoTabs.asStateFlow()

    private val _activeTab = MutableStateFlow<TabItem?>(null)
    val activeTab: StateFlow<TabItem?> = _activeTab.asStateFlow()

    private fun setActiveTab(tab: TabItem?) {
        _activeTab.value = tab
        com.onyx.browser.profiles.ProfileManager.foregroundTabId = tab?.id
        if (tab != null && !tab.isIncognito) {
            com.onyx.browser.data.preferences.BrowserPreferences.getInstance(context).lastActiveTabId = tab.id
        } else if (tab == null) {
            com.onyx.browser.data.preferences.BrowserPreferences.getInstance(context).lastActiveTabId = null
        }
    }

    fun clearActiveTab() {
        setActiveTab(null)
    }

    private val webViewPool = mutableMapOf<String, BrowserWebView>()
    private val incognitoStateBundles = java.util.concurrent.ConcurrentHashMap<String, Bundle>()
    private val tabDesktopModeStates = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    private val tabDesktopModeExplicitToggles = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    var isIncognitoUnlocked: Boolean = false
    var onTabClosedListener: ((TabItem) -> Unit)? = null

    fun recordTabDesktopMode(tabId: String, enabled: Boolean) {
        tabDesktopModeStates[tabId] = enabled
        tabDesktopModeExplicitToggles[tabId] = true
    }

    fun getTabDesktopMode(tabId: String): Boolean? = tabDesktopModeStates[tabId]

    val maxLiveWebViews: Int by lazy {
        try {
            val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            if (activityManager != null) {
                val memInfo = ActivityManager.MemoryInfo()
                activityManager.getMemoryInfo(memInfo)
                val totalRamBytes = memInfo.totalMem
                val gb = 1024L * 1024L * 1024L
                when {
                    totalRamBytes <= 0L -> 3
                    totalRamBytes < 4L * gb -> 2
                    totalRamBytes <= 6L * gb -> 3
                    else -> 4
                }
            } else {
                3
            }
        } catch (_: Throwable) {
            3
        }
    }
    
    private val maxMem = (Runtime.getRuntime().maxMemory() / 1024).toInt()
    private val cacheSize = (maxMem / 8).coerceIn(4096, 32768)

    val snapshotCache = object : android.util.LruCache<String, Bitmap>(cacheSize) {
        override fun sizeOf(key: String, value: Bitmap): Int {
            return value.byteCount / 1024
        }
        override fun entryRemoved(evicted: Boolean, key: String?, oldValue: Bitmap?, newValue: Bitmap?) {
            // Let GC reclaim memory smoothly
        }
    }

    fun clearAllThumbnailsAndCache() {
        snapshotCache.evictAll()
        com.onyx.browser.web.LocalFileLoader.cleanupAllPreviews(context)
        coroutineScope.launch(Dispatchers.IO) {
            try {
                getThumbnailDir().listFiles()?.forEach { it.delete() }
            } catch (_: Exception) {}
        }
    }

    init {
        activeInstance = this
        com.onyx.browser.userscript.UserScriptManager.getInstance(context).addOnScriptsChangedListener {
            coroutineScope.launch(Dispatchers.Main) {
                webViewPool.values.forEach { it.applyUserScripts() }
            }
        }
    }

    private fun getThumbnailDir(): File {
        val dir = File(context.cacheDir, "tab_thumbnails")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun getThumbnailFile(tabId: String): File =
        File(getThumbnailDir(), "$tabId.webp")

    private fun getStateDir(): File {
        val dir = File(context.filesDir, "tab_states")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun getStateFile(tabId: String): File =
        File(getStateDir(), "state_$tabId.bin")

    private fun saveBundleToFile(bundle: Bundle, file: File) {
        val parcel = Parcel.obtain()
        try {
            bundle.writeToParcel(parcel, 0)
            val bytes = parcel.marshall()
            file.writeBytes(bytes)
        } finally {
            parcel.recycle()
        }
    }

    private fun loadBundleFromFile(file: File): Bundle? {
        if (!file.exists() || file.length() == 0L) return null
        val bytes = file.readBytes()
        val parcel = Parcel.obtain()
        return try {
            parcel.unmarshall(bytes, 0, bytes.size)
            parcel.setDataPosition(0)
            val bundle = Bundle()
            bundle.readFromParcel(parcel)
            bundle
        } catch (_: Throwable) {
            try { file.delete() } catch (_: Throwable) {}
            null
        } finally {
            parcel.recycle()
        }
    }

    fun saveTabState(tabId: String, webView: BrowserWebView) {
        val tab = getTabById(tabId) ?: return
        val currentUrl = webView.url
        if (currentUrl.isNullOrBlank() || BrowserWebView.isSyntheticOrDataUrl(currentUrl)) return

        try {
            val bundle = Bundle()
            val list = webView.saveState(bundle)
            if (list != null && list.size > 0) {
                if (tab.isIncognito) {
                    // Store strictly in RAM for incognito tabs; never write private tab state to disk
                    incognitoStateBundles[tabId] = bundle
                } else {
                    saveBundleToFile(bundle, getStateFile(tabId))
                }
            }
        } catch (_: Throwable) {}
    }

    fun restoreTabState(tabId: String, webView: BrowserWebView): Boolean {
        val tab = getTabById(tabId) ?: return false
        if (tab.isIncognito) {
            val bundle = incognitoStateBundles[tabId] ?: return false
            return try {
                val list = webView.restoreState(bundle)
                list != null && list.size > 0
            } catch (_: Throwable) {
                incognitoStateBundles.remove(tabId)
                false
            }
        }
        val file = getStateFile(tabId)
        if (!file.exists() || file.length() == 0L) return false

        return try {
            val bundle = loadBundleFromFile(file) ?: return false
            val list = webView.restoreState(bundle)
            list != null && list.size > 0
        } catch (_: Throwable) {
            try { file.delete() } catch (_: Throwable) {}
            false
        }
    }

    fun hasSavedTabState(tabId: String): Boolean {
        if (incognitoStateBundles.containsKey(tabId)) return true
        val file = getStateFile(tabId)
        return file.exists() && file.length() > 0L
    }

    fun deleteTabState(tabId: String) {
        incognitoStateBundles.remove(tabId)
        try {
            getStateFile(tabId).delete()
        } catch (_: Throwable) {}
    }

    fun saveAllTabStates() {
        _normalTabs.value.forEach { tab ->
            val wv = webViewPool[tab.id]
            if (wv != null) {
                saveTabState(tab.id, wv)
            }
        }
    }

    fun cleanupOrphanedTabStates() {
        try {
            val validIds = (_normalTabs.value + _archivedTabs.value).map { it.id }.toSet()
            val dir = getStateDir()
            dir.listFiles()?.forEach { file ->
                val tabId = file.name.removePrefix("state_").removeSuffix(".bin")
                if (tabId !in validIds) {
                    file.delete()
                }
            }
            val thumbDir = getThumbnailDir()
            thumbDir.listFiles()?.forEach { file ->
                val tabId = file.name.removeSuffix(".webp")
                if (tabId !in validIds) {
                    file.delete()
                }
            }
        } catch (_: Throwable) {}
    }

    /**
     * Retrieves the tab snapshot from memory cache or persistent disk cache.
     */
    fun getSnapshot(tabId: String): Bitmap? {
        val mem = snapshotCache.get(tabId)
        if (mem != null) return mem

        try {
            val file = getThumbnailFile(tabId)
            if (file.exists() && file.length() > 0) {
                val diskBmp = BitmapFactory.decodeFile(file.absolutePath)
                if (diskBmp != null) {
                    snapshotCache.put(tabId, diskBmp)
                    return diskBmp
                }
            }
        } catch (_: Exception) {}
        return null
    }

    /**
     * Proactively captures a crisp, memory-optimized thumbnail of the given WebView.
     * Uses hardware PixelCopy with synchronous Canvas fallback.
     */
    fun captureTabSnapshot(tabId: String, webView: BrowserWebView?, onCaptured: ((Bitmap) -> Unit)? = null) {
        if (webView == null || webView.width <= 0 || webView.height <= 0) return
        val w = webView.width
        val h = webView.height
        val scale = (360f / w).coerceAtMost(0.5f)
        val targetW = (w * scale).toInt().coerceAtLeast(1)
        val targetH = (h * scale).toInt().coerceAtLeast(1)

        val activity = (context as? Activity)
        val window = activity?.window
        var pixelCopySuccess = false

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && window != null) {
            try {
                val bitmap = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
                val location = IntArray(2)
                webView.getLocationInWindow(location)
                val rect = Rect(
                    location[0],
                    location[1],
                    location[0] + w,
                    location[1] + h
                )
                PixelCopy.request(
                    window,
                    rect,
                    bitmap,
                    { copyResult ->
                        if (copyResult == PixelCopy.SUCCESS) {
                            saveSnapshot(tabId, bitmap)
                            onCaptured?.invoke(bitmap)
                        } else {
                            fallbackCanvasCapture(tabId, webView, targetW, targetH, scale, onCaptured)
                        }
                    },
                    Handler(Looper.getMainLooper())
                )
                pixelCopySuccess = true
            } catch (_: Exception) {
                pixelCopySuccess = false
            }
        }

        if (!pixelCopySuccess) {
            fallbackCanvasCapture(tabId, webView, targetW, targetH, scale, onCaptured)
        }
    }

    private fun fallbackCanvasCapture(
        tabId: String,
        webView: BrowserWebView,
        targetW: Int,
        targetH: Int,
        scale: Float,
        onCaptured: ((Bitmap) -> Unit)?
    ) {
        try {
            val bitmap = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.RGB_565)
            val canvas = Canvas(bitmap)
            canvas.scale(scale, scale)
            webView.draw(canvas)
            saveSnapshot(tabId, bitmap)
            onCaptured?.invoke(bitmap)
        } catch (_: Exception) {}
    }

    private fun saveSnapshot(tabId: String, bitmap: Bitmap) {
        snapshotCache.put(tabId, bitmap)
        // NEVER write incognito tab screenshots to disk
        val isIncognito = _incognitoTabs.value.any { it.id == tabId }
        if (isIncognito) return
        coroutineScope.launch(Dispatchers.IO) {
            try {
                val file = getThumbnailFile(tabId)
                FileOutputStream(file).use { out ->
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSY, 85, out)
                    } else {
                        @Suppress("DEPRECATION")
                        bitmap.compress(Bitmap.CompressFormat.WEBP, 85, out)
                    }
                    out.flush()
                }
            } catch (_: Exception) {}
        }
    }

    suspend fun restoreTabs() = withContext(Dispatchers.IO) {
        val savedGroups = try {
            database.tabGroupDao().getAllGroups()
        } catch (_: Throwable) {
            emptyList()
        }
        val validGroupIds = savedGroups.map { it.id }.toSet()
        _tabGroups.value = savedGroups

        val allSavedTabs = database.tabDao().getAllNormalTabs().map { tab ->
            if (tab.groupId != null && tab.groupId !in validGroupIds) {
                val cleaned = tab.copy(groupId = null)
                try { database.tabDao().updateTab(cleaned) } catch (_: Throwable) {}
                cleaned
            } else {
                tab
            }
        }
        val activeSavedTabs = allSavedTabs.filter { !it.isArchived }
        val archivedSavedTabs = allSavedTabs.filter { it.isArchived }.sortedByDescending { it.archivedAt }

        _normalTabs.value = activeSavedTabs
        _archivedTabs.value = archivedSavedTabs

        if (activeSavedTabs.isNotEmpty()) {
            val lastActiveId = com.onyx.browser.data.preferences.BrowserPreferences.getInstance(context).lastActiveTabId
            val targetTab = activeSavedTabs.find { it.id == lastActiveId } ?: activeSavedTabs.first()
            setActiveTab(targetTab)
        } else {
            setActiveTab(null)
        }
        cleanupOrphanedTabStates()
        withContext(Dispatchers.Main) {
            purgeIncognitoProfile()
        }
    }

    /**
     * Completely purges and deletes the isolated incognito profile partition.
     * All cookies, web storage, and cache within the incognito profile are destroyed.
     */
    fun purgeIncognitoProfile() {
        incognitoStateBundles.clear()
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) return
        try {
            val store = ProfileStore.getInstance()
            val incognitoProfile = store.getProfile(BrowserWebView.INCOGNITO_PROFILE_NAME)
            if (incognitoProfile != null) {
                try {
                    incognitoProfile.cookieManager.removeAllCookies(null)
                    incognitoProfile.cookieManager.flush()
                } catch (_: Throwable) {}
                try {
                    incognitoProfile.webStorage.deleteAllData()
                } catch (_: Throwable) {}
                // Ensure all remaining incognito WebViews from pool are destroyed before deleting profile
                val incognitoWebViews = webViewPool.filter { (_, wv) -> wv.isIncognito }
                incognitoWebViews.forEach { (tabId, wv) ->
                    webViewPool.remove(tabId)
                    wv.destroySafely()
                }
                try {
                    store.deleteProfile(BrowserWebView.INCOGNITO_PROFILE_NAME)
                } catch (e: Throwable) {
                    android.util.Log.w("TabManager", "deleteProfile failed: ${e.message}")
                }
            }
        } catch (e: Throwable) {
            android.util.Log.e("TabManager", "Error purging incognito profile", e)
        }
    }

    fun getOrCreateWebView(tab: TabItem): BrowserWebView {
        var webView = webViewPool[tab.id]
        if (webView == null) {
            com.onyx.browser.profiles.ProfileManager.init(context)
            val browserProfile = if (tab.isIncognito) null else com.onyx.browser.profiles.ProfileManager.profileForTab(tab.id)
            webView = BrowserWebView(context, initialIncognito = tab.isIncognito, browserProfile = browserProfile).apply {
                tabId = tab.id
                registerAutomationBridges()
                setIncognitoMode(tab.isIncognito)
                val savedDesktopMode = tabDesktopModeStates[tab.id]
                val wasExplicit = tabDesktopModeExplicitToggles[tab.id] == true
                if (savedDesktopMode != null && wasExplicit) {
                    setDesktopMode(savedDesktopMode, tab.url)
                } else {
                    val parentWv = tab.parentId?.let { webViewPool[it] }
                    if (parentWv != null && parentWv.isDesktopModeExplicitlyToggled) {
                        setDesktopMode(parentWv.isDesktopMode, tab.url)
                        recordTabDesktopMode(tab.id, parentWv.isDesktopMode)
                    } else if (tab.url.isNotBlank() && !BrowserWebView.isSyntheticOrDataUrl(tab.url)) {
                        val prefs = com.onyx.browser.data.preferences.BrowserPreferences.getInstance(context)
                        val key = prefs.getCanonicalDesktopKey(tab.url)
                        if (key.isNotBlank() && prefs.getEffectiveDesktopMode(key)) {
                            setDesktopMode(true, tab.url)
                        }
                    }
                }
            }
            webViewPool[tab.id] = webView
            enforceWebViewPoolLruLimit(tab.id)
        }
        return webView
    }

    fun getActiveWebView(): BrowserWebView? {
        val current = _activeTab.value ?: return null
        return webViewPool[current.id]
    }

    fun getWebView(tabId: String): BrowserWebView? = webViewPool[tabId]

    /**
     * Handles a crashed or terminated render process for a tab.
     * Evicts the dead WebView from the pool and cleanly destroys it so a fresh
     * instance will be instantiated upon next access.
     */
    fun handleRendererCrash(tabId: String) {
        val deadWv = webViewPool.remove(tabId)
        try {
            deadWv?.destroySafely(isRendererDead = true)
        } catch (e: Throwable) {
            android.util.Log.e("TabManager", "Error safely destroying crashed webview for tab $tabId", e)
        }
    }

    /** Returns all WebViews currently in the pool (live tabs). */
    fun getAllWebViews(): List<BrowserWebView> = webViewPool.values.toList()

    fun getTabById(tabId: String): TabItem? {
        return _normalTabs.value.firstOrNull { it.id == tabId }
            ?: _incognitoTabs.value.firstOrNull { it.id == tabId }
            ?: _archivedTabs.value.firstOrNull { it.id == tabId }
    }

    fun createNewTab(
        url: String = "",
        isIncognito: Boolean = false,
        parentId: String? = null,
        groupId: String? = null
    ): TabItem {
        val effectiveGroupId = if (isIncognito) null else (groupId ?: parentId?.let { getTabById(it)?.groupId })
        val newTab = TabItem(
            id = UUID.randomUUID().toString(),
            url = url,
            title = if (url.isBlank()) "New Tab" else url,
            isIncognito = isIncognito,
            position = if (isIncognito) _incognitoTabs.value.size else _normalTabs.value.size,
            parentId = parentId,
            groupId = effectiveGroupId
        )

        if (!isIncognito) {
            com.onyx.browser.profiles.ProfileManager.init(context)
            com.onyx.browser.profiles.ProfileManager.assignNewTab(newTab.id, parentId)
        }

        if (isIncognito) {
            _incognitoTabs.value = _incognitoTabs.value + newTab
        } else {
            _normalTabs.value = _normalTabs.value + newTab
            coroutineScope.launch(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
                database.tabDao().insertTab(newTab)
            }
        }

        setActiveTab(newTab)
        return newTab
    }

    fun selectTab(tab: TabItem) {
        val wasArchived = tab.isArchived
        val updatedTab = tab.copy(
            lastAccessedAt = System.currentTimeMillis(),
            isHibernated = false,
            isArchived = false,
            archivedAt = 0L
        )
        if (!updatedTab.isIncognito) {
            coroutineScope.launch(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
                database.tabDao().updateTab(updatedTab)
            }
            if (wasArchived) {
                _archivedTabs.value = _archivedTabs.value.filter { it.id != updatedTab.id }
                if (_normalTabs.value.none { it.id == updatedTab.id }) {
                    _normalTabs.value = _normalTabs.value + updatedTab
                }
            } else {
                val newList = _normalTabs.value.map { if (it.id == updatedTab.id) updatedTab else it }
                _normalTabs.value = newList
            }
        } else {
            val newList = _incognitoTabs.value.map { if (it.id == updatedTab.id) updatedTab else it }
            _incognitoTabs.value = newList
        }
        setActiveTab(updatedTab)
        val mainLooper = Looper.getMainLooper()
        if (mainLooper != null && Looper.myLooper() != mainLooper) {
            Handler(mainLooper).post { enforceWebViewPoolLruLimit(updatedTab.id) }
        } else {
            enforceWebViewPoolLruLimit(updatedTab.id)
        }
    }

    fun switchToTab(tab: TabItem) {
        selectTab(tab)
    }

    /**
     * Live WebView cap adjusted for current system memory pressure. When the device is low on free RAM
     * (many apps in background), keeping extra live WebViews competes with the active tab's renderer and
     * makes video start/buffering stall, so the pool shrinks by two (never below 2). Evicted tabs are
     * state-saved and restored on re-selection; the active and media-playing tabs are always protected.
     */
    private fun effectiveMaxLiveWebViews(): Int {
        return try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val info = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(info)
            val underPressure = am != null && (info.lowMemory ||
                (info.totalMem > 0L && info.availMem < info.totalMem / 10))
            if (underPressure) maxOf(2, maxLiveWebViews - 2) else maxLiveWebViews
        } catch (_: Throwable) {
            maxLiveWebViews
        }
    }

    /**
     * Enforces the strict LRU active WebView pool limit ([maxLiveWebViews], reduced under memory pressure).
     * Evicts the oldest background tabs while protecting the active/target tab,
     * background media playback tab, pending popups, and recently touched/created tabs.
     */
    fun enforceWebViewPoolLruLimit(protectedTabId: String? = _activeTab.value?.id) {
        val mainLooper = Looper.getMainLooper()
        if (mainLooper != null && Looper.myLooper() != mainLooper) {
            Handler(mainLooper).post { enforceWebViewPoolLruLimit(protectedTabId) }
            return
        }

        val poolLimit = effectiveMaxLiveWebViews()
        if (webViewPool.size <= poolLimit) return

        val activeId = _activeTab.value?.id
        val playingId = com.onyx.browser.media.MediaPlaybackBridge.currentPlayingTabId
        val now = System.currentTimeMillis()

        val allTabs = _normalTabs.value + _incognitoTabs.value
        val evictableCandidates = allTabs
            .filter { tab ->
                val wv = webViewPool[tab.id] ?: return@filter false
                tab.id != protectedTabId &&
                    tab.id != activeId &&
                    tab.id != playingId &&
                    !wv.isPopupPendingDisplay &&
                    (now - tab.lastAccessedAt >= 3000L)
            }
            .sortedBy { it.lastAccessedAt }

        val excessCount = webViewPool.size - poolLimit
        if (excessCount <= 0) return

        val tabsToEvict = evictableCandidates.take(excessCount)
        if (tabsToEvict.isEmpty()) return

        val evictedIds = mutableSetOf<String>()
        for (tab in tabsToEvict) {
            val webView = webViewPool.remove(tab.id)
            if (webView != null) {
                saveTabState(tab.id, webView)
                webView.destroySafely()
            }
            evictedIds.add(tab.id)
        }

        var hasNormalChanges = false
        val updatedNormal = _normalTabs.value.map { tab ->
            if (tab.id in evictedIds) {
                hasNormalChanges = true
                val hibernatedTab = tab.copy(isHibernated = true)
                coroutineScope.launch(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
                    database.tabDao().updateTab(hibernatedTab)
                }
                hibernatedTab
            } else {
                tab
            }
        }
        if (hasNormalChanges) {
            _normalTabs.value = updatedNormal
        }

        var hasIncognitoChanges = false
        val updatedIncognito = _incognitoTabs.value.map { tab ->
            if (tab.id in evictedIds) {
                hasIncognitoChanges = true
                tab.copy(isHibernated = true)
            } else {
                tab
            }
        }
        if (hasIncognitoChanges) {
            _incognitoTabs.value = updatedIncognito
        }
    }

    /**
     * Handles system memory trimming callbacks (ComponentCallbacks2.onTrimMemory).
     * Reclaims memory gracefully according to the pressure severity.
     */
    fun onTrimMemory(level: Int) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            Handler(Looper.getMainLooper()).post { onTrimMemory(level) }
            return
        }

        when {
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
            level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE -> {
                // Critical memory crunch:
                // 1. Evict in-memory bitmap thumbnails (persisted WebP thumbnails reload from disk as needed)
                snapshotCache.evictAll()
                // 2. Persist states for all normal tabs to disk
                saveAllTabStates()
                // 3. Hibernate non-active background normal tabs (preserving any active media playback tab)
                hibernateBackgroundTabs(aggressive = true)
            }
            level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> {
                // App UI is hidden (user pressed Home or switched apps):
                // 1. Evict full-res bitmap thumbnails to free ART heap
                snapshotCache.evictAll()
                // 2. Persist all normal tab states
                saveAllTabStates()
                // 3. Hibernate idle background normal tabs older than 15 minutes
                hibernateBackgroundTabs(aggressive = false, maxAgeMs = 15 * 60 * 1000L)
            }
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level >= ComponentCallbacks2.TRIM_MEMORY_MODERATE -> {
                // Moderate pressure while app is foregrounded:
                // Trim in-memory thumbnail cache by half
                snapshotCache.trimToSize(snapshotCache.maxSize() / 2)
            }
        }
    }

    fun hibernateBackgroundTabs(aggressive: Boolean = false, maxAgeMs: Long = if (aggressive) 0L else 30 * 60 * 1000L) {
        val activeId = _activeTab.value?.id
        val playingId = com.onyx.browser.media.MediaPlaybackBridge.currentPlayingTabId
        val cutoff = System.currentTimeMillis() - maxAgeMs
        
        var hasNormalChanges = false
        val updatedNormal = _normalTabs.value.map { tab ->
            val isPlayingBackgroundMedia = (tab.id == playingId)
            val isEligible = (tab.id != activeId) && !isPlayingBackgroundMedia && !tab.isHibernated && (aggressive || tab.lastAccessedAt < cutoff)
            if (isEligible) {
                val webView = webViewPool.remove(tab.id)
                if (webView != null) {
                    saveTabState(tab.id, webView)
                    webView.destroySafely()
                }
                hasNormalChanges = true
                val hibernatedTab = tab.copy(isHibernated = true)
                coroutineScope.launch(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
                    database.tabDao().updateTab(hibernatedTab)
                }
                hibernatedTab
            } else {
                tab
            }
        }
        if (hasNormalChanges) {
            _normalTabs.value = updatedNormal
        }

        var hasIncognitoChanges = false
        val updatedIncognito = _incognitoTabs.value.map { tab ->
            val isPlayingBackgroundMedia = (tab.id == playingId)
            val isEligible = (tab.id != activeId) && !isPlayingBackgroundMedia && !tab.isHibernated && (aggressive || tab.lastAccessedAt < cutoff)
            if (isEligible) {
                val webView = webViewPool.remove(tab.id)
                if (webView != null) {
                    saveTabState(tab.id, webView)
                    webView.destroySafely()
                }
                hasIncognitoChanges = true
                tab.copy(isHibernated = true)
            } else {
                tab
            }
        }
        if (hasIncognitoChanges) {
            _incognitoTabs.value = updatedIncognito
        }
    }

    fun hibernateIdleTabs() {
        hibernateBackgroundTabs(aggressive = false, maxAgeMs = 24 * 60 * 60 * 1000L)
        autoArchiveIdleTabs()
    }

    /**
     * Automatically archives normal background tabs that have been idle longer than
     * the user's configured auto-archive threshold ([BrowserPreferences.tabAutoArchiveHours]).
     * Never archives the active tab, incognito tabs, blank "New Tab" placeholders, or
     * any tab actively playing media.
     */
    fun autoArchiveIdleTabs(): Int {
        val prefs = com.onyx.browser.data.preferences.BrowserPreferences.getInstance(context)
        val timeoutMs = prefs.getTabAutoArchiveTimeoutMs()
        if (timeoutMs <= 0L) return 0

        val now = System.currentTimeMillis()
        val cutoff = now - timeoutMs
        val activeId = _activeTab.value?.id
        val playingId = com.onyx.browser.media.MediaPlaybackBridge.currentPlayingTabId

        val currentNormal = _normalTabs.value
        val toArchive = currentNormal.filter { tab ->
            !tab.isIncognito &&
                !tab.isArchived &&
                tab.id != activeId &&
                tab.id != playingId &&
                tab.url.isNotBlank() &&
                !tab.url.equals("about:blank", ignoreCase = true) &&
                tab.lastAccessedAt in 1 until cutoff
        }

        if (toArchive.isEmpty()) return 0

        val archivedIds = toArchive.map { it.id }.toSet()
        val newlyArchived = toArchive.map { tab ->
            val wv = webViewPool.remove(tab.id)
            if (wv != null) {
                saveTabState(tab.id, wv)
                wv.destroySafely()
            }
            val archivedTab = tab.copy(
                isArchived = true,
                archivedAt = now,
                isHibernated = true
            )
            coroutineScope.launch(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
                database.tabDao().updateTab(archivedTab)
            }
            archivedTab
        }

        _normalTabs.value = currentNormal.filter { it.id !in archivedIds }
        _archivedTabs.value = (newlyArchived + _archivedTabs.value).sortedByDescending { it.archivedAt }
        return newlyArchived.size
    }

    fun archiveTab(tab: TabItem) {
        if (tab.isIncognito || tab.isArchived) return
        val now = System.currentTimeMillis()
        val wasActive = (_activeTab.value?.id == tab.id)
        val originalIndex = _normalTabs.value.indexOfFirst { it.id == tab.id }

        if (tab.id == com.onyx.browser.media.MediaPlaybackBridge.currentPlayingTabId) {
            com.onyx.browser.media.MediaPlaybackBridge.onTabClosed(tab.id, context)
        }

        val wv = webViewPool.remove(tab.id)
        if (wv != null) {
            saveTabState(tab.id, wv)
            wv.destroySafely()
        }

        val archivedTab = tab.copy(
            isArchived = true,
            archivedAt = now,
            isHibernated = true
        )

        val remaining = _normalTabs.value.filter { it.id != tab.id }
        _normalTabs.value = remaining
        _archivedTabs.value = (listOf(archivedTab) + _archivedTabs.value.filter { it.id != tab.id })
            .sortedByDescending { it.archivedAt }

        coroutineScope.launch(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
            database.tabDao().updateTab(archivedTab)
        }

        if (wasActive) {
            if (remaining.isNotEmpty()) {
                val nextIdx = originalIndex.coerceIn(0, remaining.size - 1)
                setActiveTab(remaining[nextIdx])
            } else {
                setActiveTab(null)
            }
        }
    }

    fun unarchiveTab(tab: TabItem, makeActive: Boolean = false): TabItem {
        val now = System.currentTimeMillis()
        val validGroupIds = _tabGroups.value.map { it.id }.toSet()
        val effectiveGroupId = tab.groupId?.takeIf { it in validGroupIds }
        val restoredTab = tab.copy(
            isArchived = false,
            archivedAt = 0L,
            lastAccessedAt = now,
            groupId = effectiveGroupId,
            position = _normalTabs.value.size
        )

        _archivedTabs.value = _archivedTabs.value.filter { it.id != tab.id }
        if (_normalTabs.value.none { it.id == restoredTab.id }) {
            _normalTabs.value = _normalTabs.value + restoredTab
        } else {
            _normalTabs.value = _normalTabs.value.map { if (it.id == restoredTab.id) restoredTab else it }
        }

        coroutineScope.launch(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
            database.tabDao().updateTab(restoredTab)
        }

        if (makeActive || _activeTab.value == null) {
            selectTab(restoredTab)
        }
        return restoredTab
    }

    fun unarchiveAllTabs() {
        val toRestore = _archivedTabs.value
        if (toRestore.isEmpty()) return
        val now = System.currentTimeMillis()
        val validGroupIds = _tabGroups.value.map { it.id }.toSet()
        val basePos = _normalTabs.value.size

        val restoredList = toRestore.mapIndexed { idx, tab ->
            tab.copy(
                isArchived = false,
                archivedAt = 0L,
                lastAccessedAt = now,
                groupId = tab.groupId?.takeIf { it in validGroupIds },
                position = basePos + idx
            )
        }

        _archivedTabs.value = emptyList()
        _normalTabs.value = _normalTabs.value + restoredList

        coroutineScope.launch(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
            for (tab in restoredList) {
                database.tabDao().updateTab(tab)
            }
        }

        if (_activeTab.value == null && restoredList.isNotEmpty()) {
            setActiveTab(restoredList.first())
        }
    }

    fun closeAllArchivedTabs(canUndo: Boolean = true) {
        val archived = _archivedTabs.value
        if (archived.isEmpty()) return

        val closingIds = archived.map { it.id }.toSet()
        val candidateUrls = archived.mapNotNull { it.url.takeIf { u -> u.isNotBlank() } }
        val states = mutableListOf<ClosedTabState>()

        archived.forEachIndexed { index, tab ->
            onTabClosedListener?.invoke(tab)
            com.onyx.browser.web.LocalFileLoader.cleanupTabPreviews(context, tab.id)
            val snapshot = snapshotCache.get(tab.id)
            val savedBundle = loadBundleFromFile(getStateFile(tab.id))
            if (canUndo) {
                states.add(
                    ClosedTabState(
                        tab = tab,
                        index = index,
                        savedStateBundle = savedBundle,
                        snapshot = snapshot,
                        wasActive = false
                    )
                )
            } else {
                snapshotCache.remove(tab.id)
                deleteTabState(tab.id)
                try { getThumbnailFile(tab.id).delete() } catch (_: Exception) {}
            }
        }
        autoclearTabData(candidateUrls, closingIds, isIncognito = false)

        _archivedTabs.value = emptyList()
        coroutineScope.launch(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
            database.tabDao().clearArchivedTabs()
        }

        if (canUndo && states.isNotEmpty()) {
            val batch = ClosedTabBatch(
                states = states,
                autoCreatedTabId = null,
                isIncognito = false
            )
            closedBatchesStack.addLast(batch)
            if (closedBatchesStack.size > 10) {
                val oldest = closedBatchesStack.removeFirst()
                finalizeClosedBatch(oldest)
            }
        }
    }

    // ── Tab Groups Management ────────────────────────────────────────────────

    fun getGroupById(groupId: String?): TabGroupItem? {
        if (groupId.isNullOrBlank()) return null
        return _tabGroups.value.firstOrNull { it.id == groupId }
            ?: _incognitoTabGroups.value.firstOrNull { it.id == groupId }
    }

    fun isIncognitoGroup(groupId: String?): Boolean {
        if (groupId.isNullOrBlank()) return false
        return _incognitoTabGroups.value.any { it.id == groupId }
    }

    fun createTabGroup(
        title: String,
        colorHex: String = TabGroupItem.DEFAULT_COLOR_ORANGE,
        initialTabIds: List<String> = emptyList(),
        isIncognito: Boolean = false
    ): TabGroupItem {
        val cleanTitle = title.trim().ifBlank { "Tab Group" }
        val cleanColor = if (colorHex.startsWith("#")) colorHex.uppercase() else "#${colorHex.uppercase()}"
        val targetGroupsFlow = if (isIncognito) _incognitoTabGroups else _tabGroups
        val newGroup = TabGroupItem(
            id = UUID.randomUUID().toString(),
            title = cleanTitle,
            colorHex = cleanColor,
            position = targetGroupsFlow.value.size,
            createdAt = System.currentTimeMillis(),
            isCollapsed = false
        )

        targetGroupsFlow.value = targetGroupsFlow.value + newGroup
        if (!isIncognito) {
            coroutineScope.launch(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
                database.tabGroupDao().insertGroup(newGroup)
            }
        }

        if (initialTabIds.isNotEmpty()) {
            val idSet = initialTabIds.toSet()
            if (isIncognito) {
                var hasChanges = false
                val updatedIncognito = _incognitoTabs.value.map { tab ->
                    if (tab.id in idSet && tab.isIncognito) {
                        hasChanges = true
                        tab.copy(groupId = newGroup.id)
                    } else {
                        tab
                    }
                }
                if (hasChanges) {
                    _incognitoTabs.value = updatedIncognito
                    _activeTab.value?.let { active ->
                        if (active.id in idSet && active.isIncognito) {
                            setActiveTab(active.copy(groupId = newGroup.id))
                        }
                    }
                }
            } else {
                var hasChanges = false
                val updatedNormal = _normalTabs.value.map { tab ->
                    if (tab.id in idSet && !tab.isIncognito) {
                        hasChanges = true
                        val grouped = tab.copy(groupId = newGroup.id)
                        coroutineScope.launch(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
                            database.tabDao().updateTab(grouped)
                        }
                        grouped
                    } else {
                        tab
                    }
                }
                if (hasChanges) {
                    _normalTabs.value = updatedNormal
                    _activeTab.value?.let { active ->
                        if (active.id in idSet && !active.isIncognito) {
                            setActiveTab(active.copy(groupId = newGroup.id))
                        }
                    }
                }
            }
        }

        return newGroup
    }

    fun updateTabGroup(groupId: String, title: String, colorHex: String) {
        val existing = getGroupById(groupId) ?: return
        val cleanTitle = title.trim().ifBlank { existing.title }
        val cleanColor = if (colorHex.startsWith("#")) colorHex.uppercase() else "#${colorHex.uppercase()}"
        val updated = existing.copy(title = cleanTitle, colorHex = cleanColor)
        if (isIncognitoGroup(groupId)) {
            _incognitoTabGroups.value = _incognitoTabGroups.value.map { if (it.id == groupId) updated else it }
        } else {
            _tabGroups.value = _tabGroups.value.map { if (it.id == groupId) updated else it }
            coroutineScope.launch(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
                database.tabGroupDao().updateGroup(updated)
            }
        }
    }

    fun toggleTabGroupCollapsed(groupId: String) {
        val existing = getGroupById(groupId) ?: return
        val updated = existing.copy(isCollapsed = !existing.isCollapsed)
        if (isIncognitoGroup(groupId)) {
            _incognitoTabGroups.value = _incognitoTabGroups.value.map { if (it.id == groupId) updated else it }
        } else {
            _tabGroups.value = _tabGroups.value.map { if (it.id == groupId) updated else it }
            coroutineScope.launch(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
                database.tabGroupDao().updateGroup(updated)
            }
        }
    }

    fun assignTabToGroup(tabId: String, groupId: String?) {
        val targetTab = getTabById(tabId) ?: return
        val oldGroupId = targetTab.groupId
        val updated = targetTab.copy(groupId = groupId)
        if (targetTab.isIncognito) {
            _incognitoTabs.value = _incognitoTabs.value.map { if (it.id == tabId) updated else it }
            if (_activeTab.value?.id == tabId) {
                setActiveTab(updated)
            }
            if (oldGroupId != null && oldGroupId != groupId) {
                val stillHasTabs = _incognitoTabs.value.any { it.groupId == oldGroupId }
                if (!stillHasTabs) {
                    _incognitoTabGroups.value = _incognitoTabGroups.value.filter { it.id != oldGroupId }
                }
            }
            return
        }
        if (updated.isArchived) {
            _archivedTabs.value = _archivedTabs.value.map { if (it.id == tabId) updated else it }
        } else {
            _normalTabs.value = _normalTabs.value.map { if (it.id == tabId) updated else it }
        }
        if (_activeTab.value?.id == tabId) {
            setActiveTab(updated)
        }
        if (oldGroupId != null && oldGroupId != groupId) {
            val stillHasTabs = _normalTabs.value.any { it.groupId == oldGroupId } ||
                _archivedTabs.value.any { it.groupId == oldGroupId }
            if (!stillHasTabs) {
                _tabGroups.value = _tabGroups.value.filter { it.id != oldGroupId }
                coroutineScope.launch(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
                    database.tabGroupDao().deleteGroupById(oldGroupId)
                }
            }
        }
        coroutineScope.launch(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
            database.tabDao().updateTab(updated)
        }
    }

    // ── Drag & drop ordering / merging (tab switcher) ────────────────────────

    /**
     * Applies a new order to the visible tabs. [orderedIds] may be partial; tabs not listed keep
     * their relative order after the listed ones.
     */
    fun applyTabOrder(orderedIds: List<String>, isIncognito: Boolean) {
        val flow = if (isIncognito) _incognitoTabs else _normalTabs
        val current = flow.value
        val byId = current.associateBy { it.id }
        val listed = orderedIds.distinct().mapNotNull { byId[it] }
        val listedIds = listed.map { it.id }.toSet()
        val reordered = (listed + current.filter { it.id !in listedIds })
            .mapIndexed { index, tab -> if (tab.position != index) tab.copy(position = index) else tab }
        if (reordered == current) return

        flow.value = reordered
        _activeTab.value?.let { active ->
            reordered.firstOrNull { it.id == active.id }?.let { setActiveTab(it) }
        }
        if (!isIncognito) {
            val changed = reordered.filter { updated -> byId[updated.id]?.position != updated.position }
            coroutineScope.launch(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
                changed.forEach { database.tabDao().updateTab(it) }
            }
        }
    }

    /** Re-orders the tabs of one group among the slots that group already occupies. */
    fun applyGroupTabOrder(groupId: String, orderedTabIds: List<String>) {
        val isIncognito = isIncognitoGroup(groupId)
        val current = if (isIncognito) _incognitoTabs.value else _normalTabs.value
        val groupTabs = current.filter { it.groupId == groupId }
        if (groupTabs.size < 2) return
        val byId = groupTabs.associateBy { it.id }
        val newGroupOrder = orderedTabIds.distinct().mapNotNull { byId[it] }.toMutableList()
        groupTabs.forEach { if (it !in newGroupOrder) newGroupOrder.add(it) }
        var next = 0
        val merged = current.map { tab ->
            if (tab.groupId == groupId) newGroupOrder[next++] else tab
        }
        applyTabOrder(merged.map { it.id }, isIncognito)
    }

    private fun placeTabAfter(tabId: String, anchorTabId: String, isIncognito: Boolean) {
        val list = (if (isIncognito) _incognitoTabs.value else _normalTabs.value).toMutableList()
        val from = list.indexOfFirst { it.id == tabId }
        if (from < 0) return
        val tab = list.removeAt(from)
        val anchor = list.indexOfFirst { it.id == anchorTabId }
        if (anchor < 0) {
            list.add(from.coerceAtMost(list.size), tab)
        } else {
            list.add(anchor + 1, tab)
        }
        applyTabOrder(list.map { it.id }, isIncognito)
    }

    fun getGroupTabCount(groupId: String): Int {
        val list = if (isIncognitoGroup(groupId)) _incognitoTabs.value else _normalTabs.value
        return list.count { it.groupId == groupId }
    }

    /** Drop a tab onto an existing group: joins it and sits right after the group's last tab. */
    fun addTabToGroupAtEnd(tabId: String, groupId: String) {
        val tab = getTabById(tabId) ?: return
        if (tab.groupId == groupId) return
        if (getGroupById(groupId) == null) return
        if (tab.isIncognito != isIncognitoGroup(groupId)) return
        val list = if (tab.isIncognito) _incognitoTabs.value else _normalTabs.value
        val anchorId = list.lastOrNull { it.groupId == groupId && it.id != tabId }?.id
        assignTabToGroup(tabId, groupId)
        if (anchorId != null) placeTabAfter(tabId, anchorId, tab.isIncognito)
    }

    /** Drop a tab onto another tab: both go into a brand new group that takes the target's slot. */
    fun mergeTabsIntoNewGroup(draggedTabId: String, targetTabId: String): TabGroupItem? {
        val dragged = getTabById(draggedTabId) ?: return null
        val target = getTabById(targetTabId) ?: return null
        if (dragged.id == target.id || dragged.isIncognito != target.isIncognito) return null
        val isIncognito = target.isIncognito
        val existing = if (isIncognito) _incognitoTabGroups.value else _tabGroups.value
        val color = TabGroupItem.GROUP_COLORS[existing.size % TabGroupItem.GROUP_COLORS.size]
        val group = createTabGroup(
            title = "Tab Group",
            colorHex = color,
            initialTabIds = listOf(target.id, dragged.id),
            isIncognito = isIncognito
        )
        placeTabAfter(dragged.id, target.id, isIncognito)
        return group
    }

    /** Drag a tab out of its group: it becomes a normal tab placed right after the group. */
    fun removeTabFromGroupKeepPlace(tabId: String) {
        val tab = getTabById(tabId) ?: return
        val groupId = tab.groupId ?: return
        val list = if (tab.isIncognito) _incognitoTabs.value else _normalTabs.value
        val anchorId = list.lastOrNull { it.groupId == groupId && it.id != tabId }?.id
        assignTabToGroup(tabId, null)
        if (anchorId != null) placeTabAfter(tabId, anchorId, tab.isIncognito)
    }

    fun ungroupAllInGroup(groupId: String) {
        if (isIncognitoGroup(groupId)) {
            _incognitoTabs.value = _incognitoTabs.value.map { tab ->
                if (tab.groupId == groupId) tab.copy(groupId = null) else tab
            }
            _activeTab.value?.let { active ->
                if (active.groupId == groupId) {
                    setActiveTab(active.copy(groupId = null))
                }
            }
            _incognitoTabGroups.value = _incognitoTabGroups.value.filter { it.id != groupId }
            return
        }
        val updatedNormal = _normalTabs.value.map { tab ->
            if (tab.groupId == groupId) tab.copy(groupId = null) else tab
        }
        val updatedArchived = _archivedTabs.value.map { tab ->
            if (tab.groupId == groupId) tab.copy(groupId = null) else tab
        }
        _normalTabs.value = updatedNormal
        _archivedTabs.value = updatedArchived
        _activeTab.value?.let { active ->
            if (active.groupId == groupId) {
                setActiveTab(active.copy(groupId = null))
            }
        }
        _tabGroups.value = _tabGroups.value.filter { it.id != groupId }
        coroutineScope.launch(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
            database.tabDao().ungroupTabsByGroupId(groupId)
            database.tabGroupDao().deleteGroupById(groupId)
        }
    }

    fun closeTabGroup(groupId: String, closeTabs: Boolean = true): Int {
        if (!closeTabs) {
            ungroupAllInGroup(groupId)
            return 0
        }

        val closingGroup = getGroupById(groupId)
        if (isIncognitoGroup(groupId)) {
            val tabsInGroup = _incognitoTabs.value.filter { it.groupId == groupId }
            if (tabsInGroup.isEmpty()) {
                _incognitoTabGroups.value = _incognitoTabGroups.value.filter { it.id != groupId }
                return 0
            }
            val closingIds = tabsInGroup.map { it.id }.toSet()
            if (closingIds.contains(com.onyx.browser.media.MediaPlaybackBridge.currentPlayingTabId)) {
                com.onyx.browser.media.MediaPlaybackBridge.resetMediaPlayback(context)
            }
            val candidateUrls = mutableListOf<String>()
            val states = mutableListOf<ClosedTabState>()
            tabsInGroup.forEachIndexed { idx, tab ->
                onTabClosedListener?.invoke(tab)
                incognitoStateBundles.remove(tab.id)
                val webView = webViewPool.remove(tab.id)
                tabDesktopModeStates.remove(tab.id)
                tabDesktopModeExplicitToggles.remove(tab.id)
                candidateUrls.addAll(extractCandidateUrls(tab, webView))
                com.onyx.browser.web.LocalFileLoader.cleanupTabPreviews(context, tab.id)
                val snapshot = snapshotCache.get(tab.id)
                val wasActive = (_activeTab.value?.id == tab.id)
                webView?.destroySafely()
                states.add(
                    ClosedTabState(
                        tab = tab,
                        index = idx,
                        savedStateBundle = null,
                        snapshot = snapshot,
                        wasActive = wasActive
                    )
                )
            }
            autoclearTabData(candidateUrls, closingIds, isIncognito = true)
            val remainingIncognito = _incognitoTabs.value.filter { it.id !in closingIds }
            _incognitoTabs.value = remainingIncognito
            _incognitoTabGroups.value = _incognitoTabGroups.value.filter { it.id != groupId }
            if (remainingIncognito.isEmpty()) {
                purgeIncognitoProfile()
            }
            if (_activeTab.value?.id in closingIds) {
                setActiveTab(remainingIncognito.lastOrNull() ?: _normalTabs.value.lastOrNull())
            }
            if (states.isNotEmpty()) {
                val batch = ClosedTabBatch(
                    states = states,
                    autoCreatedTabId = null,
                    isIncognito = true,
                    closedGroup = closingGroup
                )
                closedBatchesStack.addLast(batch)
                if (closedBatchesStack.size > 10) {
                    val oldest = closedBatchesStack.removeFirst()
                    finalizeClosedBatch(oldest)
                }
            }
            return tabsInGroup.size
        }

        val tabsInGroup = _normalTabs.value.filter { it.groupId == groupId }
        val archivedInGroup = _archivedTabs.value.filter { it.groupId == groupId }
        val allInGroup = tabsInGroup + archivedInGroup

        if (allInGroup.isEmpty()) {
            _tabGroups.value = _tabGroups.value.filter { it.id != groupId }
            coroutineScope.launch(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
                database.tabGroupDao().deleteGroupById(groupId)
            }
            return 0
        }

        val closingIds = allInGroup.map { it.id }.toSet()
        if (closingIds.contains(com.onyx.browser.media.MediaPlaybackBridge.currentPlayingTabId)) {
            com.onyx.browser.media.MediaPlaybackBridge.resetMediaPlayback(context)
        }

        val candidateUrls = mutableListOf<String>()
        val states = mutableListOf<ClosedTabState>()

        allInGroup.forEachIndexed { idx, tab ->
            onTabClosedListener?.invoke(tab)
            val webView = webViewPool.remove(tab.id)
            tabDesktopModeStates.remove(tab.id)
            tabDesktopModeExplicitToggles.remove(tab.id)
            candidateUrls.addAll(extractCandidateUrls(tab, webView))
            com.onyx.browser.web.LocalFileLoader.cleanupTabPreviews(context, tab.id)
            var savedBundle: Bundle? = null
            if (webView != null) {
                try {
                    val b = Bundle()
                    val list = webView.saveState(b)
                    if (list != null && list.size > 0) savedBundle = b
                } catch (_: Throwable) {}
            } else {
                savedBundle = loadBundleFromFile(getStateFile(tab.id))
            }
            val snapshot = snapshotCache.get(tab.id)
            val wasActive = (_activeTab.value?.id == tab.id)
            webView?.destroySafely()

            states.add(
                ClosedTabState(
                    tab = tab,
                    index = idx,
                    savedStateBundle = savedBundle,
                    snapshot = snapshot,
                    wasActive = wasActive
                )
            )
        }
        autoclearTabData(candidateUrls, closingIds, isIncognito = false)

        val remainingNormal = _normalTabs.value.filter { it.id !in closingIds }
        val remainingArchived = _archivedTabs.value.filter { it.id !in closingIds }
        _normalTabs.value = remainingNormal
        _archivedTabs.value = remainingArchived
        _tabGroups.value = _tabGroups.value.filter { it.id != groupId }

        coroutineScope.launch(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
            database.tabDao().deleteTabsByGroupId(groupId)
            database.tabGroupDao().deleteGroupById(groupId)
        }

        if (_activeTab.value?.id in closingIds) {
            setActiveTab(remainingNormal.lastOrNull())
        }

        if (states.isNotEmpty()) {
            val batch = ClosedTabBatch(
                states = states,
                autoCreatedTabId = null,
                isIncognito = false,
                closedGroup = closingGroup
            )
            closedBatchesStack.addLast(batch)
            if (closedBatchesStack.size > 10) {
                val oldest = closedBatchesStack.removeFirst()
                finalizeClosedBatch(oldest)
            }
        }
        return allInGroup.size
    }

    private fun extractRootDomain(host: String): String = com.onyx.browser.web.SiteDataManager.extractRootDomain(host)

    private fun getPurgeDomains(host: String): Set<String> = com.onyx.browser.web.SiteDataManager.getPurgeDomains(host)

    private fun extractCandidateUrls(tab: TabItem, webView: BrowserWebView?): List<String> {
        val urls = linkedSetOf<String>()
        if (tab.url.isNotBlank()) urls.add(tab.url)
        webView?.url?.let { if (it.isNotBlank()) urls.add(it) }
        webView?.originalUrl?.let { if (it.isNotBlank()) urls.add(it) }
        try {
            val history = webView?.copyBackForwardList()
            if (history != null) {
                for (i in 0 until history.size) {
                    val u = history.getItemAtIndex(i)?.url
                    if (!u.isNullOrBlank()) urls.add(u)
                }
            }
        } catch (_: Throwable) {}
        return urls.toList()
    }

    private fun autoclearTabData(
        candidateUrls: List<String>,
        excludedTabIds: Set<String>,
        isIncognito: Boolean = false
    ) {
        val prefs = com.onyx.browser.data.preferences.BrowserPreferences.getInstance(context)
        val hasAutoShred = candidateUrls.any { u ->
            val host = try { Uri.parse(u).host?.lowercase() } catch (_: Throwable) { null }
            host != null && (prefs.isSiteAutoShredEnabled(host) || prefs.isSiteAutoShredEnabled(extractRootDomain(host)))
        }
        if ((!prefs.isCookieAutoclearOnCloseEnabled && !hasAutoShred) || candidateUrls.isEmpty()) return

        // Fast main-thread snapshot of URLs from remaining open tabs of the matching mode (normal vs incognito)
        val targetTabs = if (isIncognito) _incognitoTabs.value else _normalTabs.value
        val remainingUrls = targetTabs
            .filter { it.id !in excludedTabIds }
            .flatMap { other ->
                listOfNotNull(
                    other.url.takeIf { it.isNotBlank() },
                    webViewPool[other.id]?.url?.takeIf { it.isNotBlank() }
                )
            }

        // Run entire cookie and storage purging asynchronously on Dispatchers.IO
        // This guarantees zero UI thread freeze (no ANR) and zero WebView race conditions.
        coroutineScope.launch(Dispatchers.IO) {
            try {
                // 1. Filter out non-web schemes
                val validUrls = candidateUrls.filter { u ->
                    (u.startsWith("http://", ignoreCase = true) || u.startsWith("https://", ignoreCase = true)) &&
                        !u.startsWith("file://", ignoreCase = true) &&
                        !u.startsWith("content://", ignoreCase = true) &&
                        !u.startsWith("onyx://", ignoreCase = true) &&
                        !u.startsWith("about:", ignoreCase = true) &&
                        !u.startsWith("data:", ignoreCase = true)
                }
                if (validUrls.isEmpty()) return@launch

                // 2. Extract distinct hosts and root domains to purge
                val hostsToPurge = mutableSetOf<String>()
                val rootsToPurge = mutableSetOf<String>()

                for (urlStr in validUrls) {
                    val uri = try { Uri.parse(urlStr) } catch (_: Throwable) { null } ?: continue
                    val host = uri.host?.lowercase() ?: continue
                    val root = extractRootDomain(host)

                    // Check if this website is still open in another remaining tab
                    val stillOpen = remainingUrls.any { candidate ->
                        val otherUri = try { Uri.parse(candidate) } catch (_: Throwable) { null }
                        val otherHost = otherUri?.host?.lowercase() ?: return@any false
                        otherHost == host || (root.isNotEmpty() && extractRootDomain(otherHost) == root)
                    }

                    if (!stillOpen) {
                        val isAutoShredTarget = prefs.isSiteAutoShredEnabled(host) ||
                            (root.isNotEmpty() && prefs.isSiteAutoShredEnabled(root))
                        val isAutoKeepTarget = prefs.isSiteAutoKeepEnabled(host) ||
                            (root.isNotEmpty() && prefs.isSiteAutoKeepEnabled(root))
                        if (!isAutoKeepTarget && (prefs.isCookieAutoclearOnCloseEnabled || isAutoShredTarget)) {
                            hostsToPurge.add(host)
                            if (root.isNotEmpty()) rootsToPurge.add(root)
                        }
                    }
                }

                if (hostsToPurge.isEmpty() && rootsToPurge.isEmpty()) return@launch

                // 3. Build target purge domains
                val allPurgeDomains = linkedSetOf<String>()
                for (h in hostsToPurge) {
                    allPurgeDomains.addAll(getPurgeDomains(h))
                }
                for (r in rootsToPurge) {
                    allPurgeDomains.addAll(getPurgeDomains(r))
                }
                if (allPurgeDomains.isEmpty()) return@launch

                // 4. Delete WebStorage on Main Thread (WebStorage requires UI thread)
                try {
                    withContext(Dispatchers.Main) {
                        val webStorage = if (isIncognito && WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                            try { ProfileStore.getInstance().getProfile(BrowserWebView.INCOGNITO_PROFILE_NAME)?.webStorage ?: WebStorage.getInstance() } catch (_: Throwable) { WebStorage.getInstance() }
                        } else {
                            WebStorage.getInstance()
                        }
                        for (domain in allPurgeDomains) {
                            try { webStorage.deleteOrigin("https://$domain") } catch (_: Throwable) {}
                            try { webStorage.deleteOrigin("http://$domain") } catch (_: Throwable) {}
                        }
                    }
                } catch (_: Throwable) {}

                // 5. Purge CookieManager
                val cookieManager = if (isIncognito && WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                    try { ProfileStore.getInstance().getProfile(BrowserWebView.INCOGNITO_PROFILE_NAME)?.cookieManager ?: CookieManager.getInstance() } catch (_: Throwable) { CookieManager.getInstance() }
                } else {
                    CookieManager.getInstance()
                }
                val cookieNames = mutableSetOf<String>()

                // Collect existing cookies across target domains
                for (domain in allPurgeDomains) {
                    for (scheme in listOf("https://", "http://")) {
                        val cookieHeader = cookieManager.getCookie("$scheme$domain/")
                        if (!cookieHeader.isNullOrBlank()) {
                            cookieHeader.split(";").forEach { part ->
                                val name = part.substringBefore("=").trim()
                                if (name.isNotEmpty()) {
                                    cookieNames.add(name)
                                }
                            }
                        }
                    }
                }

                // Add well-known auth/session cookie names to ensure guaranteed logout
                if (allPurgeDomains.any { it.contains("facebook") || it.contains("fb") }) {
                    cookieNames.addAll(listOf(
                        "c_user", "xs", "datr", "sb", "fr", "wd", "presence", "spin", "act",
                        "m_pixel_ratio", "locale", "dpr", "fbl_st", "fbl_cs", "fbl_ci"
                    ))
                }
                if (allPurgeDomains.any { it.contains("github") }) {
                    cookieNames.addAll(listOf(
                        "user_session", "__Host-user_session_same_site", "logged_in", "dotcom_user",
                        "_gh_sess", "has_recent_activity", "tz", "_octo"
                    ))
                }
                if (allPurgeDomains.any { it.contains("google") }) {
                    cookieNames.addAll(listOf(
                        "SID", "HSID", "SSID", "APISID", "SAPISID", "LOGIN_INFO",
                        "__Secure-1PSID", "__Secure-3PSID", "__Secure-1PAPISID", "__Secure-3PAPISID",
                        "__Secure-1PSIDTS", "__Secure-3PSIDTS", "__Secure-1PSIDCC", "__Secure-3PSIDCC",
                        "OSID", "__Secure-OSID"
                    ))
                }
                if (allPurgeDomains.any { it.contains("twitter") || it.contains("x.com") }) {
                    cookieNames.addAll(listOf("auth_token", "ct0", "kdt", "twid", "remember_checked_on"))
                }
                if (allPurgeDomains.any { it.contains("reddit") }) {
                    cookieNames.addAll(listOf("reddit_session", "token_v2", "session", "session_tracker"))
                }
                cookieNames.addAll(listOf("session", "sessionid", "session_id", "token", "auth", "jwt", "access_token", "refresh_token"))

                // Target paths
                val targetPaths = mutableSetOf("/")
                for (urlStr in validUrls) {
                    try {
                        val path = Uri.parse(urlStr).path
                        if (!path.isNullOrBlank() && path != "/") {
                            targetPaths.add(path)
                        }
                    } catch (_: Throwable) {}
                }

                val expiry = "expires=Thu, 01 Jan 1970 00:00:00 GMT; Max-Age=0"

                for (domain in allPurgeDomains) {
                    val httpsUrl = "https://$domain/"
                    for (cookieName in cookieNames) {
                        for (path in targetPaths) {
                            val pathAttr = "; path=$path"
                            // HTTPS Domain-level and host-only cookies
                            cookieManager.setCookie(httpsUrl, "$cookieName=; $expiry$pathAttr; domain=.$domain; Secure")
                            cookieManager.setCookie(httpsUrl, "$cookieName=; $expiry$pathAttr; Secure")
                        }
                    }
                }

                cookieManager.flush()

                // 6. Clear HTTP authentication credentials and form data
                try {
                    val db = WebViewDatabase.getInstance(context)
                    db.clearHttpAuthUsernamePassword()
                    db.clearFormData()
                } catch (_: Throwable) {}

            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    data class ClosedTabState(
        val tab: TabItem,
        val index: Int,
        val savedStateBundle: Bundle? = null,
        val snapshot: Bitmap? = null,
        val wasActive: Boolean = false,
        val autoCreatedTabId: String? = null
    )

    data class ClosedTabBatch(
        val states: List<ClosedTabState>,
        val autoCreatedTabId: String? = null,
        val isIncognito: Boolean,
        val closedGroup: TabGroupItem? = null
    )

    private val closedBatchesStack = ArrayDeque<ClosedTabBatch>()

    private fun finalizeClosedBatch(batch: ClosedTabBatch) {
        for (state in batch.states) {
            val tabId = state.tab.id
            snapshotCache.remove(tabId)
            coroutineScope.launch(Dispatchers.IO) {
                try { getThumbnailFile(tabId).delete() } catch (_: Exception) {}
                try { deleteTabState(tabId) } catch (_: Exception) {}
            }
        }
    }

    fun finalizeAllClosedTabs() {
        while (closedBatchesStack.isNotEmpty()) {
            finalizeClosedBatch(closedBatchesStack.removeFirst())
        }
    }

    fun undoCloseTab(): ClosedTabBatch? {
        val batch = closedBatchesStack.removeLastOrNull() ?: return null

        if (batch.isIncognito) {
            if (batch.closedGroup != null && _incognitoTabGroups.value.none { it.id == batch.closedGroup.id }) {
                _incognitoTabGroups.value = _incognitoTabGroups.value + batch.closedGroup
            }
            val current = _incognitoTabs.value.toMutableList()
            val toRestore = batch.states.map { it.tab }.filter { tab -> current.none { it.id == tab.id } }

            val sortedStates = batch.states.sortedBy { it.index }
            for (state in sortedStates) {
                if (toRestore.any { it.id == state.tab.id }) {
                    val targetIdx = state.index.coerceIn(0, current.size)
                    current.add(targetIdx, state.tab)
                    if (state.snapshot != null) {
                        snapshotCache.put(state.tab.id, state.snapshot)
                    }
                }
            }
            _incognitoTabs.value = current

            val activeState = batch.states.firstOrNull { it.wasActive }
            if (activeState != null && current.any { it.id == activeState.tab.id }) {
                setActiveTab(activeState.tab)
            } else if (_activeTab.value == null || _activeTab.value?.isIncognito == false) {
                setActiveTab(current.lastOrNull())
            }
            return batch
        }

        // If an empty placeholder was auto-created because tabs were cleared, cleanly remove it
        if (batch.autoCreatedTabId != null) {
            val autoTab = _normalTabs.value.firstOrNull { it.id == batch.autoCreatedTabId }
            if (autoTab != null && autoTab.url.isBlank() && autoTab.title == "New Tab") {
                _normalTabs.value = _normalTabs.value.filter { it.id != autoTab.id }
                coroutineScope.launch(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
                    database.tabDao().deleteTabById(autoTab.id)
                }
            }
        }

        if (batch.closedGroup != null && _tabGroups.value.none { it.id == batch.closedGroup.id }) {
            _tabGroups.value = _tabGroups.value + batch.closedGroup
            coroutineScope.launch(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
                database.tabGroupDao().insertGroup(batch.closedGroup)
            }
        }

        val currentNormal = _normalTabs.value.toMutableList()
        val currentArchived = _archivedTabs.value.toMutableList()
        val existingIds = (currentNormal + currentArchived).map { it.id }.toSet()
        val toRestore = batch.states.map { it.tab }.filter { it.id !in existingIds }

        val sortedStates = batch.states.sortedBy { it.index }
        for (state in sortedStates) {
            if (toRestore.any { it.id == state.tab.id }) {
                if (state.tab.isArchived) {
                    currentArchived.add(state.tab)
                } else {
                    val targetIdx = state.index.coerceIn(0, currentNormal.size)
                    currentNormal.add(targetIdx, state.tab)
                }

                if (state.savedStateBundle != null) {
                    try {
                        saveBundleToFile(state.savedStateBundle, getStateFile(state.tab.id))
                    } catch (_: Exception) {}
                }

                if (state.snapshot != null) {
                    snapshotCache.put(state.tab.id, state.snapshot)
                    saveSnapshot(state.tab.id, state.snapshot)
                }
            }
        }
        _normalTabs.value = currentNormal
        _archivedTabs.value = currentArchived.sortedByDescending { it.archivedAt }

        coroutineScope.launch(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
            database.tabDao().insertTabs(toRestore)
        }

        val activeState = batch.states.firstOrNull { it.wasActive && !it.tab.isArchived }
        if (activeState != null && currentNormal.any { it.id == activeState.tab.id }) {
            setActiveTab(activeState.tab)
        } else if (_activeTab.value == null || _activeTab.value?.id == batch.autoCreatedTabId) {
            setActiveTab(currentNormal.lastOrNull())
        }

        return batch
    }

    fun peekLastClosedBatch(isIncognito: Boolean? = null): ClosedTabBatch? {
        return if (isIncognito == null) {
            closedBatchesStack.lastOrNull()
        } else {
            closedBatchesStack.lastOrNull { it.isIncognito == isIncognito }
        }
    }

    fun peekLastClosedTab(isIncognito: Boolean? = null): TabItem? {
        return peekLastClosedBatch(isIncognito)?.states?.firstOrNull()?.tab
    }

    fun closeTab(tab: TabItem) {
        val originalIndex = when {
            tab.isIncognito -> _incognitoTabs.value.indexOfFirst { it.id == tab.id }
            tab.isArchived -> _archivedTabs.value.indexOfFirst { it.id == tab.id }
            else -> _normalTabs.value.indexOfFirst { it.id == tab.id }
        }
        val wasActive = _activeTab.value?.id == tab.id

        // Retrieve webview before destruction and extract candidate URLs
        val webView = webViewPool.remove(tab.id)
        tabDesktopModeStates.remove(tab.id)
        tabDesktopModeExplicitToggles.remove(tab.id)
        val candidateUrls = extractCandidateUrls(tab, webView)
        autoclearTabData(candidateUrls, setOf(tab.id), isIncognito = tab.isIncognito)

        // Cleanup any temporary preview files associated with this tab
        com.onyx.browser.web.LocalFileLoader.cleanupTabPreviews(context, tab.id)

        // If the closed tab was currently playing media, stop background play & dismiss notification immediately
        com.onyx.browser.media.MediaPlaybackBridge.onTabClosed(tab.id, context)
        onTabClosedListener?.invoke(tab)

        var savedBundle: Bundle? = null
        if (webView != null && !tab.isIncognito) {
            try {
                val b = Bundle()
                val list = webView.saveState(b)
                if (list != null && list.size > 0) {
                    savedBundle = b
                }
            } catch (_: Throwable) {}
        } else if (!tab.isIncognito) {
            savedBundle = loadBundleFromFile(getStateFile(tab.id))
        }
        val snapshot = snapshotCache.get(tab.id)

        // Safe destruction of associated WebView
        webView?.destroySafely()

        // If this tab was opened from a parent tab, find if the parent tab is still alive
        val parentTab = tab.parentId?.let { pId ->
            _normalTabs.value.firstOrNull { it.id == pId }
                ?: _incognitoTabs.value.firstOrNull { it.id == pId }
        }

        val orphanParentId = tab.parentId
        var autoCreatedTabId: String? = null

        var autoClosedGroup: TabGroupItem? = null
        if (tab.isIncognito) {
            incognitoStateBundles.remove(tab.id)
            val updated = _incognitoTabs.value
                .filter { it.id != tab.id }
                .map { if (it.parentId == tab.id) it.copy(parentId = orphanParentId) else it }
            _incognitoTabs.value = updated
            val gId = tab.groupId
            if (gId != null && updated.none { it.groupId == gId }) {
                autoClosedGroup = getGroupById(gId)
                _incognitoTabGroups.value = _incognitoTabGroups.value.filter { it.id != gId }
            }
            if (updated.isEmpty()) {
                _incognitoTabGroups.value = emptyList()
                purgeIncognitoProfile()
            }
            if (_activeTab.value?.id == tab.id) {
                val sameGroupSibling = gId?.let { groupId ->
                    updated.lastOrNull { it.groupId == groupId }
                }
                val nextTab = sameGroupSibling ?: parentTab ?: run {
                    if (updated.isNotEmpty()) {
                        val nextIdx = originalIndex.coerceIn(0, updated.size - 1)
                        updated[nextIdx]
                    } else {
                        _normalTabs.value.lastOrNull()
                    }
                }
                setActiveTab(nextTab)
            }
        } else if (tab.isArchived) {
            _archivedTabs.value = _archivedTabs.value.filter { it.id != tab.id }
            val gId = tab.groupId
            if (gId != null && _normalTabs.value.none { it.groupId == gId } && _archivedTabs.value.none { it.groupId == gId }) {
                autoClosedGroup = getGroupById(gId)
                _tabGroups.value = _tabGroups.value.filter { it.id != gId }
            }
            coroutineScope.launch(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
                database.tabDao().deleteTabById(tab.id)
                database.tabDao().updateParentIdForChildren(tab.id, orphanParentId)
                if (autoClosedGroup != null) {
                    database.tabGroupDao().deleteGroupById(autoClosedGroup.id)
                }
            }
        } else {
            val updated = _normalTabs.value
                .filter { it.id != tab.id }
                .map { if (it.parentId == tab.id) it.copy(parentId = orphanParentId) else it }
            _normalTabs.value = updated
            val gId = tab.groupId
            if (gId != null && updated.none { it.groupId == gId } && _archivedTabs.value.none { it.groupId == gId }) {
                autoClosedGroup = getGroupById(gId)
                _tabGroups.value = _tabGroups.value.filter { it.id != gId }
            }
            coroutineScope.launch(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
                database.tabDao().deleteTabById(tab.id)
                database.tabDao().updateParentIdForChildren(tab.id, orphanParentId)
                if (autoClosedGroup != null) {
                    database.tabGroupDao().deleteGroupById(autoClosedGroup.id)
                }
            }
            if (_activeTab.value?.id == tab.id) {
                // If closing a tab inside a group, prefer switching to a sibling tab in the same group
                val sameGroupSibling = gId?.let { groupId ->
                    val sameGroupTabs = updated.filter { it.groupId == groupId }
                    sameGroupTabs.lastOrNull()
                }
                if (sameGroupSibling != null) {
                    setActiveTab(sameGroupSibling)
                } else if (parentTab != null) {
                    setActiveTab(parentTab)
                } else if (updated.isNotEmpty()) {
                    val nextIdx = originalIndex.coerceIn(0, updated.size - 1)
                    setActiveTab(updated[nextIdx])
                } else {
                    // Do not auto-create a new tab when the last tab is closed
                    setActiveTab(null)
                }
            }
        }

        val state = ClosedTabState(
            tab = tab,
            index = if (originalIndex >= 0) originalIndex else 0,
            savedStateBundle = savedBundle,
            snapshot = snapshot,
            wasActive = wasActive,
            autoCreatedTabId = autoCreatedTabId
        )
        val batch = ClosedTabBatch(
            states = listOf(state),
            autoCreatedTabId = autoCreatedTabId,
            isIncognito = tab.isIncognito,
            closedGroup = autoClosedGroup
        )
        closedBatchesStack.addLast(batch)
        if (closedBatchesStack.size > 10) {
            val oldest = closedBatchesStack.removeFirst()
            finalizeClosedBatch(oldest)
        }
    }

    fun closeOtherTabs(keepTab: TabItem) {
        val list = if (keepTab.isIncognito) _incognitoTabs.value else _normalTabs.value
        val toClose = list.filter { it.id != keepTab.id }
        toClose.forEach { closeTab(it) }
        setActiveTab(keepTab)
    }

    fun duplicateTab(tab: TabItem): TabItem {
        val newTab = createNewTab(url = tab.url, isIncognito = tab.isIncognito, parentId = tab.id, groupId = tab.groupId)
        val saved = tabDesktopModeStates[tab.id]
        if (saved != null) {
            tabDesktopModeStates[newTab.id] = saved
            tabDesktopModeExplicitToggles[newTab.id] = tabDesktopModeExplicitToggles[tab.id] ?: true
        } else if (tab.url.isNotBlank() && !BrowserWebView.isSyntheticOrDataUrl(tab.url)) {
            val prefs = com.onyx.browser.data.preferences.BrowserPreferences.getInstance(context)
            val key = prefs.getCanonicalDesktopKey(tab.url)
            if (key.isNotBlank() && prefs.getEffectiveDesktopMode(key)) {
                tabDesktopModeStates[newTab.id] = true
                tabDesktopModeExplicitToggles[newTab.id] = true
            }
        }
        return newTab
    }

    fun closeAllIncognitoTabs(canUndo: Boolean = true) {
        closeAllTabs(incognitoOnly = true, canUndo = canUndo)
    }

    fun closeAllTabs(incognitoOnly: Boolean, canUndo: Boolean = true) {
        if (incognitoOnly) {
            val tabsToClose = _incognitoTabs.value
            if (tabsToClose.isEmpty()) {
                incognitoStateBundles.clear()
                return
            }

            val closedPlayingTab = tabsToClose.any { it.id == com.onyx.browser.media.MediaPlaybackBridge.currentPlayingTabId }
            if (closedPlayingTab) {
                com.onyx.browser.media.MediaPlaybackBridge.resetMediaPlayback(context)
            }

            val closingIds = tabsToClose.map { it.id }.toSet()
            val candidateUrls = mutableListOf<String>()
            val states = mutableListOf<ClosedTabState>()
            tabsToClose.forEachIndexed { index, tab ->
                onTabClosedListener?.invoke(tab)
                incognitoStateBundles.remove(tab.id)
                val webView = webViewPool.remove(tab.id)
                candidateUrls.addAll(extractCandidateUrls(tab, webView))
                com.onyx.browser.web.LocalFileLoader.cleanupTabPreviews(context, tab.id)
                val snapshot = snapshotCache.get(tab.id)
                val wasActive = (_activeTab.value?.id == tab.id)
                webView?.destroySafely()
                if (canUndo) {
                    states.add(
                        ClosedTabState(
                            tab = tab,
                            index = index,
                            savedStateBundle = null,
                            snapshot = snapshot,
                            wasActive = wasActive
                        )
                    )
                } else {
                    snapshotCache.remove(tab.id)
                }
            }
            autoclearTabData(candidateUrls, closingIds, isIncognito = true)

            _incognitoTabs.value = emptyList()
            purgeIncognitoProfile()
            if (_activeTab.value?.isIncognito == true) {
                setActiveTab(_normalTabs.value.lastOrNull())
            }

            if (canUndo && states.isNotEmpty()) {
                val batch = ClosedTabBatch(
                    states = states,
                    autoCreatedTabId = null,
                    isIncognito = true
                )
                closedBatchesStack.addLast(batch)
                if (closedBatchesStack.size > 10) {
                    val oldest = closedBatchesStack.removeFirst()
                    finalizeClosedBatch(oldest)
                }
            } else {
                closedBatchesStack.removeAll { it.isIncognito }
            }
        } else {
            val tabsToClose = _normalTabs.value
            if (tabsToClose.isEmpty() && canUndo) return

            com.onyx.browser.media.MediaPlaybackBridge.resetMediaPlayback(context)

            val closingIds = tabsToClose.map { it.id }.toSet()
            val candidateUrls = mutableListOf<String>()
            val states = mutableListOf<ClosedTabState>()
            tabsToClose.forEachIndexed { index, tab ->
                onTabClosedListener?.invoke(tab)
                val webView = webViewPool.remove(tab.id)
                candidateUrls.addAll(extractCandidateUrls(tab, webView))
                com.onyx.browser.web.LocalFileLoader.cleanupTabPreviews(context, tab.id)
                var savedBundle: Bundle? = null
                if (webView != null) {
                    try {
                        val b = Bundle()
                        val list = webView.saveState(b)
                        if (list != null && list.size > 0) {
                            savedBundle = b
                        }
                    } catch (_: Throwable) {}
                } else {
                    savedBundle = loadBundleFromFile(getStateFile(tab.id))
                }
                val snapshot = snapshotCache.get(tab.id)
                val wasActive = (_activeTab.value?.id == tab.id)
                webView?.destroySafely()

                if (canUndo) {
                    states.add(
                        ClosedTabState(
                            tab = tab,
                            index = index,
                            savedStateBundle = savedBundle,
                            snapshot = snapshot,
                            wasActive = wasActive
                        )
                    )
                } else {
                    snapshotCache.remove(tab.id)
                    deleteTabState(tab.id)
                    try { getThumbnailFile(tab.id).delete() } catch (_: Exception) {}
                }
            }
            autoclearTabData(candidateUrls, closingIds, isIncognito = false)

            _normalTabs.value = emptyList()
            if (!canUndo) {
                _archivedTabs.value = emptyList()
                _tabGroups.value = emptyList()
            }
            coroutineScope.launch(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
                if (canUndo) {
                    for (tab in tabsToClose) {
                        database.tabDao().deleteTabById(tab.id)
                    }
                } else {
                    database.tabDao().clearNormalTabs()
                    database.tabGroupDao().clearAllGroups()
                }
            }
            if (_activeTab.value?.isIncognito != true) {
                setActiveTab(null)
            }

            if (canUndo && states.isNotEmpty()) {
                val batch = ClosedTabBatch(
                    states = states,
                    autoCreatedTabId = null,
                    isIncognito = false
                )
                closedBatchesStack.addLast(batch)
                if (closedBatchesStack.size > 10) {
                    val oldest = closedBatchesStack.removeFirst()
                    finalizeClosedBatch(oldest)
                }
            } else if (!canUndo) {
                finalizeAllClosedTabs()
            }
        }
    }

    fun clearAllTabsAndDataForExit() {
        closeAllTabs(incognitoOnly = true, canUndo = false)
        closeAllTabs(incognitoOnly = false, canUndo = false)
        _archivedTabs.value = emptyList()
        _tabGroups.value = emptyList()
        closedBatchesStack.clear()
        clearAllThumbnailsAndCache()
    }

    fun closeTabsCreatedSince(sinceTime: Long) {
        val normalToClose = _normalTabs.value.filter { it.createdAt >= sinceTime }
        val archivedToClose = _archivedTabs.value.filter { it.createdAt >= sinceTime }
        val incognitoToClose = _incognitoTabs.value.filter { it.createdAt >= sinceTime }
        val allClosing = normalToClose + archivedToClose + incognitoToClose
        val closingIds = allClosing.map { it.id }.toSet()

        allClosing.forEach { onTabClosedListener?.invoke(it) }

        if (allClosing.any { it.id == com.onyx.browser.media.MediaPlaybackBridge.currentPlayingTabId }) {
            com.onyx.browser.media.MediaPlaybackBridge.resetMediaPlayback(context)
        }

        val candidateUrls = mutableListOf<String>()
        for (tab in allClosing) {
            val webView = webViewPool.remove(tab.id)
            candidateUrls.addAll(extractCandidateUrls(tab, webView))
            webView?.destroySafely()
            deleteTabState(tab.id)
            snapshotCache.remove(tab.id)
            try { getThumbnailFile(tab.id).delete() } catch (_: Exception) {}
        }
        autoclearTabData(candidateUrls, closingIds)

        val remainingNormal = _normalTabs.value.filter { it.createdAt < sinceTime }
        val remainingArchived = _archivedTabs.value.filter { it.createdAt < sinceTime }
        val remainingIncognito = _incognitoTabs.value.filter { it.createdAt < sinceTime }

        _normalTabs.value = remainingNormal
        _archivedTabs.value = remainingArchived
        _incognitoTabs.value = remainingIncognito

        if (incognitoToClose.isNotEmpty() && remainingIncognito.isEmpty()) {
            purgeIncognitoProfile()
        }

        coroutineScope.launch(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
            for (tab in (normalToClose + archivedToClose)) {
                database.tabDao().deleteTabById(tab.id)
            }
        }

        if (remainingNormal.isEmpty() && remainingIncognito.isEmpty()) {
            setActiveTab(null)
        } else if (_activeTab.value == null || normalToClose.any { it.id == _activeTab.value?.id } || incognitoToClose.any { it.id == _activeTab.value?.id }) {
            val wasIncognito = incognitoToClose.any { it.id == _activeTab.value?.id } || _activeTab.value?.isIncognito == true
            setActiveTab(if (wasIncognito && remainingIncognito.isNotEmpty()) {
                remainingIncognito.last()
            } else {
                remainingNormal.lastOrNull() ?: remainingIncognito.lastOrNull()
            })
        }
    }

    fun updateTabUrlAndTitle(tabId: String, url: String, title: String) {
        if (url.startsWith("data:") || url.startsWith("file:///android_asset/") || url.startsWith("file:///android_res/")) {
            return
        }
        val current = getTabById(tabId) ?: return
        val targetUrl = if (com.onyx.browser.web.LocalFileLoader.isPreviewUrl(url)) {
            current.url.ifBlank { url }
        } else {
            url
        }
        val cleanTitle = if (title.startsWith("data:") || title.startsWith("file:///android_asset/") || title.startsWith("file:///android_res/")) {
            current.title.ifBlank { targetUrl }
        } else if (com.onyx.browser.web.LocalFileLoader.isPreviewUrl(title)) {
            current.title.ifBlank { "Web Archive" }
        } else {
            title.ifBlank { targetUrl }
        }
        val updatedTab = current.copy(
            url = targetUrl,
            title = cleanTitle,
            lastAccessedAt = System.currentTimeMillis(),
            isHibernated = false
        )

        if (updatedTab.isIncognito) {
            _incognitoTabs.value = _incognitoTabs.value.map { if (it.id == tabId) updatedTab else it }
        } else {
            _normalTabs.value = _normalTabs.value.map { if (it.id == tabId) updatedTab else it }
            coroutineScope.launch(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
                database.tabDao().updateTab(updatedTab)
            }
        }

        // Strictly guard: only update _activeTab if this specific tab is currently active
        if (_activeTab.value?.id == tabId) {
            setActiveTab(updatedTab)
        }
    }

    fun updateActiveTab(url: String, title: String) {
        val current = _activeTab.value ?: return
        updateTabUrlAndTitle(current.id, url, title)
    }

    fun getOpenTabCount(): Int {
        val active = _activeTab.value
        return if (active?.isIncognito == true) {
            _incognitoTabs.value.size
        } else {
            _normalTabs.value.size
        }
    }

    fun clearAllWebViews() {
        com.onyx.browser.media.MediaPlaybackBridge.resetMediaPlayback(context)
        incognitoStateBundles.clear()
        webViewPool.values.forEach { it.destroySafely() }
        webViewPool.clear()
    }
}


typealias TabManager = TabCoordinator
