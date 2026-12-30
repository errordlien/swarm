package app.swarm.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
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
import androidx.compose.ui.draw.clip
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
                Sidebar(state, swarm, platform, onSettings = { settings = true; scope.launch { drawer.close() } }, onOpened = { settings = false; scope.launch { drawer.close() } })
            }
            val content: @Composable () -> Unit = {
                if (settings) {
                    SettingsScreen(state, swarm, platform, onClose = { settings = false })
                } else {
                    ChatScreen(state, swarm, platform, drafts, artifact, { artifact = it }, onMenu = if (wide) null else ({ scope.launch { drawer.open() } }), onSettings = { settings = true })
                }
            }
            platform.OnBack(settings) { settings = false }
            if (wide) {
                Row(Modifier.fillMaxSize()) {
                    Box(Modifier.width(300.dp).fillMaxHeight().background(MaterialTheme.colorScheme.surfaceContainerLow)) { sidebar() }
                    VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Box(Modifier.weight(1f)) { content() }
                }
            } else {
                ModalNavigationDrawer(
                    drawerState = drawer,
                    // Dragging something in a page isn't reaching for the chats.
                    gesturesEnabled = drawer.isOpen || settings || artifact == null,
                    drawerContent = { ModalDrawerSheet(Modifier.width(300.dp), drawerContainerColor = MaterialTheme.colorScheme.surfaceContainerLow, windowInsets = WindowInsets(0, 0, 0, 0)) { sidebar() } },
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

@Composable
private fun Sidebar(state: SwarmState, swarm: SwarmController, platform: Platform, onSettings: () -> Unit, onOpened: () -> Unit) {
    var query by remember { mutableStateOf("") }
    val project = state.project
    val hits = remember(state.chats, project?.id, query) { searchChats(state.list, query) }
    var editing by remember(project?.id) { mutableStateOf(false) }
    var adding by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Swarm", Modifier.weight(1f).padding(start = 8.dp), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
            IconButton(onSettings) { Icon(Icons.Outlined.Settings, "Settings") }
        }
        if (project != null) Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton({ swarm.openProject(null) }) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "All chats") }
            ProjectIcon(project)
            Text(project.name, Modifier.weight(1f).padding(start = 10.dp), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
            IconButton({ editing = true }) { Icon(Icons.Outlined.Edit, "Edit project") }
        }
        FilledTonalButton({ swarm.open(null); onOpened() }, Modifier.fillMaxWidth()) {
            Icon(Icons.Outlined.Add, null)
            Text("New chat", Modifier.padding(start = 8.dp))
        }
        OutlinedTextField(
            query, { query = it }, Modifier.fillMaxWidth(), singleLine = true, placeholder = { Text(if (project == null) "Search chats" else "Search this project") },
            leadingIcon = { Icon(Icons.Outlined.Search, null) }, shape = RoundedCornerShape(24.dp),
        )
        val synced = state.synced
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            if (query.isBlank()) {
                if (project == null) {
                    state.groups.forEach { group ->
                        val folded = group.name.isNotEmpty() && group.name.lowercase() in state.settings.foldedGroups
                        if (group.name.isNotEmpty()) item(key = "group ${group.name.lowercase()}") { GroupRow(group, folded, swarm) }
                        if (!folded) items(group.projects, key = { it.id }) { ProjectRow(it, state) { swarm.openProject(it.id) } }
                    }
                    item(key = "new project") {
                        TextButton({ adding = true }) { Icon(Icons.Outlined.Add, null); Text("New project", Modifier.padding(start = 8.dp)) }
                    }
                } else {
                    val lead = state.coordinator(project.id)
                    item(key = "coordinator") {
                        TeamRow(SwarmController.COORDINATOR, state.meeting || (lead != null && lead.id == state.openId), { swarm.openCoordinator(project.id); onOpened() }) {
                            if (lead?.busy == true) ThreadMark(state.threadState(lead)) else Icon(Icons.Outlined.Hub, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                        }
                    }
                    val threads = state.threads(project.id)
                    if (threads.isNotEmpty()) {
                        item(key = "threads") { Heading("Threads") }
                        items(threads, key = { it.id }) { ChatRow(it, it.id == state.openId, null, synced, emptyList(), swarm, state.threadState(it)) { swarm.open(it.id); onOpened() } }
                        item(key = "chats") { Heading("Chats") }
                    }
                }
                val chats = state.list.filter { !state.onTeam(it) }
                if (project != null && chats.isEmpty()) {
                    item(key = "empty") { Text("No chats here yet", Modifier.padding(12.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
                items(chats, key = { it.id }) { chat ->
                    ChatRow(chat, chat.id == state.openId, null, synced, state.projects, swarm) { swarm.open(chat.id); onOpened() }
                }
            } else {
                if (hits.isEmpty()) item { Text("Nothing found", Modifier.padding(12.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
                items(hits, key = { it.chat.id }) { hit ->
                    ChatRow(hit.chat, hit.chat.id == state.openId, hit.snippet, synced, if (state.onTeam(hit.chat)) emptyList() else state.projects, swarm) { swarm.open(hit.chat.id, hit.messageId); onOpened() }
                }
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
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable(onClickLabel = if (folded) "Open" else "Close") { swarm.foldGroup(group.name, !folded) }.padding(start = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(if (folded) Icons.Outlined.ChevronRight else Icons.Outlined.KeyboardArrowDown, null, Modifier.size(18.dp), tint = quiet)
        Text(group.name, Modifier.weight(1f).padding(start = 6.dp), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelLarge, color = quiet)
        if (folded) Text("${group.projects.size}", style = MaterialTheme.typography.labelMedium, color = quiet)
        Box {
            IconButton({ menu = true }) { Icon(Icons.Outlined.MoreVert, "Options for ${group.name}", tint = quiet) }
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
private fun Heading(text: String) = Text(text, Modifier.padding(start = 12.dp, top = 12.dp, bottom = 4.dp), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
private fun TeamRow(title: String, selected: Boolean, onClick: () -> Unit, mark: @Composable () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerLow)
            .clickable(onClick = onClick).padding(12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        mark()
        Text(title, maxLines = 1, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ChatRow(chat: Conversation, selected: Boolean, snippet: String?, synced: Boolean, projects: List<Project>, swarm: SwarmController, mark: ThreadState? = null, onClick: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    var moving by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
            .background(if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerLow)
            .clickable(onClick = onClick).padding(start = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (mark != null) Box(Modifier.padding(end = 10.dp)) { ThreadMark(mark) }
        Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
            Text(chat.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
            if (snippet != null) Text(snippet, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Box {
            IconButton({ menu = true }) { Icon(Icons.Outlined.MoreVert, "Options for ${chat.title}", tint = MaterialTheme.colorScheme.onSurfaceVariant) }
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
