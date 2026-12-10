package com.onyx.browser.ui.browser

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.FrameLayout
import android.widget.PopupWindow
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.widget.AppCompatImageView
import androidx.core.content.ContextCompat
import androidx.core.widget.ImageViewCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.LifecycleCoroutineScope
import androidx.recyclerview.widget.DefaultItemAnimator
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import com.onyx.browser.MainActivity
import com.onyx.browser.R
import com.onyx.browser.data.local.AppDatabase
import com.onyx.browser.data.model.ShortcutItem
import com.onyx.browser.data.preferences.BrowserPreferences
import com.onyx.browser.databinding.ActivityMainBinding
import com.onyx.browser.ui.home.AdjustQuickActionsBottomSheet
import com.onyx.browser.ui.home.EditShortcutDialog
import com.onyx.browser.ui.home.ManageShortcutsBottomSheet
import com.onyx.browser.ui.home.ShortcutsAdapter
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Manages the browser home screen shortcuts grid, drag-and-drop reordering,
 * shortcut add/edit dialogs, quick actions, and incognito branding state.
 */
class HomeScreenController(
    private val activity: MainActivity,
    private val binding: ActivityMainBinding,
    private val preferences: BrowserPreferences,
    private val coroutineScope: LifecycleCoroutineScope,
    private val onNavigateToUrl: (String) -> Unit
) {
    lateinit var shortcutsAdapter: ShortcutsAdapter
        private set

    private var isDragging = false
    private var bookmarkedUrls: Set<String> = emptySet()
    private var bookmarkPopupWindow: PopupWindow? = null
    private var lastBookmarkIconState: Boolean? = null
    private var lastBookmarkIsWebPage: Boolean? = null
    private var lastBookmarkAccentHex: String? = null

    fun setup() {
        setupQuickActions()
        setupShortcuts()
        setupPrivacyStats()
        setupHomeBottomBar()
        observeBookmarkState()
    }

    /**
     * Unified browser chrome: the search bar removes Home, Tabs, and 3-Dots (keeping only the search/URL field,
     * plus the Back button while actively searching), while the bottom navigation bar displays
     * Home, Bookmark, Search, Tabs, and 3-Dots from left to right on both the Home page and WebView.
     */
    private fun setupHomeBottomBar() {
        binding.btnBottomHome.setOnClickListener {
            if (binding.homeLayout.root.visibility == View.VISIBLE) {
                binding.homeLayout.root.smoothScrollTo(0, 0)
                activity.showHomeScreen()
            } else {
                binding.btnHome.performClick()
            }
        }
        binding.btnBottomHome.setOnLongClickListener { binding.btnHome.performLongClick() }
        binding.btnBottomBookmarks.setOnClickListener {
            val currentUrl = getCurrentWebPageUrl()
            if (currentUrl == null) {
                activity.openBookmarks()
            } else {
                binding.btnBottomBookmarks.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                activity.toggleBookmarkForCurrentPage { isNowBookmarked ->
                    applyBottomBookmarkIcon(isBookmarked = isNowBookmarked, isWebPage = true)
                }
            }
        }
        binding.btnBottomBookmarks.setOnLongClickListener {
            showBookmarkQuickMenu(binding.btnBottomBookmarks)
        }
        binding.btnBottomSearch.setOnClickListener { activity.enterSearchMode() }
        binding.btnBottomTabs.setOnClickListener { binding.btnTabSwitcher.performClick() }
        binding.btnBottomTabs.setOnLongClickListener { activity.showTabSwitcherQuickMenu(binding.btnBottomTabs) }
        binding.btnBottomMenu.setOnClickListener { activity.showMenuBottomSheet() }

        binding.tvBottomTabCount.text = binding.tvTabCount.text
        binding.tvTabCount.doAfterTextChanged { binding.tvBottomTabCount.text = it }

        // Keep top search bar actions and bottom navigation bar synchronized across layout passes.
        binding.root.viewTreeObserver.addOnGlobalLayoutListener { syncHomeBars() }
        syncHomeBars()
    }

    private fun observeBookmarkState() {
        coroutineScope.launch {
            AppDatabase.getInstance(activity).bookmarkDao().getAllBookmarksFlow().collectLatest { items ->
                bookmarkedUrls = items.mapTo(HashSet(items.size)) { it.url }
                syncBottomBookmarkState()
            }
        }
        coroutineScope.launch {
            activity.tabManager.activeTab.collectLatest {
                syncBottomBookmarkState()
            }
        }
    }

    private fun getCurrentWebPageUrl(): String? {
        if (binding.homeLayout.root.visibility == View.VISIBLE) return null
        val activeWebView = activity.tabManager.getActiveWebView()
        val activeTab = activity.tabManager.activeTab.value
        return activeWebView?.url?.takeIf { it.isNotBlank() && !it.startsWith("about:blank", ignoreCase = true) }
            ?: activeTab?.url?.takeIf { it.isNotBlank() && !it.startsWith("about:blank", ignoreCase = true) }
    }

    fun syncBottomBookmarkState() {
        val currentUrl = getCurrentWebPageUrl()
        val isWebPage = currentUrl != null
        val isBookmarked = isWebPage && currentUrl in bookmarkedUrls
        applyBottomBookmarkIcon(isBookmarked = isBookmarked, isWebPage = isWebPage)
    }

    private fun applyBottomBookmarkIcon(isBookmarked: Boolean, isWebPage: Boolean) {
        val effectiveBookmarked = isWebPage && isBookmarked
        val currentAccent = preferences.accentColorHex
        if (lastBookmarkIconState == effectiveBookmarked &&
            lastBookmarkIsWebPage == isWebPage &&
            lastBookmarkAccentHex == currentAccent
        ) {
            return
        }
        lastBookmarkIconState = effectiveBookmarked
        lastBookmarkIsWebPage = isWebPage
        lastBookmarkAccentHex = currentAccent

        val btn = binding.btnBottomBookmarks
        if (effectiveBookmarked) {
            btn.setImageResource(R.drawable.ic_bookmark_filled)
            btn.contentDescription = activity.getString(R.string.bookmark_menu_remove)
            val accentTint = try {
                Color.parseColor(currentAccent)
            } catch (_: Throwable) {
                ContextCompat.getColor(activity, R.color.primary)
            }
            ImageViewCompat.setImageTintList(btn, ColorStateList.valueOf(accentTint))
        } else {
            btn.setImageResource(R.drawable.ic_bookmark_border)
            btn.contentDescription = activity.getString(
                if (isWebPage) R.string.bookmark_menu_add else R.string.bookmarks
            )
            val typedValue = TypedValue()
            val resolved = activity.theme.resolveAttribute(android.R.attr.colorControlNormal, typedValue, true)
            val normalTint = if (resolved) {
                if (typedValue.resourceId != 0) {
                    ContextCompat.getColor(activity, typedValue.resourceId)
                } else {
                    typedValue.data
                }
            } else {
                ContextCompat.getColor(activity, R.color.tab_text_primary)
            }
            ImageViewCompat.setImageTintList(btn, ColorStateList.valueOf(normalTint))
        }
    }

    private fun showBookmarkQuickMenu(anchor: View): Boolean {
        if (activity.isFinishing || activity.isDestroyed) return false
        anchor.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        bookmarkPopupWindow?.dismiss()

        val contentView = LayoutInflater.from(activity).inflate(R.layout.popup_bookmark_menu, null)
        val itemAddRemove = contentView.findViewById<View>(R.id.itemAddRemoveBookmark)
        val ivAddRemove = contentView.findViewById<AppCompatImageView>(R.id.ivAddRemoveBookmark)
        val tvAddRemove = contentView.findViewById<TextView>(R.id.tvAddRemoveBookmark)
        val itemViewBookmarks = contentView.findViewById<View>(R.id.itemViewBookmarks)

        val currentUrl = getCurrentWebPageUrl()
        val isWebPage = currentUrl != null
        val isBookmarked = isWebPage && currentUrl in bookmarkedUrls

        if (isBookmarked) {
            ivAddRemove.setImageResource(R.drawable.ic_bookmark_remove)
            tvAddRemove.setText(R.string.bookmark_menu_remove)
        } else {
            ivAddRemove.setImageResource(R.drawable.ic_bookmark_add)
            tvAddRemove.setText(R.string.bookmark_menu_add)
        }

        val density = activity.resources.displayMetrics.density
        val shadowPad = (8 * density).toInt()
        val wrapper = FrameLayout(activity).apply {
            clipChildren = false
            clipToPadding = false
            setPadding(shadowPad, shadowPad, shadowPad, shadowPad)
            addView(contentView)
        }

        wrapper.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val popupWidth = wrapper.measuredWidth
        val popupHeight = wrapper.measuredHeight

        val popup = PopupWindow(
            wrapper,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            true
        ).apply {
            isOutsideTouchable = true
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            elevation = 12f * density
            animationStyle = android.R.style.Animation_Dialog
        }

        itemAddRemove.setOnClickListener {
            popup.dismiss()
            if (isWebPage) {
                activity.toggleBookmarkForCurrentPage { isNowBookmarked ->
                    applyBottomBookmarkIcon(isBookmarked = isNowBookmarked, isWebPage = true)
                }
            } else {
                activity.openBookmarks(openAddDialog = true)
            }
        }

        itemViewBookmarks.setOnClickListener {
            popup.dismiss()
            activity.openBookmarks()
        }

        val loc = IntArray(2)
        anchor.getLocationOnScreen(loc)
        val screenWidth = activity.resources.displayMetrics.widthPixels
        val edgeMargin = (12 * density).toInt()
        val desiredX = loc[0] + (anchor.width / 2) - (popupWidth / 2)
        val maxX = (screenWidth - popupWidth - edgeMargin + shadowPad).coerceAtLeast(edgeMargin - shadowPad)
        val clampedX = desiredX.coerceIn(edgeMargin - shadowPad, maxX)
        val gapAboveBar = (8 * density).toInt()
        val popupY = (loc[1] - popupHeight - gapAboveBar + shadowPad).coerceAtLeast(edgeMargin)

        bookmarkPopupWindow = popup
        popup.showAtLocation(anchor, Gravity.NO_GRAVITY, clampedX, popupY)
        return true
    }

    fun syncHomeBars() {
        val inPip = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N &&
            activity.isInPictureInPictureMode
        val inFullscreen = binding.fullscreenCustomViewContainer.visibility == View.VISIBLE
        if (inPip || inFullscreen) {
            if (binding.homeBottomBar.visibility != View.GONE) {
                binding.homeBottomBar.visibility = View.GONE
            }
            return
        }

        val searching = binding.searchOverlay.visibility == View.VISIBLE ||
            binding.btnSearchBack.visibility == View.VISIBLE
        val showBottom = !searching

        val bottomVis = if (showBottom) View.VISIBLE else View.GONE
        if (binding.homeBottomBar.visibility != bottomVis) {
            binding.homeBottomBar.visibility = bottomVis
        }
        syncBottomBookmarkState()

        if (searching) {
            if (binding.flNavAction.visibility != View.VISIBLE) binding.flNavAction.visibility = View.VISIBLE
            if (binding.btnHome.visibility != View.GONE) binding.btnHome.visibility = View.GONE
            if (binding.btnSearchBack.visibility != View.VISIBLE) binding.btnSearchBack.visibility = View.VISIBLE
            if (binding.llTopActions.visibility != View.GONE) binding.llTopActions.visibility = View.GONE
            if (binding.btnTabSwitcher.visibility != View.GONE) binding.btnTabSwitcher.visibility = View.GONE
            if (binding.btnMenu.visibility != View.GONE) binding.btnMenu.visibility = View.GONE
        } else {
            if (binding.flNavAction.visibility != View.GONE) binding.flNavAction.visibility = View.GONE
            if (binding.btnHome.visibility != View.GONE) binding.btnHome.visibility = View.GONE
            if (binding.btnSearchBack.visibility != View.GONE) binding.btnSearchBack.visibility = View.GONE
            if (binding.llTopActions.visibility != View.GONE) binding.llTopActions.visibility = View.GONE
            if (binding.btnTabSwitcher.visibility != View.GONE) binding.btnTabSwitcher.visibility = View.GONE
            if (binding.btnMenu.visibility != View.GONE) binding.btnMenu.visibility = View.GONE
        }
    }

    /** Brave-style "Privacy Stats" card: trackers & ads blocked, estimated data and time saved. */
    private fun setupPrivacyStats() {
        val home = binding.homeLayout
        coroutineScope.launch {
            preferences.blockedRequestsFlow.collectLatest { count ->
                home.tvStatBlocked.text = formatCount(count)
                home.tvStatData.text = formatBytes(count * BYTES_SAVED_PER_BLOCK)
                home.tvStatTime.text = formatDuration(count * MILLIS_SAVED_PER_BLOCK)
            }
        }
    }

    private fun formatCount(n: Long): String = when {
        n >= 1_000_000 -> String.format(java.util.Locale.US, "%.1fM", n / 1_000_000.0)
        n >= 10_000 -> "${n / 1_000}K"
        n >= 1_000 -> String.format(java.util.Locale.US, "%.1fK", n / 1_000.0)
        else -> n.toString()
    }

    private fun formatBytes(bytes: Long): String = when {
        bytes >= 1_000_000_000L -> String.format(java.util.Locale.US, "%.2f GB", bytes / 1_000_000_000.0)
        bytes >= 1_000_000L -> String.format(java.util.Locale.US, "%.1f MB", bytes / 1_000_000.0)
        else -> "${bytes / 1_000} KB"
    }

    private fun formatDuration(millis: Long): String {
        val seconds = millis / 1_000
        return when {
            seconds >= 86_400 -> "${seconds / 86_400}d"
            seconds >= 3_600 -> "${seconds / 3_600}h"
            seconds >= 60 -> "${seconds / 60}m"
            else -> "${seconds}s"
        }
    }

    private companion object {
        // Rough per-request estimates (same ballpark Brave uses)
        const val BYTES_SAVED_PER_BLOCK = 35_000L
        const val MILLIS_SAVED_PER_BLOCK = 40L
    }

    fun setupShortcuts() {
        val home = binding.homeLayout

        shortcutsAdapter = ShortcutsAdapter(
            onShortcutClick = { shortcut ->
                if (shortcut.id == ShortcutItem.ID_ADD_SHORTCUT || shortcut.url == ShortcutItem.URL_ADD_SHORTCUT) {
                    showAddShortcutDialog()
                } else {
                    onNavigateToUrl(shortcut.url)
                }
            }
        )

        val shortcutSpanCount = if (activity.resources.configuration.screenWidthDp >= 600) 6 else 4
        home.rvShortcuts.layoutManager = GridLayoutManager(activity, shortcutSpanCount)
        home.rvShortcuts.adapter = shortcutsAdapter
        home.rvShortcuts.itemAnimator = DefaultItemAnimator().apply {
            moveDuration = 180
            changeDuration = 120
        }

        var hasDragged = false
        var draggedShortcut: ShortcutItem? = null

        val touchHelper = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN or ItemTouchHelper.START or ItemTouchHelper.END,
            0
        ) {
            override fun getDragDirs(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder): Int {
                val pos = viewHolder.bindingAdapterPosition
                if (pos == RecyclerView.NO_POSITION || pos >= shortcutsAdapter.getItems().size) {
                    return 0 // Add button cannot be dragged
                }
                return super.getDragDirs(recyclerView, viewHolder)
            }

            override fun canDropOver(
                recyclerView: RecyclerView,
                current: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ): Boolean {
                val targetPos = target.bindingAdapterPosition
                return targetPos != RecyclerView.NO_POSITION && targetPos < shortcutsAdapter.getItems().size
            }

            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ): Boolean {
                val from = viewHolder.bindingAdapterPosition
                val to = target.bindingAdapterPosition
                if (from != RecyclerView.NO_POSITION && to != RecyclerView.NO_POSITION && to < shortcutsAdapter.getItems().size) {
                    hasDragged = true
                    viewHolder.itemView.performHapticFeedback(HapticFeedbackConstants.TEXT_HANDLE_MOVE)
                    return shortcutsAdapter.onItemMove(from, to)
                }
                return false
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {}

            override fun onSelectedChanged(viewHolder: RecyclerView.ViewHolder?, actionState: Int) {
                super.onSelectedChanged(viewHolder, actionState)
                if (actionState == ItemTouchHelper.ACTION_STATE_DRAG) {
                    isDragging = true
                    hasDragged = false
                    val pos = viewHolder?.bindingAdapterPosition ?: RecyclerView.NO_POSITION
                    if (pos != RecyclerView.NO_POSITION && pos < shortcutsAdapter.getItems().size) {
                        draggedShortcut = shortcutsAdapter.getItems()[pos]
                    }
                    viewHolder?.itemView?.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    viewHolder?.itemView?.animate()
                        ?.scaleX(1.12f)
                        ?.scaleY(1.12f)
                        ?.translationZ(16f)
                        ?.setDuration(150)
                        ?.start()
                }
            }

            override fun clearView(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder
            ) {
                super.clearView(recyclerView, viewHolder)
                viewHolder.itemView.animate()
                    .scaleX(1.0f)
                    .scaleY(1.0f)
                    .translationZ(0f)
                    .setDuration(150)
                    .start()

                if (hasDragged) {
                    preferences.saveShortcuts(shortcutsAdapter.getItems())
                }
                // Long-press without movement does nothing: edits live in ManageShortcutsBottomSheet.
                draggedShortcut = null
                hasDragged = false
                isDragging = false
            }
        })
        touchHelper.attachToRecyclerView(home.rvShortcuts)

        coroutineScope.launch {
            preferences.shortcutsFlow.collectLatest { shortcuts ->
                if (!isDragging) {
                    shortcutsAdapter.submitList(shortcuts)
                }
            }
        }
    }

    fun refreshShortcuts() {
        if (::shortcutsAdapter.isInitialized) {
            shortcutsAdapter.submitList(preferences.getShortcuts())
        }
    }

    fun showAddShortcutDialog() {
        if (activity.isFinishing || activity.isDestroyed) return
        val sheet = ManageShortcutsBottomSheet()
        sheet.show(activity.supportFragmentManager, ManageShortcutsBottomSheet.TAG)
    }

    fun showEditShortcutDialog(shortcut: ShortcutItem) {
        if (activity.isFinishing || activity.isDestroyed) return
        val dialog = EditShortcutDialog(shortcut) { updated ->
            preferences.updateShortcut(updated)
            Toast.makeText(activity, R.string.shortcut_updated, Toast.LENGTH_SHORT).show()
        }
        dialog.show(activity.supportFragmentManager, EditShortcutDialog.TAG)
    }

    fun setupQuickActions() {
        // Quick actions are integrated with the home shortcuts grid and ManageShortcutsBottomSheet /
        // AdjustQuickActionsBottomSheet.
    }

    fun showAdjustQuickActionsSheet() {
        if (activity.isFinishing || activity.isDestroyed) return
        val sheet = AdjustQuickActionsBottomSheet()
        sheet.show(activity.supportFragmentManager, AdjustQuickActionsBottomSheet.TAG)
    }

    fun updateIncognitoUI(isIncognito: Boolean) {
        val home = binding.homeLayout
        if (isIncognito) {
            home.ivBrandLogo.visibility = View.GONE
            home.tvTagline.visibility = View.GONE
            home.statsCard.visibility = View.GONE
            home.incognitoHeader.visibility = View.VISIBLE
            home.root.setBackgroundColor(0xFF121214.toInt())
            binding.ivIncognitoIndicator.visibility = View.VISIBLE
            binding.etUrl.hint = activity.getString(R.string.search_or_type_url)
            binding.etUrl.imeOptions = binding.etUrl.imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        } else {
            home.ivBrandLogo.visibility = View.GONE
            home.tvTagline.visibility = View.GONE
            home.statsCard.visibility = View.VISIBLE
            home.incognitoHeader.visibility = View.GONE
            home.root.setBackgroundResource(R.drawable.bg_home_wallpaper)
            binding.ivIncognitoIndicator.visibility = View.GONE
            binding.etUrl.hint = activity.getString(R.string.search_or_type_url)
            binding.etUrl.imeOptions = binding.etUrl.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING.inv()
        }
    }
}
