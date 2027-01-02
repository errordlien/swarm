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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Difference
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.swarm.core.Conversation
import app.swarm.core.EditState
import app.swarm.core.Message
import app.swarm.core.SwarmController
import app.swarm.core.SwarmState
import app.swarm.core.UNDOES
import app.swarm.core.codes
import app.swarm.core.editsTitle
import app.swarm.core.says
import app.swarm.core.undoOffer
import app.swarm.core.visible

/** The files a reply changed, and a way back to before it. */
@Composable
internal fun Edits(chat: Conversation, message: Message, state: SwarmState, swarm: SwarmController, shown: Boolean = false) {
    var open by rememberSaveable(message.id) { mutableStateOf(shown) }
    var asking by remember { mutableStateOf(false) }
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    val offer = remember(chat) { chat.undoOffer(message.id) }
    Panel(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).padding(end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier.weight(1f).clickable(onClickLabel = if (open) "Hide the files" else "Show the files") { open = !open }.heightIn(min = 44.dp).padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(Icons.Outlined.Difference, null, Modifier.size(18.dp), tint = quiet)
                Text(message.editsTitle(), Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                Icon(if (open) Icons.Outlined.KeyboardArrowUp else Icons.Outlined.KeyboardArrowDown, null, Modifier.size(18.dp), tint = quiet)
            }
            if (offer != null && state.codes(UNDOES)) TextButton({ asking = true }, enabled = !chat.busy) { Text("Undo") }
        }
        if (open) Column(Modifier.fillMaxWidth().heightIn(max = 260.dp).verticalScroll(rememberScrollState()).padding(start = 12.dp, end = 12.dp, bottom = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            message.edits.forEach { edit ->
                Column {
                    Text(visible(edit.shown), style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                    Text(edit.says(), style = MaterialTheme.typography.labelMedium, color = if (edit.why != null && edit.state != EditState.UNDONE) MaterialTheme.colorScheme.error else quiet)
                }
            }
            if (message.moreEdits > 0) Text("And ${message.moreEdits} more, which can't be undone here.", style = MaterialTheme.typography.labelMedium, color = quiet)
        }
    }
    if (asking && offer != null) AlertDialog(
        onDismissRequest = { asking = false },
        title = { Text(offer.title) },
        text = {
            Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(offer.words)
                Text(offer.files.joinToString("\n"), style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
            }
        },
        confirmButton = { TextButton({ asking = false; swarm.undo(chat.id, message.id) }) { Text("Undo") } },
        dismissButton = { TextButton({ asking = false }) { Text("Cancel") } },
    )
}
