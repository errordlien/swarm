package app.swarm.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.AttachFile
import androidx.compose.material.icons.outlined.ChevronLeft
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.Menu
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.TravelExplore
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.RateReview
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.swarm.core.Attachment
import app.swarm.core.AttachmentKind
import app.swarm.core.CallState
import app.swarm.core.ChatException
import app.swarm.core.Conversation
import app.swarm.core.Device
import app.swarm.core.Message
import app.swarm.core.MessageState
import app.swarm.core.ModelRef
import app.swarm.core.Offer
import app.swarm.core.Role
import app.swarm.core.SwarmController
import app.swarm.core.SwarmState
import app.swarm.core.away
import app.swarm.core.ThreadState
import app.swarm.core.artifacts
import app.swarm.core.fromTeam
import app.swarm.core.isCoordinator
import app.swarm.core.isThread
import app.swarm.core.spot
import app.swarm.core.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val ReadingWidth = 780.dp

data class Draft(val text: String = "", val files: List<Attachment> = emptyList(), val research: Boolean = false, val review: Boolean = false)

@Composable
fun ChatScreen(state: SwarmState, swarm: SwarmController, platform: Platform, drafts: MutableMap<String, Draft>, open: OpenArtifact?, onOpen: (OpenArtifact?) -> Unit, onMenu: (() -> Unit)?, onSettings: () -> Unit) {
    val place = state.openId.orEmpty()
    val draft = drafts[place] ?: Draft()
    val chat = state.open
    val made = open?.let { now -> remember(chat) { artifacts(chat?.path().orEmpty()) }.firstOrNull { it.at(now) != null } }
    platform.OnBack(made != null) { onOpen(null) }
    LaunchedEffect(open != null && made == null) { if (open != null && made == null) onOpen(null) }
    fun show(spot: String) {
        val newest = artifacts(chat?.path().orEmpty()).any { it.versions.last().spot == spot }
        onOpen(OpenArtifact(spot, newest))
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val panel: @Composable () -> Unit = { if (made != null && open != null) ArtifactPanel(made, open, platform, onOpen) }
        val beside = maxWidth >= 800.dp
        // On a phone it covers the chat, which stays where it was underneath.
        Row(Modifier.fillMaxSize()) {
            Box(Modifier.weight(1f)) {
                Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (onMenu != null) IconButton(onMenu) { Icon(Icons.Outlined.Menu, "Chats") }
                        Column(Modifier.weight(1f).padding(horizontal = 8.dp)) {
                            Text(chat?.title ?: if (state.meeting) SwarmController.COORDINATOR else "New chat", maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                            val project = if (chat == null) state.project else state.project(chat.projectId)
                            val thread = chat != null && chat.isThread && project != null
                            if (project != null) Text(if (thread) "${project.name}, back to the coordinator" else project.name, if (thread) Modifier.clickable { swarm.openCoordinator(project.id) } else Modifier, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                        }
                    }
                    Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                        when {
                            state.settings.providers.isEmpty() && state.settings.devices.isEmpty() && chat == null -> Welcome(onSettings)
                            chat == null && state.meeting && state.project != null -> MeetCoordinator()
                            chat == null -> Text("What are we working on?", style = MaterialTheme.typography.headlineSmall)
                            else -> Messages(chat, state, swarm, platform, ::show)
                        }
                    }
                    Composer(
                        draft, state, swarm, platform, onSettings,
                        onChange = { change -> drafts[place] = change(drafts[place] ?: Draft()) },
                        onSend = {
                            val now = drafts[place] ?: Draft()
                            if (swarm.send(now.text, now.files, now.research && state.searches, now.review)) drafts.remove(place)
                        },
                    )
                }
            }
            if (beside && made != null) {
                VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Box(Modifier.weight(1.1f)) { panel() }
            }
        }
        if (!beside && made != null) Surface(Modifier.fillMaxSize()) { panel() }
    }
}

