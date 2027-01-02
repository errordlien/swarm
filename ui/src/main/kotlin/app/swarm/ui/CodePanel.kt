package app.swarm.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material.icons.outlined.NoteAdd
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.RemoveCircleOutline
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.swarm.core.CallState
import app.swarm.core.ChangedFile
import app.swarm.core.ChatException
import app.swarm.core.CheckResult
import app.swarm.core.Conversation
import app.swarm.core.DiffRow
import app.swarm.core.EditKind
import app.swarm.core.LineNote
import app.swarm.core.PULLS
import app.swarm.core.PanelAnswer
import app.swarm.core.PanelAsk
import app.swarm.core.Pull
import app.swarm.core.PullAct
import app.swarm.core.PullCheck
import app.swarm.core.PullState
import app.swarm.core.SwarmController
import app.swarm.core.SwarmState
import app.swarm.core.TERMINAL
import app.swarm.core.codes
import app.swarm.core.compare
import app.swarm.core.pullsShown
import app.swarm.core.pullsSorted
import app.swarm.core.visible
import app.swarm.core.worksInFiles
import app.swarm.core.written
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What's open beside one chat, and what was typed there. It stays while moving around the app. */
@Stable
internal class CodeDesk {
    var shown by mutableStateOf(false)
    var part by mutableStateOf<CodePart?>(null)
    /** Comments on lines, still to be sent. */
    var notes by mutableStateOf(emptyList<LineNote>())
    /** The changed files that are unfolded. */
    val unfolded = mutableStateListOf<Pair<String, String>>()
    /** The line a comment is being written on, and that comment. */
    var writing by mutableStateOf<LineNote?>(null)
    var place by mutableStateOf<String?>(null)
    var path by mutableStateOf("")
    var file by mutableStateOf<OpenFile?>(null)
    val term = TermDesk()
}

internal data class OpenFile(val key: String, val path: String, val text: String, /** As it was read or last saved. */ val saved: String, val version: String) { val changed get() = text != saved }

internal enum class CodePart(val title: String) { CHANGES("Changes"), FILES("Files"), TERMINAL("Terminal"), PULLS("Pull requests") }

/** What there is to show beside this chat, or nothing. */
internal fun codeParts(chat: Conversation, state: SwarmState): List<CodePart> = CodePart.entries.filter {
    when (it) {
        CodePart.CHANGES, CodePart.FILES -> state.worksInFiles(chat)
        CodePart.TERMINAL -> state.worksInFiles(chat) && state.codes(TERMINAL)
        CodePart.PULLS -> chat.pulls.isNotEmpty() && state.codes(PULLS)
    }
}

/** What's beside a chat that works on code: on the right where there's room, and over the chat on a phone. */
@Composable
internal fun CodePanel(chat: Conversation, state: SwarmState, swarm: SwarmController, platform: Platform, desk: CodeDesk, ask: suspend (PanelAsk) -> PanelAnswer = { swarm.panel(chat.id, it) }, onClose: () -> Unit) {
    val parts = codeParts(chat, state)
    val part = desk.part?.takeIf { it in parts } ?: parts.firstOrNull() ?: return
    var again by remember { mutableStateOf(0) }
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) {
                if (parts.size > 1) Choices(parts.map { it.title }, parts.indexOf(part), Modifier.horizontalScroll(rememberScrollState())) { desk.part = parts[it] } else Text(part.title, style = MaterialTheme.typography.titleMedium)
            }
            if (part == CodePart.CHANGES || part == CodePart.FILES) IconButton({ again++ }) { Icon(Icons.Outlined.Refresh, "Look again") }
            IconButton(onClose) { Icon(Icons.Outlined.Close, "Close") }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Box(Modifier.weight(1f)) {
            when (part) {
                CodePart.PULLS -> PullList(chat, swarm, platform)
                CodePart.CHANGES -> Changes(chat, desk, again, ask)
                CodePart.FILES -> Files(chat, platform, desk, again, ask)
                CodePart.TERMINAL -> Terminal(chat, state, swarm, platform, desk.term, again, ask)
            }
        }
        if (desk.notes.isNotEmpty() && part == CodePart.CHANGES) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(if (desk.notes.size == 1) "1 comment" else "${desk.notes.size} comments", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                TextButton({ desk.notes = emptyList() }) { Text("Discard") }
                Button({ if (swarm.send(desk.notes.written())) desk.notes = emptyList() }) { Text("Send") }
            }
        }
    }
}

