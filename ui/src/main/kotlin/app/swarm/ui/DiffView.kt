package app.swarm.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.swarm.core.DiffRow

private val Added = Color(0xFF2EA043).copy(alpha = 0.18f)
private val Removed = Color(0xFFF85149).copy(alpha = 0.18f)
/** Room for two columns of code. */
private val Wide = 620.dp

/** One line in a single column: its number, its sign, the text, and how to colour it. */
private class Line(val number: Int?, val sign: String, val text: String, val colour: Color, val skipped: Int = 0)

/** With one column, what was taken out comes before what replaced it, a whole stretch at a time. */
private fun single(rows: List<DiffRow>): List<Line> = buildList {
    val added = mutableListOf<Line>()
    fun settle() { addAll(added); added.clear() }
    rows.forEach { row ->
        when {
            row.skipped > 0 -> { settle(); add(Line(null, "", "", Color.Unspecified, row.skipped)) }
            row.same -> { settle(); add(Line(row.right, " ", row.new!!, Color.Unspecified)) }
            else -> {
                row.old?.let { add(Line(row.left, "-", it, Removed)) }
                row.new?.let { added += Line(row.right, "+", it, Added) }
            }
        }
    }
    settle()
}

/** What changed, side by side where there's room and in one column on a phone. */
@Composable
fun DiffView(rows: List<DiffRow>, modifier: Modifier = Modifier, name: String = "", actions: @Composable () -> Unit = {}) {
    val shape = RoundedCornerShape(10.dp)
    val added = remember(rows) { rows.count { !it.same && it.new != null } }
    val removed = remember(rows) { rows.count { !it.same && it.old != null } }
    Column(Modifier.fillMaxWidth().clip(shape).background(MaterialTheme.colorScheme.surfaceContainerLow).border(1.dp, MaterialTheme.colorScheme.outlineVariant, shape)) {
        DisableSelection {
            Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 4.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(name.ifEmpty { "Changes" }, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.StartEllipsis, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("+$added  -$removed", Modifier.padding(horizontal = 10.dp), style = MaterialTheme.typography.labelMedium)
                actions()
            }
        }
        BoxWithConstraints {
            if (maxWidth >= Wide) LazyColumn(modifier.fillMaxWidth()) {
                items(rows) { row ->
                    if (row.skipped > 0) Skipped(row.skipped)
                    else Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                        Half(row.left, row.old, if (row.same) Color.Unspecified else Removed)
                        Half(row.right, row.new, if (row.same) Color.Unspecified else Added)
                    }
                }
            } else LazyColumn(modifier.fillMaxWidth()) {
                items(single(rows)) { line ->
                    if (line.skipped > 0) Skipped(line.skipped)
                    else Row(Modifier.fillMaxWidth().background(line.colour).padding(end = 8.dp)) {
                        Number(line.number)
                        Code(line.sign, Modifier.width(14.dp))
                        Code(line.text, Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

@Composable
private fun RowScope.Half(number: Int?, text: String?, colour: Color) {
    val back = if (text == null) MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.5f) else colour
    Row(Modifier.weight(1f).fillMaxHeight().background(back).padding(end = 8.dp)) {
        Number(number)
        Code(text.orEmpty(), Modifier.weight(1f))
    }
}

@Composable
private fun Number(number: Int?) = DisableSelection {
    Text(number?.toString().orEmpty(), Modifier.width(44.dp).padding(end = 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f), textAlign = TextAlign.End, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun Code(text: String, modifier: Modifier) = Text(text, modifier, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)

@Composable
private fun Skipped(lines: Int) = DisableSelection {
    Text(
        if (lines == 1) "1 line that stays the same" else "$lines lines that stay the same",
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainer).padding(horizontal = 14.dp, vertical = 3.dp),
        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
