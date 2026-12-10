package com.onyx.browser.ui.settings.appearance

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BrightnessAuto
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ColorLens
import androidx.compose.material.icons.filled.Contrast
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.LightMode
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.ViewAgenda
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import com.onyx.browser.data.preferences.BrowserPreferences
import com.onyx.browser.ui.components.AppTopBar
import com.onyx.browser.ui.components.CardContainer
import com.onyx.browser.ui.components.ExpressiveGroupSurface
import com.onyx.browser.ui.components.ExpressiveSectionHeader
import com.onyx.browser.ui.components.PreferenceItem
import com.onyx.browser.ui.components.SwitchPreference
import com.onyx.browser.ui.theme.AccentColorManager
import com.onyx.browser.ui.theme.OnyxTheme

class AppearanceActivity : ComponentActivity() {

    private lateinit var preferences: BrowserPreferences
    private var selectedThemeMode by mutableIntStateOf(BrowserPreferences.THEME_SYSTEM)
    private var isForceDarkMode by mutableStateOf(false)
    private var selectedAccentHex by mutableStateOf(BrowserPreferences.DEFAULT_ACCENT_HEX)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)

        preferences = BrowserPreferences.getInstance(this)
        selectedThemeMode = preferences.themeMode
        isForceDarkMode = preferences.isForceDarkModeEnabled
        selectedAccentHex = preferences.accentColorHex

        setContent {
            val isDark = when (selectedThemeMode) {
                BrowserPreferences.THEME_DARK -> true
                BrowserPreferences.THEME_LIGHT -> false
                else -> isSystemInDarkTheme()
            }

            val accentColor = try {
                Color(android.graphics.Color.parseColor(selectedAccentHex))
            } catch (_: Exception) {
                null
            }

            OnyxTheme(darkTheme = isDark, isAmoled = false, accentColor = accentColor) {
                AppearanceScreen(
                    onBackClick = { finish() },
                    selectedTheme = selectedThemeMode,
                    onThemeSelect = { mode ->
                        if (preferences.themeMode != mode) {
                            preferences.themeMode = mode
                            preferences.applyTheme()
                            selectedThemeMode = mode
                        }
                    },
                    selectedAccent = selectedAccentHex,
                    onAccentSelect = { preset ->
                        preferences.accentColorPreset = preset.id
                        preferences.accentColorHex = preset.hex
                        selectedAccentHex = preset.hex
                    },
                    onAddressBarSettingsClick = {
                        startActivity(Intent(this, AddressBarSettingsActivity::class.java))
                    },
                    isForceDarkMode = isForceDarkMode,
                    onForceDarkModeChange = { enabled ->
                        isForceDarkMode = enabled
                        preferences.isForceDarkModeEnabled = enabled
                    }
                )
            }
        }
    }
}

