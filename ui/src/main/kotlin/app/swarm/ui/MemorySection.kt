package app.swarm.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import app.swarm.core.MAX_NOTE
import app.swarm.core.Note
import app.swarm.core.SwarmController
import app.swarm.core.SwarmState

@Composable
internal fun MemorySection(state: SwarmState, swarm: SwarmController) {
    var editing by remember { mutableStateOf<Note?>(null) }
    var adding by remember { mutableStateOf(false) }
    var clearing by remember { mutableStateOf(false) }
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    val notes = state.notes
    Text("Memory", Modifier.padding(top = 16.dp), style = MaterialTheme.typography.titleMedium)
    Text("Notes about you that go to every model you chat with, cloud ones included. Models that can use tools add to them as you talk.", color = quiet)
    Row(Modifier.fillMaxWidth().toggleable(state.settings.memory, role = Role.Switch, onValueChange = swarm::useMemory), verticalAlignment = Alignment.CenterVertically) {
        Text("Use memory on this device", Modifier.weight(1f))
        Switch(state.settings.memory, null)
    }
    if (notes.isNotEmpty()) Card(Modifier.fillMaxWidth()) {
        notes.forEach { note ->
            Row(Modifier.fillMaxWidth().clickable(onClickLabel = "Change") { editing = note }.padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(note.text, Modifier.weight(1f).padding(vertical = 10.dp), style = MaterialTheme.typography.bodyMedium)
                IconButton({ swarm.deleteNotes(listOf(note.id)) }) { Icon(Icons.Outlined.Close, "Delete \"${note.text}\"", tint = quiet) }
            }
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilledTonalButton({ adding = true }) { Text("Add a note") }
        if (notes.isNotEmpty()) TextButton({ clearing = true }) { Text("Delete all", color = MaterialTheme.colorScheme.error) }
    }
    if (adding) NoteDialog(null, swarm) { adding = false }
    editing?.let { NoteDialog(it, swarm) { editing = null } }
    if (clearing) AlertDialog(
        onDismissRequest = { clearing = false },
        title = { Text("Delete everything Swarm remembers?") },
        text = { Text("It goes from your other devices that share chats too. Your chats stay.") },
        confirmButton = { TextButton({ swarm.deleteNotes(notes.map { it.id }); clearing = false }) { Text("Delete all", color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton({ clearing = false }) { Text("Cancel") } },
    )
}

@Composable
private fun NoteDialog(existing: Note?, swarm: SwarmController, onClose: () -> Unit) {
    var text by remember { mutableStateOf(existing?.text.orEmpty()) }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(if (existing == null) "Add a note" else "Change note") },
        text = {
            Column {
                OutlinedTextField(text, { text = it.take(MAX_NOTE) }, Modifier.fillMaxWidth(), placeholder = { Text("I run Unraid at home and prefer short answers.") }, minLines = 3)
            }
        },
        confirmButton = { TextButton({ swarm.saveNote(text, existing?.id); onClose() }, enabled = text.isNotBlank()) { Text("Save") } },
        dismissButton = { TextButton(onClose) { Text("Cancel") } },
    )
}
