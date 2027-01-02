package app.swarm.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.BoxWithConstraintsScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.MenuOpen
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.MoreHoriz
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Tag
import androidx.compose.material.icons.outlined.Topic
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.swarm.core.Conversation
import app.swarm.core.MAIN_CHANNEL
import app.swarm.core.Project
import app.swarm.core.ProjectGroup
import app.swarm.core.Stage
import app.swarm.core.SettingsLock
import app.swarm.core.SwarmController
import app.swarm.core.SwarmState
import app.swarm.core.ThreadState
import app.swarm.core.isThread
import app.swarm.core.isWatch
import app.swarm.core.searchChats
import app.swarm.core.stage
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.launch

/** What fills the window beside the sidebar. On a phone these are the tabs along the bottom. */
enum class Screen(val title: String, val icon: ImageVector) {
    CHAT("Chat", Icons.Outlined.ChatBubbleOutline),
    CHANNELS("Channels", Icons.Outlined.Tag),
    ACTIVITY("Activity", Icons.Outlined.Bolt),
    PROJECTS("Projects", Icons.Outlined.Topic),
    SETTINGS("Settings", Icons.Outlined.Settings),
}

@Composable
fun SwarmApp(swarm: SwarmController, platform: Platform) {
    val state by swarm.state.collectAsState()
    val scope = rememberCoroutineScope()
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val messages = remember { SnackbarHostState() }
    // What's typed in each chat, kept while moving around the app. "" is the new chat.
    val drafts = remember { mutableStateMapOf<String, Draft>() }
    val desks = remember { HashMap<String, CodeDesk>() }
    // Turning the phone keeps the place.
    var screen by rememberSaveable { mutableStateOf(Screen.CHAT) }
    // The project whose page is open. Null is the list of them.
    var looking by rememberSaveable { mutableStateOf<String?>(null) }
    // Which part of Settings is open. Null is the list of them, on a phone.
    var page by remember { mutableStateOf<SettingsPage?>(null) }
    var folded by remember { mutableStateOf(false) }
    // They just signed in, or still have to.
    var fresh by rememberSaveable { mutableStateOf(false) }
    fun openSettings(at: SettingsPage?) { page = at; screen = Screen.SETTINGS }
    fun openProject(id: String) { swarm.openProject(id); looking = id; screen = Screen.PROJECTS }
    // Whatever opened a chat, that's what to show.
    val chatting = state.openId != null || state.meeting
    val chat = state.openId ?: if (state.meeting) "meeting" else null
    var before by rememberSaveable { mutableStateOf(chat) }
    LaunchedEffect(chat) { if (chat != before) { before = chat; if (chat != null) screen = Screen.CHAT } }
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
        // The page about updates says it all already.
        Below({
            UpdateBanner(state, platform, state.loaded && !(screen == Screen.SETTINGS && page == SettingsPage.UPDATES)) { openSettings(SettingsPage.UPDATES) }
            // Or a watch that stays away would be a riddle. On the page with the switch that's plain.
            if (state.settings.resting && screen != Screen.ACTIVITY) Banner("Background work is paused.", null, "Carry on") { swarm.setResting(false) }
        }) {
            val wide = maxWidth >= 840.dp
            if (!state.loaded) {
                CircularProgressIndicator(Modifier.align(Alignment.Center))
                return@Below
            }
            if (state.settings.hive == null) fresh = true
            val lock = state.sync.lock
            if (fresh && (state.settings.hive == null || lock == SettingsLock.LOCKED || (lock == SettingsLock.UNKNOWN && state.sync.problem == null))) {
                if (state.settings.hive == null) Welcome(state, swarm, platform)
                else if (lock == SettingsLock.LOCKED) Verify(state, swarm) { fresh = false }
                else Connecting()
                state.trust.check?.let { DeviceCheckDialog(it, state.trust.problem, swarm) }
                SnackbarHost(messages, Modifier.align(Alignment.BottomCenter).padding(bottom = 24.dp))
                return@Below
            }
            fresh = false
            val shown = looking?.let(state::project)
            fun closeDrawer() { scope.launch { drawer.close() } }
            val sidebar: @Composable () -> Unit = {
                Sidebar(state, swarm, platform, screen, shown?.id.takeIf { screen == Screen.PROJECTS }, onFold = if (wide) ({ folded = true }) else null, onProject = { openProject(it); closeDrawer() }) { to ->
                    if (to == Screen.PROJECTS) looking = null
                    if (to == Screen.SETTINGS) page = null
                    screen = to
                    closeDrawer()
                }
            }
            val onMenu = if (!wide) ({ scope.launch { drawer.open() }; Unit }) else if (folded) ({ folded = false }) else null
            val content: @Composable () -> Unit = {
                when (screen) {
                    Screen.CHAT -> ChatScreen(state, swarm, platform, drafts, desks, artifact, { artifact = it }, onMenu, ::openSettings, ::openProject)
                    Screen.PROJECTS ->
                        if (shown == null) ProjectList(state, swarm, onMenu, ::openProject)
                        else key(shown.id) { ProjectScreen(shown, state, swarm, platform, drafts, onBack = { looking = null }, onSettings = ::openSettings) { screen = Screen.CHAT } }
                    Screen.CHANNELS -> ChannelList(state, swarm, onMenu) { swarm.openChannel(it); screen = Screen.CHAT }
                    Screen.ACTIVITY -> ActivityScreen(state, swarm, platform, onMenu) { if (state.project(it) != null || state.channels.any { c -> c.id == it }) swarm.openChannel(it) else swarm.openNews(it); screen = Screen.CHAT }
                    Screen.SETTINGS -> SettingsScreen(state, swarm, platform, page, { page = it }, onClose = { screen = Screen.CHAT })
                }
            }
            platform.OnBack(screen != Screen.CHAT) { if (screen == Screen.PROJECTS && shown != null) looking = null else screen = Screen.CHAT }
            if (wide) {
                Row(Modifier.fillMaxSize()) {
                    // Settings has no button to bring it back.
                    if (!folded || screen == Screen.SETTINGS) {
                        Box(Modifier.width(284.dp).fillMaxHeight().background(Look.sidebar)) { sidebar() }
                        VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    }
                    Box(Modifier.weight(1f)) { content() }
                }
            } else {
                ModalNavigationDrawer(
                    drawerState = drawer,
                    // Dragging something in a page isn't reaching for the chats.
                    gesturesEnabled = drawer.isOpen || screen != Screen.CHAT || artifact == null,
                    drawerContent = { ModalDrawerSheet(Modifier.width(300.dp), drawerContainerColor = Look.sidebar, windowInsets = WindowInsets(0, 0, 0, 0)) { sidebar() } },
                    content = {
                        Column(Modifier.fillMaxSize()) {
                            Box(Modifier.weight(1f)) { content() }
                            // Out of the way of a chat, and of the keyboard.
                            if ((screen != Screen.CHAT || !chatting) && WindowInsets.ime.getBottom(LocalDensity.current) == 0) Tabs(screen) { to ->
                                // Pressing the one that's on goes back to its start.
                                if (to == Screen.PROJECTS && screen == to) looking = null
                                if (to == Screen.SETTINGS) page = null
                                screen = to
                            }
                        }
                    },
                )
                platform.OnBack(drawer.isOpen) { scope.launch { drawer.close() } }
            }
            if (state.invitation != null) InvitationDialog(swarm)
            state.trust.check?.let { DeviceCheckDialog(it, state.trust.problem, swarm) }
            SnackbarHost(messages, Modifier.align(Alignment.BottomCenter).padding(bottom = 96.dp))
        }
    }
}

