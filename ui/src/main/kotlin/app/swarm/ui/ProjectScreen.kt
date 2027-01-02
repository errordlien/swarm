package app.swarm.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.Menu
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Topic
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.swarm.core.waitingDrafts
import app.swarm.core.tips
import app.swarm.core.threadIdeas
import app.swarm.core.Tip
import app.swarm.core.overview
import app.swarm.core.ChatException
import app.swarm.core.Conversation
import app.swarm.core.Project
import app.swarm.core.SwarmController
import app.swarm.core.SwarmState
import app.swarm.core.ThreadState
import app.swarm.core.codes
import app.swarm.core.documents
import app.swarm.core.Standing as Where
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Every project, to open one or start another. */
@Composable
fun ProjectList(state: SwarmState, swarm: SwarmController, onMenu: (() -> Unit)?, onOpen: (String) -> Unit) {
    var query by remember { mutableStateOf("") }
    var adding by remember { mutableStateOf(false) }
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(start = if (onMenu == null) 28.dp else 8.dp, end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            if (onMenu != null) IconButton(onMenu) { Icon(Icons.Outlined.Menu, "Chats") }
            Text("Projects", Modifier.weight(1f).padding(start = if (onMenu == null) 0.dp else 8.dp), style = MaterialTheme.typography.headlineSmall)
            Button({ adding = true }, shape = RoundedCornerShape(14.dp), contentPadding = PaddingValues(start = 14.dp, end = 18.dp)) { Icon(Icons.Outlined.Add, null, Modifier.size(18.dp)); Text("New", Modifier.padding(start = 6.dp)) }
        }
        if (state.projects.isEmpty()) {
            Column(Modifier.weight(1f).widthIn(max = 420.dp).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically)) {
                Tile(Icons.Outlined.Topic, 64.dp)
                Text("Give a topic its own place", style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
                Text("A project keeps chats, files, folders and instructions together. Its coordinator can split big jobs into threads that work side by side.", color = quiet, textAlign = TextAlign.Center)
            }
        } else {
            if (state.projects.size > 6) SearchBox(query, { query = it }, "Search projects", Icons.Outlined.Search, Modifier.fillMaxWidth().padding(horizontal = if (onMenu == null) 28.dp else 16.dp))
            val typed = query.trim()
            BoxWithConstraints(Modifier.weight(1f)) {
                // Cards need company beside them. On a phone, more fit as rows.
                val rows = maxWidth < 600.dp
                LazyVerticalGrid(
                    if (rows) GridCells.Fixed(1) else GridCells.Adaptive(270.dp), Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = if (onMenu == null) 28.dp else 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    state.groups.forEach { group ->
                        val some = group.projects.filter { it.name.contains(typed, ignoreCase = true) }
                        if (some.isNotEmpty() && group.name.isNotEmpty()) item(key = "group ${group.name.lowercase()}", span = { GridItemSpan(maxLineSpan) }) { Text(group.name, Modifier.padding(start = 2.dp, top = 8.dp), style = MaterialTheme.typography.labelLarge, color = quiet) }
                        if (!rows) items(some, key = { it.id }) { ProjectCard(it, state) { onOpen(it.id) } }
                        else if (some.isNotEmpty()) item(key = "rows ${group.name.lowercase()}") {
                            Panel {
                                some.forEachIndexed { i, it ->
                                    if (i > 0) Line()
                                    OpenRow(it.name, it.instructions.lineSequence().firstOrNull { line -> line.isNotBlank() }, { onOpen(it.id) }, start = { ProjectIcon(it, 38.dp) }) { Standing(it, state) }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    if (adding) NewProject(state, swarm, onOpen) { adding = false }
}

@Composable
private fun ProjectCard(project: Project, state: SwarmState, onClick: () -> Unit) {
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    val small = MaterialTheme.typography.bodySmall
    Panel {
        Column(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).height(142.dp).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                ProjectIcon(project, 38.dp)
                Text(project.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
            }
            Text(project.instructions.ifBlank { "No instructions yet" }, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis, style = small, color = quiet)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Standing(project, state)
                state.chats.values.filter { it.projectId == project.id }.maxOfOrNull { it.updatedAt }?.let { Text(ago(it), Modifier.weight(1f), textAlign = TextAlign.End, style = small, color = quiet) }
            }
        }
    }
}

/** What's going on in a project, in a word or two. */
@Composable
private fun Standing(project: Project, state: SwarmState) {
    val inside = state.chats.values.filter { it.projectId == project.id }
    val asking = inside.count { it.busy && state.threadState(it) == ThreadState.NEEDS_YOU }
    val busy = inside.count { it.busy } - asking
    val small = MaterialTheme.typography.bodySmall
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        if (asking > 0) { ThreadMark(ThreadState.NEEDS_YOU); Text("Needs you", style = small, color = MaterialTheme.colorScheme.error) }
        else if (busy > 0) { ThreadMark(ThreadState.WORKING); Text("$busy working", style = small, color = MaterialTheme.colorScheme.primary) }
        else Text(if (inside.isEmpty()) "No chats yet" else if (inside.size == 1) "1 chat" else "${inside.size} chats", style = small, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** How long ago [at] was, in as few words as will do. */
internal fun ago(at: Long, now: Long = System.currentTimeMillis()): String {
    val minutes = (now - at) / 60_000
    return when {
        minutes < 1 -> "Just now"
        minutes < 60 -> "$minutes min ago"
        minutes < 24 * 60 -> "${minutes / 60} h ago"
        minutes < 48 * 60 -> "Yesterday"
        minutes < 7 * 24 * 60 -> "${minutes / (24 * 60)} days ago"
        else -> DateTimeFormatter.ofPattern(if (minutes < 300L * 24 * 60) "d MMM" else "MMM yyyy").format(Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault()))
    }
}

/** One project: its work, what it knows and how it's set up. */
@Composable
fun ProjectScreen(project: Project, state: SwarmState, swarm: SwarmController, platform: Platform, drafts: MutableMap<String, Draft>, tab: Int = 0, onBack: () -> Unit, onSettings: (SettingsPage?) -> Unit, onChat: () -> Unit) {
    var now by rememberSaveable(project.id) { mutableStateOf(tab) }
    // Folders are set up as they're picked. One that wasn't linked in the end has to go.
    DisposableEffect(project.id) { onDispose { swarm.dropLooseFolders() } }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= 860.dp
        val side = if (maxWidth >= 600.dp) 28.dp else 16.dp
        Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
            Column(Modifier.widthIn(max = PageWidth).fillMaxWidth()) {
                Row(Modifier.fillMaxWidth().padding(start = side - 12.dp, end = side, top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onBack) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "All projects") }
                    Box(Modifier.padding(start = 4.dp)) { ProjectIcon(project, 42.dp) }
                    Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                        Text(project.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.headlineSmall)
                        project.goal.ifBlank { project.group }.ifBlank { null }?.let { Text(it, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    }
                }
                Row(Modifier.padding(start = side - 10.dp, top = 8.dp)) {
                    listOf(0 to "Overview", DOCS to "Docs", 1 to "Files", 2 to "Settings").forEach { (i, name) ->
                        Column(Modifier.width(IntrinsicSize.Max).clip(RoundedCornerShape(10.dp)).selectable(i == now, role = Role.Tab) { now = i }, horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(name, Modifier.padding(horizontal = 10.dp, vertical = 11.dp), style = MaterialTheme.typography.labelLarge, color = if (i == now) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
                            Box(Modifier.padding(horizontal = 10.dp).fillMaxWidth().height(2.dp).background(if (i == now) MaterialTheme.colorScheme.primary else Color.Transparent))
                        }
                    }
                }
            }
            HorizontalDivider(Modifier.padding(bottom = 14.dp), color = MaterialTheme.colorScheme.outlineVariant)
            when (now) {
                0 -> Overview(project, state, swarm, platform, drafts, wide, side, { now = it }, onSettings, onChat)
                else -> key(now) {
                    Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
                        Column(Modifier.widthIn(max = PageWidth).fillMaxWidth().padding(start = side, end = side, bottom = 32.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            // A long line of settings is hard to follow across.
                            Column(Modifier.widthIn(max = 680.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                when (now) { 1 -> FilesTab(project, state, swarm, platform); DOCS -> DocsTab(project, swarm, platform); else -> SettingsTab(project, state, swarm, platform, onChat, onBack) }
                            }
                        }
                    }
                }
            }
        }
    }
}

private val PageWidth = 1080.dp

/** The tab with the project's documents. */
const val DOCS = 3

@Composable
private fun ColumnScope.Overview(project: Project, state: SwarmState, swarm: SwarmController, platform: Platform, drafts: MutableMap<String, Draft>, wide: Boolean, side: Dp, onTab: (Int) -> Unit, onSettings: (SettingsPage?) -> Unit, onChat: () -> Unit) {
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    // Goes to the coordinator, unless they pick a separate chat.
    val ask: @Composable () -> Unit = {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            SessionPick(state, swarm, inside = true)
            Composer(
                drafts[""] ?: Draft(), state, swarm, platform, 0, { onSettings(SettingsPage.MODELS) }, { onSettings(SettingsPage.SKILLS) }, { how -> drafts[""] = how(drafts[""] ?: Draft()) },
                hint = if (state.solo) "Ask about ${project.name}" else "What should get done?",
            ) {
                val said = drafts[""] ?: Draft()
                if (swarm.begin(said.text, said.files, said.research && state.searches, said.review, said.skill, said.plan == true && state.codes(1))) { drafts.remove(""); onChat() }
            }
        }
    }
    val lead = state.coordinator(project.id)
    var minute by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { delay(60_000); minute = System.currentTimeMillis() } }
    val threads = state.overview(project.id, minute)
    val letters = project.waitingDrafts()
    val ideas = state.threadIdeas(project.id)
    var watching by remember { mutableStateOf(false) }
    if (watching) WatchList(project, state, swarm, platform) { watching = false }
    val chats = state.chats.values.filter { it.projectId == project.id && !state.onTeam(it) }.sortedByDescending { it.updatedAt }
    fun open(id: String) { swarm.open(id); onChat() }
    Row(Modifier.weight(1f).widthIn(max = PageWidth).fillMaxWidth().padding(horizontal = side), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            // Lines up with what's below it.
            if (wide) item(key = "ask") { Box(Modifier.layout { it, room -> val more = 24.dp.roundToPx(); val placed = it.measure(room.copy(minWidth = 0, maxWidth = room.maxWidth + more)); layout(room.maxWidth, placed.height) { placed.place(-more / 2, 0) } }) { ask() } }
            if (lead != null) item(key = "lead") {
                val state = state.threadState(lead)
                Panel { OpenRow(SwarmController.COORDINATOR, lead.lastWords() ?: "Ask it to get something done", { open(lead.id) }, start = { if (lead.busy) ThreadMark(state) else Icon(Icons.Outlined.Hub, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary) }) }
            }
            Where.entries.filter { it != Where.EARLIER }.forEach { where ->
                threadRows(where, threads[where].orEmpty(), state, minute, ::open)
                if (where == Where.YOU && letters.isNotEmpty()) {
                    item(key = "drafts") { Section("Ready for you to send", letters.size) }
                    items(letters, key = { "draft ${it.id}" }) { DraftCard(project, it, state, swarm, folded = letters.size > 1) }
                }
            }
            if (lead != null && ideas.isNotEmpty()) item(key = "ideas") { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { Section("Suggested threads"); IdeaCards(ideas, lead.id, state, swarm) } }
            if (state.tips(project).isNotEmpty()) item(key = "tips") {
                Tips(project, state, swarm) { tip -> when (tip) { Tip.FILES -> onTab(1); Tip.WATCH -> watching = true; else -> onTab(2) } }
            }
            item(key = "todo") { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { Section("To-do"); TodoSection(project, state, swarm) { p, todo -> swarm.hand(p, todo); onChat() } } }
            if (ideas.isEmpty()) item(key = "suggest") { TextButton({ swarm.tell(project, "Suggest threads worth starting next in this project, as cards I can start. Don't start any yourself."); onChat() }) { Text("Suggest what to work on next") } }
            threadRows(Where.EARLIER, threads[Where.EARLIER].orEmpty(), state, minute, ::open)
            if (chats.isNotEmpty()) {
                item(key = "chats") { Section("Chats", chats.size) }
                items(chats, key = { it.id }) { ChatRow(it, false, it.lastWords(), state.synced, state.projects, swarm, platform) { open(it.id) } }
            } else if (lead == null && threads.isEmpty()) item(key = "empty") {
                Column(Modifier.fillMaxWidth().padding(vertical = 28.dp, horizontal = 8.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Nothing here yet", style = MaterialTheme.typography.titleMedium)
                    Text("Say what should get done. The coordinator takes it from there, and its threads show up here.", style = MaterialTheme.typography.bodyMedium, color = quiet, textAlign = TextAlign.Center)
                }
            }
            if (!wide) item(key = "about") { About(project, onTab) }
        }
        if (wide) Column(Modifier.width(300.dp).verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) { About(project, onTab) }
    }
    if (!wide) ask()
}

private val Where.words: String get() = when (this) {
    Where.YOU -> "Waiting on you"
    Where.REVIEW -> "Ready for review"
    Where.WORKING -> "Being worked on"
    Where.EARLIER -> "Earlier"
}

/** The threads that stand in one place. */
private fun LazyListScope.threadRows(where: Where, some: List<Conversation>, state: SwarmState, now: Long, onOpen: (String) -> Unit) {
    if (some.isEmpty()) return
    item(key = "where $where") { Section(where.words, some.size) }
    item(key = "threads $where") {
        var all by rememberSaveable { mutableStateOf(false) }
        Panel {
            some.take(if (all) some.size else 6).forEachIndexed { i, it ->
                if (i > 0) Line()
                OpenRow(it.title, if (where == Where.YOU) state.need(it, now) else it.lastWords() ?: state.threadState(it).words, { onOpen(it.id) }, start = { ThreadMark(state.threadState(it)) }) { Text(it.reminder() ?: ago(it.updatedAt), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
            if (!all && some.size > 6) TextButton({ all = true }, Modifier.padding(horizontal = 4.dp)) { Text("Show all ${some.size}") }
        }
    }
}

/** What the project knows, in short. */
@Composable
private fun About(project: Project, onTab: (Int) -> Unit) = Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    Panel {
        Column(Modifier.fillMaxWidth().clickable(onClickLabel = "Change the instructions", role = Role.Button) { onTab(2) }.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Instructions", style = MaterialTheme.typography.titleSmall)
            Text(project.instructions.ifBlank { "Tell the AI what to know or do in every chat here." }, maxLines = 6, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = quiet)
        }
    }
    Panel {
        Column(Modifier.fillMaxWidth().clickable(onClickLabel = "Open the documents", role = Role.Button) { onTab(DOCS) }.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Docs", style = MaterialTheme.typography.titleSmall)
            val docs = project.documents.sortedByDescending { it.at }
            if (docs.isEmpty()) Text("The AI writes down what's worth keeping as you work.", style = MaterialTheme.typography.bodySmall, color = quiet)
            docs.take(5).forEach { Text(it.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall) }
            if (docs.size > 5) Text("${docs.size - 5} more", style = MaterialTheme.typography.bodySmall, color = quiet)
        }
    }
    Panel {
        Column(Modifier.fillMaxWidth().clickable(onClickLabel = "Change the repositories", role = Role.Button) { onTab(2) }.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Repositories", style = MaterialTheme.typography.titleSmall)
            val repos = project.linkedRepos
            if (repos.isEmpty()) Text("Link the code this project is about.", style = MaterialTheme.typography.bodySmall, color = quiet)
            repos.take(5).forEach { Short(Icons.Outlined.Code, it.name) }
            if (repos.size > 5) Text("${repos.size - 5} more", style = MaterialTheme.typography.bodySmall, color = quiet)
        }
    }
    Panel {
        Column(Modifier.fillMaxWidth().clickable(onClickLabel = "Open the files", role = Role.Button) { onTab(1) }.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Files and folders", style = MaterialTheme.typography.titleSmall)
            val names = project.links.map { Icons.Outlined.FolderOpen to it.name } + project.files.map { Icons.Outlined.Description to it.name }
            if (names.isEmpty()) Text("Add what every chat here should be able to read.", style = MaterialTheme.typography.bodySmall, color = quiet)
            names.take(5).forEach { (icon, name) -> Short(icon, name) }
            if (names.size > 5) Text("${names.size - 5} more", style = MaterialTheme.typography.bodySmall, color = quiet)
        }
    }
}

@Composable
private fun Short(icon: ImageVector, name: String) = Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    Icon(icon, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
}

/** The start of the newest answer, without its formatting. */
private fun Conversation.lastWords(): String? = path().lastOrNull { it.role == app.swarm.core.Role.ASSISTANT }?.let { it.text.ifBlank { it.notice.orEmpty() } }
    ?.take(300)?.replace(Regex("[*_`#>|]+"), "")?.replace(Regex("\\s+"), " ")?.trim()?.ifEmpty { null }

@Composable
private fun Section(name: String, count: Int? = null) = Row(Modifier.padding(start = 2.dp, top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    Text(name, style = MaterialTheme.typography.titleSmall)
    if (count != null) Text("$count", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun FilesTab(project: Project, state: SwarmState, swarm: SwarmController, platform: Platform) {
    val scope = rememberCoroutineScope()
    var problem by remember { mutableStateOf<String?>(null) }
    var adding by remember { mutableStateOf(false) }
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    Section("Files")
    Text("Documents, text and code the AI reads in every chat here. They're sent each time, so big ones cost more and leave less room.", style = MaterialTheme.typography.bodyMedium, color = quiet)
    if (project.files.isNotEmpty()) Panel {
        project.files.forEachIndexed { i, file ->
            if (i > 0) Line()
            Row(Modifier.padding(start = 14.dp, end = 4.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Tile(Icons.Outlined.Description, 34.dp)
                Column(Modifier.weight(1f)) {
                    Text(file.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                    Text(if (file.size < 1_000_000) "${(file.size + 999) / 1000} KB" else "%.1f MB".format(file.size / 1e6), style = MaterialTheme.typography.bodySmall, color = quiet)
                }
                IconButton({ swarm.change(project.id) { it.copy(files = it.files.filter { f -> f.id != file.id }) } }) { Icon(Icons.Outlined.Close, "Remove ${file.name}", Modifier.size(18.dp)) }
            }
        }
    }
    problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    FilledTonalButton({
        scope.launch {
            problem = null
            try {
                platform.pickFiles { file ->
                    adding = true
                    val added = swarm.attachTo(swarm.state.value.project(project.id) ?: project, file.name, file.mime, file.bytes)
                    swarm.change(project.id) { it.copy(files = (it.files + added).distinctBy { f -> f.id }) }
                }
            } catch (e: ChatException) {
                problem = e.message
            } finally {
                adding = false
            }
        }
    }, enabled = !adding) { Text(if (adding) "Adding…" else "Add files") }
    FolderLinks(project.links, state, swarm, platform, onAdd = { folder -> swarm.change(project.id) { it.linking(folder) } }) { folder -> swarm.change(project.id) { it.unlinking(folder.id) }; swarm.dropLooseFolders() }
}

/** Changes the project as it is now, which another device may have changed as well. */
internal fun SwarmController.change(id: String, how: (Project) -> Project) {
    val now = state.value.project(id) ?: return
    how(now).takeIf { it != now }?.let { saveProject(it, now) }
}

@Composable
private fun SettingsTab(project: Project, state: SwarmState, swarm: SwarmController, platform: Platform, onChat: () -> Unit, onGone: () -> Unit) {
    var styling by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    var name by typed(project.name) { new -> if (new.isNotBlank()) swarm.change(project.id) { it.copy(name = new.trim()) } }
    var instructions by typed(project.instructions) { new -> swarm.change(project.id) { it.copy(instructions = new) } }
    var goal by typed(project.goal) { new -> swarm.change(project.id) { it.copy(goal = new.trim()) } }
    var group by typed(project.group) { new -> swarm.change(project.id) { it.copy(group = new.trim()) } }
    NameRow(project, name, { name = it }) { styling = !styling }
    if (styling) IconPicker(project) { changed -> swarm.change(project.id) { it.copy(icon = changed.icon, color = changed.color) } }
    GoalField(goal) { goal = it }
    Section("Instructions")
    OutlinedTextField(
        instructions, { instructions = it }, Modifier.fillMaxWidth().heightIn(min = 150.dp, max = 360.dp), shape = RoundedCornerShape(16.dp),
        placeholder = { Text("What the AI should know or do in every chat here") },
    )
    Section("Instruction files")
    Text("The ones from Settings count here too. Change one to give this project its own version, turn one off, or add files only this project needs.", style = MaterialTheme.typography.bodyMedium, color = quiet)
    GuidesSection(project, state, swarm, platform)
    Section("Standing rules")
    Text("Say something once, and it holds in this project from then on. Those in Main count here too.", style = MaterialTheme.typography.bodyMedium, color = quiet)
    RulesSection(project, state, swarm, onSaid = onChat)
    Section("Repositories")
    Repositories(project, swarm)
    Section("Memory")
    Panel { SwitchRow("Use memory in this project", project.memory, if (state.settings.memory) "Chats here know what Swarm remembers about you, and can add to it." else "Memory is off in Settings, so this makes no difference now.") { on -> swarm.change(project.id) { it.copy(memory = on) } } }
    Section("Models")
    Text("A thread can also be given a model of its own, in its chat.", style = MaterialTheme.typography.bodyMedium, color = quiet)
    TeamModels(project, state, swarm)
    Text("The coordinator can also pick from", style = MaterialTheme.typography.bodyMedium, color = quiet)
    ThreadModels(project.id, state, swarm)
    Section("Threads at once")
    ThreadLimit(state, swarm)
    Section("Watches")
    Text("What the coordinator does by itself at set times.", style = MaterialTheme.typography.bodyMedium, color = quiet)
    WatchDefault(project, state, swarm)
    Section("Other projects")
    Panel { SwitchRow("Keep this project to itself", project.apart, "Otherwise the coordinators of your projects can read each other's and send each other messages.") { on -> swarm.change(project.id) { it.copy(apart = on) } } }
    Section("Sidebar")
    GroupPicker(group, state) { group = it }
    Section("Delete")
    Text("Its instructions, documents and files go, on your other devices too. Its chats stay.", style = MaterialTheme.typography.bodyMedium, color = quiet)
    OutlinedButton({ deleting = true }, shape = RoundedCornerShape(14.dp)) { Text("Delete project", color = MaterialTheme.colorScheme.error) }
    if (deleting) AlertDialog(
        onDismissRequest = { deleting = false },
        title = { Text("Delete this project?") },
        text = { Text("Its instructions, documents and files will be gone, on your other devices too. Its chats and threads stay, outside any project. Work its coordinator has going stops.") },
        confirmButton = { TextButton({ deleting = false; swarm.deleteProject(project.id); onGone() }) { Text("Delete", color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton({ deleting = false }) { Text("Cancel") } },
    )
}

/** Text that's saved a moment after the last key, or on the way out. A change from elsewhere shows up, unless they're typing. */
@Composable
private fun typed(saved: String, onSave: (String) -> Unit): MutableState<String> {
    val text = remember { mutableStateOf(saved) }
    // What was here when it last matched what's saved.
    val settled = remember { mutableStateOf(saved) }
    val save by rememberUpdatedState(onSave)
    LaunchedEffect(saved) {
        if (text.value == settled.value) {
            // Saving drops spaces at the ends. Putting that back would eat the one just typed.
            if (saved.trim() != text.value.trim()) text.value = saved
            settled.value = text.value
        }
    }
    LaunchedEffect(text.value) {
        if (text.value != settled.value) {
            delay(500)
            settled.value = text.value
            save(text.value)
        }
    }
    DisposableEffect(Unit) { onDispose { if (text.value != settled.value) save(text.value) } }
    return text
}
