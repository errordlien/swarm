package app.swarm.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.MenuOpen
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.MoreHoriz
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.swarm.core.Conversation
import app.swarm.core.Project
import app.swarm.core.ProjectGroup
import app.swarm.core.SwarmController
import app.swarm.core.SwarmState
import app.swarm.core.ThreadState
import app.swarm.core.searchChats
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.launch

@Composable
fun SwarmApp(swarm: SwarmController, platform: Platform) {
    val state by swarm.state.collectAsState()
    val scope = rememberCoroutineScope()
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val messages = remember { SnackbarHostState() }
    // What's typed in each chat, kept while moving around the app. "" is the new chat.
    val drafts = remember { mutableStateMapOf<String, Draft>() }
    var settings by remember { mutableStateOf(false) }
    // Which part of Settings is open. Null is the list of them, on a phone.
    var page by remember { mutableStateOf<SettingsPage?>(null) }
    var folded by remember { mutableStateOf(false) }
    fun openSettings(at: SettingsPage?) { page = at; settings = true }
    // Here, so it stays open when turning the phone switches between the two layouts.
    var artifact by remember { mutableStateOf<OpenArtifact?>(null) }
    LaunchedEffect(state.openId) { artifact = null }

    // Something half typed in a chat that was then deleted, here or on another device, moves to the new chat.
    LaunchedEffect(state.openId) {
        if (state.openId == null) drafts.keys.filter { it.isNotEmpty() && it !in state.chats }.forEach { gone ->
            drafts.remove(gone)?.let { left -> if (drafts[""] == null) drafts[""] = left }
        }
    }
    LaunchedEffect(state.alert) {
        state.alert?.let {
            swarm.dismissAlert()
            // Its own scope, or dismissing the alert would take the message away with it.
            scope.launch { messages.showSnackbar(it) }
        }
    }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        BoxWithConstraints(Modifier.windowInsetsPadding(WindowInsets.safeDrawing).imePadding()) {
            val wide = maxWidth >= 840.dp
            if (!state.loaded) {
                CircularProgressIndicator(Modifier.align(Alignment.Center))
                return@BoxWithConstraints
            }
            val sidebar: @Composable () -> Unit = {
                Sidebar(state, swarm, platform, settings, onFold = if (wide) ({ folded = true }) else null, onSettings = { openSettings(null); scope.launch { drawer.close() } }, onOpened = { settings = false; scope.launch { drawer.close() } })
            }
            val content: @Composable () -> Unit = {
                if (settings) {
                    SettingsScreen(state, swarm, platform, page, { page = it }, onClose = { settings = false })
                } else {
                    ChatScreen(state, swarm, platform, drafts, artifact, { artifact = it }, onMenu = if (!wide) ({ scope.launch { drawer.open() } }) else if (folded) ({ folded = false }) else null, onSettings = ::openSettings)
                }
            }
            platform.OnBack(settings) { settings = false }
            if (wide) {
                Row(Modifier.fillMaxSize()) {
                    // Settings has no button to bring it back.
                    if (!folded || settings) {
                        Box(Modifier.width(284.dp).fillMaxHeight().background(Look.sidebar)) { sidebar() }
                        VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    }
                    Box(Modifier.weight(1f)) { content() }
                }
            } else {
                ModalNavigationDrawer(
                    drawerState = drawer,
                    // Dragging something in a page isn't reaching for the chats.
                    gesturesEnabled = drawer.isOpen || settings || artifact == null,
                    drawerContent = { ModalDrawerSheet(Modifier.width(300.dp), drawerContainerColor = Look.sidebar, windowInsets = WindowInsets(0, 0, 0, 0)) { sidebar() } },
                    content = content,
                )
                platform.OnBack(drawer.isOpen) { scope.launch { drawer.close() } }
            }
            if (state.invitation != null) InvitationDialog(swarm)
            state.trust.check?.let { DeviceCheckDialog(it, state.trust.problem, swarm) }
            SnackbarHost(messages, Modifier.align(Alignment.BottomCenter).padding(bottom = 96.dp))
        }
    }
}

/** Chats under the day they were last used, newest first. */
private fun byAge(chats: List<Conversation>): Map<String, List<Conversation>> {
    val zone = ZoneId.systemDefault()
    val today = LocalDate.now(zone)
    return chats.groupBy {
        when (ChronoUnit.DAYS.between(Instant.ofEpochMilli(it.updatedAt).atZone(zone).toLocalDate(), today)) {
            // Another device's clock can be ahead.
            in Long.MIN_VALUE..0L -> "Today"
            1L -> "Yesterday"
            in 2L..7L -> "Last 7 days"
            in 8L..30L -> "Last 30 days"
            else -> "Older"
        }
    }
}

