package com.onyx.browser.ui.tabs

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.biometric.BiometricPrompt
import androidx.compose.animation.*
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderOff
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Unarchive
import androidx.compose.material.icons.outlined.Archive
import androidx.compose.material.icons.outlined.BookmarkBorder
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.DashboardCustomize
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.FolderOff
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.outlined.LibraryAdd
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import com.onyx.browser.ui.home.rememberFavicon
import com.onyx.browser.web.LocalFileLoader
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.onyx.browser.R
import com.onyx.browser.data.local.AppDatabase
import com.onyx.browser.data.model.BookmarkItem
import com.onyx.browser.data.model.TabGroupItem
import com.onyx.browser.data.model.TabItem
import com.onyx.browser.data.preferences.BrowserPreferences
import com.onyx.browser.ui.browser.TabCoordinator
import com.onyx.browser.ui.common.BiometricAuthHelper
import com.onyx.browser.ui.components.AppAlertDialog
import com.onyx.browser.ui.components.RadioPreference
import com.onyx.browser.ui.theme.AccentColorManager
import com.onyx.browser.ui.theme.OnyxTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

class TabSwitcherBottomSheet @JvmOverloads constructor(
    tabManager: TabCoordinator? = TabCoordinator.activeInstance,
    private val coroutineScope: CoroutineScope? = null,
    private val onTabSelected: (TabItem) -> Unit = {},
    private val onNewTabRequested: (Boolean) -> Unit = {},
    private val onSearchRequested: (() -> Unit)? = null,
    private val initialOpenedGroupId: String? = null,
    private val isDirectGroupPreviewOnly: Boolean = false
) : DialogFragment() {

    private val tabManager: TabCoordinator by lazy {
        tabManager ?: TabCoordinator.activeInstance ?: error("TabCoordinator activeInstance is null")
    }

    private var isDismissing = false
    private val undoToastHandler = Handler(Looper.getMainLooper())
    private var undoDismissRunnable: Runnable? = null

    // State holders for Compose
    private val isViewingIncognitoState = mutableStateOf(false)
    private val undoMessageState = mutableStateOf<String?>(null)
    private var customUndoAction: (() -> Unit)? = null
    private val snapshotRevision = mutableIntStateOf(0)

    /** Closes the switcher because another tab is being brought up (a link from another app): its own selection is not applied. */
    fun closeForIncomingTab() {
        isDismissing = true
        dismissAllowingStateLoss()
    }

    private var restoredLeftover = false

    fun refreshTabsList() {
        snapshotRevision.intValue++
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setStyle(STYLE_NORMAL, R.style.Theme_OnyxBrowser_TabSwitcher)
        // a sheet brought back by Android after it destroyed the screen has none of its callbacks: it cannot open anything
        restoredLeftover = savedInstanceState != null
        if (TabCoordinator.activeInstance == null || restoredLeftover) {
            dismissAllowingStateLoss()
            return
        }
        isViewingIncognitoState.value = this.tabManager.activeTab.value?.isIncognito ?: false
    }

    override fun onStart() {
        super.onStart()
        dialog?.window?.apply {
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            val prefs = BrowserPreferences.getInstance(context)
            val isDark = when (prefs.themeMode) {
                BrowserPreferences.THEME_DARK -> true
                BrowserPreferences.THEME_LIGHT -> false
                else -> (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
            }
            val bgColor = if (isDirectGroupPreviewOnly) {
                android.graphics.Color.TRANSPARENT
            } else if (isDark) {
                0xFF161616.toInt()
            } else {
                0xFFF1F3F4.toInt()
            }
            setBackgroundDrawable(ColorDrawable(bgColor))
            statusBarColor = if (isDirectGroupPreviewOnly) android.graphics.Color.TRANSPARENT else bgColor
            navigationBarColor = if (isDirectGroupPreviewOnly) android.graphics.Color.TRANSPARENT else bgColor
            WindowCompat.setDecorFitsSystemWindows(this, false)
            val controller = WindowCompat.getInsetsController(this, decorView)
            controller.isAppearanceLightStatusBars = !isDark
            controller.isAppearanceLightNavigationBars = !isDark
        }
    }

    override fun onDismiss(dialog: DialogInterface) {
        super.onDismiss(dialog)
        if (!isDismissing && !restoredLeftover) {
            isDismissing = true
            val currentActive = tabManager.activeTab.value
            if (currentActive != null) {
                onTabSelected(currentActive)
            } else {
                val newTab = tabManager.createNewTab(isIncognito = isViewingIncognitoState.value)
                tabManager.selectTab(newTab)
                onTabSelected(newTab)
            }
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        isDismissing = false
        val prefs = BrowserPreferences.getInstance(requireContext())
        tabManager.autoArchiveIdleTabs()
        if (isViewingIncognitoState.value && prefs.isBiometricIncognitoEnabled && !tabManager.isIncognitoUnlocked) {
            isViewingIncognitoState.value = false
            promptBiometricAuth {
                isViewingIncognitoState.value = true
            }
        }

        return ComposeView(requireContext()).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent {
                val isDark = when (prefs.themeMode) {
                    BrowserPreferences.THEME_DARK -> true
                    BrowserPreferences.THEME_LIGHT -> false
                    else -> isSystemInDarkTheme()
                }
                val accentColor = remember(prefs.accentColorHex, prefs.accentColorPreset) {
                    androidx.compose.ui.graphics.Color(AccentColorManager.getAccentColor(prefs))
                }

                OnyxTheme(darkTheme = isDark, isAmoled = false, accentColor = accentColor) {
                    TabSwitcherScreen()
                }
            }
        }
    }

    private fun parseHexColor(hex: String, fallback: Color): Color {
        return try {
            val formatted = if (hex.startsWith("#")) hex else "#$hex"
            Color(android.graphics.Color.parseColor(formatted))
        } catch (_: Exception) {
            fallback
        }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun TabSwitcherScreen() {
        val context = LocalContext.current
        val configuration = LocalConfiguration.current
        val spanCount = if (configuration.screenWidthDp >= 600) 3 else 2

        val normalTabs by tabManager.normalTabs.collectAsStateWithLifecycle()
        val incognitoTabs by tabManager.incognitoTabs.collectAsStateWithLifecycle()
        val archivedTabs by tabManager.archivedTabs.collectAsStateWithLifecycle()
        val tabGroups by tabManager.tabGroups.collectAsStateWithLifecycle()
        val incognitoTabGroups by tabManager.incognitoTabGroups.collectAsStateWithLifecycle()
        val activeTab by tabManager.activeTab.collectAsStateWithLifecycle()

        var isViewingIncognito by isViewingIncognitoState
        val undoMessage by undoMessageState
        val rev = snapshotRevision.intValue

        val currentTabs = if (isViewingIncognito) incognitoTabs else normalTabs
        val currentGroups = if (isViewingIncognito) incognitoTabGroups else tabGroups
        val prefs = remember { BrowserPreferences.getInstance(context) }

        // Drag-to-reorder / drag-to-merge state for the main grid
        val gridState = rememberLazyGridState()
        val dragScope = rememberCoroutineScope()
        val haptic = LocalHapticFeedback.current
        val density = LocalDensity.current
        val dragState = remember(gridState) {
            TabGridDragState(
                gridState = gridState,
                scope = dragScope,
                edgeScrollZonePx = with(density) { 72.dp.toPx() },
                maxScrollStepPx = with(density) { 18.dp.toPx() },
                movedThresholdPx = with(density) { 10.dp.toPx() },
                outsideSlackPx = 0f,
                allowDropOutside = false,
                canMerge = { dragged, _ -> !isGroupGridKey(dragged) },
                performHaptic = { haptic.performHapticFeedback(HapticFeedbackType.LongPress) },
                contentPaddingStartPx = with(density) { 12.dp.toPx() },
                mergeStickyMarginPx = with(density) { 8.dp.toPx() },
                performMergeHaptic = { haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove) }
            )
        }
        LaunchedEffect(dragState.holdLocalOrder) {
            if (dragState.holdLocalOrder) {
                delay(500)
                dragState.releaseLocalOrder()
            }
        }

        var overflowMenuExpanded by remember { mutableStateOf(false) }
        var selectedTabForMenu by remember { mutableStateOf<TabItem?>(null) }
        var menuAnchorOnRight by remember { mutableStateOf(false) }
        var selectedTabForMoveGroup by remember { mutableStateOf<TabItem?>(null) }
        var openedGroupId by remember { mutableStateOf(initialOpenedGroupId) }
        var groupForAddingTabs by remember { mutableStateOf<TabGroupItem?>(null) }
        var showArchivedSheet by remember { mutableStateOf(false) }
        var showAutoArchiveConfigSheet by remember { mutableStateOf(false) }
        var autoArchiveHoursState by remember { mutableIntStateOf(prefs.tabAutoArchiveHours) }
        var isViewingGroupsOnly by remember { mutableStateOf(false) }
        var tabSearchQuery by remember { mutableStateOf("") }
        var isSelectionMode by remember { mutableStateOf(false) }
        val selectedTabIds = remember { mutableStateListOf<String>() }
        var preselectedTabIdsForNewGroup by remember { mutableStateOf<List<String>>(emptyList()) }

        // Group creation / editing dialog state
        var showGroupEditDialog by remember { mutableStateOf(false) }
        var editingGroup by remember { mutableStateOf<TabGroupItem?>(null) }
        var initialTabForNewGroup by remember { mutableStateOf<TabItem?>(null) }
        var groupForColorPicker by remember { mutableStateOf<TabGroupItem?>(null) }
        // Group just created by dropping one tab on another: name/colour dialog first, then an Undo toast
        var pendingMergedGroupId by remember { mutableStateOf<String?>(null) }

        // Group options bottom sheet state
        var selectedGroupForOptions by remember { mutableStateOf<TabGroupItem?>(null) }

        BackHandler(enabled = isSelectionMode) {
            isSelectionMode = false
            selectedTabIds.clear()
        }

        // Close group preview if the opened group was deleted or user switched modes
        LaunchedEffect(currentGroups, isViewingIncognito) {
            if (openedGroupId != null && currentGroups.none { it.id == openedGroupId }) {
                openedGroupId = null
                if (isDirectGroupPreviewOnly && !isDismissing) {
                    isDismissing = true
                    dismissAllowingStateLoss()
                }
            }
        }

        val groupMap = remember(currentGroups) { currentGroups.associateBy { it.id } }
        val openedGroup = openedGroupId?.let { groupMap[it] }
        val isDarkTheme = MaterialTheme.colorScheme.background.luminance() < 0.5f

        Box(modifier = Modifier.fillMaxSize()) {
            if (!isDirectGroupPreviewOnly) {
            Scaffold(
                topBar = {
                    TabSwitcherTopBar(
                        normalCount = normalTabs.size,
                        incognitoCount = incognitoTabs.size,
                        groupCount = tabGroups.count { g -> normalTabs.any { it.groupId == g.id } },
                        isViewingIncognito = isViewingIncognito,
                        isViewingGroupsOnly = isViewingGroupsOnly,
                        isSelectionMode = isSelectionMode,
                        selectedCount = selectedTabIds.size,
                        allSelected = currentTabs.isNotEmpty() && selectedTabIds.size >= currentTabs.size,
                        onSelectNormalTabs = {
                            if (!isDismissing) {
                                dismissUndoToast(animate = false)
                                isViewingGroupsOnly = false
                                isViewingIncognito = false
                            }
                        },
                        onSelectGroupsOnly = {
                            if (!isDismissing) {
                                dismissUndoToast(animate = false)
                                isViewingIncognito = false
                                isViewingGroupsOnly = true
                            }
                        },
                        onSelectIncognito = {
                            if (!isDismissing) {
                                if (prefs.isBiometricIncognitoEnabled && !tabManager.isIncognitoUnlocked) {
                                    promptBiometricAuth {
                                        dismissUndoToast(animate = false)
                                        isViewingGroupsOnly = false
                                        isViewingIncognito = true
                                    }
                                } else {
                                    dismissUndoToast(animate = false)
                                    isViewingGroupsOnly = false
                                    isViewingIncognito = true
                                }
                            }
                        },
                        onClearBrowsingDataClick = {
                            if (!isDismissing) showClearBrowsingDataDialog()
                        },
                        onExitSelectionMode = {
                            isSelectionMode = false
                            selectedTabIds.clear()
                        },
                        onToggleSelectAll = {
                            if (selectedTabIds.size >= currentTabs.size) {
                                selectedTabIds.clear()
                            } else {
                                selectedTabIds.clear()
                                selectedTabIds.addAll(currentTabs.map { it.id })
                            }
                        }
                    )
                },
                bottomBar = {
                    TabSwitcherBottomBar(
                        hasTabs = currentTabs.isNotEmpty(),
                        archivedCount = archivedTabs.size,
                        isViewingIncognito = isViewingIncognito,
                        isViewingGroupsOnly = isViewingGroupsOnly,
                        isSelectionMode = isSelectionMode,
                        selectedCount = selectedTabIds.size,
                        overflowMenuExpanded = overflowMenuExpanded,
                        onOverflowClick = { overflowMenuExpanded = true },
                        onDismissOverflow = { overflowMenuExpanded = false },
                        onNewTabClick = {
                            if (!isDismissing) {
                                if (isViewingGroupsOnly) {
                                    editingGroup = null
                                    initialTabForNewGroup = null
                                    preselectedTabIdsForNewGroup = emptyList()
                                    showGroupEditDialog = true
                                } else {
                                    isDismissing = true
                                    onNewTabRequested(isViewingIncognito)
                                    dismissAllowingStateLoss()
                                }
                            }
                        },
                        onNewNormalTabMenuClick = {
                            overflowMenuExpanded = false
                            if (!isDismissing) {
                                isDismissing = true
                                onNewTabRequested(false)
                                dismissAllowingStateLoss()
                            }
                        },
                        onNewIncognitoTabMenuClick = {
                            overflowMenuExpanded = false
                            if (!isDismissing) {
                                isDismissing = true
                                onNewTabRequested(true)
                                dismissAllowingStateLoss()
                            }
                        },
                        onNewTabGroupClick = {
                            overflowMenuExpanded = false
                            editingGroup = null
                            initialTabForNewGroup = null
                            preselectedTabIdsForNewGroup = emptyList()
                            showGroupEditDialog = true
                        },
                        onSelectTabsClick = {
                            overflowMenuExpanded = false
                            if (currentTabs.isNotEmpty()) {
                                isViewingGroupsOnly = false
                                isSelectionMode = true
                                selectedTabIds.clear()
                            }
                        },
                        onArchivedTabsClick = {
                            overflowMenuExpanded = false
                            showArchivedSheet = true
                        },
                        onCloseAllTabsClick = {
                            overflowMenuExpanded = false
                            if (!isDismissing) confirmCloseAllTabs()
                        },
                        onClearBrowsingDataClick = {
                            overflowMenuExpanded = false
                            if (!isDismissing) showClearBrowsingDataDialog()
                        },
                        onGroupSelectedTabs = {
                            if (selectedTabIds.isNotEmpty()) {
                                preselectedTabIdsForNewGroup = selectedTabIds.toList()
                                editingGroup = null
                                initialTabForNewGroup = null
                                isSelectionMode = false
                                selectedTabIds.clear()
                                showGroupEditDialog = true
                            }
                        },
                        onCloseSelectedTabs = {
                            val toClose = currentTabs.filter { it.id in selectedTabIds }
                            if (toClose.isNotEmpty()) {
                                toClose.forEach { tabManager.closeTab(it) }
                                showUndoToastWithMessage(
                                    if (toClose.size == 1) getString(R.string.tab_closed_toast, toClose.first().title.ifBlank { "Tab" })
                                    else getString(R.string.tabs_closed_toast, toClose.size)
                                )
                                isSelectionMode = false
                                selectedTabIds.clear()
                                refreshTabsList()
                            }
                        }
                    )
                },
                containerColor = MaterialTheme.colorScheme.background
            ) { innerPadding ->
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                ) {
                    // Full-width "Search your tabs" pill bar (switches cleanly to the drop hint pill when merging)
                    if (!isSelectionMode) {
                        val activeMergeTargetHeader = dragState.mergeTargetKey
                        if (activeMergeTargetHeader != null) {
                            val hintText = if (isGroupGridKey(activeMergeTargetHeader)) {
                                "Drop to add to group"
                            } else {
                                "Drop to create tab group"
                            }
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 14.dp, end = 14.dp, top = 4.dp, bottom = 0.dp)
                                    .height(48.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Surface(
                                    shape = RoundedCornerShape(50),
                                    color = MaterialTheme.colorScheme.primary,
                                    shadowElevation = 4.dp,
                                    modifier = Modifier.testTag("drag_merge_hint_pill")
                                ) {
                                    Text(
                                        text = hintText,
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.onPrimary,
                                        modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp)
                                    )
                                }
                            }
                        } else {
                            TabSwitcherSearchBar(
                                query = tabSearchQuery,
                                onQueryChange = { tabSearchQuery = it },
                                placeholderText = if (isViewingGroupsOnly) "Search your tab groups" else "Search your tabs"
                            )
                        }
                    }

                    val isIncognitoLocked = isViewingIncognito && prefs.isBiometricIncognitoEnabled && !tabManager.isIncognitoUnlocked
                    val normalizedQuery = tabSearchQuery.trim().lowercase()
                    val visibleGroups = remember(currentGroups, currentTabs, isIncognitoLocked) {
                        if (isIncognitoLocked) {
                            emptyList()
                        } else {
                            currentGroups.filter { group -> currentTabs.any { it.groupId == group.id } }
                        }
                    }

                    val validGroupIds = visibleGroups.map { it.id }.toSet()
                    val tabMap = remember(currentTabs) { currentTabs.associateBy { it.id } }
                    // One mixed list like Brave: a group sits where its first tab sits.
                    val gridKeys = remember(currentTabs, validGroupIds, isViewingGroupsOnly, normalizedQuery, groupMap) {
                        if (isViewingGroupsOnly) {
                            visibleGroups
                                .filter { group ->
                                    if (normalizedQuery.isEmpty()) true
                                    else group.title.lowercase().contains(normalizedQuery) ||
                                        currentTabs.any { t ->
                                            t.groupId == group.id && (
                                                t.title.lowercase().contains(normalizedQuery) ||
                                                    t.url.lowercase().contains(normalizedQuery)
                                                )
                                        }
                                }
                                .map { groupGridKey(it.id) }
                        } else {
                            val seenGroups = HashSet<String>()
                            val keys = ArrayList<String>()
                            for (tab in currentTabs) {
                                val gid = tab.groupId
                                if (gid != null && gid in validGroupIds) {
                                    if (seenGroups.add(gid)) {
                                        val group = groupMap[gid]
                                        val matchesGroup = normalizedQuery.isEmpty() ||
                                            (group?.title?.lowercase()?.contains(normalizedQuery) == true) ||
                                            currentTabs.any { t ->
                                                t.groupId == gid && (
                                                    t.title.lowercase().contains(normalizedQuery) ||
                                                        t.url.lowercase().contains(normalizedQuery)
                                                    )
                                            }
                                        if (matchesGroup) keys.add(groupGridKey(gid))
                                    }
                                } else {
                                    val matchesTab = normalizedQuery.isEmpty() ||
                                        tab.title.lowercase().contains(normalizedQuery) ||
                                        tab.url.lowercase().contains(normalizedQuery)
                                    if (matchesTab) keys.add(tab.id)
                                }
                            }
                            keys as List<String>
                        }
                    }

                    val hasVisibleContent = gridKeys.isNotEmpty()
                    val dragEnabled = !isIncognitoLocked && !isViewingGroupsOnly && !isSelectionMode && normalizedQuery.isEmpty()

                    dragState.sourceKeys = gridKeys
                    dragState.onLongPress = { key ->
                        if (!isDismissing && !isSelectionMode) {
                            val areaW = dragState.lastAreaSize.width
                            menuAnchorOnRight = areaW > 0 && dragState.lastPressPosition.x > areaW * 0.55f
                            if (isGroupGridKey(key)) {
                                groupMap[groupIdFromGridKey(key)]?.let { selectedGroupForOptions = it }
                            } else {
                                tabMap[key as String]?.let { tab ->
                                    val locked = tab.isIncognito && prefs.isBiometricIncognitoEnabled && !tabManager.isIncognitoUnlocked
                                    if (!locked) selectedTabForMenu = tab
                                }
                            }
                        }
                    }
                    dragState.onMerge = { dragged, target ->
                        if (!isDismissing) {
                            val draggedId = dragged as String
                            if (isGroupGridKey(target)) {
                                val targetGroupId = groupIdFromGridKey(target)
                                tabManager.addTabToGroupAtEnd(draggedId, targetGroupId)
                                val count = tabManager.getGroupTabCount(targetGroupId)
                                showUndoToastWithMessage("$count tabs grouped") {
                                    tabManager.removeTabFromGroupKeepPlace(draggedId)
                                }
                            } else {
                                val created = tabManager.mergeTabsIntoNewGroup(draggedId, target as String)
                                if (created != null) {
                                    pendingMergedGroupId = created.id
                                    editingGroup = created
                                    initialTabForNewGroup = null
                                    preselectedTabIdsForNewGroup = emptyList()
                                    showGroupEditDialog = true
                                }
                            }
                            refreshTabsList()
                        }
                    }
                    dragState.onCommitOrder = { keys ->
                        val flat = ArrayList<String>()
                        keys.forEach { k ->
                            if (isGroupGridKey(k)) {
                                val gid = groupIdFromGridKey(k)
                                currentTabs.filter { it.groupId == gid }.forEach { flat.add(it.id) }
                            } else {
                                flat.add(k as String)
                            }
                        }
                        tabManager.applyTabOrder(flat, isViewingIncognito)
                    }

                    if (!hasVisibleContent) {
                        EmptyTabsView(
                            isViewingIncognito = isViewingIncognito,
                            isViewingGroupsOnly = isViewingGroupsOnly,
                            searchQuery = tabSearchQuery,
                            archivedCount = if (isViewingIncognito) 0 else archivedTabs.size,
                            onOpenArchived = { showArchivedSheet = true },
                            onClearSearch = { tabSearchQuery = "" },
                            onCreateGroupClick = {
                                editingGroup = null
                                initialTabForNewGroup = null
                                preselectedTabIdsForNewGroup = emptyList()
                                showGroupEditDialog = true
                            }
                        )
                    } else {
                        val displayKeys = if (dragEnabled && dragState.useLocalOrder) dragState.order.toList() else gridKeys
                        val ringColor = MaterialTheme.colorScheme.primary
                        val cardCornerPx = with(LocalDensity.current) { 20.dp.toPx() }
                        // open where the user is: the current tab (or its group), else the newest one at the end
                        LaunchedEffect(isViewingIncognito, isViewingGroupsOnly) {
                            if (!isViewingGroupsOnly && tabSearchQuery.isBlank() && displayKeys.isNotEmpty()) {
                                val current = activeTab?.let { a -> currentTabs.firstOrNull { it.id == a.id } }
                                val gid = current?.groupId
                                val key = if (gid != null && gid in validGroupIds) groupGridKey(gid) else current?.id
                                val at = displayKeys.indexOfFirst { it == key }.takeIf { it >= 0 } ?: displayKeys.lastIndex
                                gridState.scrollToItem(at)
                            }
                        }
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f)
                        ) {
                        LazyVerticalGrid(
                            columns = GridCells.Fixed(spanCount),
                            state = gridState,
                            contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 14.dp, bottom = 16.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                            modifier = Modifier
                                .fillMaxSize()
                                .then(if (dragEnabled) Modifier.tabGridDrag(dragState) else Modifier)
                        ) {
                            items(displayKeys, key = { it }) { key ->
                                val itemModifier = Modifier
                                    .then(if (dragEnabled && dragState.draggingKey == key) Modifier else Modifier.animateItem())
                                    .then(if (dragEnabled) Modifier.tabDragVisual(key, dragState, ringColor, cardCornerPx) else Modifier)

                                if (isGroupGridKey(key)) {
                                    val groupId = groupIdFromGridKey(key)
                                    val group = groupMap[groupId]
                                    if (group != null) {
                                        val groupTabs = remember(currentTabs, groupId) {
                                            currentTabs.filter { it.groupId == groupId }
                                        }
                                        val isGroupActive = remember(groupTabs, activeTab?.id) {
                                            groupTabs.any { it.id == activeTab?.id }
                                        }
                                        TabGroupCard(
                                            modifier = itemModifier,
                                            longClickEnabled = !dragEnabled && !isSelectionMode,
                                            group = group,
                                            groupTabs = groupTabs,
                                            isGroupActive = isGroupActive,
                                            snapshotRevision = rev,
                                            onGroupClick = {
                                                if (!isSelectionMode) {
                                                    openedGroupId = group.id
                                                }
                                            },
                                            onGroupColorClick = {
                                                if (!isSelectionMode) {
                                                    groupForColorPicker = group
                                                }
                                            },
                                            onGroupOptionsClick = {
                                                if (!isSelectionMode) {
                                                    selectedGroupForOptions = group
                                                }
                                            },
                                            onCloseGroup = {
                                                if (isDismissing || isSelectionMode) return@TabGroupCard
                                                val closedCount = tabManager.closeTabGroup(group.id, closeTabs = true)
                                                if (closedCount > 0) {
                                                    val batch = tabManager.peekLastClosedBatch(isViewingIncognito)
                                                    if (batch != null) {
                                                        showUndoToastForBatch(batch)
                                                    }
                                                }
                                                refreshTabsList()
                                            }
                                        )
                                    }
                                } else {
                                    val tab = tabMap[key as String]
                                    if (tab != null) {
                                        val isLocked = tab.isIncognito && prefs.isBiometricIncognitoEnabled && !tabManager.isIncognitoUnlocked
                                        val isActive = tab.id == activeTab?.id
                                        val isSelectedInBatch = isSelectionMode && tab.id in selectedTabIds
                                        val snapshot = remember(tab.id, isLocked, rev) {
                                            if (isLocked) null else tabManager.getSnapshot(tab.id)
                                        }

                                        TabCard(
                                            modifier = itemModifier,
                                            longClickEnabled = !dragEnabled && !isSelectionMode,
                                            tab = tab,
                                            group = null,
                                            isActive = isActive,
                                            isLocked = isLocked,
                                            isSelectionMode = isSelectionMode,
                                            isSelected = isSelectedInBatch,
                                            snapshot = snapshot,
                                            onTabClick = {
                                                if (isDismissing) return@TabCard
                                                if (isSelectionMode) {
                                                    if (tab.id in selectedTabIds) {
                                                        selectedTabIds.remove(tab.id)
                                                    } else {
                                                        selectedTabIds.add(tab.id)
                                                    }
                                                    return@TabCard
                                                }
                                                if (isLocked) {
                                                    promptBiometricAuth {
                                                        isDismissing = true
                                                        tabManager.selectTab(tab)
                                                        onTabSelected(tab)
                                                        dismissAllowingStateLoss()
                                                    }
                                                } else {
                                                    isDismissing = true
                                                    tabManager.selectTab(tab)
                                                    onTabSelected(tab)
                                                    dismissAllowingStateLoss()
                                                }
                                            },
                                            onTabLongClick = {
                                                if (!isDismissing && !isLocked) {
                                                    menuAnchorOnRight = false
                                                    selectedTabForMenu = tab
                                                }
                                            },
                                            onCloseClick = {
                                                if (isDismissing || isSelectionMode) return@TabCard
                                                tabManager.closeTab(tab)
                                                showUndoToastForTab(tab)
                                            }
                                        )
                                    }
                                }
                            }
                        }
                        }
                    }
                }
            }
            }

            // Full-screen Tab Group Preview Overlay (2nd image: header with back + color dot + title + 3-dot, grid of group tabs, bottom-center + FAB)
            if (openedGroup != null) {
                val groupTabs = remember(currentTabs, openedGroup.id) {
                    currentTabs.filter { it.groupId == openedGroup.id }
                }
                TabGroupPreviewOverlay(
                    group = openedGroup,
                    groupTabs = groupTabs,
                    activeTabId = activeTab?.id,
                    spanCount = spanCount,
                    snapshotRevision = rev,
                    onBack = {
                        if (isDirectGroupPreviewOnly) {
                            if (!isDismissing) {
                                isDismissing = true
                                dismissAllowingStateLoss()
                            }
                        } else {
                            openedGroupId = null
                        }
                    },
                    onEditGroupClick = {
                        editingGroup = openedGroup
                        initialTabForNewGroup = null
                        showGroupEditDialog = true
                    },
                    onChangeColorClick = {
                        groupForColorPicker = openedGroup
                    },
                    onGroupOptionsClick = {
                        selectedGroupForOptions = openedGroup
                    },
                    onTabClick = { tab ->
                        if (!isDismissing) {
                            isDismissing = true
                            tabManager.selectTab(tab)
                            onTabSelected(tab)
                            dismissAllowingStateLoss()
                        }
                    },
                    onTabLongClick = { tab ->
                        if (!isDismissing) {
                            selectedTabForMenu = tab
                        }
                    },
                    onCloseTabClick = { tab ->
                        if (!isDismissing) {
                            val wasLastInGroup = groupTabs.size <= 1
                            tabManager.closeTab(tab)
                            showUndoToastForTab(tab)
                            if (wasLastInGroup) {
                                if (isDirectGroupPreviewOnly) {
                                    isDismissing = true
                                    dismissAllowingStateLoss()
                                } else {
                                    openedGroupId = null
                                }
                            }
                        }
                    },
                    onAddTabInGroup = {
                        if (!isDismissing) {
                            isDismissing = true
                            val newTab = tabManager.createNewTab(
                                isIncognito = isViewingIncognito,
                                groupId = openedGroup.id
                            )
                            tabManager.selectTab(newTab)
                            onTabSelected(newTab)
                            dismissAllowingStateLoss()
                        }
                    },
                    onReorderTabs = { orderedIds ->
                        tabManager.applyGroupTabOrder(openedGroup.id, orderedIds)
                        refreshTabsList()
                    },
                    onDragTabOut = { tab ->
                        tabManager.removeTabFromGroupKeepPlace(tab.id)
                        refreshTabsList()
                    }
                )
            }

                // Floating Undo Toast (Positioned above the bottom bar / + button so it never overlaps controls)
                AnimatedVisibility(
                    visible = undoMessage != null,
                    enter = slideInVertically(initialOffsetY = { it }) + fadeIn(tween(220)),
                    exit = slideOutVertically(targetOffsetY = { it }) + fadeOut(tween(180)),
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .navigationBarsPadding()
                        .padding(
                            bottom = if (openedGroup != null) 96.dp else 80.dp,
                            start = 16.dp,
                            end = 16.dp
                        )
                        .widthIn(max = 600.dp)
                        .fillMaxWidth()
                ) {
                    undoMessage?.let { msg ->
                        Surface(
                            shape = RoundedCornerShape(18.dp),
                            color = colorResource(R.color.tab_card_header_bg),
                            border = BorderStroke(1.dp, colorResource(R.color.tab_card_stroke)),
                            shadowElevation = 8.dp,
                            tonalElevation = 0.dp,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 16.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = msg,
                                    style = MaterialTheme.typography.bodyMedium.copy(
                                        fontSize = 14.5.sp,
                                        fontWeight = FontWeight.Medium
                                    ),
                                    color = colorResource(R.color.tab_text_primary),
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )

                                Spacer(modifier = Modifier.width(8.dp))

                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(10.dp))
                                        .clickable {
                                            val custom = customUndoAction
                                            if (custom != null) {
                                                custom()
                                                refreshTabsList()
                                                dismissUndoToast(animate = true)
                                                return@clickable
                                            }
                                            val restoredBatch = tabManager.undoCloseTab()
                                            if (restoredBatch != null && restoredBatch.states.isNotEmpty()) {
                                                refreshTabsList()
                                                val nextBatch = tabManager.peekLastClosedBatch(isViewingIncognitoState.value)
                                                if (nextBatch != null) {
                                                    showUndoToastForBatch(nextBatch)
                                                } else {
                                                    dismissUndoToast(animate = true)
                                                }
                                            } else {
                                                dismissUndoToast(animate = true)
                                            }
                                        }
                                        .padding(horizontal = 12.dp, vertical = 8.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = stringResource(R.string.undo),
                                        color = MaterialTheme.colorScheme.primary,
                                        style = MaterialTheme.typography.labelLarge.copy(
                                            fontSize = 15.sp,
                                            fontWeight = FontWeight.Bold
                                        )
                                    )
                                }
                            }
                        }
                    }
                }

                // Floating Rounded Tab Long-Press Context Menu (matches reference screenshot 3)
                selectedTabForMenu?.let { tab ->
                    val currentGroup = tab.groupId?.let { groupMap[it] }
                    val canBookmarkOrShare = tab.url.isNotBlank() && !tab.url.equals("about:blank", ignoreCase = true)
                    var isBookmarked by remember(tab.id, tab.url) { mutableStateOf(false) }

                    LaunchedEffect(tab.id, tab.url) {
                        if (canBookmarkOrShare) {
                            isBookmarked = withContext(Dispatchers.IO) {
                                AppDatabase.getInstance(context.applicationContext)
                                    .bookmarkDao()
                                    .isBookmarked(tab.url)
                            }
                        }
                    }

                    TabFloatingContextMenu(
                        anchorOnRight = menuAnchorOnRight,
                        isDarkTheme = isDarkTheme,
                        currentGroup = currentGroup,
                        isIncognito = tab.isIncognito,
                        canBookmarkOrShare = canBookmarkOrShare,
                        isBookmarked = isBookmarked,
                        onAddOrChangeGroup = {
                            val t = tab
                            selectedTabForMenu = null
                            selectedTabForMoveGroup = t
                        },
                        onRemoveFromGroup = {
                            val t = tab
                            selectedTabForMenu = null
                            tabManager.assignTabToGroup(t.id, null)
                            refreshTabsList()
                        },
                        onToggleBookmark = {
                            val t = tab
                            val currentlyBookmarked = isBookmarked
                            selectedTabForMenu = null
                            dragScope.launch(Dispatchers.IO) {
                                val dao = AppDatabase.getInstance(context.applicationContext).bookmarkDao()
                                if (currentlyBookmarked) {
                                    dao.deleteByUrl(t.url)
                                } else {
                                    dao.insertBookmark(
                                        BookmarkItem(
                                            url = t.url,
                                            title = t.title.ifBlank { t.url }
                                        )
                                    )
                                }
                                withContext(Dispatchers.Main) {
                                    Toast.makeText(
                                        context,
                                        if (currentlyBookmarked) R.string.bookmark_removed else R.string.bookmark_added,
                                        Toast.LENGTH_SHORT
                                    ).show()
                                }
                            }
                        },
                        onShare = {
                            val url = tab.url
                            selectedTabForMenu = null
                            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_TEXT, url)
                            }
                            context.startActivity(Intent.createChooser(shareIntent, context.getString(R.string.share)))
                        },
                        onCopyLink = {
                            val url = tab.url
                            selectedTabForMenu = null
                            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            clipboard.setPrimaryClip(ClipData.newPlainText("URL", url))
                            Toast.makeText(context, R.string.url_copied, Toast.LENGTH_SHORT).show()
                        },
                        onDuplicateTab = {
                            val t = tab
                            selectedTabForMenu = null
                            tabManager.duplicateTab(t)
                            refreshTabsList()
                        },
                        onArchiveTab = {
                            val t = tab
                            selectedTabForMenu = null
                            tabManager.archiveTab(t)
                            Toast.makeText(
                                context,
                                context.getString(R.string.tab_archived_toast, t.title.ifBlank { "Tab" }),
                                Toast.LENGTH_SHORT
                            ).show()
                            refreshTabsList()
                        },
                        onSelectTab = {
                            val t = tab
                            selectedTabForMenu = null
                            isViewingGroupsOnly = false
                            isSelectionMode = true
                            selectedTabIds.clear()
                            selectedTabIds.add(t.id)
                        },
                        onCloseTab = {
                            val t = tab
                            selectedTabForMenu = null
                            tabManager.closeTab(t)
                            showUndoToastForTab(t)
                        },
                        onDismiss = { selectedTabForMenu = null }
                    )
                }

                // Move Tab to Group Picker Sheet
                selectedTabForMoveGroup?.let { targetTab ->
                    MoveTabToGroupBottomSheet(
                        tab = targetTab,
                        groups = currentGroups,
                        onSelectGroup = { group ->
                            tabManager.assignTabToGroup(targetTab.id, group?.id)
                            selectedTabForMoveGroup = null
                            refreshTabsList()
                        },
                        onCreateNewGroupWithTab = {
                            val t = targetTab
                            selectedTabForMoveGroup = null
                            editingGroup = null
                            initialTabForNewGroup = t
                            showGroupEditDialog = true
                        },
                        onDismiss = { selectedTabForMoveGroup = null }
                    )
                }

                // Group Options Bottom Sheet (Edit Group Name, Add Existing Tabs, Ungroup, Close Group)
                selectedGroupForOptions?.let { group ->
                    val availableToAddCount = currentTabs.count { it.groupId != group.id }
                    TabGroupOptionsBottomSheet(
                        group = group,
                        tabCount = currentTabs.count { it.groupId == group.id },
                        hasAvailableTabsToAdd = availableToAddCount > 0,
                        onAddExistingTabsToGroup = {
                            val g = group
                            selectedGroupForOptions = null
                            groupForAddingTabs = g
                        },
                        onEditGroupName = {
                            val g = group
                            selectedGroupForOptions = null
                            editingGroup = g
                            initialTabForNewGroup = null
                            showGroupEditDialog = true
                        },
                        onChangeColor = {
                            val g = group
                            selectedGroupForOptions = null
                            groupForColorPicker = g
                        },
                        onUngroup = {
                            val g = group
                            selectedGroupForOptions = null
                            if (openedGroupId == g.id) {
                                openedGroupId = null
                            }
                            tabManager.ungroupAllInGroup(g.id)
                            refreshTabsList()
                        },
                        onCloseGroup = {
                            val g = group
                            selectedGroupForOptions = null
                            if (openedGroupId == g.id) {
                                openedGroupId = null
                            }
                            val closedCount = tabManager.closeTabGroup(g.id, closeTabs = true)
                            if (closedCount > 0) {
                                val batch = tabManager.peekLastClosedBatch(isViewingIncognito)
                                if (batch != null) {
                                    showUndoToastForBatch(batch)
                                }
                            }
                            refreshTabsList()
                        },
                        onDismiss = { selectedGroupForOptions = null }
                    )
                }

                // Instant Group Color Picker Dialog (opened by tapping the color dot beside group name)
                groupForColorPicker?.let { targetGroup ->
                    GroupColorPickerDialog(
                        group = targetGroup,
                        onSelectColor = { newColorHex ->
                            tabManager.updateTabGroup(targetGroup.id, targetGroup.title, newColorHex)
                            groupForColorPicker = null
                            refreshTabsList()
                        },
                        onDismiss = { groupForColorPicker = null }
                    )
                }

                // Add Existing Tabs to Group Dialog
                groupForAddingTabs?.let { targetGroup ->
                    val candidateTabs = remember(currentTabs, targetGroup.id) {
                        currentTabs.filter { it.groupId != targetGroup.id }
                    }
                    AddTabsToGroupDialog(
                        group = targetGroup,
                        candidateTabs = candidateTabs,
                        onConfirm = { selectedTabIds ->
                            selectedTabIds.forEach { tabId ->
                                tabManager.assignTabToGroup(tabId, targetGroup.id)
                            }
                            groupForAddingTabs = null
                            refreshTabsList()
                        },
                        onDismiss = { groupForAddingTabs = null }
                    )
                }

                // Create / Edit Tab Group Dialog
                if (showGroupEditDialog) {
                    CreateOrEditTabGroupDialog(
                        existingGroup = editingGroup,
                        isNewlyMergedGroup = pendingMergedGroupId != null,
                        normalTabs = currentTabs,
                        initialTabForNewGroup = initialTabForNewGroup,
                        preselectedTabIds = preselectedTabIdsForNewGroup,
                        onConfirm = { title, colorHex, selectedTabIds ->
                            val existing = editingGroup
                            if (existing != null) {
                                tabManager.updateTabGroup(existing.id, title, colorHex)
                            } else {
                                val createdGroup = tabManager.createTabGroup(
                                    title = title,
                                    colorHex = colorHex,
                                    initialTabIds = selectedTabIds,
                                    isIncognito = isViewingIncognito
                                )
                                if (selectedTabIds.isEmpty()) {
                                    tabManager.createNewTab(
                                        isIncognito = isViewingIncognito,
                                        groupId = createdGroup.id
                                    )
                                }
                            }
                            showGroupEditDialog = false
                            editingGroup = null
                            initialTabForNewGroup = null
                            preselectedTabIdsForNewGroup = emptyList()
                            announceMergedGroup(pendingMergedGroupId)
                            pendingMergedGroupId = null
                            refreshTabsList()
                        },
                        onDismiss = {
                            showGroupEditDialog = false
                            editingGroup = null
                            initialTabForNewGroup = null
                            preselectedTabIdsForNewGroup = emptyList()
                            announceMergedGroup(pendingMergedGroupId)
                            pendingMergedGroupId = null
                        }
                    )
                }

                // Archived Tabs Bottom Sheet
                if (showArchivedSheet) {
                    ArchivedTabsBottomSheet(
                        archivedTabs = archivedTabs,
                        autoArchiveLabel = prefs.getTabAutoArchiveDisplayLabel(),
                        onRestoreTab = { tab, openNow ->
                            val restored = tabManager.unarchiveTab(tab, makeActive = openNow)
                            if (openNow && !isDismissing) {
                                showArchivedSheet = false
                                isDismissing = true
                                onTabSelected(restored)
                                dismissAllowingStateLoss()
                            } else {
                                Toast.makeText(
                                    context,
                                    context.getString(R.string.tab_restored_toast, restored.title.ifBlank { "Tab" }),
                                    Toast.LENGTH_SHORT
                                ).show()
                                refreshTabsList()
                            }
                        },
                        onRestoreAll = {
                            tabManager.unarchiveAllTabs()
                            showArchivedSheet = false
                            refreshTabsList()
                        },
                        onDeleteArchivedTab = { tab ->
                            tabManager.closeTab(tab)
                            showUndoToastForTab(tab)
                        },
                        onClearAllArchived = {
                            val count = archivedTabs.size
                            tabManager.closeAllArchivedTabs(canUndo = true)
                            showArchivedSheet = false
                            if (count > 0) {
                                val batch = tabManager.peekLastClosedBatch(false)
                                if (batch != null) showUndoToastForBatch(batch)
                            }
                        },
                        onConfigureAutoArchive = {
                            autoArchiveHoursState = prefs.tabAutoArchiveHours
                            showAutoArchiveConfigSheet = true
                        },
                        onDismiss = { showArchivedSheet = false }
                    )
                }

                // Auto-Archive Threshold Configuration Sheet
                if (showAutoArchiveConfigSheet) {
                    AutoArchiveConfigBottomSheet(
                        selectedHours = autoArchiveHoursState,
                        onSelectHours = { hours ->
                            autoArchiveHoursState = hours
                            prefs.tabAutoArchiveHours = hours
                            val newlyArchived = tabManager.autoArchiveIdleTabs()
                            showAutoArchiveConfigSheet = false
                            if (newlyArchived > 0) {
                                Toast.makeText(
                                    context,
                                    context.getString(R.string.tabs_archived_toast, newlyArchived),
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                            refreshTabsList()
                        },
                        onDismiss = { showAutoArchiveConfigSheet = false }
                    )
                }
        }
    }

    /**
     * Grid card representing a Tab Group with a 2x2 thumbnail preview of its member tabs
     * (matching the 1st reference image).
     */
    @OptIn(ExperimentalFoundationApi::class)
    @Composable
    private fun TabGroupCard(
        group: TabGroupItem,
        groupTabs: List<TabItem>,
        isGroupActive: Boolean,
        snapshotRevision: Int,
        onGroupClick: () -> Unit,
        onGroupColorClick: () -> Unit = {},
        onGroupOptionsClick: () -> Unit,
        onCloseGroup: () -> Unit,
        modifier: Modifier = Modifier,
        longClickEnabled: Boolean = true
    ) {
        val isDark = MaterialTheme.colorScheme.background.luminance() < 0.5f
        val groupColor = parseHexColor(group.colorHex, Color(0xFF8AB4F8))
        val containerBgColor = if (isDark) {
            lerp(Color(0xFF1A1A1E), groupColor, 0.52f)
        } else {
            lerp(Color.White, groupColor, 0.28f)
        }
        val titleColor = if (containerBgColor.luminance() > 0.45f) Color(0xFF14171F) else Color.White
        val outlineColor = if (isGroupActive) groupColor else groupColor.copy(alpha = if (isDark) 0.55f else 0.35f)
        val emptySlotColor = if (isDark) {
            lerp(Color(0xFF121215), groupColor, 0.28f)
        } else {
            lerp(Color.White, groupColor, 0.14f)
        }

        val coroutineScope = rememberCoroutineScope()
        var dragOffsetX by remember(group.id) { mutableFloatStateOf(0f) }
        var cardAlpha by remember(group.id) { mutableFloatStateOf(1f) }
        var cardWidthPx by remember(group.id) { mutableFloatStateOf(0f) }
        var isDismissingGroup by remember(group.id) { mutableStateOf(false) }
        var settleJob by remember(group.id) { mutableStateOf<Job?>(null) }

        val draggableState = rememberDraggableState { delta ->
            settleJob?.cancel()
            dragOffsetX += delta
            val width = if (cardWidthPx > 0f) cardWidthPx else 300f
            cardAlpha = (1f - (abs(dragOffsetX) / width).coerceIn(0f, 0.7f))
        }

        Box(
            modifier = modifier
                .fillMaxWidth()
                .height(238.dp)
                .onSizeChanged { size ->
                    cardWidthPx = size.width.toFloat()
                }
                .graphicsLayer {
                    translationX = dragOffsetX
                    alpha = cardAlpha
                }
                .draggable(
                    state = draggableState,
                    orientation = Orientation.Horizontal,
                    enabled = !isDismissingGroup,
                    onDragStarted = {
                        settleJob?.cancel()
                    },
                    onDragStopped = { velocity ->
                        if (isDismissingGroup) return@draggable
                        val width = if (cardWidthPx > 0f) cardWidthPx else 300f
                        val dismissThreshold = width * 0.35f
                        val flingThreshold = 800f

                        val shouldDismiss = (abs(dragOffsetX) > dismissThreshold) ||
                                (abs(velocity) > flingThreshold && abs(dragOffsetX) > 20f)

                        if (shouldDismiss) {
                            isDismissingGroup = true
                            val targetOffset = if (velocity > flingThreshold) {
                                width * 1.25f
                            } else if (velocity < -flingThreshold) {
                                -width * 1.25f
                            } else if (dragOffsetX > 0) {
                                width * 1.25f
                            } else {
                                -width * 1.25f
                            }

                            settleJob = coroutineScope.launch {
                                launch {
                                    animate(
                                        initialValue = cardAlpha,
                                        targetValue = 0f,
                                        animationSpec = tween(durationMillis = 180, easing = LinearEasing)
                                    ) { value, _ -> cardAlpha = value }
                                }
                                animate(
                                    initialValue = dragOffsetX,
                                    targetValue = targetOffset,
                                    initialVelocity = velocity,
                                    animationSpec = tween(durationMillis = 180, easing = FastOutLinearInEasing)
                                ) { value, _ -> dragOffsetX = value }
                                onCloseGroup()
                            }
                        } else {
                            settleJob = coroutineScope.launch {
                                launch {
                                    animate(
                                        initialValue = cardAlpha,
                                        targetValue = 1f,
                                        animationSpec = spring(stiffness = Spring.StiffnessMediumLow)
                                    ) { value, _ -> cardAlpha = value }
                                }
                                animate(
                                    initialValue = dragOffsetX,
                                    targetValue = 0f,
                                    initialVelocity = velocity,
                                    animationSpec = spring(
                                        dampingRatio = Spring.DampingRatioMediumBouncy,
                                        stiffness = Spring.StiffnessMediumLow
                                    )
                                ) { value, _ -> dragOffsetX = value }
                            }
                        }
                    }
                )
        ) {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = containerBgColor,
                border = BorderStroke(
                    width = if (isGroupActive) 2.dp else 1.dp,
                    color = outlineColor
                ),
                shadowElevation = if (isGroupActive) 4.dp else 0.dp,
                tonalElevation = 0.dp,
                modifier = Modifier
                    .fillMaxSize()
                    .clip(RoundedCornerShape(20.dp))
                    .combinedClickable(
                        onClick = {
                            if (!isDismissingGroup) onGroupClick()
                        },
                        onLongClick = if (longClickEnabled) {
                            { if (!isDismissingGroup) onGroupOptionsClick() }
                        } else null
                    )
            ) {
                Column(modifier = Modifier.fillMaxSize()) {
                    // Group Header Row (Color Dot + Title with smooth edge fade + 3-dot Menu)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(42.dp)
                            .padding(start = 12.dp, end = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(18.dp)
                                .clip(CircleShape)
                                .background(groupColor)
                                .border(1.5.dp, titleColor.copy(alpha = 0.85f), CircleShape)
                                .clickable {
                                    if (!isDismissingGroup) onGroupColorClick()
                                }
                        )

                        Spacer(modifier = Modifier.width(8.dp))

                        Box(
                            modifier = Modifier.weight(1f),
                            contentAlignment = Alignment.CenterStart
                        ) {
                            Text(
                                text = group.title,
                                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp),
                                fontWeight = FontWeight.Medium,
                                color = titleColor,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Clip
                            )
                            Box(
                                modifier = Modifier
                                    .align(Alignment.CenterEnd)
                                    .width(18.dp)
                                    .height(22.dp)
                                    .background(
                                        Brush.horizontalGradient(
                                            colors = listOf(Color.Transparent, containerBgColor)
                                        )
                                    )
                            )
                        }

                        IconButton(
                            onClick = {
                                if (!isDismissingGroup) onGroupOptionsClick()
                            },
                            modifier = Modifier.size(34.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.MoreVert,
                                contentDescription = "Group options",
                                tint = titleColor,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }

                    // 2x2 Mini Thumbnail Preview Grid (inset with smooth 14dp rounded tiles)
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .padding(start = 6.dp, end = 6.dp, bottom = 6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        for (row in 0..1) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .weight(1f),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                for (col in 0..1) {
                                    val slotIndex = row * 2 + col
                                    val slotTab = groupTabs.getOrNull(slotIndex)
                                    val extraCount = if (slotIndex == 3 && groupTabs.size > 4) {
                                        groupTabs.size - 3
                                    } else {
                                        0
                                    }

                                    Box(
                                        modifier = Modifier
                                            .weight(1f)
                                            .fillMaxHeight()
                                            .clip(RoundedCornerShape(14.dp))
                                            .background(
                                                if (slotTab != null) MaterialTheme.colorScheme.surface
                                                else emptySlotColor
                                            ),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        if (slotTab != null) {
                                            val miniSnapshot = remember(slotTab.id, snapshotRevision) {
                                                tabManager.getSnapshot(slotTab.id)
                                            }
                                            if (miniSnapshot != null) {
                                                Image(
                                                    bitmap = miniSnapshot.asImageBitmap(),
                                                    contentDescription = null,
                                                    contentScale = ContentScale.Crop,
                                                    alignment = Alignment.TopCenter,
                                                    modifier = Modifier.fillMaxSize()
                                                )
                                            } else {
                                                val miniFavicon = rememberFavicon(slotTab.url)
                                                if (miniFavicon != null) {
                                                    Image(
                                                        bitmap = miniFavicon,
                                                        contentDescription = null,
                                                        modifier = Modifier
                                                            .size(22.dp)
                                                            .clip(CircleShape)
                                                    )
                                                } else {
                                                    Icon(
                                                        painter = painterResource(R.drawable.ic_app_emblem),
                                                        contentDescription = null,
                                                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.3f),
                                                        modifier = Modifier.size(22.dp)
                                                    )
                                                }
                                            }

                                            if (extraCount > 0) {
                                                Box(
                                                    modifier = Modifier
                                                        .fillMaxSize()
                                                        .background(Color.Black.copy(alpha = 0.55f)),
                                                    contentAlignment = Alignment.Center
                                                ) {
                                                    Text(
                                                        text = "+$extraCount",
                                                        style = MaterialTheme.typography.titleSmall,
                                                        fontWeight = FontWeight.Bold,
                                                        color = Color.White
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * Full-screen overlay showing all tabs inside a selected Tab Group with a bottom-center '+' FAB
     * to create a new tab directly in that group (matching the 2nd reference image).
     */
    @Composable
    private fun TabGroupPreviewOverlay(
        group: TabGroupItem,
        groupTabs: List<TabItem>,
        activeTabId: String?,
        spanCount: Int,
        snapshotRevision: Int,
        onBack: () -> Unit,
        onEditGroupClick: () -> Unit,
        onChangeColorClick: () -> Unit = {},
        onGroupOptionsClick: () -> Unit,
        onTabClick: (TabItem) -> Unit,
        onTabLongClick: (TabItem) -> Unit,
        onCloseTabClick: (TabItem) -> Unit,
        onAddTabInGroup: () -> Unit,
        onReorderTabs: (List<String>) -> Unit,
        onDragTabOut: (TabItem) -> Unit
    ) {
        BackHandler(onBack = onBack)

        // Drag to reorder inside the group; drag outside the grid and release to remove from the group
        val previewGridState = rememberLazyGridState()
        val previewDragScope = rememberCoroutineScope()
        val previewHaptic = LocalHapticFeedback.current
        val previewDensity = LocalDensity.current
        val dragState = remember(previewGridState) {
            TabGridDragState(
                gridState = previewGridState,
                scope = previewDragScope,
                edgeScrollZonePx = with(previewDensity) { 72.dp.toPx() },
                maxScrollStepPx = with(previewDensity) { 18.dp.toPx() },
                movedThresholdPx = with(previewDensity) { 10.dp.toPx() },
                outsideSlackPx = with(previewDensity) { 24.dp.toPx() },
                allowDropOutside = true,
                canMerge = { _, _ -> false },
                performHaptic = { previewHaptic.performHapticFeedback(HapticFeedbackType.LongPress) },
                contentPaddingStartPx = with(previewDensity) { 14.dp.toPx() },
                mergeStickyMarginPx = with(previewDensity) { 8.dp.toPx() }
            )
        }
        LaunchedEffect(dragState.holdLocalOrder) {
            if (dragState.holdLocalOrder) {
                delay(500)
                dragState.releaseLocalOrder()
            }
        }
        dragState.sourceKeys = groupTabs.map { it.id }
        dragState.onLongPress = { key -> groupTabs.firstOrNull { it.id == key }?.let(onTabLongClick) }
        dragState.onCommitOrder = { keys -> onReorderTabs(keys.map { it as String }) }
        dragState.onDropOutside = { key -> groupTabs.firstOrNull { it.id == key }?.let(onDragTabOut) }

        val groupColor = parseHexColor(group.colorHex, Color(0xFF8AB4F8))
        val isDark = isSystemInDarkTheme()
        val containerColor = if (isDark) Color(0xFF212124) else MaterialTheme.colorScheme.surface
        val fabBgColor = if (isDark) Color(0xFF171717) else MaterialTheme.colorScheme.surfaceVariant

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.55f))
                .clickable(
                    interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
                    indication = null,
                    onClick = onBack
                )
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(horizontal = 6.dp, vertical = 14.dp)
        ) {
            Surface(
                shape = RoundedCornerShape(28.dp),
                color = containerColor,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.22f)),
                shadowElevation = 16.dp,
                tonalElevation = 0.dp,
                modifier = Modifier
                    .fillMaxSize()
                    .clip(RoundedCornerShape(28.dp))
                    .clickable(
                        interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
                        indication = null,
                        onClick = {}
                    )
            ) {
                Box(modifier = Modifier.fillMaxSize()) {
                    Column(modifier = Modifier.fillMaxSize()) {
                        // Top Header Bar: Back Arrow | Centered Color Circle + Group Title | 3-dot Menu
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 8.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            IconButton(
                                onClick = onBack,
                                modifier = Modifier.size(44.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                    contentDescription = stringResource(R.string.back),
                                    tint = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.size(24.dp)
                                )
                            }

                            Row(
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(horizontal = 8.dp, vertical = 6.dp),
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                // Tapping the color dot opens the color picker
                                Box(
                                    modifier = Modifier
                                        .size(22.dp)
                                        .clip(CircleShape)
                                        .background(groupColor)
                                        .clickable(onClick = onChangeColorClick)
                                )

                                Spacer(modifier = Modifier.width(10.dp))

                                // Tapping the group title opens the Edit Group Name dialog
                                Text(
                                    text = group.title,
                                    style = MaterialTheme.typography.titleLarge.copy(fontSize = 20.sp),
                                    fontWeight = FontWeight.Medium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable(onClick = onEditGroupClick)
                                        .padding(horizontal = 4.dp, vertical = 2.dp)
                                )
                            }

                            IconButton(
                                onClick = onGroupOptionsClick,
                                modifier = Modifier.size(44.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.MoreVert,
                                    contentDescription = "Group options",
                                    tint = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.size(24.dp)
                                )
                            }
                        }

                        if (groupTabs.isEmpty()) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .weight(1f),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "No tabs in this group. Tap + below to add one.",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        } else {
                            val previewKeys = if (dragState.useLocalOrder) dragState.order.toList() else groupTabs.map { it.id }
                            val previewTabById = groupTabs.associateBy { it.id }
                            val previewCornerPx = with(LocalDensity.current) { 18.dp.toPx() }
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .weight(1f)
                            ) {
                                LazyVerticalGrid(
                                    columns = GridCells.Fixed(spanCount),
                                    state = previewGridState,
                                    contentPadding = PaddingValues(
                                        start = 14.dp,
                                        end = 14.dp,
                                        top = 14.dp,
                                        bottom = 92.dp
                                    ),
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(12.dp),
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .tabGridDrag(dragState)
                                ) {
                                    items(previewKeys, key = { it }) { key ->
                                        val tab = previewTabById[key as String]
                                        if (tab != null) {
                                            val itemModifier = Modifier
                                                .then(if (dragState.draggingKey == key) Modifier else Modifier.animateItem())
                                                .tabDragVisual(key, dragState, groupColor, previewCornerPx)
                                            val isActive = tab.id == activeTabId
                                            val snapshot = remember(tab.id, snapshotRevision) {
                                                tabManager.getSnapshot(tab.id)
                                            }
                                            TabCard(
                                                modifier = itemModifier,
                                                longClickEnabled = false,
                                                tab = tab,
                                                group = null,
                                                isActive = isActive,
                                                isLocked = false,
                                                snapshot = snapshot,
                                                onTabClick = { onTabClick(tab) },
                                                onTabLongClick = {},
                                                onCloseClick = { onCloseTabClick(tab) }
                                            )
                                        }
                                    }
                                }
                                if (dragState.isOutside) {
                                    Surface(
                                        shape = RoundedCornerShape(50),
                                        color = MaterialTheme.colorScheme.inverseSurface,
                                        modifier = Modifier
                                            .align(Alignment.TopCenter)
                                            .padding(top = 8.dp)
                                    ) {
                                        Text(
                                            text = "Release to remove from group",
                                            style = MaterialTheme.typography.labelLarge,
                                            color = MaterialTheme.colorScheme.inverseOnSurface,
                                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // Bottom-Center Circular '+' Button to create a new tab inside this group
                    Surface(
                        shape = CircleShape,
                        color = fabBgColor,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f)),
                        shadowElevation = 8.dp,
                        tonalElevation = 0.dp,
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 18.dp)
                            .size(56.dp)
                            .clip(CircleShape)
                            .clickable(onClick = onAddTabInGroup)
                    ) {
                        Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_add),
                                contentDescription = "New tab in group",
                                tint = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.size(24.dp)
                            )
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun TabSwitcherTopBar(
        normalCount: Int,
        incognitoCount: Int,
        groupCount: Int,
        isViewingIncognito: Boolean,
        isViewingGroupsOnly: Boolean,
        isSelectionMode: Boolean,
        selectedCount: Int,
        allSelected: Boolean,
        onSelectNormalTabs: () -> Unit,
        onSelectGroupsOnly: () -> Unit,
        onSelectIncognito: () -> Unit,
        onClearBrowsingDataClick: () -> Unit,
        onExitSelectionMode: () -> Unit,
        onToggleSelectAll: () -> Unit
    ) {
        val isDark = MaterialTheme.colorScheme.background.luminance() < 0.5f

        if (isSelectionMode) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 8.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = onExitSelectionMode,
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("selection_mode_close_button")
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Exit selection",
                        tint = MaterialTheme.colorScheme.onSurface
                    )
                }
                Text(
                    text = "$selectedCount selected",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = 8.dp)
                )
                TextButton(
                    onClick = onToggleSelectAll,
                    modifier = Modifier.testTag("selection_mode_toggle_all_button")
                ) {
                    Text(
                        text = if (allSelected) "Deselect all" else "Select all",
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
            return
        }

        val pillTrackColor = if (isDark) Color(0xFF212125) else Color(0xFFE3E6EC)
        val pillSelectedColor = if (isDark) Color(0xFF393940) else Color.White

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 12.dp, vertical = 8.dp)
        ) {
            // Centered Segmented Pill Switcher (Tabs count | Tab Groups 2x2 | Incognito)
            Row(
                modifier = Modifier
                    .align(Alignment.Center)
                    .height(48.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(pillTrackColor)
                    .padding(4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                // 1. Normal Tabs Counter Segment
                val normalSelected = !isViewingIncognito && !isViewingGroupsOnly
                val normalContent = if (normalSelected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
                Box(
                    modifier = Modifier
                        .size(width = 48.dp, height = 40.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(if (normalSelected) pillSelectedColor else Color.Transparent)
                        .testTag("tab_switcher_normal_segment")
                        .clickable(onClick = onSelectNormalTabs),
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        modifier = Modifier
                            .size(22.dp)
                            .border(1.8.dp, normalContent, RoundedCornerShape(6.dp)),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = if (normalCount > 99) "99+" else normalCount.toString(),
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                            fontWeight = FontWeight.Bold,
                            color = normalContent
                        )
                    }
                }

                // 2. Tab Groups 2x2 Grid Segment
                val groupsSelected = isViewingGroupsOnly && !isViewingIncognito
                val groupsContent = if (groupsSelected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
                Box(
                    modifier = Modifier
                        .size(width = 48.dp, height = 40.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(if (groupsSelected) pillSelectedColor else Color.Transparent)
                        .testTag("tab_switcher_groups_segment")
                        .clickable(onClick = onSelectGroupsOnly),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Outlined.GridView,
                        contentDescription = if (groupCount > 0) "Tab groups ($groupCount)" else "Tab groups",
                        tint = groupsContent,
                        modifier = Modifier.size(23.dp)
                    )
                }

                // 3. Incognito Tabs Segment
                val incognitoSelected = isViewingIncognito
                val incognitoContent = if (incognitoSelected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
                Box(
                    modifier = Modifier
                        .size(width = 48.dp, height = 40.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(if (incognitoSelected) pillSelectedColor else Color.Transparent)
                        .testTag("tab_switcher_incognito_segment")
                        .clickable(onClick = onSelectIncognito),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_incognito),
                        contentDescription = stringResource(R.string.incognito_mode),
                        tint = incognitoContent,
                        modifier = Modifier.size(21.dp)
                    )
                    if (incognitoCount > 0 && !incognitoSelected) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(top = 6.dp, end = 8.dp)
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.primary)
                        )
                    }
                }
            }

            // Top-Right Shred / Clear Browsing Data Button (matching reference screenshots)
            IconButton(
                onClick = onClearBrowsingDataClick,
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .size(48.dp)
                    .testTag("tab_switcher_shred_data_button")
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_shred_data),
                    contentDescription = stringResource(R.string.delete_browsing_data),
                    tint = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.size(25.dp)
                )
            }
        }
    }

    @Composable
    private fun TabSwitcherSearchBar(
        query: String,
        onQueryChange: (String) -> Unit,
        placeholderText: String
    ) {
        val isDark = MaterialTheme.colorScheme.background.luminance() < 0.5f
        val barColor = if (isDark) Color(0xFF2B2B2F) else Color(0xFFE4E7ED)

        Surface(
            shape = RoundedCornerShape(28.dp),
            color = barColor,
            tonalElevation = 0.dp,
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, end = 14.dp, top = 4.dp, bottom = 0.dp)
                .height(48.dp)
                .testTag("tab_switcher_search_bar")
        ) {
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 18.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier.weight(1f),
                    contentAlignment = Alignment.CenterStart
                ) {
                    if (query.isEmpty()) {
                        Text(
                            text = placeholderText,
                            style = MaterialTheme.typography.bodyLarge.copy(fontSize = 17.sp),
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    BasicTextField(
                        value = query,
                        onValueChange = onQueryChange,
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodyLarge.copy(
                            fontSize = 17.sp,
                            color = MaterialTheme.colorScheme.onSurface
                        ),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("tab_switcher_search_input")
                    )
                }

                if (query.isNotEmpty()) {
                    IconButton(
                        onClick = { onQueryChange("") },
                        modifier = Modifier
                            .size(36.dp)
                            .testTag("tab_switcher_search_clear")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Clear search",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            }
        }
    }

    @Composable
    private fun TabFloatingContextMenu(
        anchorOnRight: Boolean,
        isDarkTheme: Boolean,
        currentGroup: TabGroupItem?,
        isIncognito: Boolean,
        canBookmarkOrShare: Boolean,
        isBookmarked: Boolean,
        onAddOrChangeGroup: () -> Unit,
        onRemoveFromGroup: () -> Unit,
        onToggleBookmark: () -> Unit,
        onShare: () -> Unit,
        onCopyLink: () -> Unit,
        onDuplicateTab: () -> Unit,
        onArchiveTab: () -> Unit,
        onSelectTab: () -> Unit,
        onCloseTab: () -> Unit,
        onDismiss: () -> Unit
    ) {
        val menuBg = if (isDarkTheme) Color(0xFF2C2C30) else MaterialTheme.colorScheme.surface
        val contentColor = MaterialTheme.colorScheme.onSurface

        Dialog(
            onDismissRequest = onDismiss,
            properties = DialogProperties(
                dismissOnBackPress = true,
                dismissOnClickOutside = true,
                usePlatformDefaultWidth = false
            )
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.25f))
                    .clickable(
                        interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
                        indication = null,
                        onClick = onDismiss
                    )
                    .padding(horizontal = 24.dp, vertical = 48.dp)
            ) {
                Surface(
                    shape = RoundedCornerShape(22.dp),
                    color = menuBg,
                    tonalElevation = 0.dp,
                    shadowElevation = 16.dp,
                    border = BorderStroke(
                        1.dp,
                        MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (isDarkTheme) 0.18f else 0.35f)
                    ),
                    modifier = Modifier
                        .align(if (anchorOnRight) Alignment.CenterEnd else Alignment.CenterStart)
                        .width(256.dp)
                        .clickable(
                            interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
                            indication = null,
                            onClick = {}
                        )
                        .testTag("tab_floating_context_menu")
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 8.dp)
                    ) {
                        FloatingMenuRow(
                            icon = Icons.Outlined.DashboardCustomize,
                            label = if (currentGroup != null) "Change tab group" else "Add tab to group",
                            tint = contentColor,
                            tag = "tab_menu_add_to_group",
                            onClick = onAddOrChangeGroup
                        )

                        if (currentGroup != null) {
                            FloatingMenuRow(
                                icon = Icons.Outlined.FolderOff,
                                label = stringResource(R.string.remove_from_group),
                                tint = contentColor,
                                tag = "tab_menu_remove_from_group",
                                onClick = onRemoveFromGroup
                            )
                        }

                        if (canBookmarkOrShare) {
                            FloatingMenuRow(
                                icon = if (isBookmarked) Icons.Filled.Bookmark else Icons.Outlined.BookmarkBorder,
                                label = if (isBookmarked) "Remove bookmark" else "Add to bookmarks",
                                tint = contentColor,
                                tag = "tab_menu_bookmark",
                                onClick = onToggleBookmark
                            )

                            FloatingMenuRow(
                                icon = Icons.Outlined.Share,
                                label = stringResource(R.string.share),
                                tint = contentColor,
                                tag = "tab_menu_share",
                                onClick = onShare
                            )

                            FloatingMenuRow(
                                icon = Icons.Outlined.ContentCopy,
                                label = stringResource(R.string.copy_link),
                                tint = contentColor,
                                tag = "tab_menu_copy_link",
                                onClick = onCopyLink
                            )
                        }

                        FloatingMenuRow(
                            icon = Icons.Outlined.LibraryAdd,
                            label = stringResource(R.string.duplicate_tab),
                            tint = contentColor,
                            tag = "tab_menu_duplicate",
                            onClick = onDuplicateTab
                        )

                        if (!isIncognito && canBookmarkOrShare) {
                            FloatingMenuRow(
                                icon = Icons.Outlined.Archive,
                                label = stringResource(R.string.archive_tab),
                                tint = contentColor,
                                tag = "tab_menu_archive",
                                onClick = onArchiveTab
                            )
                        }

                        FloatingMenuRow(
                            icon = Icons.Outlined.Edit,
                            label = "Select tab",
                            tint = contentColor,
                            tag = "tab_menu_select_tab",
                            onClick = onSelectTab
                        )

                        FloatingMenuRow(
                            icon = Icons.Default.Close,
                            label = stringResource(R.string.close_tab),
                            tint = contentColor,
                            tag = "tab_menu_close_tab",
                            onClick = onCloseTab
                        )
                    }
                }
            }
        }
    }

    @Composable
    private fun FloatingMenuRow(
        icon: androidx.compose.ui.graphics.vector.ImageVector,
        label: String,
        tint: Color,
        tag: String,
        onClick: () -> Unit
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(50.dp)
                .testTag(tag)
                .clickable(onClick = onClick)
                .padding(horizontal = 20.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(22.dp)
            )
            Spacer(modifier = Modifier.width(18.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.bodyLarge.copy(fontSize = 16.sp),
                fontWeight = FontWeight.Normal,
                color = tint,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }

    @OptIn(ExperimentalFoundationApi::class)
    @Composable
    private fun TabCard(
        tab: TabItem,
        group: TabGroupItem? = null,
        isActive: Boolean,
        isLocked: Boolean,
        snapshot: Bitmap?,
        onTabClick: () -> Unit,
        onTabLongClick: () -> Unit,
        onCloseClick: () -> Unit,
        modifier: Modifier = Modifier,
        longClickEnabled: Boolean = true,
        isSelectionMode: Boolean = false,
        isSelected: Boolean = false
    ) {
        val isDark = MaterialTheme.colorScheme.background.luminance() < 0.5f
        val accentColor = MaterialTheme.colorScheme.primary
        val groupColor = group?.let { parseHexColor(it.colorHex, accentColor) }
        val activeContainerColor = lerp(Color.White, accentColor, if (isDark) 0.34f else 0.24f)
        val inactiveContainerColor = if (isDark) Color(0xFF2B2B2F) else Color(0xFFE6E9EF)
        val cardContainerColor = if (isActive && !isSelectionMode) activeContainerColor else inactiveContainerColor
        val titleColor = if (isActive && !isSelectionMode) Color(0xFF14171F) else MaterialTheme.colorScheme.onSurface
        val closeColor = if (isActive && !isSelectionMode) Color(0xFF1E222B) else MaterialTheme.colorScheme.onSurfaceVariant
        val cardBorder = when {
            isSelected -> BorderStroke(2.5.dp, accentColor)
            groupColor != null && !isActive -> BorderStroke(1.5.dp, groupColor.copy(alpha = 0.7f))
            else -> null
        }

        val context = LocalContext.current
        val faviconBitmap = if (!isLocked && !tab.isIncognito) rememberFavicon(tab.url) else null
        val domain = remember(tab.url) {
            if (tab.url.isBlank()) ""
            else try {
                Uri.parse(tab.url).host ?: tab.url
            } catch (_: Exception) {
                tab.url
            }
        }

        val coroutineScope = rememberCoroutineScope()
        var dragOffsetX by remember(tab.id) { mutableFloatStateOf(0f) }
        var cardAlpha by remember(tab.id) { mutableFloatStateOf(1f) }
        var cardWidthPx by remember(tab.id) { mutableFloatStateOf(0f) }
        var isDismissingTab by remember(tab.id) { mutableStateOf(false) }
        var settleJob by remember(tab.id) { mutableStateOf<Job?>(null) }

        val draggableState = rememberDraggableState { delta ->
            settleJob?.cancel()
            dragOffsetX += delta
            val width = if (cardWidthPx > 0f) cardWidthPx else 300f
            cardAlpha = (1f - (abs(dragOffsetX) / width).coerceIn(0f, 0.7f))
        }

        Box(
            modifier = modifier
                .fillMaxWidth()
                .height(238.dp)
                .onSizeChanged { size ->
                    cardWidthPx = size.width.toFloat()
                }
                .graphicsLayer {
                    translationX = dragOffsetX
                    alpha = cardAlpha
                }
                .draggable(
                    state = draggableState,
                    orientation = Orientation.Horizontal,
                    enabled = !isDismissingTab && !isSelectionMode,
                    onDragStarted = {
                        settleJob?.cancel()
                    },
                    onDragStopped = { velocity ->
                        if (isDismissingTab) return@draggable
                        val width = if (cardWidthPx > 0f) cardWidthPx else 300f
                        val dismissThreshold = width * 0.35f
                        val flingThreshold = 800f

                        val shouldDismiss = (abs(dragOffsetX) > dismissThreshold) ||
                                (abs(velocity) > flingThreshold && abs(dragOffsetX) > 20f)

                        if (shouldDismiss) {
                            isDismissingTab = true
                            val targetOffset = if (velocity > flingThreshold) {
                                width * 1.25f
                            } else if (velocity < -flingThreshold) {
                                -width * 1.25f
                            } else if (dragOffsetX > 0) {
                                width * 1.25f
                            } else {
                                -width * 1.25f
                            }

                            settleJob = coroutineScope.launch {
                                launch {
                                    animate(
                                        initialValue = cardAlpha,
                                        targetValue = 0f,
                                        animationSpec = tween(
                                            durationMillis = 180,
                                            easing = LinearEasing
                                        )
                                    ) { value, _ ->
                                        cardAlpha = value
                                    }
                                }
                                animate(
                                    initialValue = dragOffsetX,
                                    targetValue = targetOffset,
                                    initialVelocity = velocity,
                                    animationSpec = tween(
                                        durationMillis = 180,
                                        easing = FastOutLinearInEasing
                                    )
                                ) { value, _ ->
                                    dragOffsetX = value
                                }
                                onCloseClick()
                            }
                        } else {
                            settleJob = coroutineScope.launch {
                                launch {
                                    animate(
                                        initialValue = cardAlpha,
                                        targetValue = 1f,
                                        animationSpec = spring(
                                            stiffness = Spring.StiffnessMediumLow
                                        )
                                    ) { value, _ ->
                                        cardAlpha = value
                                    }
                                }
                                animate(
                                    initialValue = dragOffsetX,
                                    targetValue = 0f,
                                    initialVelocity = velocity,
                                    animationSpec = spring(
                                        dampingRatio = Spring.DampingRatioMediumBouncy,
                                        stiffness = Spring.StiffnessMediumLow
                                    )
                                ) { value, _ ->
                                    dragOffsetX = value
                                }
                            }
                        }
                    }
                )
        ) {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = cardContainerColor,
                border = cardBorder,
                shadowElevation = if (isActive) 3.dp else 0.dp,
                tonalElevation = 0.dp,
                modifier = Modifier
                    .fillMaxSize()
                    .clip(RoundedCornerShape(20.dp))
                    .combinedClickable(
                        onClick = {
                            if (!isDismissingTab) onTabClick()
                        },
                        onLongClick = if (longClickEnabled) {
                            { if (!isDismissingTab) onTabLongClick() }
                        } else null
                    )
            ) {
                Column(modifier = Modifier.fillMaxSize()) {
                    // Tab Header (44dp height, favicon + smoothly fading single-line title + close/check)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(44.dp)
                            .padding(start = 12.dp, end = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (groupColor != null && !isActive) {
                            Box(
                                modifier = Modifier
                                    .padding(end = 6.dp)
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(groupColor)
                            )
                        }

                        if (isLocked) {
                            Icon(
                                imageVector = Icons.Default.Lock,
                                contentDescription = null,
                                tint = closeColor,
                                modifier = Modifier.size(18.dp)
                            )
                        } else if (tab.isIncognito) {
                            Icon(
                                painter = painterResource(R.drawable.ic_incognito),
                                contentDescription = null,
                                tint = closeColor,
                                modifier = Modifier.size(18.dp)
                            )
                        } else if (faviconBitmap != null) {
                            Image(
                                bitmap = faviconBitmap,
                                contentDescription = null,
                                contentScale = ContentScale.Fit,
                                modifier = Modifier
                                    .size(20.dp)
                                    .clip(CircleShape)
                            )
                        } else {
                            val isLocal = remember(tab.url) {
                                LocalFileLoader.isLocalFile(context, tab.url) ||
                                LocalFileLoader.isPreviewUrl(tab.url)
                            }
                            Icon(
                                painter = painterResource(if (isLocal) R.drawable.ic_file else R.drawable.ic_web),
                                contentDescription = null,
                                tint = closeColor,
                                modifier = Modifier.size(18.dp)
                            )
                        }

                        Spacer(modifier = Modifier.width(8.dp))

                        // Title with Chromium/Brave horizontal fade-out edge
                        Box(
                            modifier = Modifier.weight(1f),
                            contentAlignment = Alignment.CenterStart
                        ) {
                            Text(
                                text = if (isLocked) "Protected Tab" else tab.title.ifBlank { stringResource(R.string.new_tab) },
                                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp),
                                fontWeight = FontWeight.Medium,
                                color = titleColor,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Clip
                            )
                            Box(
                                modifier = Modifier
                                    .align(Alignment.CenterEnd)
                                    .width(20.dp)
                                    .height(22.dp)
                                    .background(
                                        Brush.horizontalGradient(
                                            colors = listOf(Color.Transparent, cardContainerColor)
                                        )
                                    )
                            )
                        }

                        if (isSelectionMode) {
                            Box(
                                modifier = Modifier.size(34.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = if (isSelected) Icons.Filled.CheckCircle else Icons.Outlined.RadioButtonUnchecked,
                                    contentDescription = if (isSelected) "Selected" else "Not selected",
                                    tint = if (isSelected) accentColor else closeColor,
                                    modifier = Modifier.size(22.dp)
                                )
                            }
                        } else {
                            IconButton(
                                onClick = {
                                    if (!isDismissingTab) {
                                        isDismissingTab = true
                                        onCloseClick()
                                    }
                                },
                                modifier = Modifier.size(34.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = stringResource(R.string.close_tab),
                                    tint = closeColor,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }

                    // Inset Rounded Web Preview Thumbnail (4dp frame around 16dp rounded screenshot)
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .padding(start = 4.dp, end = 4.dp, bottom = 4.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .background(MaterialTheme.colorScheme.surface),
                        contentAlignment = Alignment.Center
                    ) {
                        if (isLocked) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Lock,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                                    modifier = Modifier.size(32.dp)
                                )
                                Spacer(modifier = Modifier.height(6.dp))
                                Text(
                                    text = "Locked",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
                                )
                            }
                        } else if (snapshot != null) {
                            Image(
                                bitmap = snapshot.asImageBitmap(),
                                contentDescription = null,
                                contentScale = ContentScale.Crop,
                                alignment = Alignment.TopCenter,
                                modifier = Modifier.fillMaxSize()
                            )
                        } else {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center,
                                modifier = Modifier.padding(horizontal = 12.dp)
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_app_emblem),
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.25f),
                                    modifier = Modifier.size(44.dp)
                                )
                                if (domain.isNotBlank()) {
                                    Spacer(modifier = Modifier.height(8.dp))
                                    Text(
                                        text = domain,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun EmptyTabsView(
        isViewingIncognito: Boolean,
        isViewingGroupsOnly: Boolean = false,
        searchQuery: String = "",
        archivedCount: Int = 0,
        onOpenArchived: () -> Unit = {},
        onClearSearch: () -> Unit = {},
        onCreateGroupClick: () -> Unit = {}
    ) {
        val isSearching = searchQuery.isNotBlank()
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            if (isSearching) {
                Icon(
                    imageVector = Icons.Default.Search,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
                    modifier = Modifier.size(56.dp)
                )
            } else if (isViewingGroupsOnly) {
                Icon(
                    imageVector = Icons.Outlined.GridView,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
                    modifier = Modifier.size(56.dp)
                )
            } else {
                Icon(
                    painter = painterResource(
                        if (isViewingIncognito) R.drawable.ic_incognito else R.drawable.ic_app_emblem
                    ),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f),
                    modifier = Modifier.size(64.dp)
                )
            }

            Spacer(modifier = Modifier.height(16.dp))

            Text(
                text = when {
                    isSearching -> "No matching tabs"
                    isViewingGroupsOnly -> "No tab groups yet"
                    isViewingIncognito -> stringResource(R.string.incognito_tabs)
                    else -> "No tabs open"
                },
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface
            )

            Spacer(modifier = Modifier.height(4.dp))

            Text(
                text = when {
                    isSearching -> "Try a different title or website address"
                    isViewingGroupsOnly -> "Drag one tab onto another or tap + to create a group"
                    isViewingIncognito -> stringResource(R.string.incognito_privacy_desc)
                    else -> "Tap + to open a new tab"
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            if (isSearching) {
                Spacer(modifier = Modifier.height(16.dp))
                OutlinedButton(onClick = onClearSearch) {
                    Text("Clear search")
                }
            } else if (isViewingGroupsOnly) {
                Spacer(modifier = Modifier.height(18.dp))
                Button(
                    onClick = onCreateGroupClick,
                    shape = RoundedCornerShape(16.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Add,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Create tab group")
                }
            } else if (!isViewingIncognito && archivedCount > 0) {
                Spacer(modifier = Modifier.height(18.dp))
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)),
                    tonalElevation = 0.dp,
                    modifier = Modifier
                        .clip(RoundedCornerShape(16.dp))
                        .clickable(onClick = onOpenArchived)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Archive,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = "View $archivedCount archived tab${if (archivedCount == 1) "" else "s"}",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }
        }
    }

    @Composable
    private fun TabSwitcherBottomBar(
        hasTabs: Boolean,
        archivedCount: Int,
        isViewingIncognito: Boolean,
        isViewingGroupsOnly: Boolean,
        isSelectionMode: Boolean,
        selectedCount: Int,
        overflowMenuExpanded: Boolean,
        onOverflowClick: () -> Unit,
        onDismissOverflow: () -> Unit,
        onNewTabClick: () -> Unit,
        onNewNormalTabMenuClick: () -> Unit,
        onNewIncognitoTabMenuClick: () -> Unit,
        onNewTabGroupClick: () -> Unit,
        onSelectTabsClick: () -> Unit,
        onArchivedTabsClick: () -> Unit,
        onCloseAllTabsClick: () -> Unit,
        onClearBrowsingDataClick: () -> Unit,
        onGroupSelectedTabs: () -> Unit,
        onCloseSelectedTabs: () -> Unit
    ) {
        val isDark = MaterialTheme.colorScheme.background.luminance() < 0.5f
        val fabContainerColor = lerp(Color.White, MaterialTheme.colorScheme.primary, if (isDark) 0.34f else 0.24f)
        val fabContentColor = Color(0xFF14171F)

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.background)
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .height(58.dp)
        ) {
            if (isSelectionMode) {
                Row(
                    modifier = Modifier.fillMaxSize(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Button(
                        onClick = onGroupSelectedTabs,
                        enabled = selectedCount > 0,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("selection_group_tabs_button")
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.DashboardCustomize,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Group ($selectedCount)", fontWeight = FontWeight.SemiBold)
                    }
                    OutlinedButton(
                        onClick = onCloseSelectedTabs,
                        enabled = selectedCount > 0,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("selection_close_tabs_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Close", fontWeight = FontWeight.SemiBold)
                    }
                }
            } else {
                // Center Rounded-Square '+' FAB (matches reference screenshots)
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = fabContainerColor,
                    shadowElevation = 3.dp,
                    tonalElevation = 0.dp,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .size(54.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .testTag("tab_switcher_new_tab_fab")
                        .clickable(onClick = onNewTabClick)
                ) {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.Add,
                            contentDescription = if (isViewingGroupsOnly) stringResource(R.string.new_tab_group) else stringResource(R.string.new_tab),
                            tint = fabContentColor,
                            modifier = Modifier.size(26.dp)
                        )
                    }
                }

                // Bottom-Right 3-dot Overflow Menu (matches reference screenshots)
                Box(modifier = Modifier.align(Alignment.CenterEnd)) {
                    IconButton(
                        onClick = onOverflowClick,
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("tab_switcher_overflow_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.MoreVert,
                            contentDescription = "More options",
                            tint = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(24.dp)
                        )
                    }

                    DropdownMenu(
                        expanded = overflowMenuExpanded,
                        onDismissRequest = onDismissOverflow,
                        modifier = Modifier.width(236.dp),
                        shape = RoundedCornerShape(18.dp),
                        containerColor = if (isDark) Color(0xFF2C2C30) else MaterialTheme.colorScheme.surface,
                        tonalElevation = 0.dp,
                        shadowElevation = 14.dp,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
                    ) {
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = stringResource(R.string.new_tab),
                                    style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp),
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Default.Add,
                                    contentDescription = null,
                                    modifier = Modifier.size(20.dp),
                                    tint = MaterialTheme.colorScheme.onSurface
                                )
                            },
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 0.dp),
                            modifier = Modifier.height(46.dp),
                            onClick = onNewNormalTabMenuClick
                        )

                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = stringResource(R.string.new_incognito_tab),
                                    style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp),
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            },
                            leadingIcon = {
                                Icon(
                                    painter = painterResource(R.drawable.ic_incognito),
                                    contentDescription = null,
                                    modifier = Modifier.size(20.dp),
                                    tint = MaterialTheme.colorScheme.onSurface
                                )
                            },
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 0.dp),
                            modifier = Modifier.height(46.dp),
                            onClick = onNewIncognitoTabMenuClick
                        )

                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = stringResource(R.string.new_tab_group),
                                    style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp),
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Outlined.DashboardCustomize,
                                    contentDescription = null,
                                    modifier = Modifier.size(20.dp),
                                    tint = MaterialTheme.colorScheme.onSurface
                                )
                            },
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 0.dp),
                            modifier = Modifier.height(46.dp),
                            onClick = onNewTabGroupClick
                        )

                        if (hasTabs) {
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = "Select tabs",
                                        style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp),
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                },
                                leadingIcon = {
                                    Icon(
                                        imageVector = Icons.Outlined.Edit,
                                        contentDescription = null,
                                        modifier = Modifier.size(20.dp),
                                        tint = MaterialTheme.colorScheme.onSurface
                                    )
                                },
                                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 0.dp),
                                modifier = Modifier.height(46.dp),
                                onClick = onSelectTabsClick
                            )
                        }

                        if (!isViewingIncognito) {
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = if (archivedCount > 0) "Archived Tabs ($archivedCount)" else stringResource(R.string.archived_tabs),
                                        style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp),
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                },
                                leadingIcon = {
                                    Icon(
                                        imageVector = Icons.Outlined.Archive,
                                        contentDescription = null,
                                        modifier = Modifier.size(20.dp),
                                        tint = MaterialTheme.colorScheme.onSurface
                                    )
                                },
                                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 0.dp),
                                modifier = Modifier.height(46.dp),
                                onClick = onArchivedTabsClick
                            )
                        }

                        HorizontalDivider(
                            modifier = Modifier.padding(vertical = 4.dp),
                            thickness = 1.dp,
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
                        )

                        val closeAllColor = if (hasTabs) {
                            MaterialTheme.colorScheme.onSurface
                        } else {
                            MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                        }
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = if (isViewingIncognito) {
                                        stringResource(R.string.close_all_incognito_tabs)
                                    } else {
                                        stringResource(R.string.close_all_tabs)
                                    },
                                    style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp),
                                    color = closeAllColor
                                )
                            },
                            leadingIcon = {
                                Icon(
                                    painter = painterResource(R.drawable.ic_tab_close),
                                    contentDescription = null,
                                    modifier = Modifier.size(20.dp),
                                    tint = closeAllColor
                                )
                            },
                            enabled = hasTabs,
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 0.dp),
                            modifier = Modifier.height(46.dp),
                            onClick = onCloseAllTabsClick
                        )

                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = stringResource(R.string.delete_browsing_data),
                                    style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp),
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            },
                            leadingIcon = {
                                Icon(
                                    painter = painterResource(R.drawable.ic_shred_data),
                                    contentDescription = null,
                                    modifier = Modifier.size(20.dp),
                                    tint = MaterialTheme.colorScheme.onSurface
                                )
                            },
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 0.dp),
                            modifier = Modifier.height(46.dp),
                            onClick = onClearBrowsingDataClick
                        )
                    }
                }
            }
        }
    }

    @Composable
    private fun CreateOrEditTabGroupDialog(
        existingGroup: TabGroupItem?,
        isNewlyMergedGroup: Boolean = false,
        normalTabs: List<TabItem> = emptyList(),
        initialTabForNewGroup: TabItem? = null,
        preselectedTabIds: List<String> = emptyList(),
        onConfirm: (title: String, colorHex: String, selectedTabIds: List<String>) -> Unit,
        onDismiss: () -> Unit
    ) {
        var titleInput by remember(existingGroup, isNewlyMergedGroup) {
            mutableStateOf(
                if (isNewlyMergedGroup) "" else (existingGroup?.title ?: "")
            )
        }
        var selectedColorHex by remember(existingGroup) {
            mutableStateOf(existingGroup?.colorHex ?: TabGroupItem.COLOR_BLUE)
        }
        val selectableTabs = remember(existingGroup, normalTabs) {
            if (existingGroup != null) emptyList() else normalTabs
        }
        val selectedTabIds = remember(existingGroup, initialTabForNewGroup, preselectedTabIds, selectableTabs) {
            val initialIds = when {
                existingGroup != null -> emptyList()
                preselectedTabIds.isNotEmpty() -> preselectedTabIds
                initialTabForNewGroup != null -> listOf(initialTabForNewGroup.id)
                else -> selectableTabs.filter { it.groupId == null }.map { it.id }
            }
            mutableStateListOf<String>().apply { addAll(initialIds) }
        }
        val selectedColor = parseHexColor(selectedColorHex, MaterialTheme.colorScheme.primary)
        val dialogTitle = when {
            existingGroup == null || isNewlyMergedGroup -> stringResource(R.string.new_tab_group)
            else -> "Edit tab group"
        }
        val confirmLabel = when {
            existingGroup == null -> "Create"
            else -> stringResource(R.string.save)
        }

        AppAlertDialog(
            title = dialogTitle,
            confirmButtonText = confirmLabel,
            onConfirm = {
                onConfirm(titleInput.trim().ifBlank { "Tab Group" }, selectedColorHex, selectedTabIds.toList())
            },
            onDismissRequest = onDismiss,
            text = {
                Column(modifier = Modifier.fillMaxWidth()) {
                    OutlinedTextField(
                        value = titleInput,
                        onValueChange = { titleInput = it },
                        placeholder = { Text("Tab Group") },
                        singleLine = true,
                        leadingIcon = {
                            Box(
                                modifier = Modifier
                                    .size(18.dp)
                                    .clip(CircleShape)
                                    .background(selectedColor)
                                    .border(
                                        1.dp,
                                        MaterialTheme.colorScheme.onSurface.copy(alpha = 0.25f),
                                        CircleShape
                                    )
                            )
                        },
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("tab_group_name_input")
                    )

                    Spacer(modifier = Modifier.height(16.dp))

                    Text(
                        text = "GROUP COLOR",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = 8.dp)
                    )

                    GroupColorSwatchGrid(
                        selectedColorHex = selectedColorHex,
                        onSelectColor = { selectedColorHex = it }
                    )

                    if (existingGroup == null && selectableTabs.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(16.dp))

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "TABS IN GROUP (${selectedTabIds.size})",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            val allSelected = selectedTabIds.size == selectableTabs.size
                            Text(
                                text = if (allSelected) "Clear all" else "Select all",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .clickable {
                                        if (allSelected) {
                                            selectedTabIds.clear()
                                        } else {
                                            selectedTabIds.clear()
                                            selectedTabIds.addAll(selectableTabs.map { it.id })
                                        }
                                    }
                                    .padding(horizontal = 4.dp, vertical = 2.dp)
                            )
                        }

                        Spacer(modifier = Modifier.height(6.dp))

                        val scrollState = rememberScrollState()
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 190.dp)
                                .verticalScroll(scrollState),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            selectableTabs.forEach { tab ->
                                val isChecked = tab.id in selectedTabIds
                                val favicon = rememberFavicon(tab.url)
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = if (isChecked) {
                                        MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
                                    } else {
                                        MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
                                    },
                                    border = BorderStroke(
                                        1.dp,
                                        if (isChecked) MaterialTheme.colorScheme.primary
                                        else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
                                    ),
                                    tonalElevation = 0.dp,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(12.dp))
                                        .clickable {
                                            if (isChecked) selectedTabIds.remove(tab.id)
                                            else selectedTabIds.add(tab.id)
                                        }
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 10.dp, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        if (favicon != null) {
                                            Image(
                                                bitmap = favicon,
                                                contentDescription = null,
                                                modifier = Modifier
                                                    .size(18.dp)
                                                    .clip(CircleShape)
                                            )
                                        } else {
                                            Icon(
                                                painter = painterResource(R.drawable.ic_web),
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.size(18.dp)
                                            )
                                        }

                                        Spacer(modifier = Modifier.width(10.dp))

                                        Text(
                                            text = tab.title.ifBlank { tab.url.ifBlank { stringResource(R.string.new_tab) } },
                                            style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp),
                                            fontWeight = if (isChecked) FontWeight.SemiBold else FontWeight.Normal,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f)
                                        )

                                        Spacer(modifier = Modifier.width(8.dp))

                                        Checkbox(
                                            checked = isChecked,
                                            onCheckedChange = null,
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        )
    }

    @Composable
    private fun AddTabsToGroupDialog(
        group: TabGroupItem,
        candidateTabs: List<TabItem>,
        onConfirm: (selectedTabIds: List<String>) -> Unit,
        onDismiss: () -> Unit
    ) {
        val selectedTabIds = remember(candidateTabs) {
            mutableStateListOf<String>()
        }

        AppAlertDialog(
            title = "Add Tabs to ${group.title}",
            confirmButtonText = "Add",
            onConfirm = {
                onConfirm(selectedTabIds.toList())
            },
            onDismissRequest = onDismiss,
            text = {
                Column(modifier = Modifier.fillMaxWidth()) {
                    if (candidateTabs.isEmpty()) {
                        Text(
                            text = "All open tabs are already in this group.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        val scrollState = rememberScrollState()
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 260.dp)
                                .verticalScroll(scrollState),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            candidateTabs.forEach { tab ->
                                val isChecked = tab.id in selectedTabIds
                                val favicon = rememberFavicon(tab.url)
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = if (isChecked) {
                                        MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
                                    } else {
                                        MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
                                    },
                                    border = BorderStroke(
                                        1.dp,
                                        if (isChecked) MaterialTheme.colorScheme.primary
                                        else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
                                    ),
                                    tonalElevation = 0.dp,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(12.dp))
                                        .clickable {
                                            if (isChecked) selectedTabIds.remove(tab.id)
                                            else selectedTabIds.add(tab.id)
                                        }
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 10.dp, vertical = 9.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        if (favicon != null) {
                                            Image(
                                                bitmap = favicon,
                                                contentDescription = null,
                                                modifier = Modifier
                                                    .size(18.dp)
                                                    .clip(CircleShape)
                                            )
                                        } else {
                                            Icon(
                                                painter = painterResource(R.drawable.ic_web),
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.size(18.dp)
                                            )
                                        }

                                        Spacer(modifier = Modifier.width(10.dp))

                                        Text(
                                            text = tab.title.ifBlank { tab.url.ifBlank { stringResource(R.string.new_tab) } },
                                            style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp),
                                            fontWeight = if (isChecked) FontWeight.SemiBold else FontWeight.Normal,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f)
                                        )

                                        Spacer(modifier = Modifier.width(8.dp))

                                        Checkbox(
                                            checked = isChecked,
                                            onCheckedChange = null,
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        )
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun MoveTabToGroupBottomSheet(
        tab: TabItem,
        groups: List<TabGroupItem>,
        onSelectGroup: (TabGroupItem?) -> Unit,
        onCreateNewGroupWithTab: () -> Unit,
        onDismiss: () -> Unit
    ) {
        ModalBottomSheet(
            onDismissRequest = onDismiss,
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = MaterialTheme.colorScheme.surface,
            tonalElevation = 0.dp
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(bottom = 20.dp)
            ) {
                Text(
                    text = stringResource(R.string.move_to_group),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp)
                )

                Text(
                    text = tab.title.ifBlank { stringResource(R.string.new_tab) },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 2.dp)
                )

                HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

                ListItem(
                    headlineContent = {
                        Text(
                            text = "+ Create new group with this tab",
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary
                        )
                    },
                    leadingContent = {
                        Icon(
                            imageVector = Icons.Default.CreateNewFolder,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary
                        )
                    },
                    modifier = Modifier.clickable(onClick = onCreateNewGroupWithTab)
                )

                if (tab.groupId != null) {
                    ListItem(
                        headlineContent = { Text("None (Ungrouped)") },
                        leadingContent = {
                            Icon(
                                imageVector = Icons.Default.FolderOff,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        },
                        modifier = Modifier.clickable { onSelectGroup(null) }
                    )
                }

                groups.forEach { group ->
                    val groupColor = parseHexColor(group.colorHex, MaterialTheme.colorScheme.primary)
                    val isCurrent = tab.groupId == group.id
                    ListItem(
                        headlineContent = {
                            Text(
                                text = group.title,
                                fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Medium
                            )
                        },
                        leadingContent = {
                            Box(
                                modifier = Modifier
                                    .size(16.dp)
                                    .clip(CircleShape)
                                    .background(groupColor)
                            )
                        },
                        trailingContent = if (isCurrent) {
                            {
                                Icon(
                                    imageVector = Icons.Default.Check,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary
                                )
                            }
                        } else null,
                        modifier = Modifier.clickable { onSelectGroup(group) }
                    )
                }
            }
        }
    }

    @Composable
    private fun GroupColorSwatchGrid(
        selectedColorHex: String,
        onSelectColor: (String) -> Unit,
        modifier: Modifier = Modifier
    ) {
        val colorNames = remember {
            mapOf(
                TabGroupItem.DEFAULT_COLOR_ORANGE to "Orange",
                TabGroupItem.COLOR_BLUE to "Blue",
                TabGroupItem.COLOR_GREEN to "Green",
                TabGroupItem.COLOR_VIOLET to "Violet",
                TabGroupItem.COLOR_AMBER to "Amber",
                TabGroupItem.COLOR_PINK to "Pink",
                TabGroupItem.COLOR_CYAN to "Cyan",
                TabGroupItem.COLOR_CRIMSON to "Red"
            )
        }
        val rows = remember { TabGroupItem.GROUP_COLORS.chunked(4) }

        Column(
            modifier = modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            rows.forEachIndexed { rowIndex, rowColors ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    rowColors.forEachIndexed { colIndex, hex ->
                        val flatIndex = rowIndex * 4 + colIndex
                        val swatchColor = parseHexColor(hex, MaterialTheme.colorScheme.primary)
                        val isSelected = selectedColorHex.equals(hex, ignoreCase = true)
                        val checkTint = if (swatchColor.luminance() > 0.45f) Color(0xFF141414) else Color.White
                        val colorLabel = colorNames[hex] ?: "Color ${flatIndex + 1}"

                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .clip(CircleShape)
                                .testTag("group_color_option_$flatIndex")
                                .semantics {
                                    contentDescription = "Select $colorLabel group color"
                                    selected = isSelected
                                }
                                .clickable(role = Role.RadioButton) { onSelectColor(hex) },
                            contentAlignment = Alignment.Center
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(42.dp)
                                    .then(
                                        if (isSelected) {
                                            Modifier.border(2.5.dp, MaterialTheme.colorScheme.onSurface, CircleShape)
                                        } else {
                                            Modifier
                                        }
                                    )
                                    .padding(3.dp)
                                    .clip(CircleShape)
                                    .background(swatchColor)
                                    .border(
                                        width = 1.dp,
                                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.16f),
                                        shape = CircleShape
                                    ),
                                contentAlignment = Alignment.Center
                            ) {
                                if (isSelected) {
                                    Icon(
                                        imageVector = Icons.Default.Check,
                                        contentDescription = null,
                                        tint = checkTint,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun GroupColorPickerDialog(
        group: TabGroupItem,
        onSelectColor: (String) -> Unit,
        onDismiss: () -> Unit
    ) {
        AppAlertDialog(
            title = "Group Color",
            confirmButtonText = stringResource(R.string.close),
            onConfirm = onDismiss,
            onDismissRequest = onDismiss,
            text = {
                GroupColorSwatchGrid(
                    selectedColorHex = group.colorHex,
                    onSelectColor = onSelectColor,
                    modifier = Modifier.padding(vertical = 4.dp)
                )
            }
        )
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun TabGroupOptionsBottomSheet(
        group: TabGroupItem,
        tabCount: Int,
        hasAvailableTabsToAdd: Boolean = false,
        onAddExistingTabsToGroup: () -> Unit = {},
        onEditGroupName: () -> Unit,
        onChangeColor: () -> Unit = {},
        onUngroup: () -> Unit,
        onCloseGroup: () -> Unit,
        onDismiss: () -> Unit
    ) {
        val groupColor = parseHexColor(group.colorHex, Color(0xFF8AB4F8))
        ModalBottomSheet(
            onDismissRequest = onDismiss,
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = MaterialTheme.colorScheme.surface,
            tonalElevation = 0.dp
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(bottom = 16.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(18.dp)
                            .clip(CircleShape)
                            .background(groupColor)
                            .clickable(onClick = onChangeColor)
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Text(
                        text = group.title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "($tabCount tab${if (tabCount == 1) "" else "s"})",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

                ListItem(
                    headlineContent = { Text("Edit group name") },
                    leadingContent = {
                        Icon(
                            imageVector = Icons.Default.Edit,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurface
                        )
                    },
                    modifier = Modifier.clickable(onClick = onEditGroupName)
                )

                if (hasAvailableTabsToAdd) {
                    ListItem(
                        headlineContent = { Text("Add existing tabs to group") },
                        leadingContent = {
                            Icon(
                                imageVector = Icons.Default.CreateNewFolder,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurface
                            )
                        },
                        modifier = Modifier.clickable(onClick = onAddExistingTabsToGroup)
                    )
                }

                ListItem(
                    headlineContent = { Text("Ungroup tabs (keep tabs open)") },
                    leadingContent = {
                        Icon(
                            imageVector = Icons.Default.FolderOff,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurface
                        )
                    },
                    modifier = Modifier.clickable(onClick = onUngroup)
                )

                ListItem(
                    headlineContent = {
                        Text(
                            text = "Close group and all its tabs",
                            color = MaterialTheme.colorScheme.error
                        )
                    },
                    leadingContent = {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error
                        )
                    },
                    modifier = Modifier.clickable(onClick = onCloseGroup)
                )
            }
        }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun ArchivedTabsBottomSheet(
        archivedTabs: List<TabItem>,
        autoArchiveLabel: String,
        onRestoreTab: (TabItem, Boolean) -> Unit,
        onRestoreAll: () -> Unit,
        onDeleteArchivedTab: (TabItem) -> Unit,
        onClearAllArchived: () -> Unit,
        onConfigureAutoArchive: () -> Unit,
        onDismiss: () -> Unit
    ) {
        ModalBottomSheet(
            onDismissRequest = onDismiss,
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = MaterialTheme.colorScheme.surface,
            tonalElevation = 0.dp
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 24.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Archived Tabs (${archivedTabs.size})",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "Auto-archive: $autoArchiveLabel",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier
                                .padding(top = 2.dp)
                                .clickable(onClick = onConfigureAutoArchive)
                        )
                    }

                    IconButton(onClick = onConfigureAutoArchive) {
                        Icon(
                            imageVector = Icons.Default.Settings,
                            contentDescription = stringResource(R.string.auto_archive_settings),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                if (archivedTabs.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        OutlinedButton(
                            onClick = onRestoreAll,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Unarchive,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Restore All")
                        }

                        OutlinedButton(
                            onClick = onClearAllArchived,
                            shape = RoundedCornerShape(14.dp),
                            colors = ButtonDefaults.outlinedButtonColors(
                                contentColor = MaterialTheme.colorScheme.error
                            ),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_delete),
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Close All")
                        }
                    }
                }

                Spacer(modifier = Modifier.height(6.dp))

                if (archivedTabs.isEmpty()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 36.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Icon(
                            imageVector = Icons.Default.Archive,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
                            modifier = Modifier.size(48.dp)
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        Text(
                            text = "No archived tabs",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "Inactive tabs are automatically moved here to free memory and keep your tab switcher tidy.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 24.dp)
                        )
                    }
                } else {
                    val listScroll = rememberScrollState()
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 420.dp)
                            .verticalScroll(listScroll),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        archivedTabs.forEach { tab ->
                            val favicon = rememberFavicon(tab.url)
                            val relativeIdle = remember(tab.archivedAt, tab.lastAccessedAt) {
                                val refTime = if (tab.archivedAt > 0L) tab.archivedAt else tab.lastAccessedAt
                                DateUtils.getRelativeTimeSpanString(
                                    refTime,
                                    System.currentTimeMillis(),
                                    DateUtils.MINUTE_IN_MILLIS,
                                    DateUtils.FORMAT_ABBREV_RELATIVE
                                ).toString()
                            }

                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = MaterialTheme.colorScheme.surfaceVariant,
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.4f)),
                                tonalElevation = 0.dp,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .clickable { onRestoreTab(tab, true) }
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    if (favicon != null) {
                                        Image(
                                            bitmap = favicon,
                                            contentDescription = null,
                                            modifier = Modifier
                                                .size(22.dp)
                                                .clip(CircleShape)
                                        )
                                    } else {
                                        Icon(
                                            painter = painterResource(R.drawable.ic_web),
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }

                                    Spacer(modifier = Modifier.width(12.dp))

                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = tab.title.ifBlank { tab.url.ifBlank { "Archived Tab" } },
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.SemiBold,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = "${tab.url} • Archived $relativeIdle",
                                            style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.5.sp),
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }

                                    IconButton(
                                        onClick = { onRestoreTab(tab, false) },
                                        modifier = Modifier.size(34.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Unarchive,
                                            contentDescription = stringResource(R.string.restore_tab),
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }

                                    IconButton(
                                        onClick = { onDeleteArchivedTab(tab) },
                                        modifier = Modifier.size(34.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Close,
                                            contentDescription = stringResource(R.string.close_tab),
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun AutoArchiveConfigBottomSheet(
        selectedHours: Int,
        onSelectHours: (Int) -> Unit,
        onDismiss: () -> Unit
    ) {
        val options = listOf(
            BrowserPreferences.TAB_ARCHIVE_NEVER to "Never (Keep all tabs active)",
            BrowserPreferences.TAB_ARCHIVE_1_DAY to "After 1 day of inactivity",
            BrowserPreferences.TAB_ARCHIVE_3_DAYS to "After 3 days of inactivity",
            BrowserPreferences.TAB_ARCHIVE_7_DAYS to "After 7 days of inactivity (Recommended)",
            BrowserPreferences.TAB_ARCHIVE_14_DAYS to "After 14 days of inactivity",
            BrowserPreferences.TAB_ARCHIVE_30_DAYS to "After 30 days of inactivity"
        )

        ModalBottomSheet(
            onDismissRequest = onDismiss,
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = MaterialTheme.colorScheme.surface,
            tonalElevation = 0.dp
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 28.dp)
            ) {
                Text(
                    text = "Auto-Archive Inactive Tabs",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(bottom = 6.dp)
                )
                Text(
                    text = "Tabs that have not been opened for the selected period are automatically hibernated and moved to Archived Tabs.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 12.dp)
                )

                options.forEach { (hours, label) ->
                    RadioPreference(
                        title = label,
                        selected = selectedHours == hours,
                        onClick = { onSelectHours(hours) }
                    )
                }
            }
        }
    }

    private fun promptBiometricAuth(onSuccess: (() -> Unit)? = null) {
        val context = context ?: return
        val executor = ContextCompat.getMainExecutor(context)
        val biometricPrompt = BiometricPrompt(this, executor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    super.onAuthenticationSucceeded(result)
                    tabManager.isIncognitoUnlocked = true
                    if (isDismissing) return
                    onSuccess?.invoke() ?: run {
                        isViewingIncognitoState.value = true
                    }
                }
                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    super.onAuthenticationError(errorCode, errString)
                    if (isDismissing) return
                    isViewingIncognitoState.value = false
                }
                override fun onAuthenticationFailed() {
                    super.onAuthenticationFailed()
                }
            })

        val promptInfo = BiometricAuthHelper.createPromptInfo(
            title = "Unlock Incognito Tabs",
            subtitle = "Confirm identity to access private tabs"
        )
        biometricPrompt.authenticate(promptInfo)
    }

    private fun announceMergedGroup(groupId: String?) {
        if (groupId == null) return
        val count = tabManager.getGroupTabCount(groupId)
        if (count == 0) return
        showUndoToastWithMessage("$count tabs grouped") {
            tabManager.ungroupAllInGroup(groupId)
        }
    }

    private fun showUndoToastForTab(tab: TabItem) {
        val rawTitle = tab.title.trim()
        val displayTitle = if (rawTitle.isNotBlank() && rawTitle != "New Tab") {
            rawTitle
        } else if (tab.url.isNotBlank()) {
            try {
                val host = Uri.parse(tab.url).host
                if (!host.isNullOrBlank()) host else tab.url
            } catch (_: Exception) {
                tab.url
            }
        } else {
            getString(R.string.new_tab)
        }
        showUndoToastWithMessage(getString(R.string.tab_closed_toast, displayTitle))
    }

    private fun showUndoToastForBatch(batch: TabCoordinator.ClosedTabBatch) {
        if (batch.states.size == 1) {
            showUndoToastForTab(batch.states.first().tab)
        } else {
            showUndoToastWithMessage(getString(R.string.tabs_closed_toast, batch.states.size))
        }
    }

    private fun showUndoToastWithMessage(message: String, onUndo: (() -> Unit)? = null) {
        undoDismissRunnable?.let { undoToastHandler.removeCallbacks(it) }
        customUndoAction = onUndo
        undoMessageState.value = message

        val runnable = Runnable {
            dismissUndoToast(animate = true)
        }
        undoDismissRunnable = runnable
        undoToastHandler.postDelayed(runnable, 4500)
    }

    private fun dismissUndoToast(animate: Boolean) {
        undoDismissRunnable?.let {
            undoToastHandler.removeCallbacks(it)
            undoDismissRunnable = null
        }
        undoMessageState.value = null
        customUndoAction = null
        tabManager.finalizeAllClosedTabs()
    }

    private fun showClearBrowsingDataDialog() {
        val fm = try { parentFragmentManager } catch (_: Throwable) { null } ?: return
        if (fm.isStateSaved || fm.isDestroyed) return
        val dialog = ClearBrowsingDataDialog(
            tabManager = tabManager,
            onDataCleared = {}
        )
        dialog.show(fm, ClearBrowsingDataDialog.TAG)
    }

    private fun confirmCloseAllTabs() {
        val tabList = if (isViewingIncognitoState.value) {
            tabManager.incognitoTabs.value
        } else {
            tabManager.normalTabs.value
        }
        if (tabList.isEmpty()) {
            val ctx = context ?: return
            Toast.makeText(ctx, R.string.no_tabs_to_close, Toast.LENGTH_SHORT).show()
            return
        }
        val fm = try { parentFragmentManager } catch (_: Throwable) { null } ?: return
        if (fm.isStateSaved || fm.isDestroyed) return
        val dialog = CloseAllTabsDialog(
            tabManager = tabManager,
            isIncognito = isViewingIncognitoState.value,
            onTabsClosed = { count ->
                val batch = tabManager.peekLastClosedBatch(isViewingIncognitoState.value)
                if (batch != null) {
                    showUndoToastForBatch(batch)
                }
            }
        )
        dialog.show(fm, CloseAllTabsDialog.TAG)
    }

    override fun onDestroyView() {
        isDismissing = true
        undoDismissRunnable?.let { undoToastHandler.removeCallbacks(it) }
        undoDismissRunnable = null
        dismissUndoToast(animate = false)
        super.onDestroyView()
    }

    companion object {
        const val TAG = "TabSwitcherBottomSheet"
    }
}
