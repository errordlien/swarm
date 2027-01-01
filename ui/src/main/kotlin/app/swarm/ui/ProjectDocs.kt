package app.swarm.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.swarm.core.ChatException
import app.swarm.core.DocUpload
import app.swarm.core.DocVersion
import app.swarm.core.Project
import app.swarm.core.ProjectDoc
import app.swarm.core.SwarmController
import app.swarm.core.documents
import kotlinx.coroutines.launch

/** The documents a project's chats and the person keep together. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DocsTab(project: Project, swarm: SwarmController, platform: Platform) {
    var opened by remember { mutableStateOf<String?>(null) }
    var adding by remember { mutableStateOf(false) }
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    val docs = project.documents
    val scope = rememberCoroutineScope()
    var uploading by remember { mutableStateOf(false) }
    var uploaded by remember { mutableStateOf<Uploaded?>(null) }
    Text("Notes the AI keeps about this project, like decisions, plans and how things work. It reads and updates them as you chat, and you can change them too.", style = MaterialTheme.typography.bodyMedium, color = quiet)
    if (docs.isNotEmpty()) Panel {
        docs.forEachIndexed { i, doc ->
            if (i > 0) Line()
            OpenRow(doc.name, changed(doc.version), { opened = doc.name }, start = { Tile(Icons.Outlined.Description, 34.dp) })
        }
    } else Text("None yet. The AI writes the first one when there's something worth keeping, or you can.", style = MaterialTheme.typography.bodyMedium)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilledTonalButton({ adding = true }) { Text("New document") }
        FilledTonalButton({
            uploading = true
            uploaded = null
            scope.launch { try { uploaded = upload(project.id, swarm, platform) } finally { uploading = false } }
        }, enabled = !uploading) { Text(if (uploading) "Uploading…" else "Upload files") }
    }
    uploaded?.let { UploadedText(it) } ?: Text("Upload Markdown or text files, several at once. A file with the same name as a document updates it.", style = MaterialTheme.typography.bodySmall, color = quiet)
    if (adding) DocEditor(project.id, null, "", swarm, { adding = false }) { adding = false; opened = it }
    opened?.let { name ->
        // Deleted here or elsewhere, there's nothing left to show.
        val doc = docs.firstOrNull { it.name.equals(name, ignoreCase = true) }
        if (doc != null) DocPopup(project.id, doc, swarm, platform) { opened = null }
    }
}

/** How picking files went. */
class Uploaded(val added: List<String>, val updated: List<String>, val same: List<String>, val problems: List<String>)

/** Lets the person pick files for a project's documents. One that can't go in doesn't hold up the rest. */
private suspend fun upload(project: String, swarm: SwarmController, platform: Platform): Uploaded {
    val done = LinkedHashMap<String, DocUpload>()
    val problems = mutableListOf<String>()
    try {
        platform.pickFiles { file ->
            try { swarm.uploadDoc(project, file.name, file.bytes, done.keys).let { (name, how) -> done[name] = how } } catch (e: ChatException) { problems += e.message.orEmpty() }
        }
    } catch (e: ChatException) {
        problems += e.message.orEmpty() + " Any files after it weren't uploaded."
    }
    fun of(how: DocUpload) = done.filterValues { it == how }.keys.toList()
    return Uploaded(of(DocUpload.ADDED), of(DocUpload.UPDATED), of(DocUpload.SAME), problems)
}