@Composable
private fun Sidebar(state: SwarmState, swarm: SwarmController, platform: Platform, inSettings: Boolean, onFold: (() -> Unit)?, onSettings: () -> Unit, onOpened: () -> Unit) {
    var query by remember { mutableStateOf("") }
    val project = state.project
    val hits = remember(state.chats, project?.id, query) { searchChats(state.list, query) }
    var editing by remember(project?.id) { mutableStateOf(false) }
    var adding by remember { mutableStateOf(false) }
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    // With Settings open, no chat is what's on screen.
    val openId = state.openId.takeIf { !inSettings }
    Column(Modifier.fillMaxSize().padding(horizontal = 10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.padding(start = 8.dp, top = 10.dp).heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically) {
            SwarmMark(28.dp)
            Text("Swarm", Modifier.weight(1f).padding(start = 10.dp), style = MaterialTheme.typography.titleLarge)
            if (onFold != null) IconButton(onFold) { Icon(Icons.AutoMirrored.Outlined.MenuOpen, "Hide the sidebar", Modifier.size(20.dp), tint = quiet) }
        }
        if (project != null) Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton({ swarm.openProject(null) }) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "All chats", Modifier.size(20.dp)) }
            ProjectIcon(project)
            Text(project.name, Modifier.weight(1f).padding(start = 10.dp), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
            IconButton({ editing = true }) { Icon(Icons.Outlined.Tune, "Edit project", Modifier.size(20.dp), tint = quiet) }
        }
        SearchBox(query, { query = it }, if (project == null) "Search chats" else "Search this project", Icons.Outlined.Search, Modifier.fillMaxWidth())
        val shape = RoundedCornerShape(12.dp)
        Row(
            Modifier.fillMaxWidth().clip(shape).background(MaterialTheme.colorScheme.background).border(1.dp, MaterialTheme.colorScheme.outlineVariant, shape)
                .clickable(role = Role.Button) { swarm.open(null); onOpened() }.heightIn(min = 42.dp).padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(Icons.Outlined.Add, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
            Text("New chat", style = MaterialTheme.typography.labelLarge)
        }
        val synced = state.synced
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            if (query.isBlank()) {
                if (project == null) {
                    item(key = "projects") {
                        Heading("Projects") { IconButton({ adding = true }, Modifier.size(36.dp)) { Icon(Icons.Outlined.Add, "New project", Modifier.size(18.dp), tint = quiet) } }
                    }
                    state.groups.forEach { group ->
                        val folded = group.name.isNotEmpty() && group.name.lowercase() in state.settings.foldedGroups
                        if (group.name.isNotEmpty()) item(key = "group ${group.name.lowercase()}") { GroupRow(group, folded, swarm) }
                        if (!folded) items(group.projects, key = { it.id }) { ProjectRow(it, state) { swarm.openProject(it.id) } }
                    }
                    if (state.projects.isEmpty()) item(key = "no projects") {
                        Text("Keep a topic's chats, files and instructions together.", Modifier.clip(RoundedCornerShape(10.dp)).clickable(onClickLabel = "New project") { adding = true }.padding(horizontal = 12.dp, vertical = 4.dp), style = MaterialTheme.typography.bodySmall, color = quiet)
                    }
                } else {
                    val lead = state.coordinator(project.id)
                    item(key = "coordinator") {
                        TeamRow(SwarmController.COORDINATOR, !inSettings && (state.meeting || (lead != null && lead.id == state.openId)), { swarm.openCoordinator(project.id); onOpened() }) {
                            if (lead?.busy == true) ThreadMark(state.threadState(lead)) else Icon(Icons.Outlined.Hub, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                        }
                    }
                    val threads = state.threads(project.id)
                    if (threads.isNotEmpty()) {
                        item(key = "threads") { Heading("Threads") }
                        items(threads, key = { it.id }) { ChatRow(it, it.id == openId, null, synced, emptyList(), swarm, platform, state.threadState(it)) { swarm.open(it.id); onOpened() } }
                    }
                }
                val chats = state.list.filter { !state.onTeam(it) }
                if (project != null && chats.isEmpty()) {
                    item(key = "empty") { Text("No chats here yet", Modifier.padding(12.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
                byAge(chats).forEach { (age, some) ->
                    item(key = "age $age") { Heading(age) }
                    items(some, key = { it.id }) { chat ->
                        ChatRow(chat, chat.id == openId, null, synced, state.projects, swarm, platform) { swarm.open(chat.id); onOpened() }
                    }
                }
            } else {
                if (hits.isEmpty()) item { Text("Nothing found", Modifier.padding(12.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
                items(hits, key = { it.chat.id }) { hit ->
                    ChatRow(hit.chat, hit.chat.id == openId, hit.snippet, synced, if (state.onTeam(hit.chat)) emptyList() else state.projects, swarm, platform) { swarm.open(hit.chat.id, hit.messageId); onOpened() }
                }
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(bottom = 10.dp).clip(RoundedCornerShape(12.dp)).background(if (inSettings) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
                .clickable(role = Role.Button, onClick = onSettings).heightIn(min = 44.dp).padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(Icons.Outlined.Settings, null, Modifier.size(20.dp), tint = quiet)
            Text("Settings", Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
            val linked = state.settings.devices
            val there = linked.count { state.reached[it.id] == true }
            if (linked.isNotEmpty()) {
                Box(Modifier.size(7.dp).clip(CircleShape).background(if (there > 0) Color(0xFF4CB56A) else quiet.copy(alpha = 0.5f)))
                Text(if (there == 0) "None online" else if (there == 1) "1 device" else "$there devices", style = MaterialTheme.typography.labelMedium, color = quiet)
            }
        }
    }
    if (adding) ProjectDialog(null, state, swarm, platform) { adding = false }
    if (editing && project != null) ProjectDialog(project, state, swarm, platform) { editing = false }
}

/** A heading that opens and closes the projects under it. */
@Composable
private fun GroupRow(group: ProjectGroup, folded: Boolean, swarm: SwarmController) {
    var menu by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf(false) }
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable(onClickLabel = if (folded) "Open" else "Close") { swarm.foldGroup(group.name, !folded) }.padding(start = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(if (folded) Icons.Outlined.ChevronRight else Icons.Outlined.KeyboardArrowDown, null, Modifier.size(18.dp), tint = quiet)
        Text(group.name, Modifier.weight(1f).padding(start = 6.dp), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelLarge, color = quiet)
        if (folded) Text("${group.projects.size}", style = MaterialTheme.typography.labelMedium, color = quiet)
        Box {
            IconButton({ menu = true }, Modifier.size(38.dp)) { Icon(Icons.Outlined.MoreHoriz, "Options for ${group.name}", Modifier.size(18.dp), tint = quiet) }
            DropdownMenu(menu, { menu = false }) {
                DropdownMenuItem({ Text("Rename") }, { menu = false; renaming = true })
                DropdownMenuItem({ Text("Ungroup") }, { menu = false; swarm.renameGroup(group.name, "") })
            }
        }
    }
    if (renaming) GroupDialog(group.name, swarm) { renaming = false }
}

@Composable
private fun ProjectRow(project: Project, state: SwarmState, onClick: () -> Unit) {
    val busy = state.chats.values.filter { it.projectId == project.id && it.busy }.map(state::threadState)
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        ProjectIcon(project)
        Text(project.name, Modifier.weight(1f).padding(start = 10.dp), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
        if (busy.isNotEmpty()) ThreadMark(if (ThreadState.NEEDS_YOU in busy) ThreadState.NEEDS_YOU else ThreadState.WORKING)
    }
}

@Composable
private fun Heading(text: String, action: @Composable () -> Unit = {}) = Row(Modifier.fillMaxWidth().padding(start = 12.dp, top = 8.dp).heightIn(min = 32.dp), verticalAlignment = Alignment.CenterVertically) {
    Text(text, Modifier.weight(1f), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    action()
}

@Composable
private fun TeamRow(title: String, selected: Boolean, onClick: () -> Unit, mark: @Composable () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
            .clickable(onClick = onClick).padding(12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        mark()
        Text(title, maxLines = 1, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ChatRow(chat: Conversation, selected: Boolean, snippet: String?, synced: Boolean, projects: List<Project>, swarm: SwarmController, platform: Platform, mark: ThreadState? = null, onClick: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    var moving by remember { mutableStateOf(false) }
    val pointer = remember { MutableInteractionSource() }
    val under by pointer.collectIsHoveredAsState()
    // With a mouse, a column of dots is only in the way. They're still there for a screen reader.
    val dots = !platform.isDesktop || under || selected || menu
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).hoverable(pointer)
            .background(if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
            .clickable(onClick = onClick).padding(start = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (mark != null) Box(Modifier.padding(end = 10.dp)) { ThreadMark(mark) }
        Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
            Text(chat.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
            if (snippet != null) Text(snippet, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Box {
            IconButton({ menu = true }, Modifier.size(if (platform.isDesktop) 36.dp else 44.dp).alpha(if (dots) 1f else 0f)) { Icon(Icons.Outlined.MoreHoriz, "Options for ${chat.title}", Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant) }
            DropdownMenu(menu, { menu = false }) {
                DropdownMenuItem({ Text("Rename") }, { menu = false; renaming = true })
                if (projects.isNotEmpty()) DropdownMenuItem({ Text("Move to a project") }, { menu = false; moving = true })
                DropdownMenuItem({ Text("Delete") }, { menu = false; deleting = true })
            }
        }
    }
    if (moving) MoveDialog(chat, projects, swarm) { moving = false }
    if (renaming) {
        var title by remember { mutableStateOf(chat.title) }
        AlertDialog(
            onDismissRequest = { renaming = false },
            title = { Text("Rename chat") },
            text = { OutlinedTextField(title, { title = it }, singleLine = true) },
            confirmButton = { TextButton({ swarm.rename(chat.id, title); renaming = false }, enabled = title.isNotBlank()) { Text("Save") } },
            dismissButton = { TextButton({ renaming = false }) { Text("Cancel") } },
        )
    }
    if (deleting) {
        AlertDialog(
            onDismissRequest = { deleting = false },
            title = { Text("Delete this chat?") },
            text = { Text("\"${chat.title}\" will be gone for good${if (synced) ", here and on your other devices" else ""}.") },
            confirmButton = { TextButton({ swarm.delete(chat.id); deleting = false }) { Text("Delete", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton({ deleting = false }) { Text("Cancel") } },
        )
    }
}
