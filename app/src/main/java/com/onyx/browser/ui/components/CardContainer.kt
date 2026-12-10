package com.onyx.browser.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Defines the position of an item inside a Material 3 Expressive grouped list.
 *
 * - [AUTO]: Used when placed inside [CardContainer], where the container clips outer edges to 24.dp
 *   and individual items use 6.dp inner corners with a 2.dp vertical gap.
 * - [SINGLE]: Standalone item with 24.dp corners on all four corners.
 * - [TOP]: First item in a group (24.dp top corners, 6.dp bottom corners).
 * - [MIDDLE]: Middle item in a group (6.dp corners on all sides).
 * - [BOTTOM]: Last item in a group (6.dp top corners, 24.dp bottom corners).
 */
enum class GroupPosition {
    AUTO,
    SINGLE,
    TOP,
    MIDDLE,
    BOTTOM
}

fun GroupPosition.toShape(
    outerRadius: Dp = 24.dp,
    innerRadius: Dp = 6.dp
): Shape = when (this) {
    GroupPosition.SINGLE -> RoundedCornerShape(outerRadius)
    GroupPosition.TOP -> RoundedCornerShape(
        topStart = outerRadius,
        topEnd = outerRadius,
        bottomStart = innerRadius,
        bottomEnd = innerRadius
    )
    GroupPosition.MIDDLE -> RoundedCornerShape(innerRadius)
    GroupPosition.BOTTOM -> RoundedCornerShape(
        topStart = innerRadius,
        topEnd = innerRadius,
        bottomStart = outerRadius,
        bottomEnd = outerRadius
    )
    GroupPosition.AUTO -> RoundedCornerShape(innerRadius)
}

fun groupPositionFor(index: Int, totalCount: Int): GroupPosition = when {
    totalCount <= 1 -> GroupPosition.SINGLE
    index == 0 -> GroupPosition.TOP
    index == totalCount - 1 -> GroupPosition.BOTTOM
    else -> GroupPosition.MIDDLE
}

/**
 * Material 3 Expressive grouped list container.
 *
 * Clips the outer group bounds to a 24.dp expressive squircle while separating
 * child list items with a 2.dp vertical gap and 6.dp inner item corners.
 */
@Composable
fun CardContainer(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp)
            .clip(RoundedCornerShape(24.dp)),
        verticalArrangement = Arrangement.spacedBy(2.dp),
        content = content
    )
}

/**
 * Expressive surface block for custom (non-PreferenceItem) content inside a [CardContainer]
 * or standalone in a grouped list.
 */
@Composable
fun ExpressiveGroupSurface(
    modifier: Modifier = Modifier,
    position: GroupPosition = GroupPosition.AUTO,
    color: Color = MaterialTheme.colorScheme.surface,
    content: @Composable ColumnScope.() -> Unit
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = position.toShape(),
        color = color
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            content = content
        )
    }
}

/**
 * Material 3 Expressive category section header with optional leading icon badge
 * and optional trailing action or badge slot.
 */
@Composable
fun ExpressiveSectionHeader(
    title: String,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    trailingContent: (@Composable () -> Unit)? = null
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 24.dp, end = 20.dp, top = 18.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(16.dp)
            )
            Spacer(modifier = Modifier.width(8.dp))
        }
        Text(
            text = title,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.weight(1f)
        )
        if (trailingContent != null) {
            trailingContent()
        }
    }
}

@Composable
fun OnyxCardContainer(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) = CardContainer(modifier, content)
