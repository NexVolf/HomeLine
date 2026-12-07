package com.localcall.app.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.localcall.app.ui.theme.LocalCallColors
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

fun initialsFor(name: String): String {
    val parts = name.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    return when {
        parts.isEmpty() -> "?"
        parts.size == 1 -> parts[0].take(2).uppercase(Locale.getDefault())
        else -> "${parts.first().first()}${parts.last().first()}".uppercase(Locale.getDefault())
    }
}

fun parseHexAvatarColor(hex: String?): Color? {
    val clean = hex?.trim()?.removePrefix("#") ?: return null
    if (clean.length != 6) return null
    val rgb = clean.toLongOrNull(16) ?: return null
    return Color((0xFF000000L or rgb).toInt())
}

/**
 * Apple-style initials avatar with optional hex background color and online indicator dot.
 */
@Composable
fun InitialsAvatar(
    name: String,
    seed: String,
    size: Dp = 44.dp,
    fontSize: TextUnit = (size.value * 0.36f).sp,
    isOnline: Boolean? = null,
    avatarColor: String? = null,
    modifier: Modifier = Modifier
) {
    val initials = initialsFor(name)
    val parsedColor = parseHexAvatarColor(avatarColor)
    val bg = parsedColor ?: LocalCallColors.SecondarySurface
    val textColor = if (parsedColor != null && parsedColor.luminance() < 0.45f) {
        Color.White
    } else {
        LocalCallColors.TextPrimary
    }

    Box(modifier = modifier.size(size)) {
        Box(
            modifier = Modifier
                .matchParentSize()
                .clip(CircleShape)
                .background(bg)
                .border(0.5.dp, LocalCallColors.Hairline, CircleShape),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = initials,
                color = textColor,
                fontSize = fontSize,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1
            )
        }

        if (isOnline != null) {
            val dotSize = (size * 0.26f).coerceAtLeast(10.dp).coerceAtMost(14.dp)
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .size(dotSize)
                    .clip(CircleShape)
                    .background(if (isOnline) LocalCallColors.Green else LocalCallColors.OfflineDot)
                    .border(2.dp, LocalCallColors.Background, CircleShape)
            )
        }
    }
}

/**
 * Minimal 4-bar cellular-style signal indicator (active #3C3C43 90%, inactive #D1D1D6).
 * Displays a faint grey dash when peer is offline (bars == null).
 */
@Composable
fun SignalBars(
    bars: Int?,
    modifier: Modifier = Modifier
) {
    val activeColor = Color(0xE63C3C43)
    val inactiveColor = Color(0xFFD1D1D6)

    if (bars == null) {
        Text(
            text = "–",
            color = LocalCallColors.TextTertiary,
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            modifier = modifier.semantics { contentDescription = "Offline" }
        )
        return
    }

    val clamped = bars.coerceIn(0, 4)
    val heights = listOf(4.dp, 7.dp, 10.dp, 14.dp)
    Row(
        modifier = modifier
            .height(14.dp)
            .semantics { contentDescription = "Link quality $clamped of 4 bars" },
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.Bottom
    ) {
        for (i in 0 until 4) {
            Box(
                modifier = Modifier
                    .width(2.5.dp)
                    .height(heights[i])
                    .clip(RoundedCornerShape(1.5.dp))
                    .background(if (i < clamped) activeColor else inactiveColor)
            )
        }
    }
}

@Composable
fun IosSectionHeader(
    title: String,
    modifier: Modifier = Modifier
) {
    Text(
        text = title.uppercase(Locale.getDefault()),
        color = LocalCallColors.TextSecondary,
        fontSize = 12.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.5.sp,
        modifier = modifier.padding(horizontal = 20.dp, vertical = 8.dp)
    )
}

@Composable
fun IosSectionCard(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
        shape = RoundedCornerShape(14.dp),
        color = LocalCallColors.SecondarySurface,
        border = BorderStroke(0.5.dp, LocalCallColors.Hairline),
        shadowElevation = 0.dp,
        tonalElevation = 0.dp
    ) {
        Column(content = content)
    }
}

