package com.onyx.browser.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchColors
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * Material 3 Expressive Grouped Switch Preference Item.
 *
 * Features spring-animated icon badge shape morphing, tonal surface container,
 * and an expressive M3 Switch with check/close thumb icons.
 */
@Composable
fun SwitchPreference(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    icon: ImageVector? = null,
    iconResId: Int? = null,
    enabled: Boolean = true,
    position: GroupPosition = GroupPosition.AUTO
) {
    val iconCornerRadius by animateDpAsState(
        targetValue = if (checked) 16.dp else 12.dp,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMediumLow
        ),
        label = "switch_icon_corner"
    )
    val iconContainerColor by animateColorAsState(
        targetValue = if (checked) {
            MaterialTheme.colorScheme.primary.copy(alpha = 0.18f)
        } else {
            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.8f)
        },
        label = "switch_icon_bg"
    )
    val iconTint by animateColorAsState(
        targetValue = if (checked) {
            MaterialTheme.colorScheme.primary
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        },
        label = "switch_icon_tint"
    )

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .alpha(if (enabled) 1f else 0.5f),
        shape = position.toShape(),
        color = MaterialTheme.colorScheme.surface
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .toggleable(
                    value = checked,
                    enabled = enabled,
                    role = Role.Switch,
                    onValueChange = onCheckedChange
                )
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (icon != null || iconResId != null) {
                Surface(
                    modifier = Modifier.size(42.dp),
                    shape = RoundedCornerShape(iconCornerRadius),
                    color = iconContainerColor
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        if (icon != null) {
                            Icon(
                                imageVector = icon,
                                contentDescription = null,
                                tint = iconTint,
                                modifier = Modifier.size(22.dp)
                            )
                        } else if (iconResId != null) {
                            Icon(
                                painter = painterResource(id = iconResId),
                                contentDescription = null,
                                tint = iconTint,
                                modifier = Modifier.size(22.dp)
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.width(16.dp))
            }

            Column(
                modifier = Modifier.weight(1f)
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                if (!subtitle.isNullOrEmpty()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.width(16.dp))

            Switch(
                checked = checked,
                onCheckedChange = null,
                enabled = enabled,
                thumbContent = {
                    Icon(
                        imageVector = if (checked) Icons.Default.Check else Icons.Default.Close,
                        contentDescription = null,
                        modifier = Modifier.size(SwitchDefaults.IconSize)
                    )
                },
                colors = appSwitchColors()
            )
        }
    }
}

/**
 * High-contrast Material 3 switch color palette ensuring unchecked switches remain
 * clearly visible across Light, Dark, and AMOLED themes (even on surfaceVariant cards).
 */
@Composable
fun appSwitchColors(): SwitchColors {
    val colorScheme = MaterialTheme.colorScheme
    return SwitchDefaults.colors(
        checkedThumbColor = colorScheme.onPrimary,
        checkedTrackColor = colorScheme.primary,
        checkedIconColor = colorScheme.primary,
        checkedBorderColor = Color.Transparent,
        uncheckedThumbColor = colorScheme.onSurfaceVariant,
        uncheckedTrackColor = colorScheme.onSurface.copy(alpha = 0.14f),
        uncheckedIconColor = colorScheme.surface,
        uncheckedBorderColor = colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
        disabledCheckedThumbColor = colorScheme.onPrimary.copy(alpha = 0.7f),
        disabledCheckedTrackColor = colorScheme.primary.copy(alpha = 0.38f),
        disabledCheckedIconColor = colorScheme.primary.copy(alpha = 0.5f),
        disabledCheckedBorderColor = Color.Transparent,
        disabledUncheckedThumbColor = colorScheme.onSurfaceVariant.copy(alpha = 0.45f),
        disabledUncheckedTrackColor = colorScheme.onSurface.copy(alpha = 0.08f),
        disabledUncheckedIconColor = colorScheme.surface.copy(alpha = 0.6f),
        disabledUncheckedBorderColor = colorScheme.onSurfaceVariant.copy(alpha = 0.38f)
    )
}

@Composable
fun OnyxSwitchPreference(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    icon: ImageVector? = null,
    iconResId: Int? = null,
    enabled: Boolean = true
) = SwitchPreference(
    title = title,
    checked = checked,
    onCheckedChange = onCheckedChange,
    modifier = modifier,
    subtitle = subtitle,
    icon = icon,
    iconResId = iconResId,
    enabled = enabled
)
