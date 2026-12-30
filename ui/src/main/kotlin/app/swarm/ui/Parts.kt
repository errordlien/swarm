package app.swarm.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Swarm's icon: one cell and the three it's joined to. While it's [busy] they light up in turn. */
@Composable
fun SwarmMark(size: Dp, busy: Boolean = false) {
    val line = if (Look.dark) Color(0xFFFFB938) else Color(0xFFE08A00)
    if (busy) {
        val at = rememberInfiniteTransition().animateFloat(0f, 3f, infiniteRepeatable(tween(1500, easing = LinearEasing), RepeatMode.Restart))
        // Read while drawing, so only the drawing happens again.
        Canvas(Modifier.size(size)) { mark(line) { i -> val away = (at.value - i + 3f) % 3f; 1f - 0.7f * (away / 3f) } }
    } else Canvas(Modifier.size(size)) { mark(line) { 1f } }
}

private fun DrawScope.mark(line: Color, light: (Int) -> Float) {
    // Measured as in the app's icon, which is 108 across with the mark in the middle.
    val unit = size.minDimension / 64f
    val middle = Offset(size.width / 2, size.height / 2 + 6 * unit)
    fun cell(at: Offset, radius: Float) = Path().apply {
        for (i in 0..5) {
            val turn = (PI / 3 * i - PI / 2).toFloat()
            val x = at.x + radius * unit * cos(turn)
            val y = at.y + radius * unit * sin(turn)
            if (i == 0) moveTo(x, y) else lineTo(x, y)
        }
        close()
    }
    listOf(Color(0xFFFFD15C), Color(0xFFFFA81E), Color(0xFFF26B1D)).forEachIndexed { i, color ->
        val turn = (PI * 2 / 3 * i - PI / 2).toFloat()
        val at = middle + Offset(26.4f * unit * cos(turn), 26.4f * unit * sin(turn))
        // Up to the cell and no further, or it shows through while the cell is dim.
        drawLine(line.copy(alpha = light(i)), middle, middle + Offset(19f * unit * cos(turn), 19f * unit * sin(turn)), 3.4f * unit)
        drawPath(cell(at, 9f), color.copy(alpha = light(i)))
    }
    drawPath(cell(middle, 13.5f), line)
}

/** The round button for the main thing to do. */
@Composable
fun HoneyButton(icon: ImageVector, label: String, enabled: Boolean = true, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    // The space around it can be pressed too.
    Box(Modifier.size(44.dp).clip(CircleShape).clickable(enabled = enabled, role = Role.Button, onClick = onClick), contentAlignment = Alignment.Center) {
        Box(Modifier.size(36.dp).clip(CircleShape).then(if (enabled) Modifier.background(Look.honey) else Modifier.background(colors.surfaceContainerHighest)), contentAlignment = Alignment.Center) {
            Icon(icon, label, Modifier.size(20.dp), tint = if (enabled) Look.onHoney else colors.onSurfaceVariant.copy(alpha = 0.6f))
        }
    }
}

/** A search box that doesn't shout. */
@Composable
fun SearchBox(text: String, onText: (String) -> Unit, hint: String, icon: ImageVector, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.bodyMedium
    BasicTextField(
        text, onText, modifier, singleLine = true, textStyle = style.copy(color = colors.onSurface), cursorBrush = SolidColor(colors.primary),
        decorationBox = { field ->
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(colors.surfaceContainerHighest.copy(alpha = 0.7f)).heightIn(min = 42.dp).padding(start = 12.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(icon, null, Modifier.size(18.dp), tint = colors.onSurfaceVariant)
                Box(Modifier.weight(1f)) {
                    if (text.isEmpty()) Text(hint, style = style, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    field()
                }
                if (text.isNotEmpty()) IconButton({ onText("") }, Modifier.size(40.dp)) { Icon(Icons.Outlined.Close, "Clear", Modifier.size(16.dp), tint = colors.onSurfaceVariant) }
            }
        },
    )
}

/** An icon on a soft square. */
@Composable
fun Tile(icon: ImageVector, size: Dp = 36.dp, tint: Color = MaterialTheme.colorScheme.primary) {
    Box(Modifier.size(size).clip(RoundedCornerShape(size / 3.4f)).background(tint.copy(alpha = 0.13f)), contentAlignment = Alignment.Center) {
        Icon(icon, null, Modifier.size(size * 0.54f), tint = tint)
    }
}

/** A box that groups what belongs together. */
@Composable
fun Panel(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val shape = RoundedCornerShape(16.dp)
    Column(
        modifier.fillMaxWidth().clip(shape).background(MaterialTheme.colorScheme.surfaceContainerLow).border(1.dp, MaterialTheme.colorScheme.outlineVariant, shape),
        content = content,
    )
}

/** Something to switch on or off, with the whole row to press. */
@Composable
fun SwitchRow(title: String, on: Boolean, about: String? = null, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().toggleable(on, role = Role.Switch, onValueChange = onChange).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            if (about != null) Text(about, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(on, null)
    }
}