@Composable
fun AppearanceScreen(
    onBackClick: () -> Unit,
    selectedTheme: Int,
    onThemeSelect: (Int) -> Unit,
    selectedAccent: String,
    onAccentSelect: (com.onyx.browser.ui.theme.AccentPreset) -> Unit,
    onAddressBarSettingsClick: () -> Unit,
    isForceDarkMode: Boolean,
    onForceDarkModeChange: (Boolean) -> Unit
) {
    val scrollState = rememberScrollState()
    val activePresetName = AccentColorManager.PRESETS
        .firstOrNull { it.hex.equals(selectedAccent, ignoreCase = true) }
        ?.name ?: "Custom"

    Scaffold(
        topBar = {
            AppTopBar(
                title = "Appearance & Theme",
                subtitle = "Colors, dark mode & toolbar layout",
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
                title = "Theme Mode",
                icon = Icons.Default.Palette
            )

            // Material 3 Expressive Segmented Horizontal Group
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp)
                    .clip(RoundedCornerShape(24.dp)),
                horizontalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                ThemeCard(
                    title = "System",
                    icon = Icons.Default.BrightnessAuto,
                    isSelected = selectedTheme == BrowserPreferences.THEME_SYSTEM,
                    shape = RoundedCornerShape(
                        topStart = 24.dp,
                        bottomStart = 24.dp,
                        topEnd = 6.dp,
                        bottomEnd = 6.dp
                    ),
                    onClick = { onThemeSelect(BrowserPreferences.THEME_SYSTEM) },
                    modifier = Modifier.weight(1f)
                )

                ThemeCard(
                    title = "Dark",
                    icon = Icons.Default.DarkMode,
                    isSelected = selectedTheme == BrowserPreferences.THEME_DARK,
                    shape = RoundedCornerShape(6.dp),
                    onClick = { onThemeSelect(BrowserPreferences.THEME_DARK) },
                    modifier = Modifier.weight(1f)
                )

                ThemeCard(
                    title = "Light",
                    icon = Icons.Default.LightMode,
                    isSelected = selectedTheme == BrowserPreferences.THEME_LIGHT,
                    shape = RoundedCornerShape(
                        topStart = 6.dp,
                        bottomStart = 6.dp,
                        topEnd = 24.dp,
                        bottomEnd = 24.dp
                    ),
                    onClick = { onThemeSelect(BrowserPreferences.THEME_LIGHT) },
                    modifier = Modifier.weight(1f)
                )
            }

            ExpressiveSectionHeader(
                title = "Accent Color",
                icon = Icons.Default.ColorLens,
                trailingContent = {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
                    ) {
                        Text(
                            text = activePresetName,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                        )
                    }
                }
            )
            CardContainer {
                ExpressiveGroupSurface {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 18.dp, vertical = 18.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        AccentColorManager.PRESETS.forEach { preset ->
                            val presetColor = Color(android.graphics.Color.parseColor(preset.hex))
                            val isSelected = selectedAccent.equals(preset.hex, ignoreCase = true)
                            val cornerRadius by animateDpAsState(
                                targetValue = if (isSelected) 13.dp else 20.dp,
                                animationSpec = spring(
                                    dampingRatio = Spring.DampingRatioMediumBouncy,
                                    stiffness = Spring.StiffnessMedium
                                ),
                                label = "swatch_corner"
                            )

                            Box(
                                modifier = Modifier
                                    .size(40.dp)
                                    .clip(RoundedCornerShape(cornerRadius))
                                    .background(presetColor)
                                    .clickable { onAccentSelect(preset) },
                                contentAlignment = Alignment.Center
                            ) {
                                if (isSelected) {
                                    Icon(
                                        imageVector = Icons.Default.Check,
                                        contentDescription = preset.name,
                                        tint = Color.White,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }

            ExpressiveSectionHeader(
                title = "Layout & Navigation",
                icon = Icons.Default.ViewAgenda
            )
            CardContainer {
                PreferenceItem(
                    title = "Address Bar Customization",
                    subtitle = "Adjust address bar position (Top / Bottom) and toolbar behavior",
                    icon = Icons.Default.ViewAgenda,
                    onClick = onAddressBarSettingsClick
                )
            }

            ExpressiveSectionHeader(
                title = "Web Content",
                icon = Icons.Default.Contrast
            )
            CardContainer {
                SwitchPreference(
                    title = "Force Dark Mode for Web Contents",
                    subtitle = "Automatically convert light websites to dark theme",
                    icon = Icons.Default.DarkMode,
                    checked = isForceDarkMode,
                    onCheckedChange = onForceDarkModeChange
                )
            }
        }
    }
}

@Composable
private fun ThemeCard(
    title: String,
    icon: ImageVector,
    isSelected: Boolean,
    shape: Shape,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val activeColor = MaterialTheme.colorScheme.primary
    val containerColor by animateColorAsState(
        targetValue = if (isSelected) {
            activeColor.copy(alpha = 0.16f)
        } else {
            MaterialTheme.colorScheme.surface
        },
        label = "theme_card_bg"
    )
    val iconContainerShape by animateDpAsState(
        targetValue = if (isSelected) 14.dp else 22.dp,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMediumLow
        ),
        label = "theme_icon_shape"
    )

    Surface(
        modifier = modifier
            .clip(shape)
            .clickable(onClick = onClick),
        shape = shape,
        color = containerColor,
        border = if (isSelected) BorderStroke(1.5.dp, activeColor) else null
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 18.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Surface(
                modifier = Modifier.size(44.dp),
                shape = RoundedCornerShape(iconContainerShape),
                color = if (isSelected) activeColor else MaterialTheme.colorScheme.surfaceVariant
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = icon,
                        contentDescription = title,
                        tint = if (isSelected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.SemiBold,
                color = if (isSelected) activeColor else MaterialTheme.colorScheme.onSurface
            )
        }
    }
}
