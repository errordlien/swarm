package app.swarm.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import app.swarm.core.MAX_NOTE
import app.swarm.core.MAX_NOTES
import app.swarm.core.MEMORY_PROMPT
import app.swarm.core.ChatException
import app.swarm.core.MAX_FOUND
import app.swarm.core.lookTwice
import app.swarm.core.memoriesIn
import app.swarm.core.memoriesInFile
import app.swarm.core.newTo
import app.swarm.core.memorySources
import app.swarm.core.Note
import app.swarm.core.SwarmController
import app.swarm.core.SwarmState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun MemorySection(state: SwarmState, swarm: SwarmController, platform: Platform) {
    var editing by remember { mutableStateOf<Note?>(null) }
    var adding by remember { mutableStateOf(false) }
    var importing by remember { mutableStateOf(false) }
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
        TextButton({ importing = true }) { Text("Import") }
        if (notes.isNotEmpty()) TextButton({ clearing = true }) { Text("Delete all", color = MaterialTheme.colorScheme.error) }
    }
    if (adding) NoteDialog(null, swarm) { adding = false }
    if (importing) ImportDialog(notes, swarm, platform) { importing = false }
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

/** Takes what another assistant remembers: ask it, paste what it says, then pick what to keep. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ImportDialog(notes: List<Note>, swarm: SwarmController, platform: Platform, start: List<String>? = null, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    var pasted by remember { mutableStateOf("") }
    fun likely(all: List<String>) = all.indices.filterNot { lookTwice(all[it]) }
    var found by remember { mutableStateOf(start) }
    var picked by remember { mutableStateOf(likely(start.orEmpty()).toSet()) }
    var cut by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    val room = (MAX_NOTES - notes.size).coerceAtLeast(0)
    fun look(read: suspend () -> List<String>?) {
        problem = null
        busy = true
        scope.launch {
            try {
                val raw = read() ?: return@launch
                cut = raw.size >= MAX_FOUND
                val all = raw.newTo(notes).sortedByDescending(::lookTwice)
                if (all.isEmpty()) problem = "Swarm didn't find anything new in that." else {
                    found = all
                    picked = likely(all).take(room).toSet()
                }
            } catch (e: ChatException) {
                problem = e.message
            } finally {
                busy = false
            }
        }
    }
    val list = found
    AlertDialog(
        onDismissRequest = { if (pasted.isBlank() && list == null) onClose() },
        title = { Text(if (list == null) "Import memories" else "Choose what to keep") },
        text = {
            if (list == null) Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("1. Ask your other assistant what it remembers. This copies the question and opens it, ready for you to paste.")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    memorySources.forEach { (name, address) -> TextButton({ platform.copy(MEMORY_PROMPT); platform.openUrl(address) }) { Text(name) } }
                    TextButton({ platform.copy(MEMORY_PROMPT) }) { Text("Just copy it") }
                }
                Text("2. Copy its answer and paste it here.")
                OutlinedTextField(pasted, { pasted = it }, Modifier.fillMaxWidth().heightIn(max = 220.dp), placeholder = { Text("- I live in Brisbane.\n- I like short answers.") }, minLines = 4)
                Text("Claude also puts memories in the export from its privacy settings. You can choose that file. If it's over 20 MB, unzip it and choose memories.json.", style = MaterialTheme.typography.bodySmall, color = quiet)
                TextButton({
                    look {
                        var all: List<String>? = null
                        platform.pickFiles { file -> all = all.orEmpty() + withContext(Dispatchers.Default) { memoriesInFile(file.name, file.bytes) } }
                        all
                    }
                }, enabled = !busy) { Text("Choose a file") }
                problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            } else Column {
                Text("Every model you chat with will see what you keep.", style = MaterialTheme.typography.bodyMedium, color = quiet)
                if (cut) Text("That was a lot, so only the first $MAX_FOUND are here.", color = quiet)
                if (picked.size > room) Text("There's only room for $room more. Untick some first.", color = MaterialTheme.colorScheme.error)
                Row {
                    TextButton({ picked = list.indices.toSet() }) { Text("All") }
                    TextButton({ picked = emptySet() }) { Text("None") }
                }
                LazyColumn(Modifier.weight(1f, fill = false)) {
                    itemsIndexed(list) { at, text ->
                        if (at == 0 && lookTwice(text)) Text("Check these first. They have an address in them, or may have a password or key.", Modifier.padding(vertical = 6.dp), style = MaterialTheme.typography.titleSmall)
                        else if (at > 0 && lookTwice(list[at - 1]) && !lookTwice(text)) Text("Everything else", Modifier.padding(vertical = 6.dp), style = MaterialTheme.typography.titleSmall)
                        Row(Modifier.fillMaxWidth().toggleable(at in picked, role = Role.Checkbox) { picked = if (it) picked + at else picked - at }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(at in picked, null, Modifier.padding(end = 12.dp))
                            Text(text, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (list == null) TextButton({ look { withContext(Dispatchers.Default) { memoriesIn(pasted) } } }, enabled = pasted.isNotBlank() && !busy) { Text("Next") }
            else TextButton({ swarm.addNotes(list.filterIndexed { at, _ -> at in picked }); onClose() }, enabled = picked.isNotEmpty() && picked.size <= room) { Text("Keep ${picked.size}") }
        },
        dismissButton = { TextButton({ if (list == null) onClose() else found = null }) { Text(if (list == null) "Cancel" else "Back") } },
    )
}
