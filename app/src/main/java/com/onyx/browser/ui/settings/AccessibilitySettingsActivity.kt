package com.onyx.browser.ui.settings

import android.os.Bundle
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AddToHomeScreen
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.Fingerprint
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Tab
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material.icons.filled.Widgets
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.fragment.app.FragmentActivity
import com.onyx.browser.data.preferences.BrowserPreferences
import com.onyx.browser.ui.common.BiometricAuthHelper
import com.onyx.browser.ui.components.AppTopBar
import com.onyx.browser.ui.components.CardContainer
import com.onyx.browser.ui.components.ExpressiveSectionHeader
import com.onyx.browser.ui.components.PreferenceItem
import com.onyx.browser.ui.components.RadioPreference
import com.onyx.browser.ui.components.SwitchPreference
import com.onyx.browser.ui.components.groupPositionFor
import com.onyx.browser.ui.theme.OnyxTheme
import com.onyx.browser.ui.widget.SearchWidgetManager
import com.onyx.browser.ui.widget.SearchWidgetProvider

class AccessibilitySettingsActivity : FragmentActivity() {

    private lateinit var preferences: BrowserPreferences

    private var isAddToHomeScreenEnabled by mutableStateOf(false)
    private var isScrollToTopEnabled by mutableStateOf(false)
    private var isPullToRefreshEnabled by mutableStateOf(false)
    private var isBiometricIncognitoEnabled by mutableStateOf(false)
    private var tabAutoArchiveHours by mutableIntStateOf(BrowserPreferences.TAB_ARCHIVE_7_DAYS)
    private var showTabArchivePicker by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)

        preferences = BrowserPreferences.getInstance(this)
        loadPreferencesState()

        setContent {
            val isDark = when (preferences.themeMode) {
                BrowserPreferences.THEME_DARK -> true
                BrowserPreferences.THEME_LIGHT -> false
                else -> isSystemInDarkTheme()
            }

            OnyxTheme(darkTheme = isDark, isAmoled = false) {
                AccessibilitySettingsScreen(
                    onBackClick = { finish() },
                    isAddToHomeScreen = isAddToHomeScreenEnabled,
                    onAddToHomeScreenChange = { enabled ->
                        isAddToHomeScreenEnabled = enabled
                        preferences.isAddToHomeScreenEnabled = enabled
                    },
                    isScrollToTop = isScrollToTopEnabled,
                    onScrollToTopChange = { enabled ->
                        isScrollToTopEnabled = enabled
                        preferences.isScrollToTopEnabled = enabled
                    },
                    isPullToRefresh = isPullToRefreshEnabled,
                    onPullToRefreshChange = { enabled ->
                        isPullToRefreshEnabled = enabled
                        preferences.isPullToRefreshEnabled = enabled
                    },
                    isBiometric = isBiometricIncognitoEnabled,
                    onBiometricRowClick = { handleBiometricToggle() },
                    onPinWidgetClick = { SearchWidgetManager.requestPinSearchWidget(this) },
                    tabAutoArchiveLabel = preferences.getTabAutoArchiveDisplayLabel(),
                    onTabAutoArchiveClick = { showTabArchivePicker = true }
                )

                if (showTabArchivePicker) {
                    TabAutoArchivePickerSheet(
                        selectedHours = tabAutoArchiveHours,
                        onSelect = { hours ->
                            tabAutoArchiveHours = hours
                            preferences.tabAutoArchiveHours = hours
                            com.onyx.browser.ui.browser.TabCoordinator.activeInstance?.autoArchiveIdleTabs()
                            showTabArchivePicker = false
                        },
                        onDismiss = { showTabArchivePicker = false }
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        loadPreferencesState()
        SearchWidgetProvider.updateAllWidgets(this)
    }

    private fun loadPreferencesState() {
        isAddToHomeScreenEnabled = preferences.isAddToHomeScreenEnabled
        isScrollToTopEnabled = preferences.isScrollToTopEnabled
        isPullToRefreshEnabled = preferences.isPullToRefreshEnabled
        isBiometricIncognitoEnabled = preferences.isBiometricIncognitoEnabled
        tabAutoArchiveHours = preferences.tabAutoArchiveHours
    }

    private fun handleBiometricToggle() {
        val currentlyEnabled = preferences.isBiometricIncognitoEnabled
        val executor = ContextCompat.getMainExecutor(this)

        if (!currentlyEnabled) {
            if (BiometricAuthHelper.canAuthenticate(this)) {
                val prompt = androidx.biometric.BiometricPrompt(
                    this,
                    executor,
                    object : androidx.biometric.BiometricPrompt.AuthenticationCallback() {
                        override fun onAuthenticationSucceeded(result: androidx.biometric.BiometricPrompt.AuthenticationResult) {
                            super.onAuthenticationSucceeded(result)
                            preferences.isBiometricIncognitoEnabled = true
                            isBiometricIncognitoEnabled = true
                            Toast.makeText(this@AccessibilitySettingsActivity, "Biometric Incognito Protection enabled", Toast.LENGTH_SHORT).show()
                        }

                        override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                            super.onAuthenticationError(errorCode, errString)
                            isBiometricIncognitoEnabled = preferences.isBiometricIncognitoEnabled
                        }
                    }
                )
                val promptInfo = BiometricAuthHelper.createPromptInfo(
                    title = "Biometric Incognito Setup",
                    subtitle = "Confirm fingerprint or screen lock to enable"
                )
                prompt.authenticate(promptInfo)
            } else {
                Toast.makeText(this, "Please set up a screen lock or fingerprint in Android Settings first", Toast.LENGTH_LONG).show()
            }
        } else {
            val prompt = androidx.biometric.BiometricPrompt(
                this,
                executor,
                object : androidx.biometric.BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: androidx.biometric.BiometricPrompt.AuthenticationResult) {
                        super.onAuthenticationSucceeded(result)
                        preferences.isBiometricIncognitoEnabled = false
                        isBiometricIncognitoEnabled = false
                        Toast.makeText(this@AccessibilitySettingsActivity, "Biometric Incognito Protection disabled", Toast.LENGTH_SHORT).show()
                    }

                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                        super.onAuthenticationError(errorCode, errString)
                        isBiometricIncognitoEnabled = preferences.isBiometricIncognitoEnabled
                    }
                }
            )
            val promptInfo = BiometricAuthHelper.createPromptInfo(
                title = "Confirm Identity",
                subtitle = "Confirm identity to disable Biometric Incognito Protection"
            )
            prompt.authenticate(promptInfo)
        }
    }
}

