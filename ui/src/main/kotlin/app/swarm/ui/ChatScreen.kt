package app.swarm.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.AttachFile
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.ChevronLeft
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.Computer
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Devices
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material.icons.outlined.Map
import androidx.compose.material.icons.outlined.Menu
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.RateReview
import androidx.compose.material.icons.outlined.School
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.TravelExplore
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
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
import androidx.compose.ui.semantics.Role as ButtonRole
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.swarm.core.Attachment
import app.swarm.core.AttachmentKind
import app.swarm.core.CallState
import app.swarm.core.ChatException
import app.swarm.core.Conversation
import app.swarm.core.Device
import app.swarm.core.MAIN_CHANNEL
import app.swarm.core.Message
import app.swarm.core.MessageState
import app.swarm.core.ModelRef
import app.swarm.core.Role
import app.swarm.core.SwarmController
import app.swarm.core.SwarmState
import app.swarm.core.ThreadState
import app.swarm.core.answerTo
import app.swarm.core.artifacts
import app.swarm.core.checklist
import app.swarm.core.PULLS
import app.swarm.core.codes
import app.swarm.core.planning
import app.swarm.core.away
import app.swarm.core.channel
import app.swarm.core.fromMain
import app.swarm.core.fromProject
import app.swarm.core.fromGitHub
import app.swarm.core.fromTeam
import app.swarm.core.pullsShown
import app.swarm.core.fromWatch
import app.swarm.core.isChannel
import app.swarm.core.isCoordinator
import app.swarm.core.isThread
import app.swarm.core.isWatch
import app.swarm.core.modelGroups
import app.swarm.core.EFFORTS
import app.swarm.core.HERE
import app.swarm.core.ignoresEffort
import app.swarm.core.threadDefault
import app.swarm.core.choice
import app.swarm.core.nameOf
import app.swarm.core.obstacle
import app.swarm.core.question
import app.swarm.core.refines
import app.swarm.core.spot
import app.swarm.core.thread
import app.swarm.core.visible
import java.time.LocalTime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val ReadingWidth = 768.dp

/** With [more] on lines of its own. */
internal fun String.adding(more: String) = if (more.isEmpty()) this else if (isBlank()) more else "${trimEnd()}\n\n$more"

data class Draft(val text: String = "", val files: List<Attachment> = emptyList(), val research: Boolean = false, val review: Boolean = false, /** The skill to use, by id. */ val skill: String? = null, /** Whether to approve a plan first, or null for however the chat is now. */ val plan: Boolean? = null) {
    fun plans(state: SwarmState) = (plan ?: (state.open?.planning == true)) && state.codes(1)
}

@Composable
internal fun ChatScreen(state: SwarmState, swarm: SwarmController, platform: Platform, drafts: MutableMap<String, Draft>, desks: MutableMap<String, CodeDesk>, open: OpenArtifact?, onOpen: (OpenArtifact?) -> Unit, onMenu: (() -> Unit)?, onSettings: (SettingsPage?) -> Unit, onProject: (String) -> Unit) {
    val place = state.openId.orEmpty()
    val draft = drafts[place] ?: Draft()
    val chat = state.open
    val channel = chat?.takeIf { it.isCoordinator }?.let { state.project(it.projectId) }?.takeIf { it.isChannel }
    val made = open?.let { now -> remember(chat) { artifacts(chat?.path().orEmpty()) }.firstOrNull { it.at(now) != null } }
    val desk = desks.getOrPut(place) { CodeDesk() }
    val parts = chat?.let { codeParts(it, state) }.orEmpty()
    val coding = desk.shown && made == null && parts.isNotEmpty()
    platform.OnBack(made != null || coding) { if (made != null) onOpen(null) else desk.shown = false }
    fun code(part: CodePart?) { onOpen(null); if (part != null) desk.part = part; desk.shown = part != null || !desk.shown }
    LaunchedEffect(open != null && made == null) { if (open != null && made == null) onOpen(null) }
    fun show(spot: String) {
        val newest = artifacts(chat?.path().orEmpty()).any { it.versions.last().spot == spot }
        onOpen(OpenArtifact(spot, newest))
    }
    val change = { how: (Draft) -> Draft -> drafts[place] = how(drafts[place] ?: Draft()) }
    // Goes up when a starter is pressed, which means they want to write next.
    var starts by remember { mutableStateOf(0) }
    val start = { how: (Draft) -> Draft -> change(how); starts++; Unit }
    // Nothing said yet, so the message box can be the middle of the screen where there's room.
    val fresh = chat == null && !state.meeting
    val corrected = remember(chat) { chat?.path().orEmpty().let { path -> path.indices.filter { path[it].refines }.mapNotNullTo(HashSet()) { at -> path.take(at).lastOrNull { it.role == Role.ASSISTANT }?.id } } }
    val connected = state.settings.providers.isNotEmpty() || state.settings.devices.isNotEmpty()
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val panel: @Composable () -> Unit = { if (made != null && open != null) ArtifactPanel(made, open, platform, onOpen) else if (coding && chat != null) CodePanel(chat, state, swarm, platform, desk) { desk.shown = false } }
        val roomy = maxWidth >= 800.dp
        val centred = fresh && connected && maxWidth >= 600.dp && maxHeight >= 560.dp
        // On a phone it covers the chat, which stays where it was underneath.
        Row(Modifier.fillMaxSize()) {
            Box(Modifier.weight(1f)) {
                Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                    Header(chat, state, swarm, platform, onMenu, if (parts.isEmpty()) null else ({ code(null) }), onProject)
                    Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = if (centred) Alignment.BottomCenter else Alignment.Center) {
                        when {
                            chat != null && chat.messages.isEmpty() && channel != null && connected -> ChannelStart(channel, state, swarm, platform)
                            chat != null -> CompositionLocalProvider(LocalWriting provides { more -> change { it.copy(text = it.text.adding(more)) } }) { Messages(chat, corrected, state, swarm, platform, ::show) }
                            !connected -> Welcome(onSettings)
                            state.meeting && state.project != null -> MeetCoordinator()
                            centred -> Greeting(state)
                            // On a phone the starters sit under the greeting, and with large text the two scroll rather than lie across each other.
                            else -> BoxWithConstraints(Modifier.fillMaxSize()) {
                                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = maxHeight), Arrangement.SpaceBetween, Alignment.CenterHorizontally) {
                                    Spacer(Modifier)
                                    Greeting(state)
                                    if (draft == Draft()) Starters(state, swarm, platform, start) else Spacer(Modifier)
                                }
                            }
                        }
                    }
                    if (fresh && connected) SessionPick(state, swarm)
                    // Always at this place in the code, so it keeps the cursor when the first message moves it down.
                    if (chat?.isWatch == true) WatchFoot(chat, state, swarm) else Composer(
                        draft, state, swarm, platform, starts, { onSettings(SettingsPage.MODELS) }, { onSettings(SettingsPage.SKILLS) }, change,
                        onSend = {
                            val now = drafts[place] ?: Draft()
                            if (swarm.begin(now.text, now.files, now.research && state.searches, now.review, now.skill, now.plans(state))) drafts.remove(place)
                        },
                        onCode = { code(CodePart.PULLS) },
                    )
                    if (centred) Box(Modifier.weight(1f)) { if (draft == Draft()) Starters(state, swarm, platform, start) }
                }
            }
            if (roomy && (made != null || coding)) {
                VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Box(Modifier.weight(1.1f)) { panel() }
            }
        }
        if (!roomy && (made != null || coding)) Surface(Modifier.fillMaxSize()) { panel() }
    }
}

