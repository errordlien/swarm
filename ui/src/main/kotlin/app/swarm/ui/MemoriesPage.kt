package app.swarm.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowDropDown
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.swarm.core.MAX_NOTE
import app.swarm.core.MAX_NOTES
import app.swarm.core.Note
import app.swarm.core.SwarmController
import app.swarm.core.SwarmState
import app.swarm.core.matching
import app.swarm.core.searched
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private enum class Order(val title: String) { NEWEST("Newest"), OLDEST("Oldest"), WORDS("A to Z") }

private val Kinds = listOf("All", "In every chat", "Picked up later")

/** Everything Swarm remembers about the person, to search, change and clear out. [onChat] is for after a chat was opened from here. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MemoriesPage(state: SwarmState, swarm: SwarmController, platform: Platform, side: Dp, onChat: () -> Unit) {
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    val notes = state.notes
    var looking by remember { mutableStateOf("") }
    var kind by remember { mutableStateOf(0) }
    var order by remember { mutableStateOf(Order.NEWEST) }
    var ordering by remember { mutableStateOf(false) }
    /** Ticked, while several are being picked. */
    var picked by remember { mutableStateOf<Set<String>?>(null) }
    var editing by remember { mutableStateOf<Note?>(null) }
    var adding by remember { mutableStateOf(false) }
    var importing by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<List<String>?>(null) }
    val found = remember(notes, looking, kind, order) {
        val some = notes.filter { kind == 0 || (if (kind == 1) it.core else it.from != null) }.matching(looking)
        when (order) {
            Order.NEWEST -> some.sortedByDescending { it.changedAt }
            Order.OLDEST -> some.sortedBy { it.changedAt }
            Order.WORDS -> some.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.text })
        }
    }
    // Only what can be seen is changed or deleted, never something a search has hidden since.
    val chosen = picked?.let { ids -> found.map { it.id }.filter { it in ids } }
    val list = rememberLazyListState()
    LaunchedEffect(looking, kind, order) { list.scrollToItem(0) }
    platform.OnBack(picked != null) { picked = null }

    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = 640.dp + side * 2).fillMaxSize().padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Column(Modifier.padding(horizontal = side), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (notes.isNotEmpty()) SearchBox(looking, { looking = it }, "Search ${memories(notes.size)}", Icons.Outlined.Search, Modifier.fillMaxWidth())
                if (chosen == null) FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    FilledTonalButton({ adding = true }) { Text("Add") }
                    FilledTonalButton({ importing = true }) { Text("Import") }
                    if (found.isNotEmpty()) TextButton({ picked = emptySet() }) { Text("Select") }
                    if (notes.isNotEmpty()) Box {
                        TextButton({ ordering = true }) { Text(order.title); Icon(Icons.Outlined.ArrowDropDown, "Change the order", Modifier.size(18.dp)) }
                        DropdownMenu(ordering, { ordering = false }) { Order.entries.forEach { one -> DropdownMenuItem({ Text(one.title) }, { ordering = false; order = one }) } }
                    }
                } else Column {
                    val some = chosen.isNotEmpty()
                    val every = some && chosen.size == found.size
                    val always = some && notes.all { it.core || it.id !in chosen }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("${chosen.size} selected", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                        TextButton({ picked = if (every) emptySet() else found.mapTo(HashSet()) { it.id } }, enabled = found.isNotEmpty()) { Text(if (every) "Select none" else "Select all") }
                        TextButton({ picked = null }) { Text("Done") }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton({ swarm.useNotesAlways(chosen, !always); picked = null }, enabled = some) { Text(if (always) "Not in every chat" else "Use in every chat") }
                        TextButton({ deleting = chosen }, enabled = some) { Text("Delete", color = if (some) MaterialTheme.colorScheme.error else Color.Unspecified) }
                    }
                }
            }
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), list, PaddingValues(start = side, end = side, bottom = 32.dp)) {
                if (!state.settings.memory) item { Text("Memory is off on this device, so chats here don't use these.", Modifier.padding(bottom = 10.dp), style = MaterialTheme.typography.bodyMedium, color = quiet) }
                if (notes.isNotEmpty()) item { Row { Choices(Kinds, kind) { kind = it } } }
                if (notes.size >= MAX_NOTES) item { Text("Memory is full. Delete some to make room.", Modifier.padding(top = 10.dp), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
                if (found.isEmpty()) item {
                    Text(
                        when {
                            notes.isEmpty() -> "Nothing remembered yet. Tell a model to remember something, add it yourself, or bring over what another AI knows about you."
                            looking.isNotBlank() -> "No memories with \"${looking.trim()}\"${if (kind == 0) "" else " under ${Kinds[kind]}"}."
                            kind == 1 -> "Nothing goes with every chat yet. Open a memory and turn on \"Use in every chat\"."
                            else -> "Nothing here yet. This is for what Swarm picks up by reading finished chats."
                        },
                        Modifier.padding(vertical = 20.dp), color = quiet, style = MaterialTheme.typography.bodyMedium,
                    )
                }
                val today = LocalDate.now()
                found.groupBy { if (order == Order.WORDS) null else period(it.changedAt, today) }.forEach { (title, some) ->
                    item(title ?: "words") { if (title != null) Text(title, Modifier.padding(top = 16.dp, bottom = 4.dp), style = MaterialTheme.typography.titleSmall, color = quiet) }
                    items(some, { it.id }) { note ->
                        Column {
                            NoteRow(note, note.from?.let { state.chats[it]?.title }, looking, chosen?.contains(note.id), { editing = note }) { picked = picked.orEmpty().let { if (note.id in it) it - note.id else it + note.id } }
                            Line()
                        }
                    }
                }
            }
        }
    }

    if (adding) NoteDialog(null, null, swarm, {}, {}) { adding = false }
    if (importing) ImportDialog(notes, swarm, platform) { importing = false }
    editing?.let { note ->
        val chat = note.from?.let { state.chats[it] }
        NoteDialog(note, chat?.title, swarm, { swarm.open(chat?.id); onChat() }, { deleting = listOf(note.id) }) { editing = null }
    }
    deleting?.let { ids ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text(if (ids.size == 1) "Delete this memory?" else "Delete ${memories(ids.size)}?") },
            text = { Text("${if (ids.size == 1) "It goes" else "They go"} from your other devices that share chats too. Your chats stay.") },
            confirmButton = { TextButton({ swarm.deleteNotes(ids); deleting = null; picked = null; editing = null }) { Text("Delete", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton({ deleting = null }) { Text("Cancel") } },
        )
    }
}

