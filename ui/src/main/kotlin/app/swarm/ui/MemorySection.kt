package app.swarm.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import app.swarm.core.ChatException
import app.swarm.core.MAX_FOUND
import app.swarm.core.MAX_NOTES
import app.swarm.core.MEMORY_PROMPT
import app.swarm.core.Note
import app.swarm.core.SwarmController
import app.swarm.core.SwarmState
import app.swarm.core.lookTwice
import app.swarm.core.memoriesIn
import app.swarm.core.memoriesInFile
import app.swarm.core.memorySources
import app.swarm.core.newTo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate

/** Memory's place in Settings: whether it's used, and the way to what's in it. */
@Composable
fun MemorySection(state: SwarmState, swarm: SwarmController, onManage: () -> Unit) {
    Text("Memory", Modifier.padding(top = 16.dp), style = MaterialTheme.typography.titleMedium)
    Text("What Swarm remembers about you goes to every model you chat with, cloud ones included. Models that can use tools add to it as you talk.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Panel {
        OpenRow("Manage memories", if (state.notes.isEmpty()) "Nothing remembered yet. Add something, or import it from another AI." else "${memories(state.notes.size)}. Search, change or delete them.", onManage, { Tile(Icons.Outlined.Psychology, 34.dp) })
        Line()
        SwitchRow("Use memory on this device", state.settings.memory, onChange = swarm::useMemory)
        if (state.settings.memory) {
            Line()
            SwitchRow(
                "Pick up what was missed", state.settings.learn,
                "Once a chat has been quiet for half an hour, the model you used in it reads what you typed and notes anything lasting. Only on this device, and it uses tokens.", swarm::learn,
            )
            if (state.settings.learn) LearnLimit(state, swarm)
        }
    }
}

internal fun memories(count: Int) = if (count == 1) "1 memory" else "${"%,d".format(count)} memories"

/** What reading finished chats may use in a day, and what it has used. */
@Composable
private fun LearnLimit(state: SwarmState, swarm: SwarmController) {
    val settings = state.settings
    val used = if (settings.learnSpentOn == LocalDate.now().toString()) settings.learnSpent else 0
    var picking by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Tokens for this, each day", style = MaterialTheme.typography.titleSmall)
            Text("${"%,d".format(used)} used today. Chats that don't fit wait until tomorrow.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Box {
            TextButton({ picking = true }) { Text(tokens(settings.learnLimit)) }
            DropdownMenu(picking, { picking = false }) { listOf(25_000L, 50_000L, 100_000L, 250_000L, 500_000L, 1_000_000L).forEach { n -> DropdownMenuItem({ Text(tokens(n)) }, { picking = false; swarm.setLearnLimit(n) }) } }
        }
    }
}

/** Takes what another assistant remembers: ask it, paste what it says, then pick what to keep. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ImportDialog(notes: List<Note>, swarm: SwarmController, platform: Platform, start: List<String>? = null, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    var copied by remember { mutableStateOf<Boolean?>(null) }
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
                if (all.isEmpty()) problem = if (pasted.trim() == MEMORY_PROMPT) "That's the prompt. Send it to your other AI, then paste its answer here." else "Swarm didn't find anything new in that." else {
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
    Popup(
        if (list == null) "Import memories" else "Choose what to keep", onClose, if (list == null) "Next" else "Keep ${picked.size}",
        if (list == null) pasted.isNotBlank() && !busy else picked.isNotEmpty() && picked.size <= room,
        { if (list == null) look { withContext(Dispatchers.Default) { memoriesIn(pasted) } } else { swarm.addNotes(list.filterIndexed { at, _ -> at in picked }); onClose() } },
        if (list == null) "Cancel" else "Back", { if (list == null) onClose() else found = null }, stray = pasted.isBlank() && copied == null && list == null, scrolls = list == null,
    ) {
        if (list == null) {
            fun copy(): Boolean = platform.copy(MEMORY_PROMPT).also { copied = it }
            Text("1. Copy this prompt", style = MaterialTheme.typography.titleSmall)
            Panel {
                SelectionContainer { Text(MEMORY_PROMPT, Modifier.padding(start = 16.dp, top = 14.dp, end = 16.dp), style = MaterialTheme.typography.bodyMedium) }
                FilledTonalButton({ copy() }, Modifier.padding(12.dp)) {
                    Icon(if (copied == true) Icons.Outlined.Check else Icons.Outlined.ContentCopy, null, Modifier.size(18.dp))
                    Text(if (copied == true) "Copied" else "Copy prompt", Modifier.padding(start = 8.dp))
                }
                if (copied == false) Text("That didn't copy. Try again, or select the prompt and copy it yourself.", Modifier.padding(start = 16.dp, end = 16.dp, bottom = 14.dp), color = MaterialTheme.colorScheme.error)
            }
            Text("2. Paste it into your other AI and send it", style = MaterialTheme.typography.titleSmall)
            Text("These open a new chat, with the prompt copied for you.", style = MaterialTheme.typography.bodyMedium, color = quiet)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                memorySources.forEach { (name, address) -> OutlinedButton({ if (copy()) platform.openUrl(address) }) { Text(name) } }
            }
            Text("3. Paste its whole answer here", style = MaterialTheme.typography.titleSmall)
            OutlinedTextField(pasted, { pasted = it }, Modifier.fillMaxWidth().heightIn(max = 220.dp), placeholder = { Text("- I live in Brisbane.\n- I like short answers.") }, minLines = 4)
            Text("Or use a file: Claude also puts memories in the export from its privacy settings. If it's over 20 MB, unzip it and choose memories.json.", style = MaterialTheme.typography.bodySmall, color = quiet)
            TextButton({
                look {
                    var all: List<String>? = null
                    platform.pickFiles { file -> all = all.orEmpty() + withContext(Dispatchers.Default) { memoriesInFile(file.name, file.bytes) } }
                    all
                }
            }, enabled = !busy) { Text("Choose a file") }
            problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        } else {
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
    }
}