@Composable
private fun Header(chat: Conversation?, state: SwarmState, swarm: SwarmController, platform: Platform, onMenu: (() -> Unit)?, onCode: (() -> Unit)?, onProject: (String) -> Unit) {
    val project = if (chat == null) state.project else state.project(chat.projectId)
    val thread = chat != null && chat.isThread && project != null
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    // Channels have no page. What's in one leads back to its conversation.
    val channel = project?.takeIf { it.isChannel }
    val lead = chat != null && chat.isCoordinator
    var watching by remember(chat?.id) { mutableStateOf(false) }
    fun up() { if (project != null) if (channel != null) swarm.openChannel(project.id) else if (thread) swarm.openCoordinator(project.id) else onProject(project.id) }
    Row(Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        if (onMenu != null) IconButton(onMenu) { Icon(Icons.Outlined.Menu, "Chats") }
        if (project != null) Box(Modifier.padding(start = 8.dp).clip(RoundedCornerShape(10.dp)).clickable(enabled = channel == null || !lead, onClickLabel = "Open the project") { if (channel != null) up() else onProject(project.id) }.semantics { contentDescription = "Open ${project.name}" }) { ProjectIcon(project, 32.dp) }
        Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
            val title = if (channel != null && lead) channel.name else chat?.title ?: if (state.solo) "Separate chat" else if (project != null) SwarmController.COORDINATOR else ""
            if (title.isNotEmpty()) Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
            val back = thread || chat?.isWatch == true
            if (channel != null && lead) Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (channel.id != MAIN_CHANNEL.id) Text("Under Main", Modifier.clickable(onClickLabel = "Open Main") { swarm.openChannel(MAIN_CHANNEL.id) }, maxLines = 1, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                channel.instructions.lineSequence().firstOrNull { it.isNotBlank() }?.let { Text(it, Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = quiet) }
            }
            else if (project != null) Text(if (channel != null) "Back to ${project.name}" else if (thread) "${project.name}, back to the coordinator" else project.name, Modifier.clickable { up() }, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = if (back) MaterialTheme.colorScheme.primary else quiet)
        }
        if (project != null && (lead || (chat == null && state.meeting))) WatchButton(project, state) { watching = true }
        if (onCode != null) IconButton(onCode) { Icon(Icons.Outlined.Code, "Changes and files") }
        if (channel != null && lead) EditChannel(channel, state, swarm)
    }
    if (watching && project != null) WatchList(project, state, swarm, platform) { watching = false }
}