/** What [ask] comes back with, asked again whenever one of [keys] changes. What was there stays until then. */
@Composable
private fun <T : PanelAnswer> answerTo(chatId: String, from: suspend (PanelAsk) -> PanelAnswer, ask: PanelAsk, vararg keys: Any?): Pair<T?, String?> {
    var found by remember(chatId, ask) { mutableStateOf<T?>(null) }
    var problem by remember(chatId, ask) { mutableStateOf<String?>(null) }
    LaunchedEffect(chatId, ask, *keys) {
        @Suppress("UNCHECKED_CAST")
        try { found = from(ask) as T; problem = null } catch (e: ChatException) { problem = e.message }
    }
    return found to problem
}

@Composable
private fun Told(text: String, bad: Boolean = false) = Text(text, Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium, color = if (bad) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)

// Changes

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Changes(chat: Conversation, desk: CodeDesk, again: Int, ask: suspend (PanelAsk) -> PanelAnswer) {
    // Anything the chat does may have changed something.
    val now = chat.messages.sumOf { m -> m.steps.sumOf { it.calls.count { c -> c.state == CallState.DONE } } + m.edits.hashCode() }
    val (changes, problem) = answerTo<PanelAnswer.Changes>(chat.id, ask, PanelAsk.Changes, again, now)
    val seen = remember(chat.id) { mutableStateMapOf<Pair<String, String>, List<DiffRow>>() }
    val stuck = remember(chat.id) { mutableStateMapOf<Pair<String, String>, String>() }
    val colors = MaterialTheme.colorScheme
    if (changes == null) return Told(problem ?: "Looking…", problem != null)
    changes.files.filter { it.at in desk.unfolded }.forEach { file ->
        key(file.at) {
            LaunchedEffect(changes) {
                try {
                    val one = ask(PanelAsk.Change(file.key, file.path)) as PanelAnswer.Change
                    val why = one.problem
                    if (why != null) stuck[file.at] = why else { seen[file.at] = withContext(Dispatchers.Default) { compare(one.before.orEmpty(), one.after.orEmpty()) }; stuck -= file.at }
                } catch (e: ChatException) { stuck[file.at] = e.message!! }
            }
        }
    }
    if (changes.files.isEmpty()) return Told(problem ?: "Nothing has changed yet. What the AI changes in files shows here, and you can comment on any line.", problem != null)
    val named = changes.places.associateBy { it.key }
    LazyColumn(Modifier.fillMaxSize()) {
        if (problem != null) item { Told(problem, true) }
        changes.files.forEach { file ->
            val open = file.at in desk.unfolded
            val name = named[file.key]?.name.orEmpty()
            val whole = if (name.isEmpty()) file.path else "$name/${file.path}"
            stickyHeader(key = "${file.key}\n${file.path}") {
                Row(
                    Modifier.fillMaxWidth().background(colors.surfaceContainer).clickable(onClickLabel = if (open) "Fold it" else "Show what changed") { if (open) desk.unfolded -= file.at else desk.unfolded += file.at }.heightIn(min = 46.dp).padding(horizontal = 14.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(if (open) Icons.Outlined.KeyboardArrowDown else Icons.Outlined.ChevronRight, null, Modifier.size(18.dp), tint = colors.onSurfaceVariant)
                    Column(Modifier.weight(1f)) {
                        Text(visible(file.path.substringAfterLast('/')), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                        Text(visible(whole.substringBeforeLast('/', "")), maxLines = 1, overflow = TextOverflow.StartEllipsis, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                    }
                    if (file.kind != EditKind.CHANGED) Text(if (file.kind == EditKind.MADE) "New" else "Deleted", style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                    if (file.added != null) Text("+${file.added} -${file.removed}", style = MaterialTheme.typography.labelMedium)
                }
                HorizontalDivider(color = colors.outlineVariant)
            }
            if (open) {
                val rows = seen[file.at]
                fun about(line: DiffLine?) = LineNote(file.key, visible(whole), line?.number, line?.sign == "-", line?.text.orEmpty(), "")
                if (stuck[file.at] != null || rows == null) item { Told(stuck[file.at] ?: "Looking…", stuck[file.at] != null) }
                else single(rows).forEach { line ->
                    item { DiffNotes(line, desk, if (line.skipped > 0) null else about(line)) }
                }
                item {
                    Column { Noted(desk, about(null)) }
                    if (desk.writing?.same(about(null)) != true) TextButton({ desk.writing = about(null) }, Modifier.padding(horizontal = 6.dp)) { Text("Comment on the file") }
                }
            }
        }
        if (changes.more > 0) item { Told("And ${changes.more} more files.") }
    }
}

private val ChangedFile.at get() = key to path
private fun LineNote.same(other: LineNote) = key == other.key && file == other.file && line == other.line && old == other.old

/** A line of a change, with what was said about it under it. */
@Composable
private fun DiffNotes(line: DiffLine, desk: CodeDesk, about: LineNote?) {
    if (about == null) return Skipped(line.skipped)
    Column {
        Row(Modifier.fillMaxWidth().background(line.colour).clickable(onClickLabel = "Comment on this line") { desk.writing = desk.notes.firstOrNull { it.same(about) } ?: about }.padding(end = 8.dp)) {
            Number(line.number)
            Code(line.sign, Modifier.width(14.dp))
            Code(line.text, Modifier.weight(1f))
        }
        Noted(desk, about)
    }
}

@Composable
private fun Noted(desk: CodeDesk, about: LineNote) {
    val writing = desk.writing?.takeIf { it.same(about) }
    val said = desk.notes.firstOrNull { it.same(about) }
    val colors = MaterialTheme.colorScheme
    if (writing != null) Column(Modifier.fillMaxWidth().background(colors.surfaceContainer).padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        val cursor = remember { FocusRequester() }
        LaunchedEffect(Unit) { cursor.requestFocus() }
        OutlinedTextField(writing.text, { desk.writing = writing.copy(text = it) }, Modifier.fillMaxWidth().focusRequester(cursor), placeholder = { Text("What should be different?") }, minLines = 2, maxLines = 8)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End), modifier = Modifier.fillMaxWidth()) {
            if (said != null) TextButton({ desk.notes -= said; desk.writing = null }) { Text("Delete", color = colors.error) }
            TextButton({ desk.writing = null }) { Text("Cancel") }
            Button({ desk.notes = (if (said != null) desk.notes.map { if (it === said) writing else it } else desk.notes + writing); desk.writing = null }, enabled = writing.text.isNotBlank()) { Text("Add comment") }
        }
    } else if (said != null) Row(
        Modifier.fillMaxWidth().padding(8.dp).clip(RoundedCornerShape(10.dp)).background(colors.primaryContainer).clickable(onClickLabel = "Change your comment") { desk.writing = said }.padding(10.dp),
    ) { Text(said.text, style = MaterialTheme.typography.bodyMedium, color = colors.onPrimaryContainer) }
}

// Files

@Composable
private fun Files(chat: Conversation, platform: Platform, desk: CodeDesk, again: Int, ask: suspend (PanelAsk) -> PanelAnswer) {
    val file = desk.file
    if (file != null) return FileEditor(file, platform, desk, ask)
    val (changes, problem) = answerTo<PanelAnswer.Changes>(chat.id, ask, PanelAsk.Changes, again)
    val places = changes?.places ?: return Told(problem ?: "Looking…", problem != null)
    // With only one there's nothing to pick.
    val place = places.firstOrNull { it.key == desk.place } ?: places.singleOrNull()
    val colors = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    var trouble by remember { mutableStateOf<String?>(null) }
    var naming by remember { mutableStateOf<String?>(null) }
    if (place == null) {
        if (places.isEmpty()) return Told("This chat has no folders or repositories.")
        return LazyColumn { items(places) { one -> OpenRow(visible(one.name), visible(one.where), { desk.place = one.key; desk.path = "" }, start = { Icon(if (one.repository) Icons.Outlined.Code else Icons.Outlined.FolderOpen, null, tint = colors.onSurfaceVariant) }) } }
    }
    val inside = desk.path.isNotEmpty()
    fun up() { if (inside) desk.path = desk.path.substringBeforeLast('/', "") else desk.place = null }
    platform.OnBack(inside || places.size > 1) { up() }
    val (folder, missing) = answerTo<PanelAnswer.Folder>(chat.id, ask, PanelAsk.Folder(place.key, desk.path), again, chat.busy)
    fun open(path: String) { trouble = null; scope.launch { try { desk.file = (ask(PanelAsk.File(place.key, path)) as PanelAnswer.File).let { OpenFile(place.key, path, it.text, it.text, it.version) } } catch (e: ChatException) { trouble = e.message } } }
    fun within(name: String) = if (inside) "${desk.path}/$name" else name
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            if (inside || places.size > 1) IconButton(::up) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Up") }
            Text(visible(place.name) + if (inside) "/${visible(desk.path)}" else "", Modifier.weight(1f).padding(horizontal = 12.dp, vertical = 12.dp), maxLines = 1, overflow = TextOverflow.StartEllipsis, style = MaterialTheme.typography.titleSmall)
            if (!place.readOnly) IconButton({ naming = "" }) { Icon(Icons.Outlined.NoteAdd, "New file") }
        }
        (trouble ?: missing)?.let { Told(it, true) }
        if (folder == null && missing == null) Told("Looking…")
        LazyColumn(Modifier.weight(1f)) {
            items(folder?.entries.orEmpty()) { entry ->
                Row(
                    Modifier.fillMaxWidth().clickable { if (entry.folder) desk.path = within(entry.name) else open(within(entry.name)) }.heightIn(min = 42.dp).padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(if (entry.folder) Icons.Outlined.Folder else Icons.Outlined.Description, if (entry.folder) "Folder" else null, Modifier.size(18.dp), tint = if (entry.folder) colors.primary else colors.onSurfaceVariant)
                    Text(visible(entry.name), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                }
            }
            if (folder != null && folder.entries.isEmpty()) item { Told("It's empty.") }
            if (folder != null && folder.more > 0) item { Told("And ${folder.more} more.") }
        }
    }
    naming?.let { name ->
        Popup("New file", { naming = null }, "Make it", name.isNotBlank(), {
            val path = within(name.trim())
            naming = null
            scope.launch { try { desk.file = OpenFile(place.key, path, "", "", (ask(PanelAsk.Save(place.key, path, "", null)) as PanelAnswer.Saved).version) } catch (e: ChatException) { trouble = e.message } }
        }) { OutlinedTextField(name, { naming = it }, Modifier.fillMaxWidth(), label = { Text("Name") }, singleLine = true) }
    }
}

@Composable
private fun FileEditor(file: OpenFile, platform: Platform, desk: CodeDesk, ask: suspend (PanelAsk) -> PanelAnswer) {
    val scope = rememberCoroutineScope()
    val dark = Look.dark
    val colors = MaterialTheme.colorScheme
    var problem by remember(file.key, file.path) { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    var leaving by remember { mutableStateOf(false) }
    val type = file.path.substringAfterLast('.', "")
    fun close() { if (file.changed) leaving = true else desk.file = null }
    fun save() {
        if (saving) return
        saving = true
        problem = null
        scope.launch {
            try {
                val saved = ask(PanelAsk.Save(file.key, file.path, file.text, file.version)) as PanelAnswer.Saved
                // They may have typed on meanwhile.
                desk.file = desk.file?.takeIf { it.key == file.key && it.path == file.path }?.copy(saved = file.text, version = saved.version)
            } catch (e: ChatException) { problem = e.message } finally { saving = false }
        }
    }
    platform.OnBack(true) { close() }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(::close) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back to the folder") }
            Text(visible(file.path), Modifier.weight(1f).padding(horizontal = 8.dp), maxLines = 1, overflow = TextOverflow.StartEllipsis, style = MaterialTheme.typography.titleSmall)
            if (file.changed) Button(::save, enabled = !saving) { Text(if (saving) "Saving" else "Save") }
        }
        problem?.let { Told(it, true) }
        HorizontalDivider(color = colors.outlineVariant)
        BasicTextField(
            file.text, { desk.file = file.copy(text = it) },
            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).horizontalScroll(rememberScrollState()).padding(14.dp).onPreviewKeyEvent { e ->
                if (e.key == Key.S && (e.isCtrlPressed || e.isMetaPressed)) { if (e.type == KeyEventType.KeyDown && file.changed) save(); true } else false
            },
            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = Look.code, color = colors.onSurface), cursorBrush = SolidColor(colors.primary),
            // Colouring a long file again at each key pressed would make typing slow.
            visualTransformation = if (file.text.length > MOST_COLOURED) VisualTransformation.None else remember(type, dark) { VisualTransformation { TransformedText(inked(it.text, type, dark), OffsetMapping.Identity) } },
        )
    }
    if (leaving) AlertDialog(
        onDismissRequest = { leaving = false },
        title = { Text("Close without saving?") }, text = { Text("What you changed in ${visible(file.path.substringAfterLast('/'))} isn't saved.") },
        confirmButton = { TextButton({ leaving = false; desk.file = null }) { Text("Don't save") } }, dismissButton = { TextButton({ leaving = false }) { Text("Keep editing") } },
    )
}

