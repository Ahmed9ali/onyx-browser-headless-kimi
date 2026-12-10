package com.onyx.browser.ui.settings

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Accessibility
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import com.onyx.browser.R
import com.onyx.browser.data.preferences.BrowserPreferences
import com.onyx.browser.ui.components.AppTopBar
import com.onyx.browser.ui.components.CardContainer
import com.onyx.browser.ui.components.ExpressiveGroupSurface
import com.onyx.browser.ui.components.ExpressiveSectionHeader
import com.onyx.browser.ui.components.PreferenceItem
import com.onyx.browser.ui.theme.AccentColorManager
import com.onyx.browser.ui.theme.OnyxTheme
import com.onyx.browser.update.AppUpdateManager
import com.onyx.browser.web.UserAgentManager

class SettingsActivity : AppCompatActivity() {

    private lateinit var preferences: BrowserPreferences

    private var currentSearchEngineName by mutableStateOf("")
    private var currentThemeName by mutableStateOf("")
    private var userAgentText by mutableStateOf("")
    private var userScriptsStatus by mutableStateOf("")
    private var aboutSubtitle by mutableStateOf("")
    private var hasUpdateBadge by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        AccentColorManager.applyThemeOverlay(this)
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)

        preferences = BrowserPreferences.getInstance(this)
        loadState()

        setContent {
            val isDark = when (preferences.themeMode) {
                BrowserPreferences.THEME_DARK -> true
                BrowserPreferences.THEME_LIGHT -> false
                else -> isSystemInDarkTheme()
            }

            OnyxTheme(darkTheme = isDark, isAmoled = false) {
                SettingsScreen(
                    onBackClick = { finish() },
                    searchEngineName = currentSearchEngineName,
                    onSearchEngineClick = { SettingsNavigator.navigate(this, SettingsDestination.SEARCH_ENGINE) },
                    themeName = currentThemeName,
                    onAppearanceClick = { SettingsNavigator.navigate(this, SettingsDestination.APPEARANCE) },
                    onAutofillClick = { SettingsNavigator.navigate(this, SettingsDestination.AUTOFILL) },
                    onVideoOptionsClick = { SettingsNavigator.navigate(this, SettingsDestination.VIDEO_PLAYBACK) },
                    onDownloadSettingsClick = { SettingsNavigator.navigate(this, SettingsDestination.DOWNLOADS) },
                    onAccessibilityClick = { SettingsNavigator.navigate(this, SettingsDestination.ACCESSIBILITY) },
                    onShieldsClick = { SettingsNavigator.navigate(this, SettingsDestination.SHIELDS) },
                    userAgentText = userAgentText,
                    onUserAgentClick = {
                        UserAgentPickerBottomSheet { selectedKey ->
                            userAgentText = UserAgentManager.getDisplayName(selectedKey, preferences)
                        }.show(supportFragmentManager, UserAgentPickerBottomSheet.TAG)
                    },
                    onSitePermissionsClick = { SettingsNavigator.navigate(this, SettingsDestination.SITE_SETTINGS) },
                    userScriptsStatus = userScriptsStatus,
                    onUserScriptsClick = { SettingsNavigator.navigate(this, SettingsDestination.USER_SCRIPTS) },
                    aboutSubtitle = aboutSubtitle,
                    hasUpdateBadge = hasUpdateBadge,
                    onAboutClick = { SettingsNavigator.navigate(this, SettingsDestination.ABOUT) }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        loadState()
    }

    private fun loadState() {
        currentSearchEngineName = preferences.searchEngine.displayName
        currentThemeName = when (preferences.themeMode) {
            BrowserPreferences.THEME_DARK -> "Dark"
            BrowserPreferences.THEME_LIGHT -> "Light"
            else -> "System Default"
        }
        userAgentText = UserAgentManager.getDisplayName(preferences.userAgentSpoofTemplate, preferences)
        userScriptsStatus = if (preferences.isGlobalScriptBlockingEnabled) {
            "Disabled (JavaScript blocked)"
        } else {
            "Manage custom userscripts & extensions"
        }

        val cachedUpdate = AppUpdateManager.getCachedUpdate(this)
        if (cachedUpdate != null) {
            aboutSubtitle = "Update available: ${cachedUpdate.tagName}"
            hasUpdateBadge = true
        } else {
            aboutSubtitle = "Version, release notes & update checker"
            hasUpdateBadge = false
        }
    }
}

@Composable
fun SettingsScreen(
    onBackClick: () -> Unit,
    searchEngineName: String,
    onSearchEngineClick: () -> Unit,
    themeName: String,
    onAppearanceClick: () -> Unit,
    onAutofillClick: () -> Unit,
    onVideoOptionsClick: () -> Unit,
    onDownloadSettingsClick: () -> Unit,
    onAccessibilityClick: () -> Unit,
    onShieldsClick: () -> Unit,
    userAgentText: String,
    onUserAgentClick: () -> Unit,
    onSitePermissionsClick: () -> Unit,
    userScriptsStatus: String,
    onUserScriptsClick: () -> Unit,
    aboutSubtitle: String,
    hasUpdateBadge: Boolean,
    onAboutClick: () -> Unit
) {
    val scrollState = rememberScrollState()

    Scaffold(
        topBar = {
            AppTopBar(
                title = "Settings",
                subtitle = "Customize Manta Browser",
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
            // Expressive Overview Banner
            CardContainer {
                ExpressiveGroupSurface(
                    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 18.dp, vertical = 16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Surface(
                            modifier = Modifier.size(48.dp),
                            shape = RoundedCornerShape(16.dp),
                            color = MaterialTheme.colorScheme.primary
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    painter = painterResource(id = R.drawable.ic_shield),
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onPrimary,
                                    modifier = Modifier.size(26.dp)
                                )
                            }
                        }

                        Spacer(modifier = Modifier.width(16.dp))

                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Manta Browser",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "$searchEngineName • $themeName theme • Shields active",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 2.dp)
                            )
                        }
                    }
                }
            }

            ExpressiveSectionHeader(
                title = "General",
                icon = Icons.Default.Tune
            )
            CardContainer {
                PreferenceItem(
                    title = "Search Engine",
                    subtitle = searchEngineName,
                    icon = Icons.Default.Search,
                    onClick = onSearchEngineClick
                )

                PreferenceItem(
                    title = "Appearance & Theme",
                    subtitle = themeName,
                    icon = Icons.Default.Palette,
                    onClick = onAppearanceClick
                )

                PreferenceItem(
                    title = "Autofill & Passwords",
                    subtitle = "System password manager and WebAuthn passkeys",
                    icon = Icons.Default.Lock,
                    onClick = onAutofillClick
                )

                PreferenceItem(
                    title = "Video & Media Playback",
                    subtitle = "Background playback and Picture-in-Picture",
                    icon = Icons.Default.PlayCircle,
                    onClick = onVideoOptionsClick
                )

                PreferenceItem(
                    title = "Downloads Settings",
                    subtitle = "Internal downloader and download behavior",
                    icon = Icons.Default.Download,
                    onClick = onDownloadSettingsClick
                )

                PreferenceItem(
                    title = "Accessibility & Gestures",
                    subtitle = "Pull to refresh, scroll to top, and biometric lock",
                    icon = Icons.Default.Accessibility,
                    onClick = onAccessibilityClick
                )
            }

            ExpressiveSectionHeader(
                title = "Privacy & Security",
                icon = Icons.Default.Shield
            )
            CardContainer {
                PreferenceItem(
                    title = "Shields & Privacy",
                    subtitle = "Adblock-rust, tracker blocking, HTTPS, and DoH",
                    icon = Icons.Default.Shield,
                    onClick = onShieldsClick
                )

                PreferenceItem(
                    title = "User-Agent Client",
                    subtitle = userAgentText,
                    icon = Icons.Default.Devices,
                    onClick = onUserAgentClick
                )

                PreferenceItem(
                    title = "Site Permissions",
                    subtitle = "Camera, microphone, location, and data per site",
                    icon = Icons.Default.Security,
                    onClick = onSitePermissionsClick
                )

                PreferenceItem(
                    title = "User Scripts",
                    subtitle = userScriptsStatus,
                    icon = Icons.Default.Code,
                    onClick = onUserScriptsClick
                )
            }

            ExpressiveSectionHeader(
                title = "About",
                icon = Icons.Default.Info
            )
            CardContainer {
                PreferenceItem(
                    title = "About Manta Browser",
                    subtitle = aboutSubtitle,
                    icon = Icons.Default.Info,
                    trailingContent = if (hasUpdateBadge) {
                        {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(MaterialTheme.colorScheme.primary)
                                    .padding(horizontal = 10.dp, vertical = 4.dp)
                            ) {
                                Text(
                                    text = "Update",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onPrimary,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    } else null,
                    onClick = onAboutClick
                )
            }
        }
    }
}
