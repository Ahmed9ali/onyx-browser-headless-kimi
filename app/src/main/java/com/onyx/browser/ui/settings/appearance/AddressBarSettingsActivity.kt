package com.onyx.browser.ui.settings.appearance

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.animation.animateColorAsState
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.UnfoldLess
import androidx.compose.material.icons.filled.ViewAgenda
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import com.onyx.browser.data.preferences.BrowserPreferences
import com.onyx.browser.ui.components.AppTopBar
import com.onyx.browser.ui.components.CardContainer
import com.onyx.browser.ui.components.ExpressiveSectionHeader
import com.onyx.browser.ui.components.SwitchPreference
import com.onyx.browser.ui.theme.OnyxTheme

class AddressBarSettingsActivity : ComponentActivity() {

    private lateinit var preferences: BrowserPreferences
    private var isAddressBarAtBottom by mutableStateOf(false)
    private var isHomeReplacedWithRefresh by mutableStateOf(false)
    private var isAutoHideToolbar by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)

        preferences = BrowserPreferences.getInstance(this)
        isAddressBarAtBottom = preferences.isAddressBarAtBottom
        isHomeReplacedWithRefresh = preferences.isHomeReplacedWithRefresh
        isAutoHideToolbar = preferences.isAutoHideToolbarEnabled

        setContent {
            val isDark = when (preferences.themeMode) {
                BrowserPreferences.THEME_DARK -> true
                BrowserPreferences.THEME_LIGHT -> false
                else -> isSystemInDarkTheme()
            }

            OnyxTheme(darkTheme = isDark, isAmoled = false) {
                AddressBarSettingsScreen(
                    onBackClick = { finish() },
                    isBottom = isAddressBarAtBottom,
                    onPositionSelect = { atBottom ->
                        isAddressBarAtBottom = atBottom
                        preferences.isAddressBarAtBottom = atBottom
                    },
                    isHomeRefresh = isHomeReplacedWithRefresh,
                    onHomeRefreshChange = { enabled ->
                        isHomeReplacedWithRefresh = enabled
                        preferences.isHomeReplacedWithRefresh = enabled
                    },
                    isAutoHide = isAutoHideToolbar,
                    onAutoHideChange = { enabled ->
                        isAutoHideToolbar = enabled
                        preferences.isAutoHideToolbarEnabled = enabled
                    }
                )
            }
        }
    }
}

@Composable
fun AddressBarSettingsScreen(
    onBackClick: () -> Unit,
    isBottom: Boolean,
    onPositionSelect: (Boolean) -> Unit,
    isHomeRefresh: Boolean,
    onHomeRefreshChange: (Boolean) -> Unit,
    isAutoHide: Boolean,
    onAutoHideChange: (Boolean) -> Unit
) {
    val scrollState = rememberScrollState()

    Scaffold(
        topBar = {
            AppTopBar(
                title = "Address Bar Position",
                subtitle = "Toolbar placement & behavior",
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
                title = "Placement",
                icon = Icons.Default.ViewAgenda
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp)
                    .clip(RoundedCornerShape(24.dp)),
                horizontalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                AddressBarPositionCard(
                    title = "Top",
                    subtitle = "Classic desktop style",
                    isAddressBarBottom = false,
                    isSelected = !isBottom,
                    shape = RoundedCornerShape(
                        topStart = 24.dp,
                        bottomStart = 24.dp,
                        topEnd = 6.dp,
                        bottomEnd = 6.dp
                    ),
                    onClick = { onPositionSelect(false) },
                    modifier = Modifier.weight(1f)
                )

                AddressBarPositionCard(
                    title = "Bottom",
                    subtitle = "One-hand thumb friendly",
                    isAddressBarBottom = true,
                    isSelected = isBottom,
                    shape = RoundedCornerShape(
                        topStart = 6.dp,
                        bottomStart = 6.dp,
                        topEnd = 24.dp,
                        bottomEnd = 24.dp
                    ),
                    onClick = { onPositionSelect(true) },
                    modifier = Modifier.weight(1f)
                )
            }

            ExpressiveSectionHeader(
                title = "Toolbar Controls",
                icon = Icons.Default.Tune
            )
            CardContainer {
                SwitchPreference(
                    title = "Replace Home with Refresh",
                    subtitle = "Display reload action instead of home button on the address bar",
                    icon = Icons.Default.Refresh,
                    checked = isHomeRefresh,
                    onCheckedChange = onHomeRefreshChange
                )

                SwitchPreference(
                    title = "Auto-Hide Toolbar on Scroll",
                    subtitle = "Dynamically collapse the address bar when scrolling down webpages",
                    icon = Icons.Default.UnfoldLess,
                    checked = isAutoHide,
                    onCheckedChange = onAutoHideChange
                )
            }
        }
    }
}

@Composable
private fun AddressBarPositionCard(
    title: String,
    subtitle: String,
    isAddressBarBottom: Boolean,
    isSelected: Boolean,
    shape: Shape,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val activeColor = MaterialTheme.colorScheme.primary
    val containerColor by animateColorAsState(
        targetValue = if (isSelected) {
            activeColor.copy(alpha = 0.14f)
        } else {
            MaterialTheme.colorScheme.surface
        },
        animationSpec = spring(),
        label = "containerColor"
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
                .padding(18.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // Phone Miniature Preview
            Box(
                modifier = Modifier
                    .width(76.dp)
                    .height(114.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .padding(4.dp)
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .clip(RoundedCornerShape(10.dp))
                        .background(MaterialTheme.colorScheme.background)
                )

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(16.dp)
                        .align(if (isAddressBarBottom) Alignment.BottomCenter else Alignment.TopCenter)
                        .padding(horizontal = 4.dp, vertical = 2.dp)
                        .clip(RoundedCornerShape(5.dp))
                        .background(if (isSelected) activeColor else MaterialTheme.colorScheme.outline)
                )
            }

            Spacer(modifier = Modifier.height(12.dp))

            Row(
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.SemiBold,
                    color = if (isSelected) activeColor else MaterialTheme.colorScheme.onSurface
                )

                if (isSelected) {
                    Spacer(modifier = Modifier.width(6.dp))
                    Box(
                        modifier = Modifier
                            .size(18.dp)
                            .clip(CircleShape)
                            .background(activeColor),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.Check,
                            contentDescription = "Selected",
                            tint = Color.White,
                            modifier = Modifier.size(12.dp)
                        )
                    }
                }
            }

            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp)
            )
        }
    }
}
