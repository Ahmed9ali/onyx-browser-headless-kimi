package com.onyx.browser.automation

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.graphics.Color

/**
 * Small color-token adapter so the automation screens (written against a
 * text / backgrounds / icons / brand token tree) follow the Onyx Material3 theme
 * and the user's accent color.
 */
class AutomationTextColors(
    val primary: Color,
    val secondary: Color,
    val disabled: Color,
    val destructive: Color,
)

class AutomationBackgroundColors(
    val background: Color,
    val surface: Color,
)

class AutomationIconColors(val primary: Color)

class AutomationBrandColors(val accentBlue: Color)

class AutomationColors(
    val text: AutomationTextColors,
    val backgrounds: AutomationBackgroundColors,
    val icons: AutomationIconColors,
    val brand: AutomationBrandColors,
)

object AutomationTheme {
    val colors: AutomationColors
        @Composable
        @ReadOnlyComposable
        get() {
            val cs = MaterialTheme.colorScheme
            return AutomationColors(
                text = AutomationTextColors(
                    primary = cs.onSurface,
                    secondary = cs.onSurfaceVariant,
                    disabled = cs.onSurface.copy(alpha = 0.38f),
                    destructive = cs.error,
                ),
                backgrounds = AutomationBackgroundColors(
                    background = cs.background,
                    surface = cs.surfaceVariant,
                ),
                icons = AutomationIconColors(primary = cs.onSurface),
                brand = AutomationBrandColors(accentBlue = cs.primary),
            )
        }
}