private const val MOST_COLOURED = 60_000

// Pull requests

private val Good: Color @Composable get() = if (Look.dark) Color(0xFF6FCF83) else Color(0xFF1F7A35)

@Composable
private fun Pull.mark(): Pair<ImageVector, Color> = when {
    bad -> Icons.Outlined.ErrorOutline to MaterialTheme.colorScheme.error
    ready || state == PullState.MERGED -> Icons.Outlined.CheckCircle to Good
    else -> Icons.Outlined.Schedule to MaterialTheme.colorScheme.onSurfaceVariant
}

/** Above the message box: how the pull requests of this chat are going. */
@Composable
internal fun PullStrip(chat: Conversation, onOpen: () -> Unit) = Column(Modifier.fillMaxWidth()) {
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    chat.pullsShown.forEach { pull ->
        val (icon, tint) = pull.mark()
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(onClickLabel = "Show its checks", onClick = onOpen).heightIn(min = 36.dp).padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(icon, null, Modifier.size(18.dp), tint = tint)
            Text(pull.short, maxLines = 1, style = MaterialTheme.typography.labelLarge)
            Text(pull.status, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium, color = quiet)
            Text(if (pull.ready) "Merge" else "Details", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        }
    }
}

@Composable
private fun PullList(chat: Conversation, swarm: SwarmController, platform: Platform) = Column(
    Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp),
) {
    if (chat.pulls.isEmpty()) Text("This chat looks after no pull requests. Once it opens one, or you ask it to watch one, its checks show here.", color = MaterialTheme.colorScheme.onSurfaceVariant)
    chat.pullsSorted.forEach { PullCard(chat, it, swarm, platform) }
}