/** The window, with room for a [banner] over everything else. */
@Composable
private fun Below(banner: @Composable () -> Unit, content: @Composable BoxWithConstraintsScope.() -> Unit) {
    Column(Modifier.windowInsetsPadding(WindowInsets.safeDrawing).imePadding()) {
        banner()
        BoxWithConstraints(Modifier.weight(1f), content = content)
    }
}

/** The bar along the bottom of a phone. */
@Composable
private fun Tabs(now: Screen, onPick: (Screen) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.background(Look.sidebar)) {
        HorizontalDivider(color = colors.outlineVariant)
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp)) {
            Screen.entries.forEach { one ->
                val on = one == now
                Column(Modifier.weight(1f).clip(RoundedCornerShape(14.dp)).selectable(on, role = Role.Tab) { onPick(one) }.padding(vertical = 5.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Box(Modifier.clip(CircleShape).background(if (on) colors.primaryContainer else Color.Transparent).padding(horizontal = 16.dp, vertical = 4.dp)) { Icon(one.icon, null, Modifier.size(21.dp), tint = if (on) colors.primary else colors.onSurfaceVariant) }
                    Capped(1.15f) { Text(one.title, maxLines = 1, softWrap = false, style = MaterialTheme.typography.labelMedium, color = if (on) colors.onSurface else colors.onSurfaceVariant) }
                }
            }
        }
    }
}

