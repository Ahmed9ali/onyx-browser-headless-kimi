/*
 * Copyright (c) 2025 DuckDuckGo
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.onyx.browser.automation

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color as AndroidColor
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.core.view.WindowCompat

class AutomationActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Initialize the repository and engine when the activity opens
        VaultRepository.init(applicationContext)
        AutomationEngine.init(applicationContext)

        val isLight = resolveIsLight(applicationContext)

        setContent {
            AutomationThemeWrapper(isLightMode = isLight) {
                val view = LocalView.current
                if (!view.isInEditMode) {
                    SideEffect {
                        // Status Bar
                        window.statusBarColor = if (isLight) {
                            AndroidColor.parseColor("#FFFFFF")
                        } else {
                            AndroidColor.parseColor("#1C1C1E")
                        }
                        // Navigation Bar
                        window.navigationBarColor = if (isLight) {
                            AndroidColor.parseColor("#F2F2F7")
                        } else {
                            AndroidColor.parseColor("#111111")
                        }
                        // Light/Dark Icons
                        val controller = WindowCompat.getInsetsController(window, view)
                        controller.isAppearanceLightStatusBars = isLight
                        controller.isAppearanceLightNavigationBars = isLight
                    }
                }

                // Launch the Navigation Graph
                AutomationNavHost(onBack = { finish() })
            }
        }
    }
}

fun resolveIsLight(context: Context): Boolean {
    return try {
        !com.onyx.browser.data.preferences.BrowserPreferences.getInstance(context).isDarkMode()
    } catch (_: Exception) {
        val uiMode = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        uiMode != Configuration.UI_MODE_NIGHT_YES
    }
}

/**
 * Wraps automation UI in the Onyx theme, forced to the app's Light/Dark setting.
 */
@Composable
fun AutomationThemeWrapper(
    isLightMode: Boolean,
    content: @Composable () -> Unit,
) {
    com.onyx.browser.ui.theme.OnyxTheme(darkTheme = !isLightMode) {
        ProvideTextStyle(value = TextStyle(color = AutomationTheme.colors.text.primary)) {
            content()
        }
    }
}