/** One memory, to open. With [ticked], it's to pick instead. Holding it down starts that. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun NoteRow(note: Note, chat: String?, looking: String, ticked: Boolean?, onOpen: () -> Unit, onPick: () -> Unit) {
    val mark = MaterialTheme.colorScheme.primary.copy(alpha = 0.28f)
    Row(
        Modifier.fillMaxWidth().then(
            if (ticked == null) Modifier.combinedClickable(onClickLabel = "Change", onLongClickLabel = "Select", onLongClick = onPick, onClick = onOpen)
            else Modifier.toggleable(ticked, role = Role.Checkbox) { onPick() },
        ).padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (ticked != null) Checkbox(ticked, null, Modifier.padding(end = 12.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(remember(note.text, looking, mark) { marked(note.text, looking, mark) }, style = MaterialTheme.typography.bodyMedium)
            val about = listOfNotNull("In every chat".takeIf { note.core }, day(note.changedAt), chat?.let { "Picked up from \"$it\"" })
            Text(about.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** [text] with what was searched for marked in it. */
private fun marked(text: String, looking: String, color: Color): AnnotatedString = AnnotatedString(text, looking.searched().flatMap { word ->
    generateSequence(text.indexOf(word, ignoreCase = true)) { text.indexOf(word, it + word.length, ignoreCase = true) }.takeWhile { it >= 0 }
        .map { AnnotatedString.Range(SpanStyle(background = color), it, it + word.length) }.toList()
})

private fun date(at: Long): LocalDate = Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault()).toLocalDate()

private fun day(at: Long): String = date(at).format(DateTimeFormatter.ofPattern("d MMM yyyy"))

/** Roughly when, to group them by. */
private fun period(at: Long, today: LocalDate): String {
    val day = date(at)
    return when {
        day >= today -> "Today"
        day > today.minusDays(7) -> "Last 7 days"
        day > today.minusDays(30) -> "Last 30 days"
        else -> day.format(DateTimeFormatter.ofPattern("MMMM yyyy"))
    }
}

/** Adds a memory, or changes [existing], which may have been picked up from [chat]. */
@Composable
internal fun NoteDialog(existing: Note?, chat: String?, swarm: SwarmController, onChat: () -> Unit, onDelete: () -> Unit, onClose: () -> Unit) {
    var text by remember { mutableStateOf(existing?.text.orEmpty()) }
    var core by remember { mutableStateOf(existing?.core == true) }
    val same = text == existing?.text.orEmpty() && core == (existing?.core == true)
    Popup(
        if (existing == null) "Add a memory" else "Change memory", onClose, "Save", text.isNotBlank() && !same, { swarm.saveNote(text, existing?.id, core); onClose() },
        if (existing == null) "Cancel" else "Delete", if (existing == null) onClose else onDelete, danger = existing != null, stray = same,
    ) {
        OutlinedTextField(text, { text = it.take(MAX_NOTE) }, Modifier.fillMaxWidth(), placeholder = { Text("I run Unraid at home and prefer short answers.") }, minLines = 3)
        SwitchRow("Use in every chat", core, "Otherwise, once you have a lot of memories, it only goes with chats it has something to do with.") { core = it }
        if (existing != null) Text("Last changed ${day(existing.changedAt)}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        // Not while there's something to save, which going there would lose.
        if (chat != null && same) Panel { OpenRow("Picked up from a chat", chat, onChat) }
    }
}