/** Chats under the day they were last used, newest first. */
internal fun byAge(chats: List<Conversation>): Map<String, List<Conversation>> {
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
private fun Sidebar(state: SwarmState, swarm: SwarmController, platform: Platform, screen: Screen, shown: String?, onFold: (() -> Unit)?, onProject: (String) -> Unit, onScreen: (Screen) -> Unit) {
    var query by remember { mutableStateOf("") }
    val all = remember(state.chats) { state.chats.values.filter { !it.isWatch }.sortedByDescending { it.updatedAt } }
    val hits = remember(all, query) { searchChats(all, query) }
    val threads = remember(state.chats, state.settings) { all.filter { it.isThread && state.onTeam(it) }.groupBy { it.projectId }.mapValues { (_, some) -> state.staged(some) } }
    // Stages, by key, with every thread showing rather than the newest few.
    var full by remember { mutableStateOf(emptySet<String>()) }
    var adding by remember { mutableStateOf(false) }
    var addingChannel by remember { mutableStateOf(false) }
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    val openId = state.openId.takeIf { screen == Screen.CHAT }
    // The project of what's on screen, which has its team under it.
    val within = if (screen == Screen.CHAT) state.open?.projectId ?: state.projectId.takeIf { state.openId == null } else shown
    Column(Modifier.fillMaxSize().padding(horizontal = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.padding(start = 8.dp, top = 10.dp).heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically) {
            SwarmMark(28.dp)
            Text("Swarm", Modifier.weight(1f).padding(start = 10.dp), style = MaterialTheme.typography.titleLarge)
            if (onFold != null) IconButton(onFold) { Icon(Icons.AutoMirrored.Outlined.MenuOpen, "Hide the sidebar", Modifier.size(20.dp), tint = quiet) }
        }
        SearchBox(query, { query = it }, "Search chats", Icons.Outlined.Search, Modifier.fillMaxWidth())
        val synced = state.synced
        // A project's or channel's threads, by stage. All of them: one that's done with its work is still somewhere.
        fun LazyListScope.threadsOf(project: Project, inset: Dp, line: Boolean = false) = Stage.entries.forEach { stage ->
            val some = threads[project.id]?.get(stage) ?: return@forEach
            val key = stage.key(project.id)
            val open = stage.open(project.id, state)
            item(key = "stage$key") { Box(if (line) Modifier.branch(48.dp) else Modifier) { StageRow(stage, some, open, inset) { swarm.foldGroup(key, if (stage == Stage.ARCHIVE) !open else open) } } }
            if (open) {
                val few = if (stage == Stage.ACTIVE || key in full) some else some.take(FEW) + some.drop(FEW).filter { it.id == openId }
                items(few, key = { it.id }) { Box(if (line) Modifier.branch(48.dp) else Modifier) { ThreadRow(it, it.id == openId, state, swarm, platform, inset + 8.dp) { swarm.open(it.id); onScreen(Screen.CHAT) } } }
                if (few.size < some.size) item(key = "more$key") { Box((if (line) Modifier.branch(48.dp) else Modifier).fillMaxWidth()) { TextButton({ full = full + key }, Modifier.padding(start = inset + 16.dp)) { Text("Show all ${some.size}") } } }
            }
        }
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            if (query.isBlank()) {
                item(key = "new") {
                    // Lit up while nothing's been said yet, like the chats below.
                    val here = screen == Screen.CHAT && state.openId == null && !state.meeting && state.project == null
                    PlaceRow("New session", here, { swarm.openProject(null); onScreen(Screen.CHAT) }) {
                        Box(Modifier.size(22.dp).clip(CircleShape).background(Look.honey), contentAlignment = Alignment.Center) { Icon(Icons.Outlined.Add, null, Modifier.size(16.dp), tint = Look.onHoney) }
                    }
                }
                item(key = "activity") {
                    val asking = state.chats.values.any { it.busy && state.threadState(it) == ThreadState.NEEDS_YOU }
                    PlaceRow(Screen.ACTIVITY.title, screen == Screen.ACTIVITY, { onScreen(Screen.ACTIVITY) }, end = { if (asking) Box(Modifier.padding(end = 10.dp)) { ThreadMark(ThreadState.NEEDS_YOU) } }) { Icon(Screen.ACTIVITY.icon, null, Modifier.size(20.dp), tint = quiet) }
                }
                item(key = "channels") {
                    PlaceRow(Screen.CHANNELS.title, screen == Screen.CHANNELS, { onScreen(Screen.CHANNELS) }, end = { IconButton({ addingChannel = true }, Modifier.size(38.dp)) { Icon(Icons.Outlined.Add, "New channel", Modifier.size(18.dp), tint = quiet) } }) { Icon(Screen.CHANNELS.icon, null, Modifier.size(20.dp), tint = quiet) }
                }
                // The others sit under Main. Closed, only those with something going on show.
                val under = state.channels.drop(1)
                val closed = MAIN_CHANNEL.id in state.settings.foldedGroups
                state.channels.filter { it.id == MAIN_CHANNEL.id || !closed || it.id == state.open?.projectId || state.stirs(it) }.forEach { channel ->
                    val main = channel.id == MAIN_CHANNEL.id
                    item(key = "channel ${channel.id}") { PlaceRow(channel.name, state.open?.let { it.projectId == channel.id && it.id == openId } == true, { swarm.openChannel(channel.id); onScreen(Screen.CHAT) }, inside = true, under = !main, end = {
                        Box(Modifier.padding(end = if (main && under.isNotEmpty()) 0.dp else 10.dp)) { ChannelMark(channel, state) }
                        if (main && under.isNotEmpty()) IconButton({ swarm.foldGroup(MAIN_CHANNEL.id, !closed) }, Modifier.size(36.dp)) {
                            Icon(if (closed) Icons.Outlined.ChevronRight else Icons.Outlined.KeyboardArrowDown, if (closed) "Show the channels under Main" else "Hide the channels under Main", Modifier.size(18.dp), tint = quiet)
                        }
                    }) { ProjectIcon(channel, 22.dp) } }
                    if (main) threadsOf(channel, 52.dp) else threadsOf(channel, 80.dp, line = true)
                }
                item(key = "projects") {
                    PlaceRow("Projects", screen == Screen.PROJECTS && shown == null, { onScreen(Screen.PROJECTS) }, end = { IconButton({ adding = true }, Modifier.size(38.dp)) { Icon(Icons.Outlined.Add, "New project", Modifier.size(18.dp), tint = quiet) } }) { Icon(Screen.PROJECTS.icon, null, Modifier.size(20.dp), tint = quiet) }
                }
                state.groups.forEach { group ->
                    val folded = group.name.isNotEmpty() && group.name.lowercase() in state.settings.foldedGroups
                    if (group.name.isNotEmpty()) item(key = "group ${group.name.lowercase()}") { GroupRow(group, folded, state, swarm) }
                    if (!folded) group.projects.forEach { project ->
                        val shut = projectKey(project.id) in state.settings.foldedGroups
                        item(key = "project ${project.id}") {
                            ProjectRow(project, state, project.id == shown, shut.takeIf { project.id in threads }, { swarm.foldGroup(projectKey(project.id), !shut) }) { onProject(project.id) }
                        }
                        // With nothing under it yet, the coordinator only shows while they're there.
                        if (if (project.id in threads) !shut else project.id == within) {
                            val lead = state.coordinator(project.id)
                            item(key = "coordinator ${project.id}") {
                                PlaceRow(SwarmController.COORDINATOR, screen == Screen.CHAT && ((state.meeting && state.projectId == project.id) || (lead != null && lead.id == openId)), { swarm.openCoordinator(project.id); onScreen(Screen.CHAT) }, inside = true) {
                                    if (lead?.busy == true) ThreadMark(state.threadState(lead)) else Icon(Icons.Outlined.Hub, null, Modifier.size(18.dp), tint = quiet)
                                }
                            }
                            threadsOf(project, 30.dp)
                        }
                    }
                }
                val chats = all.filter { !state.onTeam(it) }
                byAge(chats).forEach { (age, some) ->
                    item(key = "age $age") { Heading(age) }
                    items(some, key = { it.id }) { chat ->
                        ChatRow(chat, chat.id == openId, null, synced, state.projects, swarm, platform, state.project(chat.projectId)) { swarm.open(chat.id); onScreen(Screen.CHAT) }
                    }
                }
            } else {
                if (hits.isEmpty()) item { Text("Nothing found", Modifier.padding(12.dp), color = quiet) }
                items(hits, key = { it.chat.id }) { hit ->
                    ChatRow(hit.chat, hit.chat.id == openId, hit.snippet, synced, if (state.onTeam(hit.chat)) emptyList() else state.projects, swarm, platform, state.project(hit.chat.projectId)) { swarm.open(hit.chat.id, hit.messageId); onScreen(Screen.CHAT) }
                }
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(bottom = 10.dp).clip(RoundedCornerShape(12.dp)).background(if (screen == Screen.SETTINGS) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
                .clickable(role = Role.Button) { onScreen(Screen.SETTINGS) }.heightIn(min = 44.dp).padding(horizontal = 12.dp),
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
    if (adding) NewProject(state, swarm, onMade = onProject) { adding = false }
    if (addingChannel) ChannelDialog(null, state, swarm, { swarm.openChannel(it); onScreen(Screen.CHAT) }) { addingChannel = false }
}

/** A heading that opens and closes the projects under it. */
@Composable
private fun GroupRow(group: ProjectGroup, folded: Boolean, state: SwarmState, swarm: SwarmController) {
    var menu by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf(false) }
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable(onClickLabel = if (folded) "Open" else "Close") { swarm.foldGroup(group.name, !folded) }.padding(start = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(if (folded) Icons.Outlined.ChevronRight else Icons.Outlined.KeyboardArrowDown, null, Modifier.size(18.dp), tint = quiet)
        Text(group.name, Modifier.weight(1f).padding(start = 6.dp), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelLarge, color = quiet)
        // Closed, it still shows when something inside goes on.
        if (folded) group.projects.map { it.id }.let { ids -> state.chats.values.filter { it.busy && it.projectId in ids }.map(state::threadState) }.ifEmpty { null }?.let { busy ->
            Box(Modifier.padding(end = 8.dp)) { ThreadMark(if (ThreadState.NEEDS_YOU in busy) ThreadState.NEEDS_YOU else ThreadState.WORKING) }
        }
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

/** With threads, it opens and closes: [shut] is null without. */
@Composable
private fun ProjectRow(project: Project, state: SwarmState, selected: Boolean, shut: Boolean?, onFold: () -> Unit, onClick: () -> Unit) {
    val busy = state.chats.values.filter { it.projectId == project.id && it.busy }.map(state::threadState)
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent).clickable(onClick = onClick).heightIn(min = 40.dp).padding(start = 12.dp, end = if (shut == null) 12.dp else 0.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ProjectIcon(project, 26.dp)
        Text(project.name, Modifier.weight(1f).padding(start = 10.dp), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
        if (busy.isNotEmpty()) ThreadMark(if (ThreadState.NEEDS_YOU in busy) ThreadState.NEEDS_YOU else ThreadState.WORKING)
        if (shut != null) IconButton(onFold, Modifier.size(36.dp)) {
            Icon(if (shut) Icons.Outlined.ChevronRight else Icons.Outlined.KeyboardArrowDown, (if (shut) "Show" else "Hide") + " what's in ${project.name}", Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

private const val FEW = 8

/** What [SwarmController.foldGroup] knows these by. No group a person makes can start with a space. */
private fun projectKey(projectId: String) = " project $projectId"
private fun Stage.key(projectId: String) = " ${name.lowercase()} $projectId"
/** The archive starts out closed, so for that it's the other way round. */
private fun Stage.open(projectId: String, state: SwarmState) = (key(projectId) in state.settings.foldedGroups) == (this == Stage.ARCHIVE)

/** A heading that opens and closes the threads under it. */
@Composable
private fun StageRow(stage: Stage, threads: List<Conversation>, open: Boolean, inset: Dp, onClick: () -> Unit) {
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        Modifier.fillMaxWidth().padding(start = inset).clip(RoundedCornerShape(10.dp)).clickable(onClickLabel = if (open) "Close" else "Open", role = Role.Button, onClick = onClick).heightIn(min = 34.dp).padding(start = 6.dp, end = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(if (open) Icons.Outlined.KeyboardArrowDown else Icons.Outlined.ChevronRight, null, Modifier.size(18.dp), tint = quiet)
        Text(stage.words, Modifier.weight(1f).padding(start = 6.dp), maxLines = 1, style = MaterialTheme.typography.labelLarge, color = quiet)
        Text("${threads.size}", style = MaterialTheme.typography.labelMedium, color = quiet)
    }
}

/** A thread in the sidebar, under its project. */
@Composable
private fun ThreadRow(thread: Conversation, selected: Boolean, state: SwarmState, swarm: SwarmController, platform: Platform, inset: Dp, onClick: () -> Unit) {
    val stage = state.stage(thread)
    ChatRow(
        thread, selected, thread.reminder(), state.synced, emptyList(), swarm, platform, inset = inset, reminds = true, mark = { ThreadMark(state.threadState(thread)) },
        file = if (stage == Stage.ACTIVE) null else (if (stage == Stage.ARCHIVE) "Move to Idle" else "Archive") to { swarm.archive(thread.id, stage == Stage.IDLE) }, onClick = onClick,
    )
}

@Composable
private fun Heading(text: String) = Box(Modifier.fillMaxWidth().padding(start = 12.dp, top = 8.dp).heightIn(min = 32.dp), contentAlignment = Alignment.CenterStart) {
    Text(text, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** Somewhere to go from the sidebar. [inside] is for what belongs to the project above it. */
@Composable
private fun PlaceRow(title: String, selected: Boolean, onClick: () -> Unit, inside: Boolean = false, under: Boolean = false, end: @Composable () -> Unit = {}, mark: @Composable () -> Unit) {
    Row(
        Modifier.fillMaxWidth().then(if (under) Modifier.branch(48.dp) else Modifier).padding(start = if (under) 56.dp else if (inside) 26.dp else 0.dp).clip(RoundedCornerShape(10.dp)).background(if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
            .clickable(role = Role.Button, onClick = onClick).heightIn(min = if (inside) 36.dp else 42.dp).padding(start = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(Modifier.width(22.dp), contentAlignment = Alignment.Center) { mark() }
        Text(title, Modifier.weight(1f).padding(end = 4.dp), maxLines = 1, overflow = TextOverflow.Ellipsis, style = if (inside) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.labelLarge)
        end()
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ChatRow(chat: Conversation, selected: Boolean, snippet: String?, synced: Boolean, projects: List<Project>, swarm: SwarmController, platform: Platform, within: Project? = null, inset: Dp = 0.dp, mark: (@Composable () -> Unit)? = null, file: Pair<String, () -> Unit>? = null, reminds: Boolean = false, onClick: () -> Unit) {
    var reminding by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    var moving by remember { mutableStateOf(false) }
    val pointer = remember { MutableInteractionSource() }
    val under by pointer.collectIsHoveredAsState()
    // With a mouse, a column of dots is only in the way. They're still there for a screen reader.
    val dots = !platform.isDesktop || under || selected || menu
    Row(
        Modifier.fillMaxWidth().padding(start = inset).clip(RoundedCornerShape(10.dp)).hoverable(pointer)
            .background(if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
            .clickable(onClick = onClick).padding(start = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (mark != null) Box(Modifier.padding(end = 10.dp)) { mark() }
        Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
            Text(chat.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
            if (snippet != null) Text(snippet, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (within != null) Box(Modifier.padding(start = 8.dp)) { ProjectIcon(within, 18.dp) }
        Box {
            IconButton({ menu = true }, Modifier.size(if (platform.isDesktop) 36.dp else 44.dp).alpha(if (dots) 1f else 0f)) { Icon(Icons.Outlined.MoreHoriz, "Options for ${chat.title}", Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant) }
            DropdownMenu(menu, { menu = false }) {
                DropdownMenuItem({ Text("Rename") }, { menu = false; renaming = true })
                if (file != null) DropdownMenuItem({ Text(file.first) }, { menu = false; file.second() })
                if (reminds) DropdownMenuItem({ Text("Remind me") }, { menu = false; reminding = true })
                if (reminds && chat.remindAt > 0) DropdownMenuItem({ Text("Clear the reminder") }, { menu = false; swarm.remind(chat.id, null) })
                if (projects.isNotEmpty()) DropdownMenuItem({ Text("Move to a project") }, { menu = false; moving = true })
                DropdownMenuItem({ Text("Delete") }, { menu = false; deleting = true })
            }
        }
    }
    if (reminding) RemindDialog(chat, swarm) { reminding = false }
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
