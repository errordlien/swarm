package app.swarm.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Checklist
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material.icons.outlined.PlayCircle
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.swarm.core.CheckItem
import app.swarm.core.CheckState

internal fun howFar(items: List<CheckItem>) = "${items.count { it.state == CheckState.DONE }} of ${items.size} done"

/** The steps of what the AI is doing, above the message box: what it's on now, and all of them when pressed. */
@Composable
internal fun Checklist(items: List<CheckItem>, chatId: String) {
    var open by rememberSaveable(chatId) { mutableStateOf(false) }
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(onClickLabel = if (open) "Hide the steps" else "Show the steps") { open = !open }.heightIn(min = 36.dp).padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(Icons.Outlined.Checklist, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
            val now = items.firstOrNull { it.state == CheckState.DOING } ?: items.firstOrNull { it.state == CheckState.TODO }
            Text(if (open) "" else now?.text.orEmpty(), Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
            Text(howFar(items), style = MaterialTheme.typography.labelMedium, color = quiet)
            Icon(if (open) Icons.Outlined.KeyboardArrowDown else Icons.Outlined.KeyboardArrowUp, null, Modifier.size(18.dp), tint = quiet)
        }
        if (open) CheckItems(items, Modifier.heightIn(max = 220.dp).verticalScroll(rememberScrollState()).padding(start = 10.dp, end = 10.dp, bottom = 6.dp))
    }
}

@Composable
internal fun CheckItems(items: List<CheckItem>, modifier: Modifier = Modifier) = Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
    val colors = MaterialTheme.colorScheme
    items.forEach { item ->
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val (icon, says) = when (item.state) {
                CheckState.DONE -> Icons.Outlined.CheckCircle to "Done"
                CheckState.DOING -> Icons.Outlined.PlayCircle to "Working on it"
                CheckState.TODO -> Icons.Outlined.RadioButtonUnchecked to "To do"
            }
            Icon(icon, says, Modifier.padding(top = 1.dp).size(18.dp), tint = if (item.state == CheckState.TODO) colors.onSurfaceVariant else colors.primary)
            Text(item.text, style = MaterialTheme.typography.bodyMedium, color = if (item.state == CheckState.DONE) colors.onSurfaceVariant else colors.onSurface)
        }
    }
}