@Composable
internal fun PullCard(chat: Conversation, pull: Pull, swarm: SwarmController, platform: Platform) = Panel(Modifier.fillMaxWidth()) {
    val scope = rememberCoroutineScope()
    val colors = MaterialTheme.colorScheme
    var doing by remember(pull.link) { mutableStateOf(false) }
    var problem by remember(pull.link) { mutableStateOf<String?>(null) }
    var asking by remember(pull.link) { mutableStateOf(false) }
    var all by rememberSaveable(pull.link) { mutableStateOf(false) }
    fun act(what: PullAct) {
        if (doing) return
        doing = true
        problem = null
        scope.launch { try { swarm.panel(chat.id, PanelAsk.Pull(what, pull.repository, pull.number)) } catch (e: ChatException) { problem = e.message } finally { doing = false } }
    }
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(visible(pull.title).ifEmpty { pull.short }, style = MaterialTheme.typography.titleMedium)
                Text(pull.about, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
            IconButton({ platform.openUrl(pull.link) }) { Icon(Icons.AutoMirrored.Outlined.OpenInNew, "Open on GitHub", Modifier.size(20.dp)) }
        }
        val (icon, tint) = pull.mark()
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(icon, null, Modifier.size(20.dp), tint = tint)
            Text(pull.status, style = MaterialTheme.typography.titleSmall)
        }
        (problem ?: pull.trouble)?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = colors.error) }
        if (!pull.over) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (pull.ready) Button({ asking = true }, enabled = !doing) { Text("Merge") }
            if (pull.broken) Button({ act(PullAct.FIX) }, enabled = !doing && !chat.busy) { Text(if (chat.busy) "Working on it" else "Fix it now") }
            OutlinedButton({ act(PullAct.LOOK) }, enabled = !doing) { Text(if (doing) "Looking…" else "Look again") }
        }
        if (pull.checks.isNotEmpty()) {
            // The ones to worry about first, and only those if there are many.
            val sorted = pull.checksSorted
            val some = if (all || sorted.size <= FEW) sorted else sorted.filter { it.result == CheckResult.FAILED || it.result == CheckResult.WAITING }.take(FEW)
            Column { some.forEach { Check(it, platform) } }
            if (sorted.size > FEW) TextButton({ all = !all }) {
                Text(if (all) "Show fewer" else "Show all ${sorted.size} checks")
                Icon(if (all) Icons.Outlined.KeyboardArrowUp else Icons.Outlined.KeyboardArrowDown, null, Modifier.size(18.dp))
            }
        }
    }
    if (!pull.over) {
        Line()
        SwitchRow("Fix what comes up", pull.fixes, "Failed checks, conflicts and comments from people who work on it") { act(if (it) PullAct.FIXES else PullAct.NO_FIXES) }
        Line()
        SwitchRow("Merge when it's ready", pull.merges, "Once the checks have passed and GitHub allows it") { act(if (it) PullAct.MERGES else PullAct.NO_MERGES) }
    }
    Line()
    TextButton({ act(PullAct.FORGET) }, Modifier.padding(horizontal = 6.dp)) { Text(if (pull.over) "Take it off this list" else "Stop looking after it") }
    if (asking) AlertDialog(
        onDismissRequest = { asking = false },
        title = { Text("Merge ${pull.short}?") },
        text = { Text("${visible(pull.title)} goes into ${visible(pull.base)}.") },
        confirmButton = { TextButton({ asking = false; act(PullAct.MERGE) }) { Text("Merge") } },
        dismissButton = { TextButton({ asking = false }) { Text("Cancel") } },
    )
}

private const val FEW = 6

@Composable
private fun Check(check: PullCheck, platform: Platform) {
    val colors = MaterialTheme.colorScheme
    val (icon, tint, says) = when (check.result) {
        CheckResult.PASSED -> Triple(Icons.Outlined.CheckCircle, Good, "Passed")
        CheckResult.FAILED -> Triple(Icons.Outlined.ErrorOutline, colors.error, "Failed")
        CheckResult.WAITING -> Triple(Icons.Outlined.Schedule, colors.onSurfaceVariant, "Running")
        CheckResult.SKIPPED -> Triple(Icons.Outlined.RemoveCircleOutline, colors.onSurfaceVariant, "Skipped")
    }
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable(enabled = check.link.isNotEmpty(), onClickLabel = "Open it on the web") { platform.openUrl(check.link) }.heightIn(min = 34.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(icon, null, Modifier.size(16.dp), tint = tint)
        Text(visible(check.name), Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
        Text(says, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
    }
}