/** Under a watch's own work, in place of the message box. */
@Composable
private fun WatchFoot(chat: Conversation, state: SwarmState, swarm: SwarmController) = Row(
    Modifier.widthIn(max = ReadingWidth).fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
) {
    Text("This is where it works, and only its last few runs are kept. To talk about it, go back to ${state.project(chat.projectId)?.name ?: "its channel"}.", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    val watch = state.watch(chat)
    if (chat.busy) TextButton({ swarm.stop() }) { Text("Stop") } else if (watch != null) TextButton({ swarm.runWatch(watch.id) }) { Text("Run now") }
}

/** What an empty chat says. */
@Composable
private fun Greeting(state: SwarmState) {
    val hour = remember { LocalTime.now().hour }
    val hello = if (hour in 5..11) "Good morning" else if (hour in 12..17) "Good afternoon" else "Good evening"
    Column(Modifier.padding(horizontal = 24.dp, vertical = 20.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(Modifier.padding(bottom = 8.dp)) { SwarmMark(60.dp) }
        Text(hello, style = MaterialTheme.typography.headlineLarge, textAlign = TextAlign.Center)
        Text(state.project?.let { "What's next for ${it.name}?" } ?: "What are we working on?", style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
        val host = state.host
        Text(
            if (host == null) "A separate chat knows nothing of the others, and can't start threads."
            else "${if (host.isChannel) host.name else "The coordinator"} ${if (state.target?.messages.isNullOrEmpty()) "answers, and" else "carries on from last time, and"} can split a big job into threads.",
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center,
        )
    }
}

/** Who the next message goes to. It's a coordinator unless they want a separate chat. [inside] a project's page, only that project's. */
@Composable
internal fun SessionPick(state: SwarmState, swarm: SwarmController, inside: Boolean = false) {
    var open by remember { mutableStateOf(false) }
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    val main = state.channels.first()
    val project = state.project
    Box(Modifier.widthIn(max = ReadingWidth).fillMaxWidth().padding(horizontal = 16.dp)) {
        Row(
            Modifier.clip(RoundedCornerShape(12.dp)).clickable(role = ButtonRole.Button, onClickLabel = "Choose who to talk to") { open = true }.heightIn(min = 40.dp).padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (state.solo) Icon(Icons.Outlined.ChatBubbleOutline, null, Modifier.size(18.dp), tint = quiet) else if (inside) Icon(Icons.Outlined.Hub, null, Modifier.size(18.dp), tint = quiet) else ProjectIcon(project ?: main, 20.dp)
            Text(
                if (state.solo) "Separate chat" + (project?.takeIf { !inside }?.let { " in ${it.name}" } ?: "") else if (inside) "With the coordinator" else "With ${(project ?: main).name}",
                Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelLarge,
            )
            Icon(Icons.Outlined.KeyboardArrowDown, null, Modifier.size(18.dp), tint = quiet)
        }
        DropdownMenu(open, { open = false }) {
            fun pick(how: () -> Unit) { open = false; how() }
            if (inside) DropdownMenuItem({ Choice("The coordinator", "Knows the project, and splits big jobs into threads") }, { pick { swarm.goSolo(false) } }, leadingIcon = { Icon(Icons.Outlined.Hub, null) })
            else (listOf(main) + state.projects).forEach { one ->
                DropdownMenuItem({ if (one.isChannel) Choice(one.name, "For anything that isn't in a project") else Text(one.name, maxLines = 1, overflow = TextOverflow.Ellipsis) }, { pick { swarm.openProject(one.id.takeIf { !one.isChannel }) } }, leadingIcon = { ProjectIcon(one, 24.dp) })
            }
            DropdownMenuItem({ Choice("A separate chat", "One conversation, with no coordinator") }, { pick { swarm.goSolo(true) } }, leadingIcon = { Icon(Icons.Outlined.ChatBubbleOutline, null) })
        }
    }
}

/** Some of what it can do besides chat, a tap away. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Starters(state: SwarmState, swarm: SwarmController, platform: Platform, onChange: ((Draft) -> Draft) -> Unit) {
    val scope = rememberCoroutineScope()
    FlowRow(
        Modifier.widthIn(max = ReadingWidth).padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally), verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (state.searches) Starter(Icons.Outlined.TravelExplore, "Research a topic") { onChange { it.copy(research = true, review = false, skill = null) } }
        Starter(Icons.Outlined.Description, "Make a document") { onChange { it.copy(text = "Make a Word document about ") } }
        Starter(Icons.Outlined.RateReview, "Review code") { onChange { it.copy(research = false, review = true, skill = null) } }
        if (platform.isDesktop && (state.device == null || state.home != null)) Starter(Icons.Outlined.FolderOpen, "Work in a folder") { scope.launch { platform.pickFolder()?.let { swarm.workIn(it, HERE) } } }
    }
}

@Composable
private fun Starter(icon: ImageVector, name: String, onClick: () -> Unit) {
    val shape = RoundedCornerShape(14.dp)
    Row(
        Modifier.clip(shape).border(1.dp, MaterialTheme.colorScheme.outlineVariant, shape).clickable(role = ButtonRole.Button, onClick = onClick).heightIn(min = 44.dp).padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(icon, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
        Text(name, style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
private fun Welcome(onSettings: (SettingsPage?) -> Unit) {
    Column(
        Modifier.verticalScroll(rememberScrollState()).widthIn(max = 480.dp).padding(horizontal = 20.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SwarmMark(64.dp)
        Text("Welcome to Swarm", style = MaterialTheme.typography.headlineLarge, textAlign = TextAlign.Center)
        Text("Connect a model to start. You can add more later and switch between them in any chat.", Modifier.padding(bottom = 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
        Way(Icons.Outlined.Computer, "Use a model at home", "Ollama, LM Studio or anything like them, on this device or your network.") { onSettings(SettingsPage.MODELS) }
        Way(Icons.Outlined.Cloud, "Use a cloud model", "OpenAI, Claude, OpenRouter and others, with an API key.") { onSettings(SettingsPage.MODELS) }
        Way(Icons.Outlined.Devices, "Link another device", "Use the models and chats on a phone or PC that already has Swarm.") { onSettings(SettingsPage.DEVICES) }
    }
}

/** One way to get started. */
@Composable
private fun Way(icon: ImageVector, name: String, about: String, onClick: () -> Unit) = Panel {
    Row(Modifier.fillMaxWidth().clickable(role = ButtonRole.Button, onClick = onClick).padding(14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        Tile(icon, 40.dp)
        Column(Modifier.weight(1f)) {
            Text(name, style = MaterialTheme.typography.titleSmall)
            Text(about, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Icon(Icons.Outlined.ChevronRight, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun Messages(chat: Conversation, corrected: Set<String>, state: SwarmState, swarm: SwarmController, platform: Platform, onOpen: (String) -> Unit) {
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
                if (message.fromWatch) WatchReport(message, chat, state, swarm, platform)
                else if (message.fromTeam) TeamMessage(if (message.fromGitHub) "From GitHub" else if (message.fromMain) "From Main" else if (message.fromProject) "From another project" else if (chat.isCoordinator) "From a thread" else "From the coordinator", message.text) { Versions(chat, message, state.replying, swarm) }
                else if (message.role == Role.USER) UserMessage(chat, message, message.skill?.let { id -> state.skills.firstOrNull { it.id == id }?.name }, state.replying, swarm, platform)
                else Reply(chat, message, message.id in corrected, state, swarm, platform, onOpen)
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
private fun UserMessage(chat: Conversation, message: Message, skill: String?, busy: Boolean, swarm: SwarmController, platform: Platform) {
    var editing by remember { mutableStateOf(false) }
    val pointer = remember { MutableInteractionSource() }
    val under by pointer.collectIsHoveredAsState()
    Column(Modifier.fillMaxWidth().hoverable(pointer), horizontalAlignment = Alignment.End) {
        if (message.attachments.isNotEmpty()) Files(message.attachments, swarm, platform, null)
        if (message.text.isNotEmpty()) {
            SelectionContainer {
                Text(
                    message.text,
                    Modifier.padding(start = 48.dp, top = 4.dp).clip(RoundedCornerShape(20.dp, 20.dp, 6.dp, 20.dp)).background(MaterialTheme.colorScheme.secondaryContainer).padding(horizontal = 16.dp, vertical = 10.dp),
                    color = MaterialTheme.colorScheme.onSecondaryContainer, style = MaterialTheme.typography.bodyLarge,
                )
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (message.plan) Text("Plan first", Modifier.padding(end = 8.dp), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
            if (message.research || message.review) Text(if (message.research) "Research" else "Code review", Modifier.padding(end = 8.dp), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
            skill?.let { Text(it, Modifier.padding(end = 8.dp), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary) }
            Versions(chat, message, busy, swarm)
            Row(Modifier.alpha(if (!platform.isDesktop || under) 1f else 0f)) {
                Action(Icons.Outlined.ContentCopy, "Copy") { platform.copy(message.text) }
                Action(Icons.Outlined.Edit, "Edit", !busy) { editing = true }
            }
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
private fun Reply(chat: Conversation, message: Message, corrected: Boolean, state: SwarmState, swarm: SwarmController, platform: Platform, onOpen: (String) -> Unit) {
    val busy = state.replying
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        val streaming = message.state == MessageState.STREAMING
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SwarmMark(22.dp, streaming)
            Text(writer(message, state).ifEmpty { "Swarm" }, maxLines = 1, overflow = TextOverflow.MiddleEllipsis, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        // The newest use of a browser is where to look in on it, as long as it may still be there.
        val lastBrowser = if (!swarm.canBrowse || message.id != chat.path().lastOrNull()?.id) null else message.steps.indexOfLast { step -> step.calls.any { it.browser != null } }.takeIf { it >= 0 }?.let { at -> at to message.steps[at].calls.indexOfLast { it.browser != null } }
        var watching by remember { mutableStateOf<String?>(null) }
        watching?.let { BrowserWindow(it, chat.id, state, swarm, platform) { watching = null } }
        message.steps.forEachIndexed { at, step ->
            if (step.reasoning.isNotBlank()) Thinking(step.reasoning, false)
            if (step.text.isNotBlank()) SelectionContainer { MarkdownView(step.text, platform) { onOpen(spot(message.id, at, it)) } }
            step.calls.forEachIndexed { i, call ->
                val thread = if (chat.isCoordinator && call.name == "start_thread") call.thread()?.let(state.chats::get) else null
                val idea = if (chat.isCoordinator) call.channel() else null
                if (DeskCard(call, chat, state, swarm)) Unit else if (idea != null) ChannelCard(idea, state, swarm) else if (thread != null) ThreadCard(thread, state) { swarm.open(thread.id) } else ToolView(call, platform, if (at to i == lastBrowser) ({ watching = call.browser }) else null) { answer, filled -> swarm.answer(message, at, i, answer, filled) }
                call.files.forEach { MadeFile(it, swarm, platform, state.arrived) }
            }
        }
        // While a tool runs or waits for an answer, that's what's being waited for.
        val usingTool = message.steps.lastOrNull()?.calls.orEmpty().any { it.state == CallState.RUNNING || it.state == CallState.WAITING }
        if (message.reasoning.isNotBlank()) Thinking(message.reasoning, streaming && message.text.isEmpty())
        else if (streaming && message.text.isEmpty() && !usingTool) {
            Text("Waiting for an answer…", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
        }
        if (message.text.isNotEmpty()) SelectionContainer { MarkdownView(message.text, platform) { onOpen(spot(message.id, message.steps.size, it)) } }
        if (!streaming) message.question()?.let { QuestionCard(it, chat.answerTo(message), false) { said -> swarm.send(said) } }
        if (!streaming && message.edits.isNotEmpty()) Edits(chat, message, state, swarm)
        if (!streaming) LookedIn(message, state, swarm)
        message.notice?.let {
            val failed = message.state == MessageState.FAILED
            Text(
                if (corrected && message.state == MessageState.STOPPED) "You stepped in here." else it,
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
                Text(used(message), Modifier.padding(start = 8.dp), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** Roughly, as most providers don't say. */
private fun used(message: Message): String = when (val n = message.tokens) {
    0L -> ""
    in 1..999 -> "Under 1k tokens"
    in 1_000..999_999 -> "About ${n / 1000}k tokens"
    else -> "About ${n / 100_000 / 10.0}m tokens"
}

/** The model that wrote it, and where if not here. */
private fun writer(message: Message, state: SwarmState): String =
    message.model?.model.orEmpty() + message.model?.device?.takeIf { it != state.home?.id }?.let { id -> state.settings.devices.firstOrNull { it.id == id }?.name }?.let { " on $it" }.orEmpty()

@Composable
private fun Thinking(text: String, now: Boolean) {
    var open by remember { mutableStateOf(false) }
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    Column {
        Row(
            Modifier.clip(RoundedCornerShape(10.dp)).clickable(role = ButtonRole.Button, onClickLabel = if (open) "Hide" else "Show") { open = !open }.heightIn(min = 36.dp).padding(end = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(Icons.Outlined.Psychology, null, Modifier.size(18.dp), tint = quiet)
            Text(if (now) "Thinking…" else "Thought about it", style = MaterialTheme.typography.labelLarge, color = quiet)
            Icon(if (open) Icons.Outlined.KeyboardArrowUp else Icons.Outlined.KeyboardArrowDown, null, Modifier.size(18.dp), tint = quiet)
        }
        if (open) Row(Modifier.padding(top = 4.dp).height(IntrinsicSize.Min)) {
            Spacer(Modifier.padding(start = 8.dp).width(2.dp).fillMaxHeight().background(MaterialTheme.colorScheme.outlineVariant))
            SelectionContainer {
                Text(text.trim(), Modifier.padding(start = 16.dp), style = MaterialTheme.typography.bodyMedium, color = quiet)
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
        Icon(icon, label, Modifier.size(17.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (enabled) 1f else 0.35f))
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
internal fun Composer(
    draft: Draft,
    state: SwarmState,
    swarm: SwarmController,
    platform: Platform,
    starts: Int,
    onSettings: () -> Unit,
    onSkills: () -> Unit,
    onChange: ((Draft) -> Draft) -> Unit,
    hint: String = "Ask anything",
    /** Opens what's beside the chat. */
    onCode: () -> Unit = {},
    onSend: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var choosing by remember { mutableStateOf(false) }
    var picking by remember { mutableStateOf(false) }
    var ways by remember { mutableStateOf(false) }
    var learning by remember { mutableStateOf(false) }
    var offering by remember { mutableStateOf(false) }
    val skills = state.skills.filter { it.on }
    val researching = draft.research && state.searches
    val planning = draft.plans(state)
    var problem by remember { mutableStateOf<String?>(null) }
    val shape = RoundedCornerShape(24.dp)
    val cursor = remember { FocusRequester() }
    var typed by remember { mutableStateOf(TextFieldValue(draft.text, TextRange(draft.text.length))) }
    // Put there by something else, like a starter or another chat's draft: carry on from its end.
    if (typed.text != draft.text) typed = TextFieldValue(draft.text, TextRange(draft.text.length))
    // On a phone this would bring the keyboard up over what they came to read.
    LaunchedEffect(state.openId, state.meeting) { if (platform.isDesktop) cursor.requestFocus() }
    val before = remember { starts }
    LaunchedEffect(starts) { if (starts != before) cursor.requestFocus() }
    val ready = draft.text.isNotBlank() || draft.files.isNotEmpty()
    Column(
        Modifier.widthIn(max = ReadingWidth).fillMaxWidth().padding(12.dp).clip(shape)
            .background(MaterialTheme.colorScheme.surfaceContainer).border(1.dp, MaterialTheme.colorScheme.outlineVariant, shape).padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (draft.files.isNotEmpty()) Files(draft.files, swarm, platform) { gone -> onChange { it.copy(files = it.files - gone) } }
        state.open?.takeIf { it.isCoordinator && state.onTeam(it) }?.let { TeamStrip(it, state, swarm) }
        remember(state.open) { state.open?.checklist() }?.let { Checklist(it, state.openId.orEmpty()) }
        state.open?.takeIf { it.pullsShown.isNotEmpty() && state.codes(PULLS) }?.let { PullStrip(it, onCode) }
        state.folder?.let { folder ->
            Tag(Icons.Outlined.FolderOpen, "Working in $folder" + state.folderDevice?.let { " on ${it.name}" }.orEmpty(), "Stop working in this folder", !state.replying) { swarm.workIn(null) }
        }
        state.tied?.takeIf { state.folder == null && state.home == null }?.let { place ->
            Tag(Icons.Outlined.Computer, "Only runs on ${state.nameOf(place)}", "Let it run on any device", !state.replying) { swarm.runOn(null) }
        }
        val obstacle = state.obstacle?.takeIf { !state.replying }
        // It may only have been so a while ago.
        LaunchedEffect(obstacle != null) { if (obstacle != null) swarm.refreshDevices() }
        if (obstacle != null) Row(Modifier.padding(start = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(obstacle, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            TextButton({ picking = true }) { Text("Change") }
        }
        val links = (state.open?.let { state.project(it.projectId) } ?: state.project.takeIf { state.openId == null })?.links.orEmpty()
        if (links.isNotEmpty()) {
            val away = links.mapNotNull { folder -> state.away(folder)?.let { "${folder.name}: $it" } }
            Text(
                "Project folders: " + links.joinToString { it.name } + away.joinToString("") { "\n$it" }, Modifier.padding(horizontal = 10.dp), maxLines = 4, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall, color = if (away.isEmpty()) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
            )
        }
        if (researching || draft.review) {
            Tag(if (researching) Icons.Outlined.TravelExplore else Icons.Outlined.RateReview, if (researching) "Research" else "Code review", "An ordinary answer instead") { onChange { it.copy(research = false, review = false) } }
        }
        if (planning) Tag(Icons.Outlined.Map, "Plan first", "Go ahead without a plan") { onChange { it.copy(plan = false) } }
        draft.skill?.let { id -> skills.firstOrNull { it.id == id } }?.let { skill ->
            Tag(Icons.Outlined.School, skill.name, "Don't use this skill") { onChange { it.copy(skill = null) } }
        }
        problem?.let { Text(it, Modifier.padding(horizontal = 8.dp).clickable { problem = null }, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
        BasicTextField(
            typed, { now -> typed = now; onChange { it.copy(text = now.text) } },
            Modifier.fillMaxWidth().focusRequester(cursor).heightIn(min = 44.dp, max = 220.dp).padding(horizontal = 10.dp, vertical = 8.dp).onPreviewKeyEvent {
                if (platform.isDesktop && it.key == Key.Enter && !it.isShiftPressed) {
                    if (it.type == KeyEventType.KeyDown) onSend()
                    true
                } else false
            },
            textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
            decorationBox = { field ->
                Box {
                    if (draft.text.isEmpty()) Text(if (researching) "What should be researched?" else if (draft.review) "Paste a pull request's link or code, or say what to review" else if (state.replying) "Add something, or change course" else if (planning) "What should be planned?" else if (state.open?.messages.isNullOrEmpty()) hint else "Reply", style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    field()
                }
            },
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            // With a server that does the work, a folder can be on any device, and the model on another.
            val device = state.device.takeIf { state.home == null }
            // From a phone, any computer's folders will do, and the chat then runs there.
            val away = if (device != null) listOf(device) else if (platform.isDesktop) emptyList() else state.settings.devices.filter { it.folders.isNotEmpty() && (it.offers.isNotEmpty() || state.home != null) && (state.home != null || state.tied == null || state.tied == it.id) }
            fun attach() {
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
            }
            Box {
                Box(
                    Modifier.size(40.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainerHigh).clickable(role = ButtonRole.Button) { ways = true },
                    contentAlignment = Alignment.Center,
                ) { Icon(Icons.Outlined.Add, "Add files, a folder, research, a code review, a plan or a skill", Modifier.size(20.dp)) }
                DropdownMenu(ways, { ways = false }) {
                    DropdownMenuItem({ Choice("Attach files", "Pictures, documents, text and code") }, { ways = false; attach() }, leadingIcon = { Icon(Icons.Outlined.AttachFile, null) })
                    if (away.isNotEmpty() || platform.isDesktop) DropdownMenuItem(
                        { Choice("Work in a folder", if (away.isNotEmpty()) "On ${away.joinToString { it.name }}" else "Read, change and run things there, asking first") },
                        { ways = false; if (away.isNotEmpty()) choosing = true else scope.launch { platform.pickFolder()?.let { swarm.workIn(it, HERE) } } }, enabled = !state.replying, leadingIcon = { Icon(Icons.Outlined.FolderOpen, null) },
                    )
                    DropdownMenuItem(
                        { Choice("Research", if (state.searches) "Search widely and write a report with sources" else "Needs web search. See Tools in Settings.") },
                        { onChange { it.copy(research = true, review = false, skill = null) }; ways = false }, enabled = state.searches, leadingIcon = { Icon(Icons.Outlined.TravelExplore, null) },
                    )
                    DropdownMenuItem(
                        { Choice("Review code", "A pull request, a folder's changes or code you paste") },
                        { onChange { it.copy(research = false, review = true, skill = null) }; ways = false }, leadingIcon = { Icon(Icons.Outlined.RateReview, null) },
                    )
                    DropdownMenuItem(
                        { Choice("Plan first", if (state.codes(1)) "See and approve a plan before anything is changed" else "Your server needs a newer Swarm for this") },
                        { onChange { it.copy(plan = true) }; ways = false }, enabled = state.codes(1), leadingIcon = { Icon(Icons.Outlined.Map, null) },
                    )
                    DropdownMenuItem({ Choice("Use a skill", "Instructions for a kind of job, like changing code") }, { ways = false; learning = true }, leadingIcon = { Icon(Icons.Outlined.School, null) })
                    if (state.settings.servers.any { it.on }) DropdownMenuItem({ Choice("From a service", "Prompts and files your services have ready") }, { ways = false; offering = true }, leadingIcon = { Icon(Icons.Outlined.Extension, null) })
                }
                if (away.isNotEmpty()) DropdownMenu(choosing, { choosing = false }) {
                    if (device != null && device.folders.isEmpty()) Text("To work on ${device.name}, open Swarm's Settings there and add a folder for linked devices.", Modifier.widthIn(max = 280.dp).padding(16.dp))
                    away.forEach { at -> at.folders.forEach { folder -> DropdownMenuItem({ if (away.size > 1) Choice(folder, "On ${at.name}") else Text(folder) }, { swarm.workIn(folder, at.id); choosing = false }) } }
                }
            }
            // All the room that's left, so a long name isn't cut short beside empty space.
            Row(Modifier.weight(1f).padding(horizontal = 6.dp), horizontalArrangement = Arrangement.End) {
                Row(
                    Modifier.clip(RoundedCornerShape(12.dp)).clickable(role = ButtonRole.Button, onClickLabel = "Pick a model") { if (state.settings.providers.isEmpty() && state.settings.devices.isEmpty()) onSettings() else picking = true }.heightIn(min = 40.dp).padding(start = 12.dp, end = 8.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Box(Modifier.weight(1f, fill = false)) { Capped { Text(state.picked?.model?.plus(state.lender?.let { " on ${it.name}" }.orEmpty()) ?: "Pick a model", maxLines = 1, overflow = TextOverflow.MiddleEllipsis, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant) } }
                    Icon(Icons.Outlined.KeyboardArrowDown, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            val queued = state.open?.takeIf { it.isThread && state.onTeam(it) && state.threadState(it) == ThreadState.QUEUED && state.mailFor(it.id).isNotEmpty() }
            if (queued != null && !ready) HoneyButton(Icons.Outlined.Stop, "Stop") { swarm.stopThread(queued.id) }
            else if (state.replying && !ready) HoneyButton(Icons.Outlined.Stop, "Stop") { swarm.stop() }
            else {
                // Sending ends the reply too, but not everyone who wants it to end has more to say.
                if (state.replying) IconButton({ swarm.stop() }, Modifier.size(40.dp)) { Icon(Icons.Outlined.Stop, "Stop", Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant) }
                HoneyButton(Icons.Outlined.ArrowUpward, "Send", ready, onSend)
            }
        }
    }
    if (offering) OfferPicker(swarm, { text, files -> onChange { d -> d.copy(text = d.text.adding(text), files = d.files + files.filter { f -> d.files.none { it.id == f.id } }) } }) { offering = false }
    if (learning) SkillPicker(skills, onSkills, { skill -> onChange { it.copy(skill = skill.id, research = false, review = false) } }) { learning = false }
    // A thread runs on what its project has for threads, until it's given a model of its own.
    val thread = state.open?.takeIf { it.isThread && state.onTeam(it) }
    val usual = thread?.let { state.project(it.projectId) }?.let { state.followed("project", state.threadDefault(it)) }
    if (picking) ModelPicker(state, swarm, if (thread?.follows == true) null else state.model ?: state.picked, swarm::pickModel, state.tied, swarm::runOn, usual, { thread?.let { swarm.setThreadModel(it.id, null) } }) { picking = false }
}

/** Something that's on for this message, and a way to turn it off. */
@Composable
private fun Tag(icon: ImageVector, text: String, off: String, enabled: Boolean = true, onOff: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.clip(RoundedCornerShape(12.dp)).background(colors.primaryContainer).padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(16.dp), tint = colors.onPrimaryContainer)
        Text(text, Modifier.weight(1f, fill = false).padding(start = 8.dp), maxLines = 1, overflow = TextOverflow.StartEllipsis, style = MaterialTheme.typography.labelMedium, color = colors.onPrimaryContainer)
        Action(Icons.Outlined.Close, off, enabled, onOff)
    }
}

@Composable
private fun Choice(name: String, about: String) = Column(Modifier.widthIn(max = 280.dp).padding(vertical = 4.dp)) {
    Text(name)
    Text(about, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** A row that says which model something runs on, and opens the list to change it. Nothing picked is [usual], in words. */
@Composable
fun ModelRow(title: String, picked: ModelRef?, usual: String, state: SwarmState, swarm: SwarmController, onPick: (ModelRef?) -> Unit) {
    var picking by remember { mutableStateOf(false) }
    Panel {
        OpenRow(title, picked?.words ?: usual, { picking = true })
        // What's in the way is only worth saying about a choice made here.
        picked?.let { state.obstacle(it, null) }?.let { Text(it, Modifier.padding(start = 14.dp, end = 14.dp, bottom = 10.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
    }
    if (picking) ModelPicker(state, swarm, picked, onPick, usual = usual, onUsual = { onPick(null) }) { picking = false }
}

/** What it says where nothing was picked: that it goes by [whom], and what that comes to now. */
internal fun SwarmState.followed(whom: String, model: ModelRef?) = "Follow the $whom" + model?.let { " (${it.words})" }.orEmpty()

private val EffortNames = listOf("" to "Usual") + EFFORTS.zip(listOf("Low", "Medium", "High", "Extra high"))

/** Every model once. With [usual], there's a way to pick none first. With [onTie], the person can also have the chat run on one device only, which it is now if it's [tied]. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ModelPicker(state: SwarmState, swarm: SwarmController, picked: ModelRef?, onPick: (ModelRef) -> Unit, tied: String? = null, onTie: ((String?) -> Unit)? = null, usual: String? = null, onUsual: () -> Unit = {}, onClose: () -> Unit) {
    var query by remember { mutableStateOf("") }
    LaunchedEffect(Unit) { swarm.refreshDevices() }
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    val small = MaterialTheme.typography.bodySmall
    val groups = remember(state.settings) { state.modelGroups }
    val devices = state.settings.devices.filter { it.offers.isNotEmpty() || it.id == tied }
    Popup("Pick a model", onClose, scrolls = false) {
        SearchBox(query, { query = it }, "Search models", Icons.Outlined.Search, Modifier.fillMaxWidth())
        state.home?.let { home ->
            val problem = state.obstacle(picked, null)
            Text(problem ?: "${visible(home.name)} does the work, with models from any of your devices.", Modifier.padding(start = 2.dp), style = small, color = if (problem != null) MaterialTheme.colorScheme.error else quiet)
        }
        if (onTie != null && state.home == null && (devices.isNotEmpty() || tied != null)) Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Runs on", Modifier.padding(start = 2.dp), style = MaterialTheme.typography.labelMedium, color = quiet)
            // One that's gone still shows, so it's clear what the chat is waiting for.
            val gone = tied?.takeIf { it != HERE && devices.none { d -> d.id == it } }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                (listOf(null, HERE) + devices.map { it.id } + listOfNotNull(gone)).forEach { place ->
                    val asleep = place != null && state.reached[place] == false
                    val name = when (place) { null -> "Automatic"; HERE -> "This device"; else -> state.nameOf(place) } + if (place != null && place == gone) ", not linked" else if (asleep) ", not answering" else ""
                    FilterChip(tied == place, { onTie(place) }, { Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis) }, enabled = !asleep || tied == place)
                }
            }
            val problem = state.obstacle(picked, tied)
            Text(
                problem ?: if (tied == null) "Cloud models run on the device you're using. A model at home runs on the machine that has it." else "This chat only runs on ${state.nameOf(tied)}, whichever device you're using.",
                Modifier.padding(start = 2.dp), style = small, color = if (problem != null) MaterialTheme.colorScheme.error else quiet,
            )
        }
        if (picked != null) Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("How hard ${picked.model} thinks", Modifier.padding(start = 2.dp), style = MaterialTheme.typography.labelMedium, color = quiet)
            if (state.ignoresEffort(picked)) Text("It decides that itself when it's used straight from Claude's own service. Through OpenRouter you can choose.", Modifier.padding(start = 2.dp), style = small, color = quiet)
            else FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) { EffortNames.forEach { (effort, name) -> FilterChip(picked.effort == effort, { onPick(picked.copy(effort = effort)) }, { Text(name) }) } }
        }
        LazyColumn(Modifier.weight(1f, fill = false).fillMaxWidth()) {
            val typed = query.trim()
            if (usual != null && typed.isEmpty()) item(key = "usual") { PickRow(usual, picked == null, true) { onUsual(); onClose() } }
            groups.forEachIndexed { i, group ->
                val models = group.shown.filter { it.contains(typed, ignoreCase = true) }
                // Some providers don't list everything they serve.
                val rows = if (typed.isNotEmpty() && group.models.none { it.equals(typed, ignoreCase = true) }) models + typed else models
                // All of it is hidden, and it isn't what's being looked for.
                if (rows.isEmpty() && group.models.isNotEmpty()) return@forEachIndexed
                item(key = "group $i") { Text(group.name, Modifier.padding(start = 12.dp, top = 10.dp, bottom = 4.dp), style = MaterialTheme.typography.labelMedium, color = quiet) }
                items(rows, key = { "$i/$it" }) { model ->
                    val listed = model in group.models
                    val ref = state.choice(group, model, picked, tied)
                    val on = picked != null && group.has(picked) && picked.model == model
                    val place = ref?.device
                    val asleep = ref == null || state.reached[place] == false
                    PickRow(
                        if (listed) model else "Use \"$model\"", on, !asleep,
                        if (ref == null) "Not on ${state.nameOf(tied ?: HERE)}" else if (place != null && place != tied && place != state.home?.id) "Runs on ${state.nameOf(place)}" + if (asleep) ", which isn't answering" else "" else null,
                    ) { ref?.let(onPick); onClose() }
                }
            }
            val hidden = groups.sumOf { g -> g.models.count { it !in g.shown && it.contains(typed, ignoreCase = true) } }
            if (hidden > 0) item(key = "hidden") { Text("$hidden hidden. Change that in Settings, under Models.", Modifier.padding(12.dp), style = small, color = quiet) }
        }
    }
}

/** One of a list to pick from. */
@Composable
private fun PickRow(name: String, on: Boolean, enabled: Boolean, about: String? = null, onPick: () -> Unit) = Row(
    Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(if (on) MaterialTheme.colorScheme.primaryContainer else Color.Transparent)
        .selectable(on, enabled = enabled, role = ButtonRole.RadioButton, onClick = onPick).heightIn(min = 46.dp).padding(horizontal = 12.dp, vertical = 6.dp),
    verticalAlignment = Alignment.CenterVertically,
) {
    Column(Modifier.weight(1f)) {
        Text(name, style = MaterialTheme.typography.titleSmall, color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
        if (about != null) Text(about, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if (on) Icon(Icons.Outlined.Check, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
}