@Composable
fun IosDivider(insetStart: Dp = 16.dp) {
    HorizontalDivider(
        modifier = Modifier.padding(start = insetStart),
        thickness = 0.5.dp,
        color = LocalCallColors.Hairline
    )
}

@Composable
fun IosSearchBar(
    query: String,
    onQueryChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .height(42.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(LocalCallColors.SearchField)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = Icons.Outlined.Search,
            contentDescription = null,
            tint = LocalCallColors.TextSecondary,
            modifier = Modifier.size(19.dp)
        )
        Spacer(Modifier.width(8.dp))
        Box(
            modifier = Modifier.weight(1f),
            contentAlignment = Alignment.CenterStart
        ) {
            if (query.isEmpty()) {
                Text(
                    text = placeholder,
                    color = LocalCallColors.TextTertiary,
                    fontSize = 16.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            BasicTextField(
                value = query,
                onValueChange = onQueryChange,
                singleLine = true,
                textStyle = TextStyle(
                    color = LocalCallColors.TextPrimary,
                    fontSize = 16.sp
                ),
                cursorBrush = SolidColor(LocalCallColors.TextPrimary),
                modifier = Modifier.fillMaxWidth()
            )
        }
        if (query.isNotEmpty()) {
            IconButton(
                onClick = { onQueryChange("") },
                modifier = Modifier.size(28.dp)
            ) {
                Icon(
                    imageVector = Icons.Outlined.Close,
                    contentDescription = "Clear search",
                    tint = LocalCallColors.TextSecondary,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun RoundCallControlButton(
    icon: ImageVector,
    label: String,
    backgroundColor: Color,
    iconTint: Color,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
    size: Dp = 66.dp,
    labelColor: Color = LocalCallColors.TextPrimary,
    borderColor: Color? = LocalCallColors.Hairline,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Surface(
            modifier = Modifier
                .size(size)
                .clip(CircleShape)
                .combinedClickable(
                    onClick = onClick,
                    onLongClick = onLongClick
                ),
            shape = CircleShape,
            color = backgroundColor,
            shadowElevation = 0.dp,
            tonalElevation = 0.dp,
            border = borderColor?.let { BorderStroke(0.5.dp, it) }
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = icon,
                    contentDescription = label,
                    tint = iconTint,
                    modifier = Modifier.size(size * 0.42f)
                )
            }
        }
        Text(
            text = label,
            color = labelColor,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1
        )
    }
}

fun formatDuration(seconds: Long): String {
    val safe = seconds.coerceAtLeast(0L)
    val mins = safe / 60L
    val secs = safe % 60L
    return String.format(Locale.US, "%02d:%02d", mins, secs)
}

fun formatCallTimestamp(timestampMs: Long): String {
    val now = Calendar.getInstance()
    val then = Calendar.getInstance().apply { timeInMillis = timestampMs }
    val timeFmt = SimpleDateFormat("HH:mm", Locale.getDefault())
    val sameDay = now.get(Calendar.YEAR) == then.get(Calendar.YEAR) &&
        now.get(Calendar.DAY_OF_YEAR) == then.get(Calendar.DAY_OF_YEAR)
    if (sameDay) {
        return timeFmt.format(Date(timestampMs))
    }

    now.add(Calendar.DAY_OF_YEAR, -1)
    val yesterday = now.get(Calendar.YEAR) == then.get(Calendar.YEAR) &&
        now.get(Calendar.DAY_OF_YEAR) == then.get(Calendar.DAY_OF_YEAR)
    if (yesterday) {
        return "Yesterday, ${timeFmt.format(Date(timestampMs))}"
    }

    val dateFmt = SimpleDateFormat("MMM d, HH:mm", Locale.getDefault())
    return dateFmt.format(Date(timestampMs))
}