@Composable
private fun Welcome(onSettings: () -> Unit) {
    Column(Modifier.widthIn(max = 420.dp).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text("Connect your first model", style = MaterialTheme.typography.headlineSmall)
        Text(
            "Swarm works with models on your own PC, like Ollama or LM Studio, and with cloud models through an API key. Already use Swarm on another device? Link it in Settings to use the models there.",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Button(onSettings) { Text("Add a provider") }
    }
}

@Composable
private fun Messages(chat: Conversation, state: SwarmState, swarm: SwarmController, platform: Platform, onOpen: (String) -> Unit) {
    val path = remember(chat) { chat.path() }
    val list = rememberLazyListState()
    // Follow the reply as it's written, until the person scrolls up to read.
    var follow by remember(chat.id) { mutableStateOf(true) }
    val watcher = remember(chat.id) {
        object : NestedScrollConnection {
            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput && consumed.y > 0) follow = false
                if (consumed.y <= 0 && !list.canScrollForward) follow = true
                return Offset.Zero
            }
        }
    }
    LaunchedEffect(chat.id, path.size) { follow = true; list.scrollToItem(path.size) }
    LaunchedEffect(path.lastOrNull()) { if (follow) list.scrollToItem(path.size) }
    LazyColumn(
        Modifier.fillMaxSize().nestedScroll(watcher), list, horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        items(path, key = { it.id }) { message ->
            Box(Modifier.widthIn(max = ReadingWidth).fillMaxWidth().padding(horizontal = 16.dp)) {
                if (message.fromTeam) TeamMessage(if (chat.isCoordinator) "From a thread" else "From the coordinator", message.text) { Versions(chat, message, state.replying, swarm) }
                else if (message.role == Role.USER) UserMessage(chat, message, state.replying, swarm, platform)
                else Reply(chat, message, state, swarm, platform, onOpen)
            }
        }
        // On its way, once this chat is free or there's room for another thread.
        if (state.onTeam(chat)) items(state.mailFor(chat.id), key = { "mail ${it.id}" }) { mail ->
            Box(Modifier.widthIn(max = ReadingWidth).fillMaxWidth().padding(horizontal = 16.dp)) {
                TeamMessage((if (chat.isCoordinator) "From a thread" else "From the coordinator") + ", waiting its turn", mail.text)
            }
        }
        item(key = "end") { Spacer(Modifier.size(1.dp)) }
    }
}