@Composable
fun AccessibilitySettingsScreen(
    onBackClick: () -> Unit,
    isAddToHomeScreen: Boolean,
    onAddToHomeScreenChange: (Boolean) -> Unit,
    isScrollToTop: Boolean,
    onScrollToTopChange: (Boolean) -> Unit,
    isPullToRefresh: Boolean,
    onPullToRefreshChange: (Boolean) -> Unit,
    isBiometric: Boolean,
    onBiometricRowClick: () -> Unit,
    onPinWidgetClick: () -> Unit,
    tabAutoArchiveLabel: String = "After 7 days",
    onTabAutoArchiveClick: () -> Unit = {}
) {
    val scrollState = rememberScrollState()

    Scaffold(
        topBar = {
            AppTopBar(
                title = "Accessibility & Gestures",
                subtitle = "Widgets, tab lifecycle & gestures",
                onBackClick = onBackClick
            )
        },
        containerColor = MaterialTheme.colorScheme.background
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(scrollState)
                .padding(bottom = 32.dp)
        ) {
            ExpressiveSectionHeader(
                title = "Home & Widgets",
                icon = Icons.Default.Widgets
            )
            CardContainer {
                PreferenceItem(
                    title = "Pin Search Widget",
                    subtitle = "Add Manta quick search bar to your Android home screen",
                    icon = Icons.Default.Widgets,
                    onClick = onPinWidgetClick
                )

                SwitchPreference(
                    title = "Add to Home Screen in Menu",
                    subtitle = "Show shortcut option in browser menu for quick access",
                    icon = Icons.Default.AddToHomeScreen,
                    checked = isAddToHomeScreen,
                    onCheckedChange = onAddToHomeScreenChange
                )
            }

            ExpressiveSectionHeader(
                title = "Tabs & Organization",
                icon = Icons.Default.Tab
            )
            CardContainer {
                PreferenceItem(
                    title = "Auto-Archive Inactive Tabs",
                    subtitle = "$tabAutoArchiveLabel • Moves idle background tabs to Archived Tabs",
                    icon = Icons.Default.Archive,
                    onClick = onTabAutoArchiveClick
                )
            }

            ExpressiveSectionHeader(
                title = "Browsing Controls & Gestures",
                icon = Icons.Default.TouchApp
            )
            CardContainer {
                SwitchPreference(
                    title = "Scroll to Top Button",
                    subtitle = "Quickly jump back to page top with floating indicator",
                    icon = Icons.Default.KeyboardArrowUp,
                    checked = isScrollToTop,
                    onCheckedChange = onScrollToTopChange
                )

                SwitchPreference(
                    title = "Pull to Refresh",
                    subtitle = "Swipe down from top of webpage to reload",
                    icon = Icons.Default.Refresh,
                    checked = isPullToRefresh,
                    onCheckedChange = onPullToRefreshChange
                )
            }

            ExpressiveSectionHeader(
                title = "Privacy & Lock",
                icon = Icons.Default.Security
            )
            CardContainer {
                SwitchPreference(
                    title = "Biometric Incognito Protection",
                    subtitle = "Require fingerprint or screen lock to open private tabs",
                    icon = Icons.Default.Fingerprint,
                    checked = isBiometric,
                    onCheckedChange = { onBiometricRowClick() }
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TabAutoArchivePickerSheet(
    selectedHours: Int,
    onSelect: (Int) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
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
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.background,
        tonalElevation = 0.dp
    ) {
        Column(
            modifier = Modifier
                .padding(bottom = 32.dp)
        ) {
            Text(
                text = "Auto-Archive Inactive Tabs",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp)
            )
            Text(
                text = "Tabs not opened for this duration are automatically hibernated and moved to Archived Tabs so your tab grid stays clean.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 6.dp)
            )

            CardContainer {
                options.forEachIndexed { index, (hours, label) ->
                    RadioPreference(
                        title = label,
                        selected = selectedHours == hours,
                        position = groupPositionFor(index, options.size),
                        onClick = { onSelect(hours) }
                    )
                }
            }
        }
    }
}
