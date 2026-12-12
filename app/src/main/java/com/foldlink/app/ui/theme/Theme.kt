package com.foldlink.app.ui.theme

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

object FoldLinkColors {
    // Material 3 Expressive dark surface hierarchy
    val LauncherBg = Color(0xFF14171E)
    val SearchPillBg = Color(0xFF242834)
    val ChevronCircleBg = Color(0xFF33394A)
    val CanvasBg = Color(0xFF101318)
    val SidebarBg = Color(0xFF181C24)
    val SurfaceContainerLow = Color(0xFF1B1F29)
    val SurfaceCard = Color(0xFF212633)
    val SurfaceElevated = Color(0xFF2B3140)
    val SurfaceContainerHighest = Color(0xFF343B4D)
    val BorderSubtle = Color(0xFF343B4B)
    val PrimaryCyan = Color(0xFF8AB4F8)
    val AccentIndigo = Color(0xFFA8C7FA)
    val SamsungBlue = Color(0xFF38BDF8)
    val FoldGold = Color(0xFFFBBF24)
    val SuccessGreen = Color(0xFF34D399)
    val DangerRed = Color(0xFFF87171)
    val TextPrimary = Color(0xFFE8EAED)
    val TextSecondary = Color(0xFF9AA0A6)
}

private val DarkPalette = darkColorScheme(
    primary = FoldLinkColors.PrimaryCyan,
    onPrimary = Color(0xFF062E6F),
    primaryContainer = Color(0xFF0842A0),
    onPrimaryContainer = Color(0xFFD3E3FD),
    secondary = FoldLinkColors.SamsungBlue,
    onSecondary = Color(0xFF041E30),
    secondaryContainer = Color(0xFF1F3352),
    onSecondaryContainer = Color(0xFFD3E3FD),
    tertiary = FoldLinkColors.SuccessGreen,
    background = FoldLinkColors.LauncherBg,
    onBackground = FoldLinkColors.TextPrimary,
    surface = FoldLinkColors.SurfaceCard,
    onSurface = FoldLinkColors.TextPrimary,
    surfaceVariant = FoldLinkColors.SurfaceElevated,
    onSurfaceVariant = FoldLinkColors.TextSecondary,
    surfaceContainerLow = FoldLinkColors.SurfaceContainerLow,
    surfaceContainer = FoldLinkColors.SurfaceCard,
    surfaceContainerHigh = FoldLinkColors.SurfaceElevated,
    surfaceContainerHighest = FoldLinkColors.SurfaceContainerHighest,
    outline = FoldLinkColors.BorderSubtle,
    error = FoldLinkColors.DangerRed,
    onError = Color.White
)

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun FoldLinkTheme(content: @Composable () -> Unit) {
    MaterialExpressiveTheme(
        colorScheme = DarkPalette,
        motionScheme = MotionScheme.expressive(),
        content = content
    )
}

/**
 * Material 3 Expressive segmented list corner shape for item [index] in a group of [count].
 * Outer corners are 22.dp; inner adjacent corners are 6.dp separated by a 2.dp gap.
 */
fun segmentedItemShape(index: Int, count: Int): Shape {
    val outer = 22.dp
    val inner = 6.dp
    return when {
        count <= 1 -> RoundedCornerShape(outer)
        index == 0 -> RoundedCornerShape(topStart = outer, topEnd = outer, bottomStart = inner, bottomEnd = inner)
        index == count - 1 -> RoundedCornerShape(topStart = inner, topEnd = inner, bottomStart = outer, bottomEnd = outer)
        else -> RoundedCornerShape(inner)
    }
}

@Composable
fun SegmentedListColumn(
    modifier: Modifier = Modifier,
    title: String? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        if (!title.isNullOrBlank()) {
            Text(
                text = title,
                color = MaterialTheme.colorScheme.primary,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(start = 8.dp, bottom = 4.dp)
            )
        }
        content()
    }
}

@Composable
fun SegmentedListItem(
    index: Int,
    count: Int,
    headline: String,
    modifier: Modifier = Modifier,
    supportingText: String? = null,
    leadingContent: (@Composable () -> Unit)? = null,
    trailingContent: (@Composable () -> Unit)? = null,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainer,
    onClick: (() -> Unit)? = null
) {
    val shape = segmentedItemShape(index, count)
    val baseMod = modifier
        .fillMaxWidth()
        .clip(shape)
        .let { if (onClick != null) it.clickable(onClick = onClick) else it }

    ListItem(
        modifier = baseMod,
        colors = ListItemDefaults.colors(
            containerColor = containerColor,
            headlineColor = MaterialTheme.colorScheme.onSurface,
            supportingColor = MaterialTheme.colorScheme.onSurfaceVariant,
            leadingIconColor = MaterialTheme.colorScheme.primary,
            trailingIconColor = MaterialTheme.colorScheme.onSurfaceVariant
        ),
        headlineContent = {
            Text(
                text = headline,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium
            )
        },
        supportingContent = supportingText?.let { sub ->
            {
                Text(
                    text = sub,
                    fontSize = 11.5.sp
                )
            }
        },
        leadingContent = leadingContent,
        trailingContent = trailingContent
    )
}

@Composable
fun SegmentedListSwitchItem(
    index: Int,
    count: Int,
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    supportingText: String? = null,
    leadingContent: (@Composable () -> Unit)? = null
) {
    SegmentedListItem(
        index = index,
        count = count,
        headline = label,
        supportingText = supportingText,
        leadingContent = leadingContent,
        trailingContent = {
            Switch(
                checked = checked,
                onCheckedChange = onCheckedChange
            )
        },
        onClick = { onCheckedChange(!checked) }
    )
}