@Composable
private fun UserMessage(chat: Conversation, message: Message, busy: Boolean, swarm: SwarmController, platform: Platform) {
    var editing by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
        if (message.attachments.isNotEmpty()) Files(message.attachments, swarm, platform, null)
        if (message.text.isNotEmpty()) {
            SelectionContainer {
                Text(
                    message.text,
                    Modifier.padding(start = 40.dp, top = 4.dp).clip(RoundedCornerShape(18.dp)).background(MaterialTheme.colorScheme.secondaryContainer).padding(horizontal = 16.dp, vertical = 10.dp),
                    color = MaterialTheme.colorScheme.onSecondaryContainer, style = MaterialTheme.typography.bodyLarge,
                )
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (message.research || message.review) Text(if (message.research) "Research" else "Code review", Modifier.padding(end = 8.dp), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
            Versions(chat, message, busy, swarm)
            Action(Icons.Outlined.ContentCopy, "Copy") { platform.copy(message.text) }
            Action(Icons.Outlined.Edit, "Edit", !busy) { editing = true }
        }
    }
    if (editing) {
        var text by remember { mutableStateOf(message.text) }
        AlertDialog(
            onDismissRequest = { editing = false },
            title = { Text("Edit message") },
            text = { OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth().heightIn(max = 320.dp)) },
            confirmButton = { TextButton({ if (swarm.edit(message, text)) editing = false }) { Text("Send") } },
            dismissButton = { TextButton({ editing = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun Reply(chat: Conversation, message: Message, state: SwarmState, swarm: SwarmController, platform: Platform, onOpen: (String) -> Unit) {
    val busy = state.replying
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val streaming = message.state == MessageState.STREAMING
        message.steps.forEachIndexed { at, step ->
            if (step.reasoning.isNotBlank()) Thinking(step.reasoning, false)
            if (step.text.isNotBlank()) SelectionContainer { MarkdownView(step.text, platform) { onOpen(spot(message.id, at, it)) } }
            step.calls.forEachIndexed { i, call ->
                val thread = if (chat.isCoordinator && call.name == "start_thread") call.thread()?.let(state.chats::get) else null
                if (thread != null) ThreadCard(thread, state) { swarm.open(thread.id) } else ToolView(call) { swarm.answer(message, at, i, it) }
                call.files.forEach { MadeFile(it, swarm, platform, state.arrived) }
            }
        }
        // While a tool runs or waits for an answer, that's what's being waited for.
        val usingTool = message.steps.lastOrNull()?.calls.orEmpty().any { it.state == CallState.RUNNING || it.state == CallState.WAITING }
        if (message.reasoning.isNotBlank()) Thinking(message.reasoning, streaming && message.text.isEmpty())
        else if (streaming && message.text.isEmpty() && !usingTool) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                Text("Waiting for ${writer(message, state)}", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (message.text.isNotEmpty()) SelectionContainer { MarkdownView(message.text, platform) { onOpen(spot(message.id, message.steps.size, it)) } }
        message.notice?.let {
            val failed = message.state == MessageState.FAILED
            Text(
                it,
                if (failed) Modifier.clip(RoundedCornerShape(10.dp)).background(MaterialTheme.colorScheme.errorContainer).padding(12.dp) else Modifier,
                color = if (failed) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        if (!streaming) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Versions(chat, message, busy, swarm)
                Action(Icons.Outlined.ContentCopy, "Copy", message.fullText.isNotEmpty()) { platform.copy(message.fullText) }
                Action(Icons.Outlined.Refresh, "Try again", !busy) { swarm.retry(message) }
                Text(writer(message, state) + used(message), Modifier.padding(start = 8.dp), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** Roughly, as most providers don't say. */
private fun used(message: Message): String = when (val n = message.tokens) {
    0L -> ""
    in 1..999 -> ", under 1k tokens"
    in 1_000..999_999 -> ", about ${n / 1000}k tokens"
    else -> ", about ${n / 100_000 / 10.0}m tokens"
}

/** The model that wrote it, and where if not here. */
private fun writer(message: Message, state: SwarmState): String =
    message.model?.model.orEmpty() + message.model?.device?.let { id -> state.settings.devices.firstOrNull { it.id == id }?.name }?.let { " on $it" }.orEmpty()

@Composable
private fun Thinking(text: String, now: Boolean) {
    var open by remember { mutableStateOf(false) }
    Column {
        TextButton({ open = !open }) { Text(if (now) "Thinking…" else if (open) "Hide thinking" else "Show thinking") }
        if (open) {
            SelectionContainer {
                Text(text.trim(), Modifier.padding(start = 12.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun Versions(chat: Conversation, message: Message, busy: Boolean, swarm: SwarmController) {
    val versions = remember(chat, message.id) { chat.versions(message) }
    if (versions.size < 2) return
    val at = versions.indexOfFirst { it.id == message.id }
    Action(Icons.Outlined.ChevronLeft, "Earlier version", !busy && at > 0) { swarm.showVersion(versions[at - 1].id) }
    Text("${at + 1}/${versions.size}", style = MaterialTheme.typography.labelMedium)
    Action(Icons.Outlined.ChevronRight, "Later version", !busy && at < versions.size - 1) { swarm.showVersion(versions[at + 1].id) }
}

@Composable
private fun Action(icon: ImageVector, label: String, enabled: Boolean = true, onClick: () -> Unit) {
    IconButton(onClick, Modifier.size(36.dp), enabled = enabled) {
        Icon(icon, label, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (enabled) 1f else 0.35f))
    }
}

@Composable
private fun Files(files: List<Attachment>, swarm: SwarmController, platform: Platform, onRemove: ((Attachment) -> Unit)?) {
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        files.forEach { file ->
            val shape = RoundedCornerShape(10.dp)
            Row(Modifier.clip(shape).border(1.dp, MaterialTheme.colorScheme.outlineVariant, shape).padding(6.dp), verticalAlignment = Alignment.CenterVertically) {
                if (file.kind == AttachmentKind.IMAGE) {
                    val picture by produceState<ImageBitmap?>(null, file.id) {
                        value = withContext(Dispatchers.Default) { swarm.file(file.id)?.let(platform::decodeImage) }
                    }
                    picture?.let { Image(it, file.name, Modifier.size(if (onRemove == null) 120.dp else 48.dp).clip(RoundedCornerShape(6.dp)), contentScale = ContentScale.Crop) }
                }
                if (file.kind != AttachmentKind.IMAGE || onRemove != null) {
                    Text(file.name, Modifier.widthIn(max = 180.dp).padding(horizontal = 8.dp), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                }
                if (onRemove != null) Action(Icons.Outlined.Close, "Remove ${file.name}") { onRemove(file) }
            }
        }
    }
}

@Composable
private fun Composer(
    draft: Draft,
    state: SwarmState,
    swarm: SwarmController,
    platform: Platform,
    onSettings: () -> Unit,
    onChange: ((Draft) -> Draft) -> Unit,
    onSend: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var choosing by remember { mutableStateOf(false) }
    var picking by remember { mutableStateOf(false) }
    var ways by remember { mutableStateOf(false) }
    val researching = draft.research && state.searches
    var problem by remember { mutableStateOf<String?>(null) }
    val shape = RoundedCornerShape(22.dp)
    val ready = draft.text.isNotBlank() || draft.files.isNotEmpty()
    Column(
        Modifier.widthIn(max = ReadingWidth).fillMaxWidth().padding(12.dp).clip(shape)
            .background(MaterialTheme.colorScheme.surfaceContainer).border(1.dp, MaterialTheme.colorScheme.outlineVariant, shape).padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (draft.files.isNotEmpty()) Files(draft.files, swarm, platform) { gone -> onChange { it.copy(files = it.files - gone) } }
        state.open?.takeIf { it.isCoordinator && state.onTeam(it) }?.let { TeamStrip(it, state, swarm) }
        state.folder?.let { folder ->
            Row(Modifier.padding(start = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Working in $folder" + state.device?.let { " on ${it.name}" }.orEmpty(), Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.StartEllipsis, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                Action(Icons.Outlined.Close, "Stop working in this folder", !state.replying) { swarm.workIn(null) }
            }
        }
        val links = (state.open?.let { state.project(it.projectId) } ?: state.project.takeIf { state.openId == null })?.links.orEmpty()
        if (links.isNotEmpty()) {
            val away = links.mapNotNull { folder -> state.away(folder)?.let { "${folder.name}: $it" } }
            Text(
                "Project folders: " + links.joinToString { it.name } + away.joinToString("") { "\n$it" }, Modifier.padding(horizontal = 10.dp), maxLines = 4, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall, color = if (away.isEmpty()) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
            )
        }
        if (researching || draft.review) {
            Row(Modifier.padding(start = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(if (researching) "Research" else "Code review", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                Action(Icons.Outlined.Close, "An ordinary answer instead") { onChange { it.copy(research = false, review = false) } }
            }
        }
        problem?.let { Text(it, Modifier.padding(horizontal = 8.dp).clickable { problem = null }, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
        BasicTextField(
            draft.text, { text -> onChange { it.copy(text = text) } },
            Modifier.fillMaxWidth().heightIn(min = 40.dp, max = 220.dp).padding(horizontal = 10.dp, vertical = 8.dp).onPreviewKeyEvent {
                if (platform.isDesktop && it.key == Key.Enter && !it.isShiftPressed) {
                    if (it.type == KeyEventType.KeyDown && !state.replying) onSend()
                    true
                } else false
            },
            textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
            decorationBox = { field ->
                Box {
                    if (draft.text.isEmpty()) Text(if (researching) "What should be researched?" else if (draft.review) "Paste a pull request's link or code, or say what to review" else "Message", style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    field()
                }
            },
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton({
                scope.launch {
                    problem = null
                    try {
                        platform.pickFiles { file ->
                            val added = swarm.attach(file.name, file.mime, file.bytes)
                            onChange { if (it.files.any { f -> f.id == added.id }) it else it.copy(files = it.files + added) }
                        }
                    } catch (e: ChatException) {
                        problem = e.message
                    }
                }
            }) { Icon(Icons.Outlined.AttachFile, "Attach files") }
            val device = state.device
            if (device != null || platform.isDesktop) Box {
                IconButton({ if (device != null) choosing = true else scope.launch { platform.pickFolder()?.let(swarm::workIn) } }, enabled = !state.replying) { Icon(Icons.Outlined.FolderOpen, "Work in a folder") }
                if (device != null) DropdownMenu(choosing, { choosing = false }) {
                    if (device.folders.isEmpty()) Text("To work on ${device.name}, open Swarm's Settings there and add a folder for linked devices.", Modifier.widthIn(max = 280.dp).padding(16.dp))
                    device.folders.forEach { folder -> DropdownMenuItem({ Text(folder) }, { swarm.workIn(folder); choosing = false }) }
                }
            }
            Box {
                IconButton({ ways = true }) { Icon(Icons.Outlined.Tune, "Research or review") }
                DropdownMenu(ways, { ways = false }) {
                    DropdownMenuItem(
                        { Way("Research", if (state.searches) "Search widely and write a report with sources" else "Needs web search. See Tools in Settings.") },
                        { onChange { it.copy(research = true, review = false) }; ways = false }, enabled = state.searches, leadingIcon = { Icon(Icons.Outlined.TravelExplore, null) },
                    )
                    DropdownMenuItem(
                        { Way("Review code", "A pull request, a folder's changes or code you paste") },
                        { onChange { it.copy(research = false, review = true) }; ways = false }, leadingIcon = { Icon(Icons.Outlined.RateReview, null) },
                    )
                }
            }
            TextButton({ if (state.settings.providers.isEmpty() && state.settings.devices.isEmpty()) onSettings() else picking = true }, Modifier.weight(1f, fill = false)) {
                Text(state.model?.model?.plus(state.device?.let { " on ${it.name}" }.orEmpty()) ?: "Pick a model", maxLines = 1, overflow = TextOverflow.Ellipsis)
                Icon(Icons.Outlined.KeyboardArrowDown, null, Modifier.size(18.dp))
            }
            Spacer(Modifier.weight(1f))
            val queued = state.open?.takeIf { it.isThread && state.onTeam(it) && state.threadState(it) == ThreadState.QUEUED && state.mailFor(it.id).isNotEmpty() }
            if (queued != null && !ready) FilledIconButton({ swarm.stopThread(queued.id) }) { Icon(Icons.Outlined.Stop, "Stop") }
            else if (state.replying) FilledIconButton({ swarm.stop() }) { Icon(Icons.Outlined.Stop, "Stop") }
            else FilledIconButton(onSend, enabled = ready) { Icon(Icons.Outlined.ArrowUpward, "Send") }
        }
    }
    if (picking) ModelPicker(state, swarm, state.model, swarm::pickModel) { picking = false }
}

@Composable
private fun Way(name: String, about: String) = Column(Modifier.widthIn(max = 280.dp).padding(vertical = 4.dp)) {
    Text(name)
    Text(about, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
fun ModelPicker(state: SwarmState, swarm: SwarmController, picked: ModelRef?, onPick: (ModelRef) -> Unit, onClose: () -> Unit) {
    var query by remember { mutableStateOf("") }
    LaunchedEffect(Unit) { swarm.refreshDevices() }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(if (state.settings.devices.isEmpty()) "Pick a model" else "Pick a model and device") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), singleLine = true, placeholder = { Text("Search models") })
                LazyColumn(Modifier.heightIn(max = 420.dp).fillMaxWidth()) {
                    val here = state.settings.providers.map { Offer(it.id, it.name, state.settings.models[it.id].orEmpty()) }
                    val places = listOf<Device?>(null) + state.settings.devices
                    places.forEach { device ->
                        (device?.offers ?: here).forEach { offer ->
                            val typed = query.trim()
                            val models = offer.models.filter { it.contains(typed, ignoreCase = true) }
                            item(key = "${device?.id}/${offer.providerId}") {
                                Text(
                                    offer.name + if (device == null) "" else " on ${device.name}" + if (state.reached[device.id] == false) " (not answering)" else "",
                                    Modifier.padding(top = 12.dp, bottom = 4.dp), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary,
                                )
                            }
                            // Some providers don't list everything they serve.
                            val rows = if (typed.isNotEmpty() && offer.models.none { it.equals(typed, ignoreCase = true) }) models + typed else models
                            items(rows, key = { "${device?.id}/${offer.providerId}/$it" }) { model ->
                                val ref = ModelRef(offer.providerId, model, device?.id)
                                Text(
                                    if (model in offer.models) model else "Use \"$model\"",
                                    Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                                        .background(if (ref == picked) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh)
                                        .clickable { onPick(ref); onClose() }.padding(12.dp),
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClose) { Text("Close") } },
    )
}
