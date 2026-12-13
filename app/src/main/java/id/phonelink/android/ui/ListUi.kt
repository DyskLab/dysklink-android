package id.phonelink.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.layout
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * The list style used across the app: rows grouped in one card, each with a colored icon tile, a title, and one
 * short line. The same language as the Mac app.
 */
object TileColor {
    val Green = Color(0xFF25A645)
    val Red = Color(0xFFFF453A)
    val Blue = Color(0xFF0A84FF)
    /** A blue that white text reads on at 4.5:1 or more (the Mac's selection blue). */
    val BlueDeep = Color(0xFF0A66E0)
    val Purple = Color(0xFFBF5AF2)
    val Orange = Color(0xFFCE7D00)
    val Teal = Color(0xFF2B9EB2)
    val Cyan = Color(0xFF1A9AD5)
    val Gray = Color(0xFF8E8E93)
}

/** A solid rounded square with a white icon on it. */
@Composable
fun IconTile(icon: ImageVector, color: Color, size: Dp = 32.dp, modifier: Modifier = Modifier) {
    Box(
        modifier.size(size).clip(RoundedCornerShape(size * 0.28f)).background(color),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = null, tint = Color.White, modifier = Modifier.size(size * 0.56f))
    }
}

/** The small heading over a group, in sentence case. */
@Composable
fun GroupLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        color = Palette.TextSecondary,
        fontSize = 13.sp,
        fontWeight = FontWeight.SemiBold,
        modifier = modifier.padding(start = 4.dp, bottom = 8.dp, top = 4.dp),
    )
}

/** A big page title with one line under it. */
@Composable
fun PageTitle(title: String, subtitle: String? = null) {
    Column(Modifier.padding(bottom = 16.dp)) {
        Text(title, color = Palette.TextPrimary, fontSize = 30.sp, fontWeight = FontWeight.Bold)
        if (subtitle != null) Text(subtitle, color = Palette.TextSecondary, fontSize = 14.sp)
    }
}

/**
 * Rows in one rounded card. A row draws a thin line under itself, inset past its icon; the last pixel row of the
 * group is cut off, so the last line never shows.
 */
@Composable
fun ListGroup(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val shape = RoundedCornerShape(18.dp)
    Column(
        modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Palette.Panel.copy(alpha = 0.9f))
            .border(1.dp, Palette.Stroke, shape)
            .layout { measurable, constraints ->
                val placeable = measurable.measure(constraints)
                layout(placeable.width, (placeable.height - 1).coerceAtLeast(0)) { placeable.place(0, 0) }
            },
        content = content,
    )
}

@Composable
private fun RowDivider(inset: Dp): Modifier {
    val line = Palette.Stroke
    return Modifier.drawBehind {
        val y = size.height - 0.5f
        drawLine(line, Offset(inset.toPx(), y), Offset(size.width, y), 1.dp.toPx())
    }
}

/** One row: icon tile, title, a line of detail, and whatever is on the right (a chevron when it opens something). */
@Composable
fun ListRow(
    icon: ImageVector,
    tile: Color,
    title: String,
    subtitle: String? = null,
    onClick: (() -> Unit)? = null,
    chevron: Boolean = onClick != null,
    trailing: (@Composable RowScope.() -> Unit)? = null,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .then(RowDivider(inset = 58.dp))
            .heightIn(min = 56.dp)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconTile(icon, tile)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(title, color = Palette.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (subtitle != null) {
                Text(subtitle, color = Palette.TextSecondary, fontSize = 12.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (trailing != null) {
            Spacer(Modifier.width(8.dp))
            trailing()
        }
        if (chevron) {
            Spacer(Modifier.width(6.dp))
            Text("›", color = Palette.TextFaint, fontSize = 22.sp)
        }
    }
}

/** A row with a switch; the whole row turns it. */
@Composable
fun ToggleRow(
    icon: ImageVector,
    tile: Color,
    title: String,
    subtitle: String? = null,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
) {
    ListRow(icon, tile, title, subtitle, onClick = { onChange(!checked) }, chevron = false) {
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

/** Text that explains a group, under it and outside the card. */
@Composable
fun GroupNote(text: String, color: Color = Palette.TextSecondary) {
    Text(text, color = color, fontSize = 12.sp, lineHeight = 17.sp, modifier = Modifier.padding(start = 6.dp, end = 6.dp, top = 8.dp))
}

/** The tile color for one of the accents the older cards pass in. */
@Composable
fun tileFor(accent: Color): Color = when (accent) {
    Palette.Mint -> TileColor.Green
    Palette.Sky -> TileColor.Cyan
    Palette.Violet -> TileColor.Purple
    Palette.Amber -> TileColor.Orange
    Palette.Coral -> TileColor.Red
    else -> TileColor.Gray
}