@Composable
fun UploadedText(now: Uploaded) {
    fun said(how: String, names: List<String>) = if (names.isEmpty()) null else "$how ${if (names.size <= 3) names.joinToString() else "${names.size} documents"}."
    listOfNotNull(said("Added", now.added), said("Updated", now.updated), said("Already the same:", now.same)).joinToString(" ").ifEmpty { null }?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
    now.problems.forEach { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
}

private fun changed(version: DocVersion) = "${ago(version.at)}, by ${if (version.by.isEmpty()) "you" else "the AI"}"

/** A document as it reads, with what can be done with it. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DocPopup(project: String, doc: ProjectDoc, swarm: SwarmController, platform: Platform, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    /** An earlier version they're looking at. */
    var earlier by remember { mutableStateOf<DocVersion?>(null) }
    var listing by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    val shown = earlier ?: doc.version
    var text by remember(shown.file) { mutableStateOf<String?>(null) }
    var missing by remember(shown.file) { mutableStateOf(false) }
    LaunchedEffect(shown.file) { text = swarm.file(shown.file)?.decodeToString(); missing = text == null }
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    val now = text
    if (editing && now != null) return DocEditor(project, doc, now, swarm, { editing = false }) { editing = false }
    Popup(
        doc.name, onClose, if (earlier == null) "Edit" else "Bring this back", enabled = now != null,
        onAction = { earlier?.let { swarm.restoreDoc(project, doc.name, it); earlier = null } ?: run { editing = true } },
        other = if (earlier == null) null else "Back to the newest", onOther = { earlier = null },
    ) {
        Text((if (earlier == null) "Changed " else "As it was: changed ") + changed(shown).replaceFirstChar { it.lowercase() }, style = MaterialTheme.typography.bodySmall, color = quiet)
        if (now != null) SelectionContainer { MarkdownView(now, platform, Modifier.fillMaxWidth()) }
        else Text(if (missing) "This hasn't reached this device yet. Open Swarm on the device where it was last changed." else "Loading…", color = quiet)
        problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (listing) Panel {
            doc.past.forEachIndexed { i, version ->
                if (i > 0) Line()
                OpenRow(ago(version.at), "By ${if (version.by.isEmpty()) "you" else "the AI"}, ${(version.size + 999) / 1000} KB", { earlier = version; listing = false })
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            if (doc.past.isNotEmpty() && earlier == null) TextButton({ listing = !listing }) { Text(if (listing) "Hide earlier versions" else "Earlier versions (${doc.past.size})") }
            if (now != null) TextButton({ scope.launch { problem = try { platform.saveFile(doc.name, now.encodeToByteArray()); null } catch (e: ChatException) { e.message } } }) { Text("Save a copy") }
            if (earlier == null) TextButton({ deleting = true }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
        }
    }
    if (deleting) AlertDialog(
        onDismissRequest = { deleting = false },
        title = { Text("Delete ${doc.name}?") },
        text = { Text("It goes from your other devices too, with its earlier versions.") },
        confirmButton = { TextButton({ deleting = false; swarm.deleteDoc(project, doc.name); onClose() }) { Text("Delete", color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton({ deleting = false }) { Text("Cancel") } },
    )
}

/** For writing in [doc], or with null, a new one. */
@Composable
fun DocEditor(project: String, doc: ProjectDoc?, was: String, swarm: SwarmController, onClose: () -> Unit, onSaved: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf("") }
    var text by remember { mutableStateOf(was) }
    var problem by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    val began = remember { doc?.file }
    Popup(
        doc?.name ?: "New document", onClose, "Save", enabled = !saving && text.isNotBlank() && (doc != null || name.isNotBlank()),
        onAction = {
            saving = true
            scope.launch {
                try { onSaved(swarm.saveDoc(project, doc?.name ?: name, text, new = doc == null)) } catch (e: ChatException) { problem = e.message } finally { saving = false }
            }
        },
        // Closing by a stray press would lose what was typed.
        stray = false,
    ) {
        if (doc == null) OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp), singleLine = true, label = { Text("Name") }, placeholder = { Text("decisions.md") })
        OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth().heightIn(min = 260.dp, max = 520.dp), shape = RoundedCornerShape(16.dp), label = { Text("Markdown") })
        if (doc != null && doc.file != began) Text("This was changed while you were writing. If you save, yours takes its place, and the other one stays under earlier versions.", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
        problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
}
