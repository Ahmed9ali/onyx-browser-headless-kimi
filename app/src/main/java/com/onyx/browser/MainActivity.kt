package com.onyx.browser

import android.Manifest
import android.app.Activity
import android.app.AppOpsManager
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.app.SearchManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.drawable.Icon
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.speech.RecognizerIntent
import android.util.Rational
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.provider.MediaStore
import android.webkit.GeolocationPermissions
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.constraintlayout.widget.ConstraintSet
import androidx.core.content.ContextCompat
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.core.view.ViewCompat
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.os.PersistableBundle
import java.io.File
import com.onyx.browser.ui.home.AdjustQuickActionsBottomSheet
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.onyx.browser.data.local.AppDatabase
import com.onyx.browser.data.model.SearchEngine
import com.onyx.browser.data.model.ShortcutItem
import com.onyx.browser.data.model.TabItem
import com.onyx.browser.data.preferences.BrowserPreferences
import com.onyx.browser.data.search.SearchSuggestionRepository
import com.onyx.browser.databinding.ActivityMainBinding
import com.onyx.browser.ui.bookmarks.BookmarksActivity
import com.onyx.browser.ui.browser.*
import com.onyx.browser.ui.viewmodel.BrowserViewModel
import com.onyx.browser.ui.common.SearchEnginePickerBottomSheet
import com.onyx.browser.ui.common.SearchEnginePopupMenu
import com.onyx.browser.ui.common.SearchEngineIconHelper
import com.onyx.browser.ui.downloads.DownloadsActivity
import com.onyx.browser.ui.history.HistoryActivity
import com.onyx.browser.ui.home.EditShortcutDialog
import com.onyx.browser.ui.home.ManageShortcutsBottomSheet
import com.onyx.browser.ui.home.ShortcutsAdapter
import com.onyx.browser.ui.menu.MenuBottomSheet
import com.onyx.browser.ui.menu.ContextMenuBottomSheet
import com.onyx.browser.ui.menu.LanguageSelectionDialog
import com.onyx.browser.ui.tabs.TabSwitcherBottomSheet
import com.onyx.browser.download.DownloadHandler
import com.onyx.browser.web.bridge.FormPostRegistry
import com.onyx.browser.web.LocalFileLoader
import com.onyx.browser.web.BrowserWebChromeClient
import com.onyx.browser.web.BrowserWebView
import com.onyx.browser.web.BrowserWebViewClient
import com.onyx.browser.data.filter.FilterListManager
import com.onyx.browser.download.DownloadNotificationHelper
import com.onyx.browser.media.MediaPlaybackBridge
import com.onyx.browser.media.MediaPlaybackService
import com.onyx.browser.web.DevToolsManager
import com.onyx.browser.web.MediaPlaybackManager
import com.onyx.browser.web.translate.PageTranslateManager
import com.onyx.browser.ui.theme.AccentColorManager
import com.onyx.browser.update.AppUpdateManager
import com.onyx.browser.update.AppUpdatePromptHelper
import com.onyx.browser.update.UpdateInfo
import com.google.android.material.snackbar.Snackbar
import com.onyx.browser.web.TabActionCallback
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity(), TabActionCallback {

    private lateinit var binding: ActivityMainBinding
    lateinit var tabManager: TabCoordinator
    val tabCoordinator: TabCoordinator get() = tabManager
    lateinit var browserViewModel: BrowserViewModel
    lateinit var toolbarLayoutDelegate: ToolbarLayoutController
    val toolbarLayoutController: ToolbarLayoutController get() = toolbarLayoutDelegate
    lateinit var browserMenuCoordinator: BrowserMenuCoordinator
    lateinit var navigationCoordinator: NavigationCoordinator
    lateinit var webChromeCoordinator: WebChromeCoordinator
    lateinit var homeScreenController: HomeScreenController
    lateinit var fileChooserCoordinator: FileChooserCoordinator
    lateinit var webContextMenuController: WebContextMenuCoordinator
    val webContextMenuCoordinator: WebContextMenuCoordinator get() = webContextMenuController
    private lateinit var preferences: BrowserPreferences
    private lateinit var pageExportManager: PageExportCoordinator
    val pageExportCoordinator: PageExportCoordinator get() = pageExportManager
    private lateinit var findInPageController: FindInPageController
    private lateinit var searchController: SearchController

    fun getActiveWebView(): BrowserWebView? = if (::tabManager.isInitialized) tabManager.getActiveWebView() else null

    lateinit var pipController: PipController
    val customVideoView: View?
        get() = if (::pipController.isInitialized) pipController.customVideoView else null
    val customViewCallback: WebChromeClient.CustomViewCallback?
        get() = if (::pipController.isInitialized) pipController.customViewCallback else null
    var justExitedPip: Boolean
        get() = if (::pipController.isInitialized) pipController.justExitedPip else false
        set(value) {
            if (::pipController.isInitialized) pipController.justExitedPip = value
        }
    var isCurrentlyInPip: Boolean
        get() = MediaPlaybackBridge.isCurrentlyInPip
        set(value) {
            MediaPlaybackBridge.isCurrentlyInPip = value
            if (::pipController.isInitialized) pipController.isCurrentlyInPip = value
        }
    private var currentDisplayedTabId: String? = null
    private var isTabSwitching = false
    private var isTabsRestored = false
    private var pendingIntent: Intent? = null
    private var lastThemeMode: Int = -1
    private var lastNightMode: Int = -1
    private var lastAccentColor: String = ""
    private var pendingNightModeRecreate: Boolean = false
    private var isLaunchingChildActivity: Boolean = false
    private val rendererCrashTimestamps = mutableMapOf<String, MutableList<Long>>()
    private var isToolbarHidden: Boolean
        get() = if (::toolbarLayoutDelegate.isInitialized) toolbarLayoutDelegate.isToolbarHidden else false
        set(value) {
            if (::toolbarLayoutDelegate.isInitialized) toolbarLayoutDelegate.isToolbarHidden = value
        }
    private var lastKnownTopBarHeight: Int
        get() = if (::toolbarLayoutDelegate.isInitialized) toolbarLayoutDelegate.lastKnownTopBarHeight else 0
        set(value) {
            if (::toolbarLayoutDelegate.isInitialized) toolbarLayoutDelegate.lastKnownTopBarHeight = value
        }
    private var lastAddressBarAtBottom: Boolean?
        get() = if (::toolbarLayoutDelegate.isInitialized) toolbarLayoutDelegate.lastAddressBarAtBottom else null
        set(value) {
            if (::toolbarLayoutDelegate.isInitialized) toolbarLayoutDelegate.lastAddressBarAtBottom = value
        }
    private var lastStatusBarTopInset: Int = 0
    private var ptrTouchDownX: Float = 0f
    private var ptrTouchDownY: Float = 0f
    private var ptrLastMoveY: Float = 0f
    private var ptrGestureStartedAtTop: Boolean = false
    private var ptrDisarmedForGesture: Boolean = false
    private var ptrIsInTouchMove: Boolean = false
    private var tabSwipeController: TabSwipeController? = null
    // SwipeRefreshLayout stops handling a gesture the moment it is disarmed mid-pull (page scrolled, second finger, DevTools...), and then
    // never gets to run its "release" animation: the half-pulled circle stays on the page. isRefreshing = false does nothing then (it is
    // already false); setProgressViewOffset() is the call that resets the circle (stops animations, hides it, puts it back).
    private val ptrSpinnerReset = Runnable {
        if (::binding.isInitialized && !binding.swipeRefreshLayout.isRefreshing && !ptrIsInTouchMove) updateSwipeRefreshOffset()
    }
    private val ptrTouchSlop: Int by lazy { android.view.ViewConfiguration.get(this).scaledTouchSlop }

    private fun isInPipMode(): Boolean {
        return isCurrentlyInPip ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInPictureInPictureMode)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN && ::pipController.isInitialized) {
            pipController.onFullscreenUserInteraction()
        }
        val wv = if (::tabManager.isInitialized) tabManager.getActiveWebView() else null
        // Multi-touch pinch-to-zoom & direction/scroll-position safety hook for pull-to-refresh
        if (ev.pointerCount > 1) {
            ptrDisarmedForGesture = true
            binding.swipeRefreshLayout.isEnabled = false
        } else if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            ptrTouchDownX = ev.rawX
            ptrTouchDownY = ev.rawY
            ptrLastMoveY = ev.rawY
            ptrIsInTouchMove = false
            val url = (wv?.url ?: "").lowercase()
            // On ACTION_DOWN, check synchronous native top-of-page state so SwipeRefreshLayout always
            // runs its ACTION_DOWN branch to record a fresh mInitialDownY (preventing stale mInitialDownY).
            // Inner-container scroll state from TouchBridge is enforced on ACTION_MOVE.
            val canStartPtr = preferences.isPullToRefreshEnabled &&
                binding.homeLayout.root.visibility != View.VISIBLE &&
                wv != null &&
                !wv.isDevToolsExpanded &&
                !wv.canScrollVertically(-1) &&
                wv.scrollY == 0 &&
                !isReelOrFeedUrl(url)
            ptrGestureStartedAtTop = canStartPtr
            ptrDisarmedForGesture = !canStartPtr
            if (wv?.isDevToolsExpanded != true && binding.homeLayout.root.visibility != View.VISIBLE) {
                binding.swipeRefreshLayout.isEnabled = preferences.isPullToRefreshEnabled
            }
        } else if (ev.actionMasked == MotionEvent.ACTION_MOVE) {
            ptrIsInTouchMove = true
            val dyFromDown = ev.rawY - ptrTouchDownY
            val dxFromDown = ev.rawX - ptrTouchDownX
            val dyStep = ev.rawY - ptrLastMoveY
            ptrLastMoveY = ev.rawY
            if (wv == null ||
                wv.scrollY > 0 ||
                wv.canScrollVertically(-1) ||
                wv.hasScrolledDuringCurrentTouch ||
                !wv.touchBridge.isPullToRefreshAllowed
            ) {
                ptrDisarmedForGesture = true
            }
            // Any upward swipe (scrolling down the page) or horizontal drag permanently disarms PTR for this gesture
            if (dyFromDown < -ptrTouchSlop ||
                dyStep < -ptrTouchSlop ||
                (kotlin.math.abs(dxFromDown) > ptrTouchSlop && kotlin.math.abs(dxFromDown) > kotlin.math.abs(dyFromDown))
            ) {
                ptrDisarmedForGesture = true
            }
        }
        val gestureEnded = ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL
        // swipe sideways on the address bar = previous / next tab (the controller takes a gesture over only once it is clearly horizontal)
        when (tabSwipeController?.onTouch(ev)) {
            TabSwipeController.Result.STARTED -> {
                val cancel = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
                super.dispatchTouchEvent(cancel)
                cancel.recycle()
                return true
            }
            TabSwipeController.Result.CONSUMED -> { if (gestureEnded) endPtrGesture(wv); return true }
            else -> {}
        }
        val handled = super.dispatchTouchEvent(ev)
        // The pull-to-refresh state is cleared only AFTER the layout has seen the release: its release (snap back / start refreshing)
        // runs only while its child-scroll callback still says "pull allowed", and that callback reads these flags. Clearing them first
        // made the layout ignore the lift and leave the half-pulled circle on the page.
        if (gestureEnded) endPtrGesture(wv)
        return handled
    }

    /**
     * The tabs in the order the tab switcher shows them: one mixed list where a group sits where its first tab sits and its tabs stay
     * together. A swipe on the address bar moves to the neighbour in THIS order, not to the neighbour in storage order (which can be
     * a tab of another group, or a far tab that only sits next to it in the list).
     */
    private fun tabSwipeOrder(): List<TabItem> {
        val list = if (tabManager.activeTab.value?.isIncognito == true) tabManager.incognitoTabs.value else tabManager.normalTabs.value
        val seen = HashSet<String>()
        val out = ArrayList<TabItem>(list.size)
        for (t in list) {
            val gid = t.groupId
            if (gid == null) out.add(t)
            else if (seen.add(gid)) out.addAll(list.filter { it.groupId == gid })
        }
        return out
    }

    private fun endPtrGesture(wv: BrowserWebView?) {
        ptrIsInTouchMove = false
        ptrGestureStartedAtTop = false
        ptrDisarmedForGesture = false
        binding.swipeRefreshLayout.isEnabled = preferences.isPullToRefreshEnabled && (wv?.isDevToolsExpanded != true) && binding.homeLayout.root.visibility != View.VISIBLE
        // safety net: a circle still showing after the layout's own release animation (about 0.3 s) is stuck
        binding.swipeRefreshLayout.removeCallbacks(ptrSpinnerReset)
        binding.swipeRefreshLayout.postDelayed(ptrSpinnerReset, 650L)
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun startActivityForResult(intent: Intent, requestCode: Int, options: Bundle?) {
        isLaunchingChildActivity = true
        if (::pipController.isInitialized) {
            pipController.disarmAutoEnter()
        }
        super.startActivityForResult(intent, requestCode, options)
    }

    companion object {
        var currentInstance: java.lang.ref.WeakReference<MainActivity>? = null
        const val ACTION_PIP_PLAY_PAUSE = "com.onyx.browser.action.PIP_PLAY_PAUSE"
        const val ACTION_PIP_REWIND = "com.onyx.browser.action.PIP_REWIND"
        const val ACTION_PIP_FORWARD = "com.onyx.browser.action.PIP_FORWARD"
        const val ACTION_WIDGET_SEARCH = "com.onyx.browser.action.WIDGET_SEARCH"
        const val ACTION_WIDGET_VOICE_SEARCH = "com.onyx.browser.action.WIDGET_VOICE_SEARCH"
        const val ACTION_WIDGET_INCOGNITO_SEARCH = "com.onyx.browser.action.WIDGET_INCOGNITO_SEARCH"
        const val EXTRA_FROM_DOWNLOADS = "com.onyx.browser.extra.FROM_DOWNLOADS"
    }

    private fun getMediaTargetWebView(): BrowserWebView? {
        val playingWv = MediaPlaybackBridge.currentPlayingWebView?.get() as? BrowserWebView
        if (playingWv != null) return playingWv
        val playingId = MediaPlaybackBridge.currentPlayingTabId
        if (!playingId.isNullOrBlank()) {
            val wv = tabManager.getWebView(playingId)
            if (wv != null) return wv
        }
        return tabManager.getActiveWebView()
    }


    private var lastNavBarBottomInset: Int = 0
    // Permission Launchers
    private var pendingStorageAction: (() -> Unit)? = null
    private val storagePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        if (isGranted) {
            pendingStorageAction?.invoke()
        } else {
            Toast.makeText(this, "Storage permission required to download files", Toast.LENGTH_SHORT).show()
        }
        pendingStorageAction = null
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        isSystemDialogOrChooserPending = false
    }

    private val voiceSearchMicLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        if (isGranted) {
            startVoiceSearchIntent()
        } else {
            Toast.makeText(this, "Microphone permission required for voice search", Toast.LENGTH_SHORT).show()
        }
    }

    private val locationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        isSystemDialogOrChooserPending = false
        if (::webChromeCoordinator.isInitialized) {
            webChromeCoordinator.onLocationPermissionsResult(permissions)
        }
    }

    private fun promptWebPermission(
        host: String,
        title: String,
        message: String,
        iconResId: Int = R.drawable.ic_lock,
        isHttps: Boolean = true,
        onAllowedAlways: () -> Unit,
        onAllowedWhileVisiting: () -> Unit,
        onDenied: (permanently: Boolean) -> Unit
    ) {
        if (::webChromeCoordinator.isInitialized) {
            webChromeCoordinator.showWebPermissionDialog(
                host = host,
                title = title,
                message = message,
                iconResId = iconResId,
                isHttps = isHttps,
                onAllowedAlways = onAllowedAlways,
                onAllowedWhileVisiting = onAllowedWhileVisiting,
                onDenied = onDenied
            )
        } else {
            onDenied(false)
        }
    }

    private fun handleGeolocationPrompt(origin: String?, callback: GeolocationPermissions.Callback?) {
        if (!::webChromeCoordinator.isInitialized) return
        webChromeCoordinator.showGeolocationPermissionDialog(
            origin = origin,
            callback = callback,
            requestOsLocationPermissions = { perms ->
                isSystemDialogOrChooserPending = true
                locationPermissionLauncher.launch(perms)
            }
        )
    }

    private var isSystemDialogOrChooserPending: Boolean = false

    internal fun onCredentialManagerDialogStart() {
        isSystemDialogOrChooserPending = true
        if (::pipController.isInitialized) {
            pipController.disarmAutoEnter()
        }
    }

    internal fun onCredentialManagerDialogEnd() {
        isSystemDialogOrChooserPending = false
        updatePipParams()
    }

    private fun safeGrantWebPermission(request: PermissionRequest, resources: Array<String>) {
        if (::webChromeCoordinator.isInitialized) {
            webChromeCoordinator.safeGrantWebPermission(request, resources)
        }
    }

    private fun safeDenyWebPermission(request: PermissionRequest) {
        if (::webChromeCoordinator.isInitialized) {
            webChromeCoordinator.safeDenyWebPermission(request)
        }
    }

    private val webMediaPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        isSystemDialogOrChooserPending = false
        if (::webChromeCoordinator.isInitialized) {
            webChromeCoordinator.onWebMediaPermissionsResult(permissions)
        }
    }

    private fun handleWebPermissionRequest(request: PermissionRequest?) {
        if (!::webChromeCoordinator.isInitialized) return
        webChromeCoordinator.handleWebPermissionRequest(
            request = request,
            requestOsMediaPermissions = { perms ->
                isSystemDialogOrChooserPending = true
                webMediaPermissionLauncher.launch(perms)
            }
        )
    }

    private fun handleWebPermissionRequestCanceled(request: PermissionRequest?) {
        if (::webChromeCoordinator.isInitialized) {
            webChromeCoordinator.handleWebPermissionRequestCanceled(request)
        }
    }

    fun requestNotificationPermissionForSite(host: String, callback: (String) -> Unit) {
        if (!::webChromeCoordinator.isInitialized) {
            callback("denied")
            return
        }
        webChromeCoordinator.requestNotificationPermissionForSite(
            host = host,
            requestOsNotificationPermission = {
                isSystemDialogOrChooserPending = true
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            },
            callback = callback
        )
    }

    // ── File Chooser Subsystem (File uploads, Gallery selection & Photo capture) ──
    private val fileChooserCameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (::fileChooserCoordinator.isInitialized) {
            fileChooserCoordinator.handleCameraPermissionResult(granted)
        } else {
            isSystemDialogOrChooserPending = false
        }
    }

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (::fileChooserCoordinator.isInitialized) {
            fileChooserCoordinator.handleActivityResult(result.resultCode, result.data)
        } else {
            isSystemDialogOrChooserPending = false
        }
    }

    fun createCameraImageUri(): Uri? {
        return if (::fileChooserCoordinator.isInitialized) {
            fileChooserCoordinator.createCameraImageUri()
        } else {
            null
        }
    }

    fun launchFileChooser(fileChooserParams: WebChromeClient.FileChooserParams?): Boolean {
        return if (::fileChooserCoordinator.isInitialized) {
            fileChooserCoordinator.launchFileChooser(fileChooserParams)
        } else {
            false
        }
    }

    private fun handleShowFileChooser(
        filePathCallback: ValueCallback<Array<Uri>>?,
        fileChooserParams: WebChromeClient.FileChooserParams?
    ): Boolean {
        return if (::fileChooserCoordinator.isInitialized) {
            fileChooserCoordinator.handleShowFileChooser(filePathCallback, fileChooserParams)
        } else {
            try { filePathCallback?.onReceiveValue(null) } catch (_: Throwable) {}
            false
        }
    }

    // Voice Search Result Launcher
    private val voiceSearchLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val matches = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
            if (!matches.isNullOrEmpty()) {
                val query = matches[0]
                binding.etUrl.setText(query)
                performSearchOrLoad(query)
            }
        }
    }

    // Bookmarks URL Result Launcher
    private val bookmarksLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val url = result.data?.getStringExtra(BookmarksActivity.EXTRA_URL)
            val action = result.data?.getStringExtra(BookmarksActivity.EXTRA_ACTION) ?: BookmarksActivity.ACTION_OPEN
            val title = result.data?.getStringExtra(BookmarksActivity.EXTRA_TITLE)
            val isBookmarklet = result.data?.getBooleanExtra(BookmarksActivity.EXTRA_IS_BOOKMARKLET, false) == true ||
                    url?.trim()?.startsWith("javascript:", ignoreCase = true) == true

            if (!url.isNullOrBlank()) {
                when {
                    isBookmarklet || action == BookmarksActivity.ACTION_RUN_BOOKMARKLET -> {
                        executeBookmarklet(url, title)
                    }
                    action == BookmarksActivity.ACTION_OPEN_NEW_TAB -> {
                        val newTab = tabManager.createNewTab(url, isIncognito = false)
                        tabManager.selectTab(newTab)
                        currentDisplayedTabId = newTab.id
                        updateTabBadgeCount()
                        showWebView(newTab, forceUrl = url)
                    }
                    action == BookmarksActivity.ACTION_OPEN_INCOGNITO -> {
                        val newTab = tabManager.createNewTab(url, isIncognito = true)
                        tabManager.selectTab(newTab)
                        currentDisplayedTabId = newTab.id
                        updateTabBadgeCount()
                        showWebView(newTab, forceUrl = url)
                    }
                    else -> {
                        performSearchOrLoad(url)
                    }
                }
            }
        }
    }

    // History URL Result Launcher
    private val historyLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val url = result.data?.getStringExtra(HistoryActivity.EXTRA_URL)
            if (!url.isNullOrBlank()) {
                performSearchOrLoad(url)
            }
        }
    }

    fun executeBookmarklet(scriptOrUrl: String, title: String? = null) {
        val webView = tabManager.getActiveWebView()
        if (webView == null) {
            Toast.makeText(this, R.string.no_active_page_for_bookmarklet, Toast.LENGTH_SHORT).show()
            return
        }

        var script = if (scriptOrUrl.trim().startsWith("javascript:", ignoreCase = true)) {
            scriptOrUrl.trim().substring(11).trim()
        } else {
            scriptOrUrl.trim()
        }

        if (script.contains("%")) {
            try {
                val protectedScript = script.replace("+", "%2B")
                script = java.net.URLDecoder.decode(protectedScript, "UTF-8")
            } catch (_: Exception) {
                // Fallback to raw script
            }
        }

        if (script.isBlank()) return

        val displayName = if (!title.isNullOrBlank()) title else getString(R.string.bookmarklet_badge)
        Toast.makeText(this, getString(R.string.running_bookmarklet, displayName), Toast.LENGTH_SHORT).show()

        runOnUiThread {
            webView.evaluateJavascript(script, null)
        }

        if (searchController.isSearchMode) {
            searchController.exitSearchMode()
        }
    }

    fun openBookmarks(openAddDialog: Boolean = false) {
        val intent = Intent(this, BookmarksActivity::class.java).apply {
            if (openAddDialog) {
                putExtra(BookmarksActivity.EXTRA_OPEN_ADD_DIALOG, true)
            }
        }
        bookmarksLauncher.launch(intent)
    }

    fun openHistory() {
        historyLauncher.launch(Intent(this, HistoryActivity::class.java))
    }

    fun openDownloads() {
        startActivity(Intent(this, DownloadsActivity::class.java))
    }

    // QR Scanner Result Launcher
    private val qrScannerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val value = result.data?.getStringExtra(com.onyx.browser.ui.qr.QrScannerActivity.RESULT_QR_VALUE)
            if (!value.isNullOrBlank()) {
                performSearchOrLoad(value)
            }
        }
    }

    private val previewTabsFromDownloads = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    private val previewTabsFromExternal = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    private val localFileViewTabs = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    fun isLocalFileView(tab: TabItem?): Boolean {
        if (tab == null) return false
        val activeWv = tabManager.getActiveWebView()
        val currentWvUrl = activeWv?.url
        if (currentWvUrl != null && (currentWvUrl.startsWith("http://", ignoreCase = true) || currentWvUrl.startsWith("https://", ignoreCase = true))) {
            return false
        }
        val tabUrl = tab.url
        if (tabUrl.startsWith("http://", ignoreCase = true) || tabUrl.startsWith("https://", ignoreCase = true)) {
            return false
        }
        return localFileViewTabs.contains(tab.id) ||
                previewTabsFromDownloads.contains(tab.id) ||
                previewTabsFromExternal.contains(tab.id) ||
                com.onyx.browser.web.LocalFileLoader.isLocalFile(this, tabUrl) ||
                com.onyx.browser.web.LocalFileLoader.isPreviewUrl(tabUrl) ||
                (currentWvUrl != null && (com.onyx.browser.web.LocalFileLoader.isLocalFile(this, currentWvUrl) || com.onyx.browser.web.LocalFileLoader.isPreviewUrl(currentWvUrl)))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        AccentColorManager.applyThemeOverlay(this)
        super.onCreate(savedInstanceState)
        currentInstance = java.lang.ref.WeakReference(this)
        window.setFlags(
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
        )
        enforceHighRefreshRate()
        
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = android.graphics.Color.TRANSPARENT
        val insetsController = WindowCompat.getInsetsController(window, window.decorView)
        val isNightMode = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        insetsController.isAppearanceLightStatusBars = !isNightMode
        
        preferences = BrowserPreferences.getInstance(this)
        preferences.applyTheme()
        lastThemeMode = preferences.themeMode
        lastNightMode = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        lastAccentColor = preferences.accentColorHex
        com.onyx.browser.download.DownloadEngineManager.init(this)
        pageExportManager = PageExportCoordinator(this, lifecycleScope)
        navigationCoordinator = NavigationCoordinator(this, preferences)
        webChromeCoordinator = WebChromeCoordinator(this, preferences)
        tabManager = TabCoordinator(this, lifecycleScope)
        tabManager.onTabClosedListener = { tab ->
            previewTabsFromDownloads.remove(tab.id)
            previewTabsFromExternal.remove(tab.id)
            localFileViewTabs.remove(tab.id)
        }
        browserViewModel = ViewModelProvider(this)[BrowserViewModel::class.java]
        browserViewModel.bindTabManager(tabManager)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        // needs the inflated layout (binding) and tabManager: built here, never earlier in onCreate
        tabSwipeController = TabSwipeController(
            bar = binding.topBarBox,
            content = { if (binding.homeLayout.root.visibility == View.VISIBLE) binding.homeLayout.root else binding.swipeRefreshLayout },
            tabs = { tabSwipeOrder() },
            activeTabId = { tabManager.activeTab.value?.id },
            select = { tabManager.switchToTab(it) },
            blocked = { (::searchController.isInitialized && searchController.isSearchMode) || binding.etUrl.hasFocus() }
        )
        toolbarLayoutDelegate = ToolbarLayoutController(this, binding, preferences)
        browserMenuCoordinator = BrowserMenuCoordinator(this, binding, preferences)
        fileChooserCoordinator = FileChooserCoordinator(
            activity = this,
            onLaunchFileChooserIntent = { intent -> fileChooserLauncher.launch(intent) },
            onRequestCameraPermission = { fileChooserCameraPermissionLauncher.launch(Manifest.permission.CAMERA) },
            onChooserPendingStateChanged = { pending -> isSystemDialogOrChooserPending = pending },
            onActiveWebViewResume = { tabManager.getActiveWebView()?.onResume() }
        )
        homeScreenController = HomeScreenController(
            activity = this,
            binding = binding,
            preferences = preferences,
            coroutineScope = lifecycleScope,
            onNavigateToUrl = { url -> performSearchOrLoad(url) }
        )
        webContextMenuController = WebContextMenuCoordinator(
            activity = this,
            coroutineScope = lifecycleScope,
            isTabIncognito = { tabId ->
                tabManager.getTabById(tabId)?.isIncognito ?: (tabManager.activeTab.value?.isIncognito ?: false)
            },
            onOpenInNewTab = { url, isIncognito -> openUrlInNewTab(url, isIncognito) },
            onOpenInIncognitoTab = { url -> openUrlInIncognitoTab(url) },
            onEditUrlInSearchBar = { url -> editUrlInSearchBar(url) }
        )

        applyToolbarPosition(preferences.isAddressBarAtBottom && binding.homeLayout.root.visibility != View.VISIBLE, initial = true)

        try {
            startService(Intent(this, com.onyx.browser.privacy.ClearOnExitService::class.java))
        } catch (_: Throwable) {}

        val accentTint = AccentColorManager.getAccentColorStateList(this)
        binding.progressBar.progressTintList = accentTint
        binding.ivTranslateIcon.imageTintList = accentTint
        binding.pbTranslateLoading.indeterminateTintList = accentTint

        // Handle Scroll to Top FAB
        binding.fabScrollToTop.setOnClickListener {
            val wv = tabManager.getActiveWebView()
            wv?.scrollTo(0, 0)
            binding.fabScrollToTop.visibility = android.view.View.GONE
            showToolbar(animated = true)
        }
        
        // Handle edge-to-edge system bars (Status Bar & Gesture Nav Bar)
        ViewCompat.setOnApplyWindowInsetsListener(binding.mainRoot) { _, windowInsets ->
            if (isInPipMode()) {
                binding.statusBarSpace.visibility = View.GONE
                binding.contentContainer.setPadding(0, 0, 0, 0)
                return@setOnApplyWindowInsetsListener windowInsets
            }

            val statusBarInsets = windowInsets.getInsets(
                WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val navBarInsets = windowInsets.getInsets(WindowInsetsCompat.Type.navigationBars())
            val imeInsets = windowInsets.getInsets(WindowInsetsCompat.Type.ime())
            if (customVideoView == null) {
                lastNavBarBottomInset = navBarInsets.bottom
                lastStatusBarTopInset = statusBarInsets.top
            } else {
                if (navBarInsets.bottom > 0) lastNavBarBottomInset = navBarInsets.bottom
                if (statusBarInsets.top > 0) lastStatusBarTopInset = statusBarInsets.top
                binding.statusBarSpace.visibility = View.GONE
                binding.contentContainer.setPadding(0, 0, 0, 0)
                return@setOnApplyWindowInsetsListener windowInsets
            }

            val statusBarHeight = statusBarInsets.top
            val spaceLp = binding.statusBarSpace.layoutParams
            if (spaceLp != null && spaceLp.height != statusBarHeight) {
                spaceLp.height = statusBarHeight
                binding.statusBarSpace.layoutParams = spaceLp
            }
            binding.statusBarSpace.visibility = if (statusBarHeight > 0) View.VISIBLE else View.GONE

            val baseBottomPaddingPx = (8 * resources.displayMetrics.density).toInt()
            val topPaddingPx = (6 * resources.displayMetrics.density).toInt()
            val isBottom = preferences.isAddressBarAtBottom && binding.homeLayout.root.visibility != View.VISIBLE

            if (isBottom) {
                if (imeInsets.bottom > 0) {
                    binding.topBar.setPadding(
                        binding.topBar.paddingLeft,
                        topPaddingPx,
                        binding.topBar.paddingRight,
                        baseBottomPaddingPx
                    )
                    val lp = binding.topBar.layoutParams as? ViewGroup.MarginLayoutParams
                    if (lp != null && !isToolbarHidden && lp.bottomMargin != imeInsets.bottom) {
                        lp.bottomMargin = imeInsets.bottom
                        binding.topBar.layoutParams = lp
                    }
                } else {
                    binding.topBar.setPadding(
                        binding.topBar.paddingLeft,
                        topPaddingPx,
                        binding.topBar.paddingRight,
                        baseBottomPaddingPx + navBarInsets.bottom
                    )
                    val lp = binding.topBar.layoutParams as? ViewGroup.MarginLayoutParams
                    if (lp != null && !isToolbarHidden && lp.bottomMargin != 0) {
                        lp.bottomMargin = 0
                        binding.topBar.layoutParams = lp
                    }
                }
                binding.contentContainer.setPadding(
                    binding.contentContainer.paddingLeft,
                    binding.contentContainer.paddingTop,
                    binding.contentContainer.paddingRight,
                    0
                )
                binding.searchOverlay.setPadding(0, 0, 0, 0)
            } else {
                binding.topBar.setPadding(
                    binding.topBar.paddingLeft,
                    topPaddingPx,
                    binding.topBar.paddingRight,
                    baseBottomPaddingPx
                )
                val effectiveBottom = if (imeInsets.bottom > 0) imeInsets.bottom else navBarInsets.bottom
                binding.contentContainer.setPadding(
                    binding.contentContainer.paddingLeft,
                    binding.contentContainer.paddingTop,
                    binding.contentContainer.paddingRight,
                    effectiveBottom
                )
                binding.searchOverlay.setPadding(
                    0,
                    0,
                    0,
                    effectiveBottom
                )
            }

            binding.topBar.post {
                if (binding.topBar.height > 0) {
                    lastKnownTopBarHeight = binding.topBar.height
                }
                if (isBottom) {
                    val fabLp = binding.fabScrollToTop.layoutParams as? ViewGroup.MarginLayoutParams
                    if (fabLp != null) {
                        val barH = if (lastKnownTopBarHeight > 0) lastKnownTopBarHeight else (56 * resources.displayMetrics.density).toInt()
                        val targetFabMargin = barH + (16 * resources.displayMetrics.density).toInt()
                        if (fabLp.bottomMargin != targetFabMargin) {
                            fabLp.bottomMargin = targetFabMargin
                            binding.fabScrollToTop.layoutParams = fabLp
                        }
                    }
                }
            }

            windowInsets
        }
        
        binding.swipeRefreshLayout.setOnRefreshListener { 
            val activeTab = tabManager.activeTab.value
            val wv = tabManager.getActiveWebView()
            val failingUrl = wv?.currentSyntheticState?.failingUrl ?: wv?.lastFailingUrl
            if (!failingUrl.isNullOrBlank() && wv != null) {
                wv.clearSyntheticState()
                wv.loadUrl(failingUrl)
                binding.swipeRefreshLayout.isRefreshing = false
            } else if (activeTab != null && wv != null && LocalFileLoader.isLocalFile(this, activeTab.url)) {
                LocalFileLoader.loadLocalFile(this, wv, activeTab.url)
                binding.swipeRefreshLayout.isRefreshing = false
            } else {
                wv?.reload()
                // The spinner only says "refresh started" (the progress bar shows the loading). It used to wait for progress 100 of
                // the displayed tab, so a reload that never reported it (single-page sites, a tab change, a stalled page) left the
                // spinner hanging for good.
                binding.swipeRefreshLayout.postDelayed({
                    if (binding.swipeRefreshLayout.isRefreshing) binding.swipeRefreshLayout.isRefreshing = false
                }, 700L)
            }
        }
        // Fluid, responsive pull-to-refresh trigger distance (76dp matching modern Chrome & Clint).
        val triggerDp = (76 * resources.displayMetrics.density).toInt()
        binding.swipeRefreshLayout.setDistanceToTriggerSync(triggerDp)
        updateSwipeRefreshTheme()
        updateSwipeRefreshOffset()

        binding.swipeRefreshLayout.setOnChildScrollUpCallback { _, _ ->
            // Block pull-to-refresh if disabled in settings
            if (!preferences.isPullToRefreshEnabled) return@setOnChildScrollUpCallback true
            // Block pull-to-refresh on homepage and when webview can't scroll up
            if (binding.homeLayout.root.visibility == View.VISIBLE) return@setOnChildScrollUpCallback true
            val webView = tabManager.getActiveWebView() ?: return@setOnChildScrollUpCallback true
            if (webView.canScrollVertically(-1) || webView.scrollY > 0 || webView.hasScrolledDuringCurrentTouch) {
                return@setOnChildScrollUpCallback true
            }

            // Block pull-to-refresh if gesture did not start at the top or was disarmed by upward/horizontal scroll
            if (!ptrGestureStartedAtTop || ptrDisarmedForGesture) return@setOnChildScrollUpCallback true

            // Block pull-to-refresh if DevTools panel is open/expanded
            if (webView.isDevToolsExpanded) return@setOnChildScrollUpCallback true

            // Block pull-to-refresh on immersive reels, shorts, and video feeds
            val url = (webView.url ?: "").lowercase()
            if (isReelOrFeedUrl(url)) return@setOnChildScrollUpCallback true

            // Block pull-to-refresh if inner container is scrolled, overscroll-behavior is none/contain,
            // or body is overflow-hidden (enforced during ACTION_MOVE so ACTION_DOWN always initializes mInitialDownY)
            if (ptrIsInTouchMove && !webView.touchBridge.isPullToRefreshAllowed) return@setOnChildScrollUpCallback true

            false
        }

        val database = AppDatabase.getInstance(this)
        val suggestionRepository = (application as? BrowserApplication)?.appContainer?.searchSuggestionRepository
            ?: SearchSuggestionRepository(database.historyDao(), database.bookmarkDao())
        searchController = SearchController(
            activity = this,
            binding = binding,
            preferences = preferences,
            suggestionRepository = suggestionRepository,
            coroutineScope = lifecycleScope,
            getActivePageUrl = { getActivePageUrl() },
            getActiveTab = { tabManager.activeTab.value },
            performSearchOrLoad = { target -> performSearchOrLoad(target) },
            updateAddressBarDisplay = { url -> updateAddressBarDisplay(url) },
            showSoftKeyboard = { showSoftKeyboard() },
            hideSoftKeyboard = { hideSoftKeyboard() },
            isLikelyUrl = { url -> isLikelyUrl(url) }
        )
        searchController.setup()

        setupTopToolbar()
        findInPageController = FindInPageController(this, binding) { tabManager.getActiveWebView() }
        findInPageController.setup()
        setupTranslateBar()
        setupHomepageInteractions()
        setupBackNavigation()
        setupMediaPlaybackListener()

        pipController = PipController(
            activity = this,
            binding = binding,
            preferences = preferences,
            getActiveWebView = { tabManager.getActiveWebView() },
            getMediaTargetWebView = { getMediaTargetWebView() },
            onHideUiForPip = {
                binding.contentContainer.setPadding(0, 0, 0, 0)
                binding.statusBarSpace.visibility = View.GONE
                binding.topBar.visibility = View.GONE
                binding.topBarDivider.visibility = View.GONE
                binding.homeBottomBar.visibility = View.GONE
                binding.tabGroupBottomBar.visibility = View.GONE
                binding.homeLayout.root.visibility = View.GONE
                binding.fullscreenControlsOverlay.visibility = View.GONE
                binding.progressBar.visibility = View.GONE
                findInPageController.hide()
                binding.searchOverlay.visibility = View.GONE
            },
            onRestoreUiFromPip = { isCustomVideo ->
                if (!isCustomVideo) {
                    val activeTab = tabManager.activeTab.value
                    if (activeTab != null && activeTab.url.isNotBlank() &&
                        !activeTab.url.startsWith("onyx://") && !activeTab.url.startsWith("about:")) {
                        binding.homeLayout.root.visibility = View.GONE
                        binding.webViewContainer.visibility = View.VISIBLE
                    } else {
                        binding.homeLayout.root.visibility = View.VISIBLE
                        binding.webViewContainer.visibility = View.GONE
                    }
                    val effectiveBottom = preferences.isAddressBarAtBottom && binding.homeLayout.root.visibility != View.VISIBLE
                    binding.contentContainer.setPadding(0, 0, 0, if (effectiveBottom) 0 else lastNavBarBottomInset)
                    if (lastStatusBarTopInset > 0) {
                        binding.statusBarSpace.visibility = View.VISIBLE
                    }
                    binding.tabGroupBottomBar.visibility = if (searchController.isSearchMode) View.GONE else View.VISIBLE
                    if (::homeScreenController.isInitialized) {
                        homeScreenController.syncHomeBars()
                    }
                    ViewCompat.requestApplyInsets(binding.mainRoot)
                }
            }
        )
        pipController.registerReceiver()

        checkNotificationPermissionForDownloads()
        setupAppUpdateChecker()
        setupAutomationKeyboardGuard()

        lifecycleScope.launch {
            if (preferences.isClearOnExitEnabled && preferences.hasPendingExitClearance) {
                com.onyx.browser.privacy.ClearDataOnExitHelper.clearAllBrowsingDataSync(applicationContext, tabManager)
                preferences.hasPendingExitClearance = false
            }
            tabManager.restoreTabs()
            tabManager.hibernateIdleTabs()
            isTabsRestored = true
            observeTabs()
            val arrivedWhileStarting = pendingIntent != null   // onNewIntent also replaces [intent], so comparing the two says nothing
            val intentToHandle = pendingIntent ?: intent
            pendingIntent = null
            val isActionIntent = intentToHandle?.action?.startsWith("com.onyx.browser.action.") == true
            if (savedInstanceState == null || arrivedWhileStarting || isActionIntent) {
                handleIncomingIntent(intentToHandle)
            }
        }
    }

    fun applyAddressBarPositionLayout(isBottom: Boolean = preferences.isAddressBarAtBottom, initial: Boolean = false) {
        val effectiveBottom = isBottom && binding.homeLayout.root.visibility != View.VISIBLE
        applyToolbarPosition(effectiveBottom, initial)
    }

    fun applyToolbarPosition(isBottom: Boolean, initial: Boolean = false) {
        val effectiveBottom = isBottom && binding.homeLayout.root.visibility != View.VISIBLE
        if (::toolbarLayoutDelegate.isInitialized) {
            toolbarLayoutDelegate.applyToolbarPosition(effectiveBottom, lastNavBarBottomInset, initial)
        }
        if (::homeScreenController.isInitialized) {
            homeScreenController.syncHomeBars()
        }
        if (::browserViewModel.isInitialized) {
            browserViewModel.refreshPreferences()
        }
        binding.topBar.post { updateSwipeRefreshOffset() }
    }

    fun updateSwipeRefreshOffset() {
        val density = resources.displayMetrics.density
        val topBarHeight = if (lastKnownTopBarHeight > 0) lastKnownTopBarHeight else binding.topBar.height
        val statusBarHeight = binding.root.rootWindowInsets?.let { insets ->
            WindowInsetsCompat.toWindowInsetsCompat(insets, binding.root)
                .getInsets(WindowInsetsCompat.Type.statusBars()).top
        } ?: (24 * density).toInt()

        // The circle slides OUT from the top edge of the page, like Brave's: it starts fully above the layout (clipped, so hidden under the
        // address bar) and travels down as the finger pulls. (The offsets are measured from the layout's own top, which is the bottom of the
        // address bar when the bar is on top: adding the bar's height again made the circle pop up in the middle of the page.)
        val startOffset = -(44 * density).toInt()
        val endOffset = (if (preferences.isAddressBarAtBottom) statusBarHeight else 0) + (64 * density).toInt()

        binding.swipeRefreshLayout.setProgressViewOffset(false, startOffset, endOffset)
    }

    fun updateSwipeRefreshTheme() {
        val typedValue = android.util.TypedValue()
        theme.resolveAttribute(com.google.android.material.R.attr.colorSurface, typedValue, true)
        val surfaceColor = typedValue.data

        theme.resolveAttribute(androidx.appcompat.R.attr.colorPrimary, typedValue, true)
        val primaryColor = typedValue.data

        binding.swipeRefreshLayout.setProgressBackgroundColorSchemeColor(surfaceColor)
        binding.swipeRefreshLayout.setColorSchemeColors(primaryColor)
    }

    private fun setupTopToolbar() {
        // Back Button in Search Mode (returns to page or homepage)
        binding.btnSearchBack.setOnClickListener {
            searchController.exitSearchMode()
        }

        // Search Engine Icon
        updateSearchEngineIcon()
        binding.btnSearchEngine.setOnClickListener {
            val popup = SearchEnginePopupMenu(
                context = this,
                currentEngine = preferences.searchEngine,
                onEngineSelected = { engine ->
                    preferences.searchEngine = engine
                    updateSearchEngineIcon()
                    com.onyx.browser.ui.widget.SearchWidgetProvider.updateAllWidgets(this)
                    val currentQuery = binding.etUrl.text?.toString()?.trim() ?: ""
                    if (searchController.isSearchMode && currentQuery.isNotEmpty()) {
                        searchController.fetchSearchSuggestions(currentQuery)
                    }
                }
            )
            popup.show(binding.btnSearchEngine)
        }

        // Home / Refresh / Back Button
        updateHomeButtonAppearance()
        binding.btnHome.setOnClickListener {
            val currentTab = tabManager.activeTab.value
            if (isLocalFileView(currentTab)) {
                onBackPressedDispatcher.onBackPressed()
            } else if (preferences.isHomeReplacedWithRefresh) {
                tabManager.getActiveWebView()?.reload()
            } else if (currentTab != null && currentTab.url.isNotBlank() && !currentTab.url.startsWith("about:blank", ignoreCase = true)) {
                val newTab = tabManager.createNewTab(url = "", isIncognito = currentTab.isIncognito)
                displayTab(newTab)
            } else {
                showHomeScreen()
            }
        }

        binding.btnHome.setOnLongClickListener {
            if (preferences.isHomeReplacedWithRefresh) {
                val currentTab = tabManager.activeTab.value
                if (currentTab != null && currentTab.url.isNotBlank() && !currentTab.url.startsWith("about:blank", ignoreCase = true)) {
                    val newTab = tabManager.createNewTab(url = "", isIncognito = currentTab.isIncognito)
                    displayTab(newTab)
                } else {
                    showHomeScreen()
                }
                true
            } else {
                false
            }
        }

        // SSL Lock Icon: opens per-site adblock controls (Brave Shields panel)
        binding.ivSslLock.setOnClickListener {
            showSiteShieldDialog()
        }

        // Address Bar Focus & Search Mode
        binding.etUrl.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus && !searchController.isSearchMode && !isTabSwitching) {
                searchController.enterSearchMode()
            }
        }

        binding.etUrl.setOnClickListener {
            if (!searchController.isSearchMode) {
                searchController.enterSearchMode()
            }
        }

        binding.searchBarContainer.setOnClickListener {
            if (!searchController.isSearchMode) {
                searchController.enterSearchMode()
            }
        }

        binding.etUrl.doAfterTextChanged { text ->
            if (searchController.isSearchMode) {
                searchController.onQueryTextChanged(text)
            }
        }

        binding.btnClearUrl.setOnClickListener {
            binding.etUrl.setText("")
        }

        binding.btnQrScanner.setOnClickListener {
            startQrScanner()
        }

        binding.btnVoiceSearch.setOnClickListener {
            launchVoiceSearch()
        }

        binding.btnAutomation.setOnClickListener {
            com.onyx.browser.automation.AutomationEngine.init(applicationContext)
            com.onyx.browser.automation.AutomationEngine.onOmnibarBotIconClicked()
        }

        binding.etUrl.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_GO ||
                (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            ) {
                val input = binding.etUrl.text?.toString()?.trim() ?: ""
                if (input.isNotEmpty()) {
                    performSearchOrLoad(input)
                    hideSoftKeyboard()
                    binding.etUrl.clearFocus()
                }
                true
            } else {
                false
            }
        }

        // Tab Switcher Button
        binding.btnTabSwitcher.setOnClickListener {
            val activeTabId = tabManager.activeTab.value?.id
            val activeWebView = tabManager.getActiveWebView()

            if (com.onyx.browser.ui.menu.ElementPickerManager.isPickerActive && activeWebView != null) {
                com.onyx.browser.ui.menu.ElementPickerManager.cancelPicker(activeWebView)
            }

            val sheet = TabSwitcherBottomSheet(
                tabManager = tabManager,
                coroutineScope = lifecycleScope,
                onTabSelected = { tab ->
                    displayTab(tab)
                },
                onNewTabRequested = { isIncognito ->
                    val newTab = tabManager.createNewTab(isIncognito = isIncognito)
                    tabManager.selectTab(newTab)
                    displayTab(newTab)
                },
                onSearchRequested = {
                    searchController.enterSearchMode()
                }
            )

            if (activeTabId != null && activeWebView != null) {
                tabManager.captureTabSnapshot(activeTabId, activeWebView) {
                    runOnUiThread {
                        if (sheet.isAdded && !sheet.isHidden) {
                            sheet.refreshTabsList()
                        }
                    }
                }
            }

            sheet.show(supportFragmentManager, TabSwitcherBottomSheet.TAG)
        }

        // Persistent Bottom Tab Group Bar (visible when active tab is inside a Tab Group)
        binding.tabGroupBottomBar.apply {
            setViewCompositionStrategy(androidx.compose.ui.platform.ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent {
                val isDark = when (preferences.themeMode) {
                    BrowserPreferences.THEME_DARK -> true
                    BrowserPreferences.THEME_LIGHT -> false
                    else -> androidx.compose.foundation.isSystemInDarkTheme()
                }
                val accentColor = androidx.compose.runtime.remember(preferences.accentColorHex, preferences.accentColorPreset) {
                    androidx.compose.ui.graphics.Color(com.onyx.browser.ui.theme.AccentColorManager.getAccentColor(preferences))
                }
                com.onyx.browser.ui.theme.OnyxTheme(darkTheme = isDark, isAmoled = false, accentColor = accentColor) {
                    com.onyx.browser.ui.tabs.TabGroupBottomBar(
                        tabManager = tabManager,
                        onExpandGroupClick = { group ->
                            val activeTabId = tabManager.activeTab.value?.id
                            val activeWebView = tabManager.getActiveWebView()

                            if (com.onyx.browser.ui.menu.ElementPickerManager.isPickerActive && activeWebView != null) {
                                com.onyx.browser.ui.menu.ElementPickerManager.cancelPicker(activeWebView)
                            }

                            val previewSheet = TabSwitcherBottomSheet(
                                tabManager = tabManager,
                                coroutineScope = lifecycleScope,
                                onTabSelected = { tab ->
                                    displayTab(tab)
                                },
                                onNewTabRequested = { isIncognito ->
                                    val newTab = tabManager.createNewTab(isIncognito = isIncognito)
                                    displayTab(newTab)
                                },
                                onSearchRequested = {
                                    searchController.enterSearchMode()
                                },
                                initialOpenedGroupId = group.id,
                                isDirectGroupPreviewOnly = true
                            )

                            if (activeTabId != null && activeWebView != null) {
                                tabManager.captureTabSnapshot(activeTabId, activeWebView) {
                                    runOnUiThread {
                                        if (previewSheet.isAdded && !previewSheet.isHidden) {
                                            previewSheet.refreshTabsList()
                                        }
                                    }
                                }
                            }

                            previewSheet.show(supportFragmentManager, TabSwitcherBottomSheet.TAG)
                        },
                        onSelectTabClick = { targetTab ->
                            val activeTabId = tabManager.activeTab.value?.id
                            val activeWebView = tabManager.getActiveWebView()
                            if (activeTabId != null && activeWebView != null) {
                                tabManager.captureTabSnapshot(activeTabId, activeWebView)
                            }
                            tabManager.selectTab(targetTab)
                            displayTab(targetTab)
                        },
                        onCloseTabClick = { tabToClose ->
                            tabManager.closeTab(tabToClose)
                            val nextActive = tabManager.activeTab.value
                            if (nextActive != null) {
                                displayTab(nextActive)
                            } else {
                                showHomeScreen()
                            }
                        },
                        onNewTabInGroupClick = { group ->
                            val activeTabId = tabManager.activeTab.value?.id
                            val activeWebView = tabManager.getActiveWebView()
                            if (activeTabId != null && activeWebView != null) {
                                tabManager.captureTabSnapshot(activeTabId, activeWebView)
                            }
                            val isIncog = tabManager.isIncognitoGroup(group.id)
                            val newTab = tabManager.createNewTab(
                                isIncognito = isIncog,
                                groupId = group.id
                            )
                            tabManager.selectTab(newTab)
                            displayTab(newTab)
                        }
                    )
                }
            }
        }

        // Long-Press Tab Switcher: Quick Tab Actions Menu
        binding.btnTabSwitcher.setOnLongClickListener { view ->
            showTabSwitcherQuickMenu(view)
        }

        // Three-Dot Menu Button
        binding.btnMenu.setOnClickListener {
            showMenuBottomSheet()
        }
    }

    fun enterSearchMode() {
        if (::searchController.isInitialized && !searchController.isSearchMode) {
            searchController.enterSearchMode()
        }
    }

    fun showTabSwitcherQuickMenu(anchorView: View): Boolean {
        val popup = androidx.appcompat.widget.PopupMenu(this, anchorView)
        popup.menu.add(0, 1, 0, R.string.new_tab).setIcon(R.drawable.ic_add)
        popup.menu.add(0, 2, 1, R.string.new_incognito_tab).setIcon(R.drawable.ic_incognito)
        if (tabManager.activeTab.value != null && binding.homeLayout.root.visibility != View.VISIBLE) {
            popup.menu.add(0, 3, 2, R.string.close_tab).setIcon(R.drawable.ic_close)
        }
        try {
            val fieldMPopup = popup.javaClass.getDeclaredField("mPopup")
            fieldMPopup.isAccessible = true
            val mPopup = fieldMPopup.get(popup)
            mPopup.javaClass.getMethod("setForceShowIcon", Boolean::class.java).invoke(mPopup, true)
        } catch (_: Throwable) {}

        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> {
                    openNewTab(isIncognito = false)
                    true
                }
                2 -> {
                    openNewTab(isIncognito = true)
                    true
                }
                3 -> {
                    closeCurrentTab()
                    true
                }
                else -> false
            }
        }
        popup.show()
        return true
    }

    private fun setupHomepageInteractions() {
        if (::homeScreenController.isInitialized) {
            homeScreenController.setup()
        }
    }

    fun setupShortcuts() {
        if (::homeScreenController.isInitialized) {
            homeScreenController.setupShortcuts()
        }
    }

    fun refreshShortcuts() {
        if (::homeScreenController.isInitialized) {
            homeScreenController.refreshShortcuts()
        }
    }

    fun showAddShortcutDialog() {
        if (::homeScreenController.isInitialized) {
            homeScreenController.showAddShortcutDialog()
        }
    }

    fun showEditShortcutDialog(shortcut: ShortcutItem) {
        if (::homeScreenController.isInitialized) {
            homeScreenController.showEditShortcutDialog(shortcut)
        }
    }

    fun setupQuickActions() {
        if (::homeScreenController.isInitialized) {
            homeScreenController.setupQuickActions()
        }
    }

    private fun observeTabs() {
        lifecycleScope.launch {
            tabManager.activeTab.collectLatest { activeTab ->
                if (activeTab != null) {
                    displayTab(activeTab)
                } else {
                    currentDisplayedTabId = null
                    showHomeScreen()
                    updateTabBadgeCount()
                }
            }
        }

        lifecycleScope.launch {
            tabManager.normalTabs.collectLatest {
                updateTabBadgeCount()
            }
        }

        lifecycleScope.launch {
            tabManager.incognitoTabs.collectLatest { tabs ->
                updateTabBadgeCount()
                // Update (or dismiss) incognito persistent notification
                com.onyx.browser.incognito.IncognitoNotificationHelper.updateNotification(this@MainActivity, tabs.size)
            }
        }
    }

    private fun displayTab(tab: TabItem) {
        updateTabBadgeCount()

        val previousTabId = currentDisplayedTabId
        val tabChanged = (previousTabId != tab.id)
        if (tabChanged) {
            if (com.onyx.browser.ui.menu.ElementPickerManager.isPickerActive) {
                if (previousTabId != null) {
                    val outgoingWebView = tabManager.getWebView(previousTabId)
                    if (outgoingWebView != null) {
                        com.onyx.browser.ui.menu.ElementPickerManager.cancelPicker(outgoingWebView)
                    } else {
                        com.onyx.browser.ui.menu.ElementPickerManager.resetPickerState()
                    }
                } else {
                    com.onyx.browser.ui.menu.ElementPickerManager.resetPickerState()
                }
            }
            if (previousTabId != null) {
                val outgoingWebView = tabManager.getWebView(previousTabId)
                if (outgoingWebView != null) {
                    val isPlayingMedia = preferences.isBackgroundPlayEnabled && (previousTabId == MediaPlaybackBridge.currentPlayingTabId)
                    if (!isPlayingMedia) {
                        outgoingWebView.onPause()
                    } else {
                        outgoingWebView.resumeTimers()
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            try {
                                outgoingWebView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
                            } catch (_: Throwable) {}
                        }
                        if (!MediaPlaybackService.isServiceRunning && (MediaPlaybackBridge.isAudioOrVideoPlaying || MediaPlaybackBridge.isVideoPlaying)) {
                            MediaPlaybackService.start(
                                this,
                                MediaPlaybackBridge.currentTitle,
                                MediaPlaybackBridge.currentArtist,
                                MediaPlaybackBridge.currentArtworkUrl,
                                MediaPlaybackBridge.currentPositionMs,
                                MediaPlaybackBridge.currentDurationMs,
                                true
                            )
                        }
                    }
                    tabManager.captureTabSnapshot(previousTabId, outgoingWebView)
                    tabManager.saveTabState(previousTabId, outgoingWebView)
                }
            }
            // Suppress etUrl focus-change → enterSearchMode() during the WebView swap.
            // When removeAllViews()/addView(webView) happens, Android may briefly give focus
            // back to etUrl (next focusable view after the removed WebView), which would
            // incorrectly trigger the search overlay on every tab switch.
            isTabSwitching = true
            searchController.exitSearchMode()
            hideTranslateBar(restoreOriginal = false)
            window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        currentDisplayedTabId = tab.id

        val webView = tabManager.getWebView(tab.id)
        val hasActiveWebUrl = (tab.url.isNotBlank() && tab.url != "about:blank") ||
                (!webView?.url.isNullOrBlank() && webView?.url != "about:blank") ||
                (!webView?.pendingMainFrameUrl.isNullOrBlank() && webView?.pendingMainFrameUrl != "about:blank") ||
                (webView?.isPopupTab == true)

        if (!hasActiveWebUrl) {
            showHomeScreen()
        } else {
            showWebView(tab, reloadIfChanged = tabChanged)
        }

        if (tabChanged) {
            // Clear the guard after the current layout pass so normal user taps on the
            // address bar still open search mode as expected.
            binding.root.post { isTabSwitching = false }
        }
    }

    fun hideAddressBarAnimated(animated: Boolean = true) {
        hideToolbar(animated)
    }

    fun showAddressBarAnimated(animated: Boolean = true) {
        showToolbar(animated)
    }

    fun hideToolbar(animated: Boolean = true) {
        if (::toolbarLayoutDelegate.isInitialized) {
            toolbarLayoutDelegate.hideToolbar(
                animated = animated,
                hasCustomVideoView = customVideoView != null
            )
        }
    }

    fun showToolbar(animated: Boolean = true) {
        if (::toolbarLayoutDelegate.isInitialized) {
            toolbarLayoutDelegate.showToolbar(
                animated = animated,
                isInPipMode = isInPipMode(),
                hasCustomVideoView = customVideoView != null
            )
        }
    }

    fun showHomeScreen() {
        val inPip = isInPipMode()
        if (!inPip && customVideoView == null) {
            showToolbar(animated = false)
            binding.topBar.visibility = View.VISIBLE
            binding.topBarDivider.visibility = View.GONE
        }
        binding.homeLayout.root.visibility = if (inPip) View.GONE else View.VISIBLE
        binding.webViewContainer.visibility = View.GONE
        binding.tabGroupBottomBar.visibility = if (inPip || customVideoView != null || (::searchController.isInitialized && searchController.isSearchMode)) View.GONE else View.VISIBLE
        if (lastAddressBarAtBottom == true) {
            applyToolbarPosition(false)
        }
        if (::homeScreenController.isInitialized) {
            homeScreenController.syncHomeBars()
        }
        binding.etUrl.setText("")
        binding.ivSslLock.visibility = View.GONE
        binding.progressBar.visibility = View.GONE
        binding.swipeRefreshLayout.isEnabled = false
        updateHomeButtonAppearance()
        hideTranslateBar(restoreOriginal = false)

        val isIncognito = tabManager.activeTab.value?.isIncognito == true
        updateIncognitoUI(isIncognito)
        if (::browserViewModel.isInitialized) {
            browserViewModel.updateLoadingState(isLoading = false, progress = 0)
            browserViewModel.updateNavigationState(canGoBack = false, canGoForward = false, isDesktopMode = false)
        }

        val child = if (binding.webViewContainer.childCount > 0) binding.webViewContainer.getChildAt(0) as? BrowserWebView else null
        val isPlayingChild = preferences.isBackgroundPlayEnabled && (child?.tabId == MediaPlaybackBridge.currentPlayingTabId)
        if (!isPlayingChild) {
            child?.onPause()
        } else {
            child?.resumeTimers()
            if (!MediaPlaybackService.isServiceRunning && (MediaPlaybackBridge.isAudioOrVideoPlaying || MediaPlaybackBridge.isVideoPlaying)) {
                MediaPlaybackService.start(
                    this,
                    MediaPlaybackBridge.currentTitle,
                    MediaPlaybackBridge.currentArtist,
                    MediaPlaybackBridge.currentArtworkUrl,
                    MediaPlaybackBridge.currentPositionMs,
                    MediaPlaybackBridge.currentDurationMs,
                    true
                )
            }
        }
        binding.webViewContainer.removeAllViews()
        if (!inPip) {
            updatePipParams(isVideoPlaying = false, shouldAutoEnter = false)
        }
    }

    private fun updateIncognitoUI(isIncognito: Boolean) {
        if (::homeScreenController.isInitialized) {
            homeScreenController.updateIncognitoUI(isIncognito)
        }
    }

    private fun showWebView(tab: TabItem, forceUrl: String? = null, reloadIfChanged: Boolean = false) {
        val inPip = isInPipMode()
        if (!inPip && customVideoView == null) {
            showToolbar(animated = false)
            binding.topBar.visibility = View.VISIBLE
            binding.topBarDivider.visibility = View.GONE
        }
        binding.homeLayout.root.visibility = View.GONE
        binding.webViewContainer.visibility = View.VISIBLE
        binding.tabGroupBottomBar.visibility = if (inPip || customVideoView != null || (::searchController.isInitialized && searchController.isSearchMode)) View.GONE else View.VISIBLE
        if (lastAddressBarAtBottom != preferences.isAddressBarAtBottom) {
            applyToolbarPosition(preferences.isAddressBarAtBottom)
        }
        if (::homeScreenController.isInitialized) {
            homeScreenController.syncHomeBars()
        }

        updateIncognitoUI(tab.isIncognito)

        val webView = tabManager.getOrCreateWebView(tab)
        binding.swipeRefreshLayout.isEnabled = preferences.isPullToRefreshEnabled && !webView.isDevToolsExpanded && binding.homeLayout.root.visibility != View.VISIBLE
        attachWebViewToContainer(webView)
        if (!inPip) {
            updatePipParams()
        }

        val targetUrl = forceUrl ?: tab.url.takeIf { it.isNotBlank() && it != "about:blank" }
            ?: webView.url?.takeIf { it.isNotBlank() && it != "about:blank" }
            ?: webView.pendingMainFrameUrl?.takeIf { it.isNotBlank() && it != "about:blank" }
            ?: ""
        if (targetUrl.isNotBlank() && targetUrl != "about:blank") {
            val isCurrentLoaded = !webView.url.isNullOrBlank() && webView.url != "about:blank"
            val needsLoad = forceUrl != null || !isCurrentLoaded
            if (needsLoad) {
                // If it's a popup tab and Chromium is already loading it (transport was supplied), do NOT re-load or stopLoading!
                if (!webView.isPopupTab || webView.url.isNullOrBlank()) {
                    try {
                        if (LocalFileLoader.isLocalFile(this, targetUrl)) {
                            LocalFileLoader.loadLocalFile(this, webView, targetUrl) { title ->
                                tabManager.updateActiveTab(targetUrl, title)
                            }
                        } else {
                            var restored = false
                            if (forceUrl == null && (webView.url.isNullOrBlank() || webView.url == "about:blank")) {
                                restored = tabManager.restoreTabState(tab.id, webView)
                            }
                            if (!restored) {
                                webView.stopLoading()
                                webView.loadUrl(targetUrl)
                            }
                        }
                    } catch (t: Throwable) {
                        Toast.makeText(this, "Failed to load URL: ${t.message}", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            updateAddressBarDisplay(if (LocalFileLoader.isLocalFile(this, targetUrl)) targetUrl else (webView.url ?: targetUrl))
            if (::browserViewModel.isInitialized) {
                browserViewModel.updateNavigationState(
                    canGoBack = webView.canGoBack(),
                    canGoForward = webView.canGoForward(),
                    isDesktopMode = webView.isDesktopMode
                )
            }
            webView.evaluateJavascript(com.onyx.browser.web.MediaPlaybackManager.mediaMonitorScript, null)
        } else if (webView.isPopupTab) {
            updateAddressBarDisplay(webView.url ?: "")
        } else {
            showHomeScreen()
        }
    }

    private fun attachWebViewToContainer(webView: BrowserWebView) {
        if (webView.parent != binding.webViewContainer) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                try {
                    webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
                } catch (_: Throwable) {}
            }
            val currentChild = if (binding.webViewContainer.childCount > 0) {
                binding.webViewContainer.getChildAt(0) as? BrowserWebView
            } else null
            val isPlayingCurrent = preferences.isBackgroundPlayEnabled && (currentChild?.tabId == MediaPlaybackBridge.currentPlayingTabId)
            if (!isPlayingCurrent) {
                currentChild?.onPause()
            } else {
                currentChild?.resumeTimers()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    try {
                        currentChild?.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
                    } catch (_: Throwable) {}
                }
                if (!MediaPlaybackService.isServiceRunning && (MediaPlaybackBridge.isAudioOrVideoPlaying || MediaPlaybackBridge.isVideoPlaying)) {
                    MediaPlaybackService.start(
                        this,
                        MediaPlaybackBridge.currentTitle,
                        MediaPlaybackBridge.currentArtist,
                        MediaPlaybackBridge.currentArtworkUrl,
                        MediaPlaybackBridge.currentPositionMs,
                        MediaPlaybackBridge.currentDurationMs,
                        true
                    )
                }
            }

            (webView.parent as? ViewGroup)?.removeView(webView)
            binding.webViewContainer.removeAllViews()
            binding.webViewContainer.addView(
                webView,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )

            setupWebViewClients(webView)
            webView.onResume()

            // Automation: scope the engine to the tab now on screen
            try {
                com.onyx.browser.automation.AutomationEngine.init(applicationContext)
                com.onyx.browser.automation.AutomationEngine.setActiveTab(webView.tabId)
                com.onyx.browser.automation.AutomationEngine.attachWebView(webView, webView.tabId)
                com.onyx.browser.automation.AutomationEngine.injectScanner()
            } catch (_: Throwable) {}
        }
    }

    private fun setupWebViewClients(webView: BrowserWebView) {
        val tabId = webView.tabId
        webView.touchBridge.onDevToolsVisibilityChanged = { expanded ->
            webView.isDevToolsExpanded = expanded
            if (currentDisplayedTabId == tabId || tabManager.getActiveWebView()?.tabId == tabId) {
                binding.swipeRefreshLayout.isEnabled = preferences.isPullToRefreshEnabled && !expanded && binding.homeLayout.root.visibility != View.VISIBLE
            }
        }
        if (::toolbarLayoutDelegate.isInitialized) {
            toolbarLayoutDelegate.attachWebViewScrollAutoHide(
                webView = webView,
                isTargetActiveTab = { currentDisplayedTabId == tabId && tabManager.activeTab.value?.id == tabId },
                isInPipMode = { isInPipMode() },
                hasCustomVideoView = { customVideoView != null }
            )
        }

        val client = BrowserWebViewClient(
            context = this,
            coroutineScope = lifecycleScope,
            onUrlChanged = { newUrl ->
                if (isToolbarHidden && currentDisplayedTabId == tabId) {
                    showToolbar(animated = true)
                }
                val isPreview = LocalFileLoader.isPreviewUrl(newUrl)
                val currentTab = tabManager.getTabById(tabId)
                val realTabUrl = currentTab?.url ?: ""
                val isLocalView = isLocalFileView(currentTab)
                val isDirectoryUrl = newUrl.endsWith("/") || (newUrl.startsWith("file://") && try { File(Uri.parse(newUrl).path ?: "").isDirectory } catch (_: Exception) { false })
                val cleanUrl = if (isPreview) {
                    realTabUrl
                } else if (isLocalView && isDirectoryUrl) {
                    realTabUrl
                } else if (newUrl.startsWith("data:") || newUrl.startsWith("file:///android_asset/") || newUrl.startsWith("file:///android_res/")) {
                    webView.currentSyntheticState?.failingUrl ?: realTabUrl
                } else {
                    newUrl
                }
                if (cleanUrl.isNotBlank() && !cleanUrl.startsWith("about:blank", ignoreCase = true) && !cleanUrl.startsWith("data:") && !cleanUrl.startsWith("file:///android_asset/") && !cleanUrl.startsWith("file:///android_res/")) {
                    val finalTitle = webView.title?.takeIf { it.isNotBlank() }
                        ?: if (isPreview) currentTab?.title?.takeIf { it.isNotBlank() } ?: "Web Archive" else cleanUrl
                    tabManager.updateTabUrlAndTitle(tabId, cleanUrl, finalTitle)
                    if (currentDisplayedTabId == tabId && tabManager.activeTab.value?.id == tabId) {
                        updateAddressBarDisplay(cleanUrl)
                        if (::browserViewModel.isInitialized) {
                            browserViewModel.updateNavigationState(
                                canGoBack = webView.canGoBack(),
                                canGoForward = webView.canGoForward(),
                                isDesktopMode = webView.isDesktopMode
                            )
                        }
                        val activeTab = tabManager.activeTab.value
                        if (activeTab != null) {
                            tabManager.saveTabState(activeTab.id, webView)
                        }
                    }
                }
            },
            onPageFinishedCallback = { finishedUrl ->
                val isPreview = LocalFileLoader.isPreviewUrl(finishedUrl)
                val currentTab = tabManager.getTabById(tabId)
                val realTabUrl = currentTab?.url ?: ""
                val isLocalView = isLocalFileView(currentTab)
                val isDirectoryUrl = finishedUrl.endsWith("/") || (finishedUrl.startsWith("file://") && try { File(Uri.parse(finishedUrl).path ?: "").isDirectory } catch (_: Exception) { false })
                val cleanUrl = if (isPreview) {
                    realTabUrl
                } else if (isLocalView && isDirectoryUrl) {
                    realTabUrl
                } else if (finishedUrl.startsWith("data:") || finishedUrl.startsWith("file:///android_asset/") || finishedUrl.startsWith("file:///android_res/")) {
                    webView.currentSyntheticState?.failingUrl ?: realTabUrl
                } else {
                    finishedUrl
                }
                if (cleanUrl.isNotBlank() && !cleanUrl.startsWith("about:blank", ignoreCase = true) && !cleanUrl.startsWith("data:") && !cleanUrl.startsWith("file:///android_asset/") && !cleanUrl.startsWith("file:///android_res/")) {
                    val finalTitle = webView.title?.takeIf { it.isNotBlank() }
                        ?: if (isPreview) currentTab?.title?.takeIf { it.isNotBlank() } ?: "Web Archive" else cleanUrl
                    tabManager.updateTabUrlAndTitle(tabId, cleanUrl, finalTitle)
                    if (currentDisplayedTabId == tabId && tabManager.activeTab.value?.id == tabId) {
                        updateAddressBarDisplay(cleanUrl)
                    }
                }
                if (currentDisplayedTabId == tabId) {
                    binding.progressBar.visibility = View.GONE
                    if (::browserViewModel.isInitialized) {
                        browserViewModel.updateLoadingState(isLoading = false, progress = 100)
                        browserViewModel.updateNavigationState(
                            canGoBack = webView.canGoBack(),
                            canGoForward = webView.canGoForward(),
                            isDesktopMode = webView.isDesktopMode
                        )
                    }
                    val activeTab = tabManager.activeTab.value
                    if (activeTab != null) {
                        tabManager.saveTabState(activeTab.id, webView)
                    }
                    if (activeTab != null && (webView.url == finishedUrl || webView.currentSyntheticState != null)) {
                        webView.postDelayed({
                            if (currentDisplayedTabId == tabId) {
                                tabManager.captureTabSnapshot(activeTab.id, webView)
                            }
                        }, 400)
                    }
                }
            },
            onPageCommitVisibleCallback = { view, _ ->
                if (view is BrowserWebView && view.tabId == currentDisplayedTabId && tabManager.activeTab.value?.id == tabId) {
                    val activeTab = tabManager.activeTab.value
                    if (activeTab != null) {
                        view.postDelayed({
                            if (currentDisplayedTabId == tabId) {
                                tabManager.captureTabSnapshot(activeTab.id, view)
                            }
                        }, 300)
                    }
                }
            },
            tabActionCallback = this
        )
        client.onOpenInAppPrompt = { intent, appName, fallback ->
            if (!isFinishing && !isDestroyed) {
                val promptDialog = com.onyx.browser.ui.dialog.OpenInAppPromptDialog.newInstance(
                    intent = intent,
                    appName = appName,
                    onStayInOnyx = { fallback?.invoke() },
                    onOpenInApp = null
                )
                promptDialog.showSafely(supportFragmentManager)
            }
        }
        webView.webViewClient = client

        webView.webChromeClient = BrowserWebChromeClient(
            onProgressChangedCallback = { progress ->
                if (currentDisplayedTabId != tabId || isInPipMode()) return@BrowserWebChromeClient
                if (::browserViewModel.isInitialized) {
                    browserViewModel.updateLoadingState(isLoading = progress < 100, progress = progress)
                }
                if (binding.progressBar.visibility != android.view.View.VISIBLE && progress < 100) {
                    binding.progressBar.visibility = android.view.View.VISIBLE
                    binding.progressBar.alpha = 1f
                    binding.progressBar.progress = 0
                    if (isToolbarHidden) {
                        showToolbar(animated = true)
                    }
                }
                
                val animator = android.animation.ObjectAnimator.ofInt(binding.progressBar, "progress", binding.progressBar.progress, progress)
                animator.duration = 200
                animator.interpolator = android.view.animation.DecelerateInterpolator()
                animator.start()
                
                if (progress >= 100) {
                    binding.swipeRefreshLayout.isRefreshing = false
                    binding.progressBar.animate()
                        .alpha(0f)
                        .setStartDelay(200)
                        .setDuration(200)
                        .withEndAction {
                            binding.progressBar.visibility = android.view.View.GONE
                            binding.progressBar.progress = 0
                            binding.progressBar.alpha = 1f
                        }
                        .start()
                }
            },
            onTitleReceivedCallback = { title ->
                tabManager.updateTabUrlAndTitle(tabId, webView.url ?: "", title)
            },
            onShowCustomViewCallback = { view, callback ->
                showCustomFullscreenVideo(view, callback)
            },
            onHideCustomViewCallback = {
                hideCustomFullscreenVideo()
            },
            onFileChooserCallback = { callback, params ->
                handleShowFileChooser(callback, params)
            },
            onGeolocationPromptCallback = { origin, callback ->
                handleGeolocationPrompt(origin, callback)
            },
            onGeolocationHidePromptCallback = {
                if (::webChromeCoordinator.isInitialized) {
                    webChromeCoordinator.onGeolocationPermissionsHidePrompt()
                }
            },
            onPermissionRequestCallback = { request ->
                handleWebPermissionRequest(request)
            },
            onPermissionRequestCanceledCallback = { request ->
                handleWebPermissionRequestCanceled(request)
            },
            onCreateWindowCallback = { sourceWebView, isDialog, isUserGesture, resultMsg ->
                // Check per-domain and global popup blocking preferences
                val parentUrl = (sourceWebView as? BrowserWebView)?.url ?: ""
                val parentDomain = preferences.cleanDomain(parentUrl)
                val popupPerm = if (parentDomain.isNotBlank()) preferences.isWebPopupsAllowed(parentDomain) else null
                val recentTouch = (sourceWebView as? BrowserWebView)?.isWithinRecentTouchWindow() ?: false

                val isStreamingOrMedia = BrowserWebViewClient.isStreamingOrMediaPage(parentUrl) ||
                        BrowserWebViewClient.isMediaOrStreamingHost(parentDomain) ||
                        MediaPlaybackBridge.isVideoAvailableForTab((sourceWebView as? BrowserWebView)?.tabId)

                val isAdBlockActive = preferences.isAdBlockEnabled && !preferences.isDomainWhitelisted(parentDomain)

                val allowPopups = when (popupPerm) {
                    true -> true
                    false -> false
                    null -> {
                        if (isStreamingOrMedia && isAdBlockActive) {
                            // Only real user-gesture popups on media pages. They open hidden and are
                            // vetted by BrowserWebViewClient.isPopupAd, which drops cross-site clickjack
                            // popunders while same-site windows (e.g. download forms) still open.
                            isUserGesture
                        } else {
                            !preferences.isPopupsBlockedGlobal || isUserGesture || recentTouch
                        }
                    }
                }

                if (!allowPopups || resultMsg == null) {
                    false
                } else {
                    val parentTab = (sourceWebView as? BrowserWebView)?.tabId?.let { tabManager.getTabById(it) }
                        ?: tabManager.activeTab.value
                    val isIncognito = parentTab?.isIncognito ?: false
                    val newTab = tabManager.createNewTab(
                        url = "",
                        isIncognito = isIncognito,
                        parentId = parentTab?.id
                    )
                    val newWebView = tabManager.getOrCreateWebView(newTab)
                    newWebView.isPopupPendingDisplay = true
                    newWebView.isPopupTab = true
                    newWebView.lastOAuthInteractionTimestamp = System.currentTimeMillis()
                    (sourceWebView as? BrowserWebView)?.lastOAuthInteractionTimestamp = System.currentTimeMillis()
                    if (!isIncognito) {
                        try {
                            newWebView.cookieManager.setAcceptThirdPartyCookies(newWebView, true)
                        } catch (_: Exception) {}
                    }

                    // Pre-setup the clients before passing it back, so it instantly has download listeners
                    setupWebViewClients(newWebView)

                    val transport = resultMsg.obj as? WebView.WebViewTransport
                    if (transport != null) {
                        transport.webView = newWebView
                        resultMsg.sendToTarget()

                        // NOTE: Do NOT immediately switch tabs or pause the parent tab!
                        // If this window.open was triggered by an ad clickjack on a video player,
                        // switching tabs would call onPause() on the video tab and pause the video!
                        // Instead, keep the parent tab active. When newWebView navigates:
                        // - If it's an ad URL, handleUrlLoading cancels it and closes newTab silently!
                        // - If it's a legitimate URL, displayPopupTab(newTab) switches to it smoothly!
                        val popupOpenedAt = System.currentTimeMillis()
                        lateinit var popupCleanup: Runnable
                        popupCleanup = Runnable {
                            if (newWebView.isPopupPendingDisplay) {
                                val current = tabManager.getTabById(newTab.id)
                                val currentUrl = (newWebView.url ?: "").lowercase()
                                val isAuth = currentUrl.contains("login") || currentUrl.contains("auth") ||
                                        currentUrl.contains("oauth") || currentUrl.contains("facebook") ||
                                        currentUrl.contains("google") || currentUrl.contains("checkpoint") ||
                                        currentUrl.contains("apple") || currentUrl.contains("signin") ||
                                        currentUrl.contains("paypal") || currentUrl.contains("stripe")
                                // A slow server (e.g. a form POST still waiting for its response) keeps the
                                // popup alive for up to 60s instead of silently discarding the request.
                                val stillLoading = newWebView.progress in 1..99 &&
                                        System.currentTimeMillis() - popupOpenedAt < 60_000L
                                if (stillLoading) {
                                    newWebView.postDelayed(popupCleanup, 5000)
                                } else if (!isAuth && current != null && currentDisplayedTabId != newTab.id) {
                                    closeTabById(newTab.id)
                                }
                            }
                        }
                        newWebView.postDelayed(popupCleanup, 12000)

                        true
                    } else {
                        false
                    }
                }
            },
            onCloseWindowCallback = { closingWebView ->
                val targetTabId = (closingWebView as? BrowserWebView)?.tabId
                val tabToClose = targetTabId?.let { tabManager.getTabById(it) } ?: tabManager.activeTab.value
                if (tabToClose != null) {
                    tabManager.closeTab(tabToClose)
                }
            }
        )

        webView.setDownloadListener { url, userAgent, contentDisposition, mimetype, contentLength ->
            if (LocalFileLoader.isLocalFile(this, url)) {
                LocalFileLoader.loadLocalFile(this, webView, url)
                return@setDownloadListener
            }
            val guessedFileName = android.webkit.URLUtil.guessFileName(url, contentDisposition, mimetype).lowercase()
            if (com.onyx.browser.userscript.UserScriptManager.isUserScriptUrl(url) || guessedFileName.endsWith(".user.js")) {
                com.onyx.browser.ui.settings.userscript.InstallUserScriptBottomSheet.show(supportFragmentManager, url)
                return@setDownloadListener
            }
            val cookies = try {
                webView.cookieManager.getCookie(url) ?: ""
            } catch (_: Exception) {
                ""
            }
            val referer = webView.url ?: ""
            // Downloads produced by POST forms must be replayed with the original POST body.
            FormPostRegistry.claimForDownload(url)
            DownloadHandler.handleDownload(
                activity = this,
                coroutineScope = lifecycleScope,
                url = url,
                userAgent = userAgent,
                contentDisposition = contentDisposition,
                mimeType = mimetype,
                contentLength = contentLength,
                cookies = cookies,
                referer = referer
            )
            // If this download was triggered in a transient popup tab (e.g. target="_blank" download button or redirect),
            // clean up the blank popup window so it doesn't linger as an orphan tab or leave the user on an empty screen.
            if (webView.isPopupTab && (!webView.canGoBack() || (webView.isPopupPendingDisplay && currentDisplayedTabId != tabId))) {
                closeTabById(tabId)
            }
        }

        if (::webContextMenuController.isInitialized) {
            webContextMenuController.attachToWebView(webView)
        }
    }

    fun showCustomContextMenu(webView: BrowserWebView, hitResult: WebView.HitTestResult): Boolean {
        return if (::webContextMenuController.isInitialized) {
            webContextMenuController.showCustomContextMenu(webView, hitResult)
        } else {
            false
        }
    }

    fun showImagePreviewDialog(imageUrl: String) {
        if (::webContextMenuController.isInitialized) {
            webContextMenuController.showImagePreviewDialog(imageUrl)
        }
    }

    private fun editUrlInSearchBar(url: String) {
        binding.etUrl.setText(url)
        binding.etUrl.setSelection(binding.etUrl.text?.length ?: 0)
        binding.etUrl.requestFocus()
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.showSoftInput(binding.etUrl, InputMethodManager.SHOW_IMPLICIT)
    }

    fun openUrlInNewTab(url: String, isIncognito: Boolean? = null) {
        val parentTab = tabManager.activeTab.value
        val incognito = isIncognito ?: (parentTab?.isIncognito ?: false)
        val newTab = tabManager.createNewTab(url = url, isIncognito = incognito, parentId = parentTab?.id)
        // Explicitly set as active tab and navigate to it, ensuring currentDisplayedTabId
        // is updated before the StateFlow observer fires to avoid a no-op reload.
        tabManager.selectTab(newTab)
        currentDisplayedTabId = newTab.id
        updateTabBadgeCount()
        showWebView(newTab, forceUrl = url, reloadIfChanged = true)
    }

    private fun openUrlInIncognitoTab(url: String) {
        val parentTab = tabManager.activeTab.value
        val newTab = tabManager.createNewTab(url = url, isIncognito = true, parentId = parentTab?.id)
        tabManager.selectTab(newTab)
        currentDisplayedTabId = newTab.id
        updateTabBadgeCount()
        showWebView(newTab, forceUrl = url, reloadIfChanged = true)
    }

    override fun closeTab(tabId: String) {
        closeTabById(tabId)
    }

    fun closeTabById(tabId: String) {
        val tab = tabManager.getTabById(tabId) ?: return
        tabManager.closeTab(tab)
    }

    override fun getTabById(tabId: String): TabItem? {
        return if (::tabManager.isInitialized) tabManager.getTabById(tabId) else null
    }

    override fun displayPopupTab(tab: TabItem, targetUrl: String?) {
        runOnUiThread {
            val wv = tabManager.getWebView(tab.id)
            if (wv != null && wv.isPopupPendingDisplay) {
                wv.isPopupPendingDisplay = false
                val effectiveUrl = targetUrl?.takeIf { it.isNotBlank() && it != "about:blank" }
                    ?: wv.url?.takeIf { it.isNotBlank() && it != "about:blank" }
                    ?: wv.pendingMainFrameUrl?.takeIf { it.isNotBlank() && it != "about:blank" }
                    ?: tab.url
                if (effectiveUrl.isNotBlank() && effectiveUrl != "about:blank") {
                    tabManager.updateTabUrlAndTitle(tab.id, effectiveUrl, wv.title?.takeIf { it.isNotBlank() } ?: effectiveUrl)
                }
                val updatedTab = tabManager.getTabById(tab.id) ?: tab
                currentDisplayedTabId = updatedTab.id
                tabManager.selectTab(updatedTab)
                updateTabBadgeCount()
                showWebView(updatedTab, forceUrl = effectiveUrl.takeIf { it.isNotBlank() && it != "about:blank" })
            }
        }
    }

    override fun onRendererCrash(tabId: String) {
        runOnUiThread {
            tabManager.handleRendererCrash(tabId)
            if (isFinishing || isDestroyed) return@runOnUiThread

            val now = android.os.SystemClock.elapsedRealtime()
            val history = rendererCrashTimestamps.getOrPut(tabId) { mutableListOf() }
            history.removeAll { now - it > 15_000L }
            history.add(now)
            val isCrashLoop = history.size >= 2

            // Defer WebView recreation until after onRenderProcessGone returns to Chromium
            binding.webViewContainer.post {
                if (isFinishing || isDestroyed) return@post
                val currentTab = tabManager.activeTab.value
                if (currentTab != null && currentTab.id == tabId) {
                    currentDisplayedTabId = null
                    if (isCrashLoop) {
                        rendererCrashTimestamps.remove(tabId)
                        Toast.makeText(this, "Page stopped responding. Tap reload to retry.", Toast.LENGTH_SHORT).show()
                        showHomeScreen()
                    } else {
                        displayTab(currentTab)
                    }
                }
            }
        }
    }

    private fun startQrScanner() {
        qrScannerLauncher.launch(Intent(this, com.onyx.browser.ui.qr.QrScannerActivity::class.java))
    }

    fun performSearchOrLoad(input: String) {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return

        if (trimmed.startsWith("javascript:", ignoreCase = true)) {
            executeBookmarklet(trimmed)
            return
        }

        if (trimmed == "onyx://bookmarks") {
            openBookmarks()
            return
        }
        if (trimmed == "onyx://history") {
            openHistory()
            return
        }
        if (trimmed == "onyx://downloads") {
            openDownloads()
            return
        }
        if (trimmed == "onyx://qr") {
            qrScannerLauncher.launch(Intent(this, com.onyx.browser.ui.qr.QrScannerActivity::class.java))
            return
        }

        val url = if (::navigationCoordinator.isInitialized) {
            navigationCoordinator.resolveOmniboxInputToUrl(trimmed) ?: return
        } else {
            return
        }

        val activeTab = tabManager.activeTab.value ?: tabManager.createNewTab()
        tabManager.updateActiveTab(url, url)
        showWebView(activeTab, forceUrl = url)
        hideTranslateBar(restoreOriginal = false)
        if (searchController.isSearchMode) {
            searchController.exitSearchMode()
        }
    }

    private fun isLikelyUrl(input: String): Boolean {
        return if (::navigationCoordinator.isInitialized) {
            navigationCoordinator.isLikelyUrl(input)
        } else {
            com.onyx.browser.data.search.SearchSuggestionRepository.isLikelyDomainOrUrl(input)
        }
    }

    private fun isReelOrFeedUrl(url: String): Boolean {
        return if (::navigationCoordinator.isInitialized) {
            navigationCoordinator.isReelOrFeedUrl(url)
        } else {
            false
        }
    }

    private fun getActivePageUrl(): String {
        val activeWv = tabManager.getActiveWebView()
        val failingUrl = activeWv?.currentSyntheticState?.failingUrl
        if (!failingUrl.isNullOrBlank()) {
            return failingUrl
        }
        val tabUrl = tabManager.activeTab.value?.url ?: ""
        if (tabUrl.startsWith("data:") || tabUrl.startsWith("file:///android_asset/") || tabUrl.startsWith("file:///android_res/") ||
            LocalFileLoader.isPreviewUrl(tabUrl) || LocalFileLoader.isSensitiveOrRestrictedPath(this, tabUrl)) {
            return ""
        }
        return tabUrl
    }

    private fun updateAddressBarDisplay(url: String) {
        val activeWv = tabManager.getActiveWebView()
        val displayUrl = when {
            url.isBlank() || url.startsWith("about:blank", ignoreCase = true) || url.startsWith("data:") || url.startsWith("file:///android_asset/") || url.startsWith("file:///android_res/") -> {
                activeWv?.currentSyntheticState?.failingUrl ?: tabManager.activeTab.value?.url?.takeIf { !it.startsWith("about:blank", ignoreCase = true) } ?: ""
            }
            LocalFileLoader.isPreviewUrl(url) -> {
                tabManager.activeTab.value?.url ?: ""
            }
            else -> url
        }

        if (::homeScreenController.isInitialized) {
            homeScreenController.syncBottomBookmarkState()
        }

        if (displayUrl.isBlank() || displayUrl.startsWith("about:blank", ignoreCase = true) || displayUrl.startsWith("data:") || displayUrl.startsWith("file:///android_asset/") || displayUrl.startsWith("file:///android_res/")) {
            binding.etUrl.setText("")
            binding.ivSslLock.visibility = View.GONE
            binding.btnAutomation.visibility = View.GONE
            updateHomeButtonAppearance(displayUrl)
            return
        }

        binding.btnAutomation.visibility =
            if (::searchController.isInitialized && searchController.isSearchMode) View.GONE else View.VISIBLE
        val isHttps = displayUrl.startsWith("https://")
        binding.ivSslLock.visibility = if (isHttps) View.VISIBLE else View.GONE

        updateHomeButtonAppearance(displayUrl)

        val isLocalDoc = isLocalFileView(tabManager.activeTab.value) ||
                LocalFileLoader.isLocalFile(this, displayUrl) ||
                LocalFileLoader.isPreviewUrl(displayUrl)

        val host = when {
            isLocalDoc -> {
                val realDocUrl = tabManager.activeTab.value?.url?.takeIf { !it.endsWith("/") && (LocalFileLoader.isLocalFile(this, it) || LocalFileLoader.isPreviewUrl(it)) } ?: displayUrl
                if (LocalFileLoader.isLocalFile(this, realDocUrl)) {
                    LocalFileLoader.getDisplayName(this, LocalFileLoader.parseUri(realDocUrl))
                } else {
                    tabManager.activeTab.value?.title?.takeIf { it.isNotBlank() } ?: "Document Preview"
                }
            }
            LocalFileLoader.isLocalFile(this, displayUrl) -> {
                LocalFileLoader.getDisplayName(this, LocalFileLoader.parseUri(displayUrl))
            }
            LocalFileLoader.isPreviewUrl(displayUrl) -> {
                tabManager.activeTab.value?.title?.takeIf { it.isNotBlank() } ?: "Web Archive"
            }
            else -> try {
                Uri.parse(displayUrl).host ?: displayUrl
            } catch (e: Exception) {
                displayUrl
            }
        }

        if (!searchController.isSearchMode) {
            binding.etUrl.setText(host)
        }
    }

    private fun updateSearchEngineIcon() {
        SearchEngineIconHelper.loadSearchEngineIcon(this, binding.btnSearchEngine, preferences.searchEngine)
    }

    fun updateHomeButtonAppearance(displayUrl: String = "") {
        val currentTab = tabManager.activeTab.value
        val effectiveUrl = displayUrl.ifBlank { currentTab?.url ?: "" }
        val isLocalDoc = isLocalFileView(currentTab) ||
                LocalFileLoader.isLocalFile(this, effectiveUrl) ||
                LocalFileLoader.isPreviewUrl(effectiveUrl)

        if (isLocalDoc) {
            binding.btnHome.setImageResource(R.drawable.ic_arrow_back)
            binding.btnHome.contentDescription = getString(R.string.back)
        } else if (preferences.isHomeReplacedWithRefresh) {
            binding.btnHome.setImageResource(R.drawable.ic_refresh)
            binding.btnHome.contentDescription = getString(R.string.refresh)
        } else {
            binding.btnHome.setImageResource(R.drawable.ic_home)
            binding.btnHome.contentDescription = getString(R.string.home)
        }
    }

    private fun updateTabBadgeCount() {
        val count = tabManager.getOpenTabCount().toString()
        binding.tvTabCount.text = count
        binding.tvBottomTabCount.text = count
    }

    fun checkNotificationPermissionForDownloads() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                isSystemDialogOrChooserPending = true
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    fun checkAndRequestStoragePermission(onGranted: () -> Unit) {
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                pendingStorageAction = onGranted
                storagePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                return
            }
        }
        onGranted()
    }

    private fun launchVoiceSearch() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            startVoiceSearchIntent()
        } else {
            voiceSearchMicLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun startVoiceSearchIntent() {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_WEB_SEARCH
            )
            putExtra(RecognizerIntent.EXTRA_PROMPT, getString(R.string.voice_search))
        }
        try {
            voiceSearchLauncher.launch(intent)
        } catch (e: Exception) {
            Toast.makeText(this, "Voice search unavailable", Toast.LENGTH_SHORT).show()
        }
    }

    fun showCustomFullscreenVideo(view: View, callback: WebChromeClient.CustomViewCallback) {
        if (::pipController.isInitialized) {
            pipController.showCustomFullscreenVideo(view, callback)
        } else {
            callback.onCustomViewHidden()
        }
    }

    fun hideCustomFullscreenVideo() {
        if (::pipController.isInitialized) {
            pipController.hideCustomFullscreenVideo()
        }
    }

    fun updatePipParams(
        isVideoPlaying: Boolean = if (::pipController.isInitialized) pipController.isActiveTabVideoPlaying() else MediaPlaybackBridge.isVideoPlaying,
        width: Int = MediaPlaybackBridge.lastVideoWidth,
        height: Int = MediaPlaybackBridge.lastVideoHeight,
        shouldAutoEnter: Boolean = isVideoPlaying
    ) {
        if (::pipController.isInitialized) {
            pipController.updatePipParams(isVideoPlaying, width, height, shouldAutoEnter)
        }
    }

    fun requestInPageVideoPip() {
        if (::pipController.isInitialized) {
            pipController.requestInPageVideoPip()
        }
    }

    fun enterPipMode() {
        if (::pipController.isInitialized) {
            pipController.enterPipMode()
        }
    }

    private fun setupMediaPlaybackListener() {
        MediaPlaybackService.mediaActionListener = object : MediaPlaybackService.MediaActionListener {
            override fun onPlayMedia() {
                runOnUiThread {
                    getMediaTargetWebView()?.evaluateJavascript(MediaPlaybackManager.playAllMediaScript, null)
                }
            }

            override fun onPauseMedia() {
                runOnUiThread {
                    getMediaTargetWebView()?.evaluateJavascript(MediaPlaybackManager.pauseAllMediaScript, null)
                }
            }

            override fun onSeekMedia(deltaSeconds: Int) {
                runOnUiThread {
                    getMediaTargetWebView()?.evaluateJavascript(MediaPlaybackManager.getSeekMediaScript(deltaSeconds), null)
                }
            }

            override fun onSeekToMedia(positionMs: Long) {
                runOnUiThread {
                    val posSec = positionMs / 1000.0
                    getMediaTargetWebView()?.evaluateJavascript(MediaPlaybackManager.getSeekToPositionScript(posSec), null)
                }
            }

            override fun onSkipNextMedia() {
                runOnUiThread {
                    getMediaTargetWebView()?.evaluateJavascript(MediaPlaybackManager.skipNextMediaScript, null)
                }
            }

            override fun onSkipPreviousMedia() {
                runOnUiThread {
                    getMediaTargetWebView()?.evaluateJavascript(MediaPlaybackManager.skipPreviousMediaScript, null)
                }
            }

            override fun onStopMedia() {
                runOnUiThread {
                    getMediaTargetWebView()?.evaluateJavascript(MediaPlaybackManager.pauseAllMediaScript, null)
                    MediaPlaybackBridge.resetMediaPlayback(this@MainActivity)
                }
            }
        }

        MediaPlaybackBridge.onMediaPlaybackStartedListener = { playingWebView ->
            runOnUiThread {
                tabManager.normalTabs.value.forEach { tab ->
                    val wv = tabManager.getWebView(tab.id)
                    if (wv != null && wv != playingWebView) {
                        wv.evaluateJavascript(MediaPlaybackManager.pauseAllMediaScript, null)
                    }
                }
                tabManager.incognitoTabs.value.forEach { tab ->
                    val wv = tabManager.getWebView(tab.id)
                    if (wv != null && wv != playingWebView) {
                        wv.evaluateJavascript(MediaPlaybackManager.pauseAllMediaScript, null)
                    }
                }
            }
        }

        MediaPlaybackBridge.onMediaStateListener = { isPlaying, isVideo, width, height ->
            runOnUiThread {
                val inPip = isInPipMode()
                val activeVideo = isVideo && isPlaying && (inPip || (::pipController.isInitialized && pipController.isActiveTabVideoPlaying()))
                updatePipParams(activeVideo, width, height)
                if (inPip && isVideo && isPlaying && customVideoView == null) {
                    tabManager.getActiveWebView()?.evaluateJavascript(MediaPlaybackManager.isolateVideoForPipScript, null)
                }
                // Keep screen on while video is actively playing in-page
                if (isVideo && isPlaying) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else if (!isPlaying && !inPip && customVideoView == null) {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }
        }

        MediaPlaybackBridge.onVideoBoundsListener = { _, _, _, _ ->
            runOnUiThread {
                if (!isInPipMode() && MediaPlaybackBridge.isVideoPlaying && customVideoView == null) {
                    updatePipParams()
                }
            }
        }

        MediaPlaybackBridge.onPipRequestedListener = {
            runOnUiThread {
                if (!isInPipMode() && !justExitedPip) {
                    requestInPageVideoPip()
                }
            }
        }

        MediaPlaybackBridge.onPipExitListener = {
            runOnUiThread {
                if (customVideoView != null) {
                    hideCustomFullscreenVideo()
                }
            }
        }
    }

    private fun showSoftKeyboard() {
        if (::browserViewModel.isInitialized) {
            browserViewModel.updateSearchOverlayVisible(binding.searchOverlay.visibility == View.VISIBLE)
        }
        binding.etUrl.post {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(binding.etUrl, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun hideSoftKeyboard() {
        if (::browserViewModel.isInitialized) {
            browserViewModel.updateSearchOverlayVisible(binding.searchOverlay.visibility == View.VISIBLE)
        }
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(binding.etUrl.windowToken, 0)
    }

    fun showMenuBottomSheet() {
        if (::browserMenuCoordinator.isInitialized) {
            browserMenuCoordinator.showMenuBottomSheet()
        }
    }

    fun updateMenuUpdateBadge() {
        // no "update available" badge: the app is not updated from inside itself
        val vis = View.GONE
        binding.badgeMenuUpdate.visibility = vis
        binding.badgeBottomMenuUpdate.visibility = vis
    }

    /**
     * Recording and replay keep the keyboard away. The window itself is marked as not taking a keyboard, so a tap or the
     * page's own focus() cannot raise it (not even for a moment). One of the app's own text boxes (address bar, find in
     * page) still gets it.
     */
    private fun setupAutomationKeyboardGuard() {
        window.decorView.viewTreeObserver.addOnGlobalFocusChangeListener { _, focused -> applyAutomationKeyboardGuard(focused) }
        lifecycleScope.launch {
            androidx.compose.runtime.snapshotFlow { com.onyx.browser.automation.AutomationEngine.keyboardBlocked() }
                .collect { applyAutomationKeyboardGuard(currentFocus) }
        }
    }

    private fun applyAutomationKeyboardGuard(focused: View?) {
        val block = com.onyx.browser.automation.AutomationEngine.keyboardBlocked() && focused !is android.widget.EditText
        val flag = WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
        if (block == ((window.attributes.flags and flag) != 0)) return
        val imm = getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
        if (block) {
            imm.hideSoftInputFromWindow(window.decorView.windowToken, 0)   // one already open: close it first
            window.addFlags(flag)
        } else {
            window.clearFlags(flag)
            focused?.let { view -> view.post { imm.restartInput(view) } }
        }
    }

    private fun setupAppUpdateChecker() {
        updateMenuUpdateBadge()

        lifecycleScope.launch {
            delay(2500)
            runSilentUpdateChecks()
        }
    }

    private var lastPromptedUpdateTag: String? = null
    private var lastForegroundUpdateCheck = 0L

    /** App, filter list and userscript checks; each is a no-op unless its interval has elapsed. */
    private suspend fun runSilentUpdateChecks() {
        val now = System.currentTimeMillis()
        if (now - lastForegroundUpdateCheck < 10 * 60_000L) return
        lastForegroundUpdateCheck = now

        // Catch up on filter/userscript updates that background work may have deferred
        com.onyx.browser.update.UpdateScheduler.runDueTasks(
            applicationContext,
            com.onyx.browser.update.UpdateTask.FILTERS,
            com.onyx.browser.update.UpdateTask.USERSCRIPTS
        )
    }

    private fun showUpdateAvailableSnackbar(updateInfo: UpdateInfo) {
        if (isFinishing || isDestroyed) return
        val snackbar = Snackbar.make(
            binding.contentContainer,
            getString(R.string.update_available_snackbar_msg, updateInfo.tagName),
            Snackbar.LENGTH_LONG
        ).setAction(R.string.update) {
            AppUpdatePromptHelper.showUpdateAvailableDialog(this, updateInfo)
        }.setActionTextColor(AccentColorManager.getAccentColor(this))

        if (preferences.isAddressBarAtBottom && binding.homeLayout.root.visibility != View.VISIBLE) {
            snackbar.anchorView = binding.topBar
        } else if (binding.homeBottomBar.visibility == View.VISIBLE) {
            snackbar.anchorView = binding.homeBottomBar
        }
        snackbar.show()
    }

    fun showSiteShieldDialog() {
        if (::browserMenuCoordinator.isInitialized) {
            browserMenuCoordinator.showSiteShieldDialog()
        }
    }

    fun showLanguageSelectionDialog(webView: BrowserWebView? = getActiveWebView()) {
        if (::browserMenuCoordinator.isInitialized) {
            browserMenuCoordinator.showLanguageSelectionDialog(webView)
        }
    }

    fun toggleBookmarkForCurrentPage(onResult: ((Boolean) -> Unit)? = null) {
        if (::browserMenuCoordinator.isInitialized) {
            browserMenuCoordinator.toggleBookmarkForCurrentPage(onResult)
        }
    }

    fun showFindInPage() {
        if (::findInPageController.isInitialized) {
            findInPageController.show()
        }
    }

    fun setTranslateLoading(isLoading: Boolean) {
        if (::browserMenuCoordinator.isInitialized) {
            browserMenuCoordinator.setTranslateLoading(isLoading)
        }
    }

    private fun setupTranslateBar() {
        if (::browserMenuCoordinator.isInitialized) {
            browserMenuCoordinator.setupTranslateBar()
        }
    }

    private fun hideTranslateBar(restoreOriginal: Boolean = false) {
        if (::browserMenuCoordinator.isInitialized) {
            browserMenuCoordinator.hideTranslateBar(restoreOriginal)
        }
    }

    fun pinWebpageToHomeScreen() {
        if (::navigationCoordinator.isInitialized) {
            navigationCoordinator.pinWebpageToHomeScreen(
                activeTab = tabManager.activeTab.value,
                favicon = tabManager.getActiveWebView()?.favicon
            )
        }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // Don't intercept back in PiP mode — system manages PiP dismissal
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInPictureInPictureMode) {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                    isEnabled = true
                    return
                }

                if (customVideoView != null || binding.fullscreenCustomViewContainer.visibility == View.VISIBLE) {
                    hideCustomFullscreenVideo()
                    return
                }

                // Cancel element picker if active — back press exits picker, not page
                if (com.onyx.browser.ui.menu.ElementPickerManager.isPickerActive) {
                    val wv = tabManager.getActiveWebView()
                    if (wv != null) com.onyx.browser.ui.menu.ElementPickerManager.cancelPicker(wv)
                    return
                }

                if (binding.topBar.visibility != View.VISIBLE) {
                    binding.topBar.visibility = View.VISIBLE
                    binding.topBarDivider.visibility = View.VISIBLE
                    val activeTab = tabManager.activeTab.value
                    if (activeTab != null && activeTab.url.isNotBlank() &&
                        !activeTab.url.startsWith("onyx://") && !activeTab.url.startsWith("about:")) {
                        binding.webViewContainer.visibility = View.VISIBLE
                        binding.webViewContainer.setBackgroundColor(android.graphics.Color.TRANSPARENT)
                        binding.webViewContainer.requestLayout()
                    }
                    tabManager.getActiveWebView()?.evaluateJavascript(MediaPlaybackManager.restoreVideoFromPipScript, null)
                    return
                }

                if (findInPageController.isVisible) {
                    findInPageController.hide()
                    return
                }

                if (binding.translateBar.visibility == View.VISIBLE) {
                    hideTranslateBar(restoreOriginal = true)
                    return
                }

                if (searchController.isSearchMode) {
                    searchController.exitSearchMode()
                    return
                }

                val activeWebView = tabManager.getActiveWebView()
                if (activeWebView != null) {
                    val isErrorPage = (
                        activeWebView.currentSyntheticState != null ||
                        activeWebView.url?.startsWith("https://onyx.browser/", ignoreCase = true) == true ||
                        activeWebView.url?.startsWith("file:///android_asset/error_page.html", ignoreCase = true) == true
                    )
                    if (isErrorPage && handleErrorPageBack(activeWebView)) {
                        return
                    }
                }

                val activeTab = tabManager.activeTab.value
                val isLocalPreview = isLocalFileView(activeTab)

                if (isLocalPreview && activeTab != null) {
                    val anchorStep = activeWebView?.let { findPreviousValidLocalPreviewStep(it, activeTab.url) }
                    if (anchorStep != null) {
                        activeWebView?.goBackOrForward(anchorStep)
                        return
                    }

                    val tabId = activeTab.id
                    val wasFromDownloads = previewTabsFromDownloads.remove(tabId)
                    val wasFromExternal = previewTabsFromExternal.remove(tabId)
                    localFileViewTabs.remove(tabId)

                    // If opened from an external app (ACTION_VIEW / external task): call finish() to return to the file manager
                    if (wasFromExternal) {
                        tabManager.closeTab(activeTab)
                        finish()
                        return
                    }

                    // If opened from within Onyx (with a parent tab or Downloads behind it):
                    // close the preview tab (tabManager.closeTab(activeTab)), restoring the previous tab or Downloads
                    tabManager.closeTab(activeTab)

                    if (wasFromDownloads) {
                        startActivity(Intent(this@MainActivity, DownloadsActivity::class.java).apply {
                            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                        })
                        return
                    }

                    // Never wipe the tab to "" or trap the user on a blank white page
                    return
                }

                if (activeWebView != null) {
                    val steps = findPreviousValidHistoryStep(activeWebView)
                    if (steps != null) {
                        activeWebView.goBackOrForward(steps)
                        return
                    }
                }

                if (activeTab != null) {
                    val parentId = activeTab.parentId
                    val parentTab = if (!parentId.isNullOrBlank()) {
                        tabManager.getTabById(parentId)
                    } else null

                    if (parentTab != null) {
                        // This tab was opened from another tab (e.g. redirected or opened in new tab).
                        // Since all history steps in this tab are gone, pressing back closes this tab
                        // and returns to the original tab from where the user was redirected.
                        tabManager.closeTab(activeTab)
                        return
                    }

                    // If this was a popup tab with no valid history left and multiple tabs exist,
                    // close it so the user returns to their prior tabs instead of minimizing the app.
                    if (activeWebView?.isPopupTab == true && (tabManager.normalTabs.value.size + tabManager.incognitoTabs.value.size) > 1) {
                        tabManager.closeTab(activeTab)
                        return
                    }

                    if (binding.homeLayout.root.visibility != View.VISIBLE && (activeTab.url.isNotBlank() && !activeTab.url.startsWith("about:blank", ignoreCase = true))) {
                        if (preferences.isClearOnExitEnabled) {
                            com.onyx.browser.privacy.ClearDataOnExitHelper.clearAllBrowsingDataSync(applicationContext, tabManager)
                            finishAffinity()
                            return
                        } else {
                            // All navigation steps in this tab are exhausted.
                            // Standard browser parity (Chrome/Brave/Firefox): Minimize the app to background,
                            // preserving the tab and its URL intact for instant resumption.
                            moveTaskToBack(true)
                            return
                        }
                    }
                }

                if (preferences.isClearOnExitEnabled) {
                    com.onyx.browser.privacy.ClearDataOnExitHelper.clearAllBrowsingDataSync(applicationContext, tabManager)
                    finishAffinity()
                } else {
                    // Default activity back behavior: minimize to home screen
                    moveTaskToBack(true)
                }
            }
        })
    }

    fun handleErrorPageBack(webView: BrowserWebView): Boolean {
        val activeTab = tabManager.activeTab.value
        val steps = findPreviousValidHistoryStep(webView)

        if (steps != null) {
            webView.clearSyntheticState()
            webView.goBackOrForward(steps)
            return true
        }

        // No valid previous history step in this tab — return to home screen or parent tab
        webView.clearSyntheticState()
        webView.stopLoading()
        webView.loadUrl("about:blank")

        if (activeTab != null) {
            val parentId = activeTab.parentId
            val parentTab = if (!parentId.isNullOrBlank()) {
                tabManager.getTabById(parentId)
            } else null

            if (parentTab != null) {
                tabManager.closeTab(activeTab)
                return true
            }

            tabManager.updateActiveTab("", "New Tab")
            showHomeScreen()
            return true
        }

        showHomeScreen()
        return true
    }

    private fun findPreviousValidLocalPreviewStep(webView: BrowserWebView, currentFileUrl: String): Int? {
        val list = try { webView.copyBackForwardList() } catch (_: Throwable) { return null }
        val currentIndex = list.currentIndex
        if (currentIndex <= 0) return null

        val currentNormalized = currentFileUrl.substringBefore('#').trimEnd('/')

        for (i in currentIndex - 1 downTo 0) {
            val item = list.getItemAtIndex(i) ?: continue
            val itemUrl = item.url ?: continue

            // Skip blank, data, or synthetic error page URLs
            if (itemUrl.isBlank() ||
                itemUrl == "about:blank" ||
                itemUrl.startsWith("about:blank", ignoreCase = true) ||
                BrowserWebView.isSyntheticOrDataUrl(itemUrl) ||
                itemUrl.startsWith("https://onyx.browser/", ignoreCase = true) ||
                itemUrl.startsWith("file:///android_asset/error_page.html", ignoreCase = true)
            ) {
                continue
            }

            // Only allow back navigation within the preview if it is an in-document anchor to the same local file
            val itemNormalized = itemUrl.substringBefore('#').trimEnd('/')
            if (itemNormalized.equals(currentNormalized, ignoreCase = true) && itemUrl != webView.url) {
                return i - currentIndex
            }
        }

        return null
    }

    private fun findPreviousValidHistoryStep(webView: BrowserWebView): Int? {
        val list = try { webView.copyBackForwardList() } catch (_: Throwable) { return null }
        val currentIndex = list.currentIndex
        if (currentIndex <= 0) return null

        val failingUrl = webView.currentSyntheticState?.failingUrl ?: webView.lastFailingUrl ?: ""
        val normalizedFailing = failingUrl.trimEnd('/')
        val failingWithoutScheme = normalizedFailing.removePrefix("https://").removePrefix("http://")

        for (i in currentIndex - 1 downTo 0) {
            val item = list.getItemAtIndex(i) ?: continue
            val itemUrl = item.url ?: continue
            val normalizedItem = itemUrl.trimEnd('/')
            val itemWithoutScheme = normalizedItem.removePrefix("https://").removePrefix("http://")

            // Skip blank, data, or synthetic error page URLs
            if (itemUrl.isBlank() ||
                itemUrl == "about:blank" ||
                itemUrl.startsWith("about:blank", ignoreCase = true) ||
                BrowserWebView.isSyntheticOrDataUrl(itemUrl) ||
                itemUrl.startsWith("https://onyx.browser/", ignoreCase = true) ||
                itemUrl.startsWith("file:///android_asset/error_page.html", ignoreCase = true)
            ) {
                continue
            }

            // Skip the failing URL itself (or redirects between http/https)
            if (failingWithoutScheme.isNotBlank() && itemWithoutScheme.equals(failingWithoutScheme, ignoreCase = true)) {
                continue
            }

            // Valid previous webpage found!
            return i - currentIndex
        }

        return null
    }

    override fun onPause() {
        super.onPause()
        val activeTabId = tabManager.activeTab.value?.id
        val activeWebView = tabManager.getActiveWebView()
        if (activeTabId != null && activeWebView != null) {
            tabManager.captureTabSnapshot(activeTabId, activeWebView)
            tabManager.saveTabState(activeTabId, activeWebView)
        }
        if (!preferences.isPipEnabled) {
            updatePipParams(isVideoPlaying = false)
        }
        // Playback is never paused here: onPause also fires for PiP entry, multi-window focus
        // loss and system dialogs. Pause/keep-alive decisions are made in onStop, which is not
        // called while the activity is visible in PiP.
        val isPip = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) isInPictureInPictureMode else false
        val isPlayingAnyMedia = MediaPlaybackBridge.isVideoPlaying || MediaPlaybackBridge.isAudioOrVideoPlaying
        if (!isPip && preferences.isBackgroundPlayEnabled && isPlayingAnyMedia) {
            // Promote to a foreground service while still visible (Android 12+ FGS start rules).
            MediaPlaybackService.start(
                this,
                MediaPlaybackBridge.currentTitle,
                MediaPlaybackBridge.currentArtist,
                MediaPlaybackBridge.currentArtworkUrl,
                MediaPlaybackBridge.currentPositionMs,
                MediaPlaybackBridge.currentDurationMs,
                true
            )
        }
    }



    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (!preferences.isClearOnExitEnabled || !preferences.isClearOnExitTabsEnabled) {
            tabManager.saveAllTabStates()
        }
    }

    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private fun registerNetworkRecoveryCallback() {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()

        networkCallback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                runOnUiThread {
                    val wv = tabManager.getActiveWebView() ?: return@runOnUiThread
                    val state = wv.currentSyntheticState
                    if (state?.category == com.onyx.browser.web.error.SyntheticNavigationState.ErrorCategory.OFFLINE) {
                        val url = state.failingUrl.ifBlank { wv.lastFailingUrl ?: "" }
                        wv.clearSyntheticState()
                        if (url.isNotBlank() && !LocalFileLoader.isLocalFile(this@MainActivity, url)) {
                            wv.loadUrl(url)
                        } else {
                            wv.reload()
                        }
                    }
                }
            }
        }
        try {
            cm.registerNetworkCallback(request, networkCallback!!)
        } catch (_: Exception) {}
    }

    private fun unregisterNetworkRecoveryCallback() {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        networkCallback?.let {
            try {
                cm.unregisterNetworkCallback(it)
            } catch (_: Exception) {}
        }
        networkCallback = null
    }

    override fun onStart() {
        super.onStart()
        if (preferences.isClearOnExitEnabled) {
            preferences.hasPendingExitClearance = false
        }
        MediaPlaybackBridge.isAppInBackground = false
        registerNetworkRecoveryCallback()
        
        val activeTab = tabManager.activeTab.value
        if (activeTab?.isIncognito == true && preferences.isBiometricIncognitoEnabled && !tabManager.isIncognitoUnlocked) {
            // Show overlay to obscure the webview
            binding.incognitoLockedOverlay.visibility = android.view.View.VISIBLE
            
            // Must authenticate
            val executor = androidx.core.content.ContextCompat.getMainExecutor(this)
            val biometricPrompt = androidx.biometric.BiometricPrompt(this, executor,
                object : androidx.biometric.BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: androidx.biometric.BiometricPrompt.AuthenticationResult) {
                        super.onAuthenticationSucceeded(result)
                        tabManager.isIncognitoUnlocked = true
                        binding.incognitoLockedOverlay.visibility = android.view.View.GONE
                    }
                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                        super.onAuthenticationError(errorCode, errString)
                        binding.incognitoLockedOverlay.visibility = android.view.View.GONE
                        switchToNormalTabOrNew()
                    }
                    override fun onAuthenticationFailed() {
                        super.onAuthenticationFailed()
                        // Allow user retry on biometric prompt UI
                    }
                })

            val promptInfo = com.onyx.browser.ui.common.BiometricAuthHelper.createPromptInfo(
                title = "Unlock Incognito Tab",
                subtitle = "Confirm identity to resume browsing"
            )
            biometricPrompt.authenticate(promptInfo)
        }
    }
    
    private fun switchToNormalTabOrNew() {
        val normalTabs = tabManager.normalTabs.value
        if (normalTabs.isNotEmpty()) {
            tabManager.selectTab(normalTabs.first())
        } else {
            tabManager.clearActiveTab()
            showHomeScreen()
            updateTabBadgeCount()
        }
    }

    override fun onStop() {
        super.onStop()
        if (preferences.isClearOnExitEnabled && !isChangingConfigurations) {
            preferences.hasPendingExitClearance = true
        }
        if (!preferences.isClearOnExitEnabled || !preferences.isClearOnExitTabsEnabled) {
            tabManager.saveAllTabStates()
        }
        unregisterNetworkRecoveryCallback()
        tabManager.isIncognitoUnlocked = false
        val isPip = isInPipMode()
        val wasDismissedFromPip = ::pipController.isInitialized && pipController.consumePendingPipClose()

        // Deterministic PiP close detection:
        // If onPictureInPictureModeChanged(false) transitioned directly to onStop() without onResume(),
        // and the device screen is interactive (user tapped 'X' on PiP window rather than locking screen),
        // treat it as an explicit user pause and tear down playback cleanly.
        if (wasDismissedFromPip) {
            val screenOff = MediaPlaybackBridge.isScreenOffOrLocked(this)
            if (customVideoView != null) {
                hideCustomFullscreenVideo()
            }
            tabManager.getActiveWebView()?.evaluateJavascript(MediaPlaybackManager.restoreVideoFromPipScript, null)
            if (!screenOff || !preferences.isBackgroundPlayEnabled) {
                MediaPlaybackBridge.isExplicitUserPause = true
                MediaPlaybackBridge.isVideoPlaying = false
                MediaPlaybackBridge.isAudioOrVideoPlaying = false
                val targetWv = getMediaTargetWebView() ?: tabManager.getActiveWebView()
                targetWv?.evaluateJavascript(MediaPlaybackManager.pauseAllMediaScript, null)
                MediaPlaybackService.stopNotificationOnly(this)
                tabManager.getAllWebViews().forEach { it.onPause() }
                MediaPlaybackBridge.isAppInBackground = true
                return
            }
        }

        // Still visible in PiP (e.g. screen turned off while in PiP): leave playback untouched.
        if (isPip) return

        MediaPlaybackBridge.isAppInBackground = true
        val isPlayingAnyMedia = MediaPlaybackBridge.isVideoPlaying || MediaPlaybackBridge.isAudioOrVideoPlaying
        val mediaTabWv = getMediaTargetWebView() ?: tabManager.getActiveWebView()

        if (preferences.isBackgroundPlayEnabled && isPlayingAnyMedia) {
            // Background play: keep the media tab fully running, suspend every other tab.
            tabManager.getAllWebViews().forEach { wv ->
                if (wv == mediaTabWv) {
                    wv.evaluateJavascript(MediaPlaybackManager.getSetBackgroundStateScript(true), null)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        try {
                            wv.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
                        } catch (_: Throwable) {}
                    }
                } else {
                    wv.onPause()
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        try {
                            wv.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_BOUND, false)
                        } catch (_: Throwable) {}
                    }
                }
            }
            mediaTabWv?.resumeTimers()
        } else if (!isSystemDialogOrChooserPending) {
            // No background play: WebView.onPause() alone does not stop HTML5 audio, so pause explicitly.
            if (isPlayingAnyMedia) {
                mediaTabWv?.evaluateJavascript(MediaPlaybackManager.pauseAllMediaScript, null)
            }
            tabManager.getActiveWebView()?.onPause()
            // Keep renderer priority IMPORTANT while navigating to internal child screens (Settings, Bookmarks, etc.)
            // so the OS does not kill the shared Chromium renderer while the app is still in the foreground.
            if (!isLaunchingChildActivity && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                tabManager.getAllWebViews().forEach { wv ->
                    try {
                        wv.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_BOUND, false)
                    } catch (_: Throwable) {}
                }
            }
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // Never auto-enter PiP when opening internal Onyx screens, Share sheets, or system dialogs
        if (isLaunchingChildActivity || isSystemDialogOrChooserPending) return
        // On Android 12+ the system auto-enters PiP when setAutoEnterEnabled(true) is armed;
        // calling enterPictureInPictureMode() again would double-trigger the transition.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ::pipController.isInitialized && pipController.isAutoEnterArmed) return
        if (preferences.isPipEnabled && !justExitedPip && !isInPipMode()) {
            if (::pipController.isInitialized && pipController.isActiveTabVideoPlaying()) {
                // Manual PiP entry for Android 8-11, and fallback on 12+ when auto-enter was not armed
                pipController.enterPipMode()
            }
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (::pipController.isInitialized) {
            pipController.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        }
    }

    private fun maybeDeferNightModeRecreate(isPip: Boolean) {
        if (isPip) {
            pendingNightModeRecreate = true
        } else {
            pendingNightModeRecreate = false
            recreate()
        }
    }

    override fun onResume() {
        super.onResume()
        AppUpdatePromptHelper.handleResumeInstall(this)
        updateMenuUpdateBadge()
        if (isTabsRestored) lifecycleScope.launch { runSilentUpdateChecks() }
        isLaunchingChildActivity = false
        MediaPlaybackBridge.isAppInBackground = false
        if (MediaPlaybackBridge.isMediaPlaying) {
            MediaPlaybackBridge.isExplicitUserPause = false
        }

        val isPip = isInPipMode()
        if (!isPip && ::pipController.isInitialized) {
            pipController.onActivityResumed()
        }

        // 1. Sync theme if changed in Settings or system dark mode toggled
        preferences.applyTheme()
        val currentNightMode = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        if (!isPip && (pendingNightModeRecreate ||
            (lastThemeMode != -1 && lastThemeMode != preferences.themeMode) ||
            (lastNightMode != -1 && lastNightMode != currentNightMode) ||
            (lastAccentColor.isNotBlank() && lastAccentColor != preferences.accentColorHex))) {
            pendingNightModeRecreate = false
            lastThemeMode = preferences.themeMode
            lastNightMode = currentNightMode
            lastAccentColor = preferences.accentColorHex
            recreate()
            return
        }

        // 2. Sync search engine, address bar position & update home widgets
        updateSearchEngineIcon()
        updateHomeButtonAppearance()
        val currentAddressBarAtBottom = preferences.isAddressBarAtBottom && binding.homeLayout.root.visibility != View.VISIBLE
        if (lastAddressBarAtBottom != null && lastAddressBarAtBottom != currentAddressBarAtBottom) {
            applyToolbarPosition(currentAddressBarAtBottom)
        }
        if (::homeScreenController.isInitialized) {
            homeScreenController.syncHomeBars()
        }
        if (::browserViewModel.isInitialized) {
            browserViewModel.refreshPreferences()
        }
        com.onyx.browser.ui.widget.SearchWidgetProvider.updateAllWidgets(this)

        // 3. Sync scroll to top FAB visibility & auto-hide toolbar state
        if (!preferences.isScrollToTopEnabled) {
            binding.fabScrollToTop.visibility = View.GONE
        }
        if (!preferences.isAutoHideToolbarEnabled && !isPip && customVideoView == null) {
            showToolbar(animated = false)
        }

        // 4. Sync webview settings
        isSystemDialogOrChooserPending = false
        val wv = tabManager.getActiveWebView()
        if (wv != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                wv.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
            } catch (_: Throwable) {}
        }
        wv?.onResume()
        wv?.applyUserAgentForUrl(wv.url ?: "")
        if (wv != null) {
            wv.applyCookieSettings()
            if (::browserViewModel.isInitialized) {
                browserViewModel.updateNavigationState(
                    canGoBack = wv.canGoBack(),
                    canGoForward = wv.canGoForward(),
                    isDesktopMode = wv.isDesktopMode
                )
            }
            // JS enablement is managed by applySiteSettingsForUrl (called above in applyUserAgentForUrl),
            // which correctly applies both the global isJavaScriptEnabledGlobal toggle and
            // per-site exceptions. Do NOT blindly overwrite it here.
        }

        // 5. Sync pull to refresh, autofill & force dark settings
        binding.swipeRefreshLayout.isEnabled = preferences.isPullToRefreshEnabled && (wv?.isDevToolsExpanded != true) && binding.homeLayout.root.visibility != View.VISIBLE
        updateSwipeRefreshTheme()
        updateSwipeRefreshOffset()
        tabManager.getAllWebViews().forEach {
            it.syncAutofillSettings()
            it.applyForceDark()
        }

        updatePipParams()
        if (isTabsRestored) {
            tabManager.autoArchiveIdleTabs()
        }
        binding.root.post {
            wv?.resumeTimers()
            wv?.requestFocus()
        }
        tabManager.getAllWebViews().forEach { v ->
            v.evaluateJavascript(
                MediaPlaybackManager.getSetBackgroundStateScript(false),
                null
            )
        }

        // Restore screen-on flag if video was still playing when we came back to the app
        if (MediaPlaybackBridge.isVideoPlaying || customVideoView != null) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        
        // Guarantee cleanup of custom view container and restoration of toolbar
        if (!isPip) {
            if (customVideoView == null) {
                binding.fullscreenCustomViewContainer.visibility = View.GONE
                binding.fullscreenControlsOverlay.visibility = View.GONE
                if (lastStatusBarTopInset > 0) {
                    binding.statusBarSpace.visibility = View.VISIBLE
                }
                binding.topBar.visibility = View.VISIBLE
                binding.topBarDivider.visibility = View.VISIBLE
                val activeTab = tabManager.activeTab.value
                if (activeTab != null && activeTab.url.isNotBlank() &&
                    !activeTab.url.startsWith("onyx://") && !activeTab.url.startsWith("about:")) {
                    binding.homeLayout.root.visibility = View.GONE
                    binding.webViewContainer.visibility = View.VISIBLE
                    binding.webViewContainer.setBackgroundColor(android.graphics.Color.TRANSPARENT)
                }
                androidx.core.view.WindowInsetsControllerCompat(window, window.decorView).show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
                if (justExitedPip) {
                    wv?.evaluateJavascript(MediaPlaybackManager.restoreVideoFromPipScript, null)
                }
                binding.topBar.requestLayout()
                binding.webViewContainer.requestLayout()
            } else if (::pipController.isInitialized) {
                pipController.onFullscreenUserInteraction()
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val isPip = isInPipMode()
        val newNightMode = newConfig.uiMode and Configuration.UI_MODE_NIGHT_MASK
        if (lastNightMode != -1 && lastNightMode != newNightMode) {
            lastNightMode = newNightMode
            maybeDeferNightModeRecreate(isPip)
        }
        tabManager.getAllWebViews().forEach { webView ->
            if (webView.isDesktopMode) {
                val newScale = com.onyx.browser.web.DesktopModeManager.calculateDesktopScalePercent(this)
                webView.setInitialScale(newScale)
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            val wv = tabManager.getActiveWebView()
            wv?.resumeTimers()
            wv?.requestFocus()
            val isPip = isInPipMode()
            if (!isPip && customVideoView == null) {
                if (!isToolbarHidden && binding.topBar.visibility != View.VISIBLE) {
                    binding.topBar.visibility = View.VISIBLE
                    binding.topBarDivider.visibility = View.VISIBLE
                }
                val activeTab = tabManager.activeTab.value
                if (activeTab != null && activeTab.url.isNotBlank() &&
                    !activeTab.url.startsWith("onyx://") && !activeTab.url.startsWith("about:")) {
                    if (binding.webViewContainer.visibility != View.VISIBLE) {
                        binding.webViewContainer.visibility = View.VISIBLE
                        binding.webViewContainer.setBackgroundColor(android.graphics.Color.TRANSPARENT)
                        binding.webViewContainer.requestLayout()
                    }
                }
                if (justExitedPip) {
                    wv?.evaluateJavascript(MediaPlaybackManager.restoreVideoFromPipScript, null)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (isTabsRestored) {
            handleIncomingIntent(intent)
        } else {
            pendingIntent = intent
        }
    }


    private fun handleShortcuts(intent: Intent?): Boolean {
        if (intent == null) return false
        val action = intent.action ?: return false
        when (action) {
            ACTION_WIDGET_SEARCH, "com.onyx.browser.action.SEARCH" -> {
                intent.action = null
                binding.root.post {
                    searchController.enterSearchMode()
                }
                return true
            }
            ACTION_WIDGET_VOICE_SEARCH -> {
                intent.action = null
                binding.root.post {
                    launchVoiceSearch()
                }
                return true
            }
            ACTION_WIDGET_INCOGNITO_SEARCH -> {
                intent.action = null
                val newTab = tabManager.createNewTab(url = "", isIncognito = true)
                displayTab(newTab)
                binding.root.post {
                    searchController.enterSearchMode()
                }
                return true
            }
            "com.onyx.browser.action.NEW_INCOGNITO_TAB" -> {
                intent.action = null
                val newTab = tabManager.createNewTab(url = "", isIncognito = true)
                displayTab(newTab)
                return true
            }
            "com.onyx.browser.action.SCAN_QR" -> {
                intent.action = null
                startQrScanner()
                return true
            }
        }
        return false
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent != null && (intent.action?.startsWith("com.onyx.browser.action.") == true || extractUrlFromIntent(intent) != null)) {
            // the tab list may be open over the page: the link's tab must come to the front, not stay behind it
            supportFragmentManager.fragments.filterIsInstance<TabSwitcherBottomSheet>().forEach { it.closeForIncomingTab() }
        }
        if (handleShortcuts(intent)) return
        if (intent == null) return
        val targetUrl = extractUrlFromIntent(intent) ?: return

        val isFromDownloads = intent.getBooleanExtra(EXTRA_FROM_DOWNLOADS, false)
        val isFromExternal = !isFromDownloads && (
            intent.action == Intent.ACTION_VIEW ||
            intent.categories?.contains(Intent.CATEGORY_BROWSABLE) == true ||
            intent.data != null
        )
        val isLocalDoc = com.onyx.browser.web.LocalFileLoader.isLocalFile(this, targetUrl) ||
                com.onyx.browser.web.LocalFileLoader.isPreviewUrl(targetUrl)

        // always a tab of its own: an open homepage tab stays as it was. No parent, so it does not join the group of the
        // tab last visited.
        val targetTab = tabManager.createNewTab(url = targetUrl, isIncognito = false, parentId = null)
        displayTab(targetTab)

        if (isLocalDoc || intent.action == Intent.ACTION_VIEW) {
            localFileViewTabs.add(targetTab.id)
            if (isFromDownloads) {
                previewTabsFromDownloads.add(targetTab.id)
            } else if (isFromExternal) {
                previewTabsFromExternal.add(targetTab.id)
            }
        }

        if (searchController.isSearchMode) {
            searchController.exitSearchMode()
        }
    }

    private fun extractUrlFromIntent(intent: Intent?): String? {
        return if (::navigationCoordinator.isInitialized) {
            navigationCoordinator.extractUrlFromIntent(intent)
        } else {
            null
        }
    }

    private fun parseUrlOrExtract(text: String): String {
        return if (::navigationCoordinator.isInitialized) {
            navigationCoordinator.parseUrlOrExtract(text)
        } else {
            preferences.searchEngine.buildSearchUrl(text.trim())
        }
    }

    private fun enforceHighRefreshRate() {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
            try {
                val display = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                    display
                } else {
                    @Suppress("DEPRECATION")
                    windowManager.defaultDisplay
                }
                val modes = display?.supportedModes
                val highestMode = modes?.maxByOrNull { it.refreshRate }
                if (highestMode != null) {
                    val params = window.attributes
                    params.preferredDisplayModeId = highestMode.modeId
                    window.attributes = params
                }
            } catch (_: Exception) {}
        }
    }

    fun showSavePageDialog() {
        val activeWebView = tabManager.getActiveWebView() ?: return
        val currentTab = tabManager.activeTab.value ?: return
        pageExportManager.showSavePageDialog(activeWebView, currentTab.title)
    }

    fun openNewTab(isIncognito: Boolean = false) {
        val newTab = tabManager.createNewTab(url = "", isIncognito = isIncognito)
        displayTab(newTab)
    }

    fun closeCurrentTab() {
        val currentTab = tabManager.activeTab.value ?: return
        tabManager.closeTab(currentTab)
        val nextTab = tabManager.activeTab.value
        if (nextTab != null) {
            displayTab(nextTab)
        } else {
            val newTab = tabManager.createNewTab(isIncognito = currentTab.isIncognito)
            displayTab(newTab)
        }
        updateTabBadgeCount()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        try {
            tabManager.onTrimMemory(level)
        } catch (t: Throwable) {
            android.util.Log.e("MainActivity", "Error handling onTrimMemory in MainActivity", t)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (::fileChooserCoordinator.isInitialized) {
            fileChooserCoordinator.clearPendingCallbacks()
        }
        if (::webChromeCoordinator.isInitialized) {
            webChromeCoordinator.cleanupOnDestroy()
        }
        if (!preferences.isClearOnExitEnabled || !preferences.isClearOnExitTabsEnabled) {
            tabManager.saveAllTabStates()
        }
        if (::pipController.isInitialized) {
            pipController.unregisterReceiver()
        }
        MediaPlaybackService.mediaActionListener = null
        try {
            MediaPlaybackService.stop(applicationContext)
        } catch (_: Exception) {}
        if (isFinishing) {
            if (preferences.isClearOnExitEnabled) {
                com.onyx.browser.privacy.ClearDataOnExitHelper.clearAllBrowsingDataSync(applicationContext, tabManager)
                preferences.hasPendingExitClearance = false
            }
            tabManager.closeAllTabs(incognitoOnly = true)
            com.onyx.browser.incognito.IncognitoNotificationHelper.dismissNotification(this)
            if (TabCoordinator.activeInstance == tabManager) {
                TabCoordinator.activeInstance = null
            }
        }
        tabManager.clearAllWebViews()
        if (currentInstance?.get() == this) {
            currentInstance = null
        }
    }
}
