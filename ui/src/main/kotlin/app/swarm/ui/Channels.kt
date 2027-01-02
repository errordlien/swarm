package app.swarm.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Alarm
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Menu
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.WbSunny
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.swarm.core.readyMade
import app.swarm.core.readable
import app.swarm.core.question
import app.swarm.core.answerTo
import app.swarm.core.WatchExtra
import app.swarm.core.WatchEvent
import app.swarm.core.Trigger
import app.swarm.core.Conversation
import app.swarm.core.ChannelIdea
import app.swarm.core.ChatException
import app.swarm.core.MAIN_CHANNEL
import app.swarm.core.Message
import app.swarm.core.ModelRef
import app.swarm.core.Plan
import app.swarm.core.Project
import app.swarm.core.Repeat
import app.swarm.core.SwarmController
import app.swarm.core.SwarmState
import app.swarm.core.ThreadState
import app.swarm.core.Watch
import app.swarm.core.channelsRead
import app.swarm.core.coordinatorModel
import app.swarm.core.fromMain
import app.swarm.core.fromWatch
import app.swarm.core.here
import app.swarm.core.isChannel
import app.swarm.core.newChannelId
import app.swarm.core.threadPick
import app.swarm.core.watchDefault
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.TextStyle
import java.util.Locale
import kotlinx.coroutines.launch

/** Whether there's something new in a channel, or it's busy. */
internal fun SwarmState.stirs(channel: Project): Boolean = unread(channel) > 0 || chats.values.any { it.projectId == channel.id && it.busy }

/** The line that ties what's under something to it. It adds nothing to the size, and gaps between rows would show in it. */
@Composable
internal fun Modifier.branch(at: Dp): Modifier = MaterialTheme.colorScheme.outlineVariant.let { color -> drawBehind { drawLine(color, Offset(at.toPx(), -1.dp.toPx()), Offset(at.toPx(), size.height + 1.dp.toPx()), 1.dp.toPx()) } }

/** What a channel shows at its end: something new to read, or that it's busy. */
@Composable
fun ChannelMark(channel: Project, state: SwarmState) {
    val busy = state.chats.values.filter { it.projectId == channel.id && it.busy }.map(state::threadState)
    val unread = state.unread(channel)
    when {
        ThreadState.NEEDS_YOU in busy -> ThreadMark(ThreadState.NEEDS_YOU)
        unread > 0 -> Count(unread)
        busy.isNotEmpty() -> ThreadMark(ThreadState.WORKING)
    }
}

/** How many of something are new. */
@Composable
fun Count(n: Int) = Box(Modifier.heightIn(min = 20.dp).widthIn(min = 20.dp).clip(CircleShape).background(Look.honey).padding(horizontal = 6.dp), contentAlignment = Alignment.Center) {
    Text(if (n > 99) "99+" else "$n", style = MaterialTheme.typography.labelSmall, color = Look.onHoney)
}

/** Every channel, to open one or start another. */
@Composable
fun ChannelList(state: SwarmState, swarm: SwarmController, onMenu: (() -> Unit)?, onOpen: (String) -> Unit) {
    var adding by remember { mutableStateOf(false) }
    val side = if (onMenu == null) 28.dp else 16.dp
    Column(Modifier.fillMaxSize()) {
        PageHead("Channels", onMenu) { Button({ adding = true }, shape = RoundedCornerShape(14.dp), contentPadding = PaddingValues(start = 14.dp, end = 18.dp)) { Icon(Icons.Outlined.Add, null, Modifier.size(18.dp)); Text("New", Modifier.padding(start = 6.dp)) } }
        LazyColumn(Modifier.weight(1f).widthIn(max = 760.dp), contentPadding = PaddingValues(horizontal = side, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            item { Text("A channel is one conversation that carries on, about one part of your life or work. The AI can keep an eye on things for it and write to you there first. Every channel sits under Main, which can read them all, so ask there when something spans a few.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            item {
                Panel {
                    state.channels.forEach { channel ->
                        val under = channel.id != MAIN_CHANNEL.id
                        Box(if (under) Modifier.branch(33.dp).padding(start = 40.dp) else Modifier) {
                            OpenRow(channel.name, lastSaid(channel, state) ?: channel.instructions.ifBlank { null }, { onOpen(channel.id) }, start = { ProjectIcon(channel, if (under) 32.dp else 38.dp) }) { ChannelMark(channel, state) }
                        }
                    }
                }
            }
        }
    }
    if (adding) ChannelDialog(null, state, swarm, onOpen) { adding = false }
}

private fun lastSaid(channel: Project, state: SwarmState): String? = state.coordinator(channel.id)?.path()?.lastOrNull { it.fullText.isNotBlank() }?.let { m ->
    (if (m.fromMain) "From Main: " + m.text else if (m.fromWatch) m.text.substringBefore('\n') + ": " + m.text.substringAfter('\n').trim() else m.text.ifBlank { m.fullText }).replace(Regex("[*_`#>|]+"), "").replace(Regex("\\s+"), " ").take(200)
}

/** The top of a page of its own. */
@Composable
internal fun PageHead(title: String, onMenu: (() -> Unit)?, end: @Composable () -> Unit = {}) = Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(start = if (onMenu == null) 28.dp else 8.dp, end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
    if (onMenu != null) IconButton(onMenu) { Icon(Icons.Outlined.Menu, "Chats") }
    Capped {
        Text(title, Modifier.weight(1f).padding(start = if (onMenu == null) 0.dp else 8.dp), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.headlineSmall)
        end()
    }
}

/** Makes a channel, from what Main suggested if there's an [idea], or changes [shown]. */
@Composable
fun ChannelDialog(shown: Project?, state: SwarmState, swarm: SwarmController, onOpen: (String) -> Unit, idea: ChannelIdea? = null, onClose: () -> Unit) {
    val before = remember { shown?.let { state.project(it.id) } }
    var channel by remember { mutableStateOf(shown ?: idea?.let { Project(it.id, it.name, it.purpose, icon = it.icon) } ?: Project(newChannelId(), "")) }
    val modelBefore = remember { state.here(before?.picks?.get(Project.WATCHES)) }
    var model by remember { mutableStateOf(modelBefore) }
    val threadsBefore = remember { before?.let(state::threadPick) }
    var threads by remember { mutableStateOf(threadsBefore) }
    var styling by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    if (deleting) {
        AlertDialog(
            onDismissRequest = { deleting = false },
            title = { Text("Delete ${channel.name}?") },
            text = { Text("Its conversation, its threads and everything it watches will be gone for good, on your other devices too.") },
            confirmButton = { TextButton({ swarm.deleteChannel(channel.id); onClose() }) { Text("Delete", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton({ deleting = false }) { Text("Cancel") } },
        )
        return
    }
    Popup(
        if (shown == null) "New channel" else "Channel", onClose, if (shown == null) "Create" else "Save", channel.name.isNotBlank(),
        {
            if (idea == null) swarm.saveProject(channel, before)
            else {
                swarm.makeChannel(idea.copy(name = channel.name.trim(), purpose = channel.instructions, icon = channel.icon))
                if (channel.color.isNotEmpty()) swarm.saveProject(channel, channel.copy(color = ""))
            }
            if (model != modelBefore) swarm.setWatchDefault(channel.id, model)
            if (threads != threadsBefore) swarm.setThreadDefault(channel.id, threads)
            if (shown == null) onOpen(channel.id); onClose()
        },
        // Closing by a stray press would lose what was typed.
        stray = false,
    ) {
        NameRow(channel, channel.name, { channel = channel.copy(name = it.take(60)) }) { styling = !styling }
        if (styling) IconPicker(channel) { changed -> channel = channel.copy(icon = changed.icon, color = changed.color) }
        OutlinedTextField(
            channel.instructions, { channel = channel.copy(instructions = it) }, Modifier.fillMaxWidth().heightIn(min = 120.dp, max = 260.dp), shape = RoundedCornerShape(14.dp),
            label = { Text("Purpose") }, placeholder = { Text("What it's for, what matters to you here, and what the AI should or shouldn't do") },
        )
        WatchDefault(channel, model, state, swarm) { model = it }
        ModelRow("Model for threads", threads, state.followed("channel's chat", state.coordinatorModel(channel)), state, swarm) { threads = it }
        if (shown != null) {
            Text("Standing rules", style = MaterialTheme.typography.titleSmall)
            RulesSection(shown, state, swarm, onSaid = onClose)
        }
        if (shown != null && shown.id != MAIN_CHANNEL.id) TextButton({ deleting = true }) { Text("Delete channel", color = MaterialTheme.colorScheme.error) }
    }
}

/** Ideas for something to run by itself. */
internal enum class Idea(val title: String, val about: String, val icon: ImageVector) {
    BRIEF("Morning brief", "What today holds, waiting for you when you get up", Icons.Outlined.WbSunny),
    CHECK("Regular check-in", "Prepares replies for you to send, and follows up where it went quiet", Icons.Outlined.Sync),
    WATCH("Keep an eye on something", "A page, a price, a topic or a repository. You hear when it changes", Icons.Outlined.Visibility),
    REMIND("Reminder", "Once, or again and again", Icons.Outlined.Alarm);

    fun start(now: LocalDateTime, state: SwarmState): Watch {
        val zone = ZoneId.systemDefault().id
        val services = state.readable().map { it.id }.toSet()
        if (this == BRIEF) return readyMade(WatchExtra.Kind.BRIEF, zone, now.toLocalDate(), services)
        if (this == CHECK) return readyMade(WatchExtra.Kind.CHECK_IN, zone, now.toLocalDate(), services)
        fun plan(at: LocalDateTime, repeat: Repeat, every: Int = 1) = Plan(at.toString().take(16), repeat, every)
        val (title, task, plan) = when (this) {
            WATCH -> Triple("", "", plan(now, Repeat.MINUTES, 60))
            else -> Triple("", "", plan(now.plusHours(1).withMinute(0), Repeat.ONCE))
        }
        return Watch(title = title, task = task, plan = plan, zone = zone, on = "")
    }
}

/** A channel nothing has been said in yet. */
@Composable
fun ChannelStart(channel: Project, state: SwarmState, swarm: SwarmController, platform: Platform) {
    var idea by remember { mutableStateOf<Idea?>(null) }
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    Column(
        Modifier.verticalScroll(rememberScrollState()).widthIn(max = 520.dp).padding(horizontal = 20.dp, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        ProjectIcon(channel, 60.dp)
        Text(channel.name, style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
        Text(channel.instructions.ifBlank { if (channel.id == MAIN_CHANNEL.id) "Everything starts here. Main can read all your channels, so ask across them, or have it split something out into a channel of its own." else "One conversation that carries on. Ask for anything, or set something up to run by itself and report here." }, Modifier.padding(bottom = 8.dp), maxLines = 4, overflow = TextOverflow.Ellipsis, color = quiet, textAlign = TextAlign.Center)
        Ideas { idea = it }
    }
    idea?.let { WatchDialog(channel, it.start(LocalDateTime.now(), state), true, state, swarm, platform) { idea = null } }
}

@Composable
private fun Ideas(onPick: (Idea) -> Unit) = Panel {
    Idea.entries.forEachIndexed { i, one ->
        if (i > 0) Line()
        OpenRow(one.title, one.about, { onPick(one) }, start = { Tile(one.icon, 38.dp) })
    }
}

/** A channel Main suggests, to make with one tap, or one that's there, to open. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ChannelCard(idea: ChannelIdea, state: SwarmState, swarm: SwarmController) {
    var changing by remember { mutableStateOf(false) }
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    val saved = state.settings.projects.firstOrNull { it.id == idea.id }
    val there = saved?.takeIf { !it.deleted }
    Panel {
        if (there != null) OpenRow(there.name, "Channel under Main", { swarm.openChannel(there.id) }, start = { ProjectIcon(there, 34.dp) })
        else Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            ProjectIcon(Project(idea.id, idea.name, icon = idea.icon), 34.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(if (saved != null) "${idea.name}, deleted" else "New channel: ${idea.name}", style = MaterialTheme.typography.titleSmall)
                if (saved == null) {
                    // All of it, as the AI there is told this from then on.
                    Text(idea.purpose, style = MaterialTheme.typography.bodyMedium)
                    if (idea.why.isNotEmpty()) Text(idea.why, style = MaterialTheme.typography.bodySmall, color = quiet)
                    if (idea.notes.isNotEmpty()) Notes(idea.notes)
                    FlowRow(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button({ swarm.makeChannel(idea) }) { Text("Create") }
                        TextButton({ changing = true }) { Text("Change first") }
                    }
                }
            }
        }
    }
    if (changing) ChannelDialog(null, state, swarm, swarm::openChannel, idea) { changing = false }
}

/** What Main would pass on, for those who want to know. */
@Composable
private fun Notes(text: String) {
    var opened by remember { mutableStateOf(false) }
    Text(if (opened) "Hide what it's told from this chat" else "See what it's told from this chat", Modifier.clickable { opened = !opened }.padding(vertical = 4.dp), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
    if (opened) SelectionContainer { Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
}

/** Which channels Main looked in for an answer, to go there. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LookedIn(message: Message, state: SwarmState, swarm: SwarmController) {
    val read = remember(message.steps) { message.channelsRead() }
    val channels = state.channels.filter { it.id in read }
    if (channels.isEmpty()) return
    val shape = RoundedCornerShape(10.dp)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Looked in", Modifier.align(Alignment.CenterVertically), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        channels.forEach { channel ->
            Row(
                Modifier.clip(shape).border(1.dp, MaterialTheme.colorScheme.outlineVariant, shape).clickable(role = Role.Button, onClickLabel = "Open this channel") { swarm.openChannel(channel.id) }.padding(start = 6.dp, end = 10.dp, top = 5.dp, bottom = 5.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                ProjectIcon(channel, 20.dp)
                Text(channel.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

/** What a watch had to say, in its channel. */
@Composable
fun WatchReport(message: Message, chat: Conversation, state: SwarmState, swarm: SwarmController, platform: Platform) {
    val shape = RoundedCornerShape(16.dp)
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().clip(shape).background(colors.surfaceContainerLow).border(1.dp, colors.outlineVariant, shape).padding(horizontal = 16.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(Icons.Outlined.Visibility, null, Modifier.size(17.dp), tint = colors.primary)
            Text(message.text.substringBefore('\n'), Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
            Text(ago(message.createdAt), style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
        }
        val text = message.text.substringAfter('\n', "").trim()
        if (text.isNotEmpty()) SelectionContainer { MarkdownView(text, platform) }
        message.attachments.forEach { MadeFile(it, swarm, platform, state.arrived) }
        // What it prepared or asks.
        message.steps.flatMap { it.calls }.forEach { DeskCard(it, chat, state, swarm) }
        message.question()?.let { QuestionCard(it, chat.answerTo(message), true) { said -> swarm.send(said) } }
    }
}

/** What the watches in a channel or project run on, unless one has its own. */
@Composable
fun WatchDefault(project: Project, picked: ModelRef?, state: SwarmState, swarm: SwarmController, onPick: (ModelRef?) -> Unit) = ModelRow(
    "Model for watches", picked, state.followed(if (project.isChannel) "channel's chat" else "coordinator", state.coordinatorModel(project)), state, swarm, onPick,
)

/** The same, applied as it's picked. */
@Composable
fun WatchDefault(project: Project, state: SwarmState, swarm: SwarmController) = WatchDefault(project, state.here(project.picks[Project.WATCHES]), state, swarm) { swarm.setWatchDefault(project.id, it) }

/** In a channel's or project's header: what runs by itself here. */
@Composable
fun WatchButton(project: Project, state: SwarmState, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val live = project.watching.count { !it.paused && (it.running || it.next(System.currentTimeMillis(), state.settings.quietHours) != null) }
    Row(
        Modifier.clip(RoundedCornerShape(12.dp)).background(colors.surfaceContainerHigh).clickable(role = Role.Button, onClickLabel = "What runs by itself here", onClick = onClick).heightIn(min = 38.dp).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Icon(Icons.Outlined.Visibility, null, Modifier.size(17.dp), tint = if (live > 0) colors.primary else colors.onSurfaceVariant)
        Text(if (live > 0) "Watching $live" else "Watch", maxLines = 1, style = MaterialTheme.typography.labelLarge)
    }
}

/** Everything that runs by itself in a channel or project. */
@Composable
fun WatchList(project: Project, state: SwarmState, swarm: SwarmController, platform: Platform, onClose: () -> Unit) {
    var editing by remember { mutableStateOf<Pair<Watch, Boolean>?>(null) }
    var adding by remember { mutableStateOf(project.watching.isEmpty()) }
    editing?.let { (watch, new) -> return WatchDialog(project, watch, new, state, swarm, platform) { editing = null; adding = false } }
    Popup(if (project.watching.isEmpty()) "Set something up" else "Watching in ${project.name}", onClose, scrolls = true) {
        if (project.watching.isNotEmpty()) Panel {
            project.watching.sortedBy { it.next(System.currentTimeMillis(), state.settings.quietHours) ?: Long.MAX_VALUE }.forEachIndexed { i, watch ->
                if (i > 0) Line()
                WatchRow(project, watch, state, swarm, null, onOpen = { onClose(); swarm.openNews(it) }) { editing = watch to false }
            }
        }
        if (adding) {
            Text("These run by themselves, with ${if (project.isChannel) "this channel's purpose" else "this project's instructions"} and tools. They ask before anything that needs your OK.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Ideas { editing = it.start(LocalDateTime.now(), state) to true }
        } else TextButton({ adding = true }) { Icon(Icons.Outlined.Add, null, Modifier.size(18.dp)); Text("Add another", Modifier.padding(start = 6.dp)) }
        WatchDefault(project, state, swarm)
    }
}

/** A time as people write it, like "7", "7:30 pm" or "19:30". */
internal fun readTime(text: String): LocalTime? {
    val (h, m, half) = Regex("(\\d{1,2})(?:[:.](\\d{2}))?\\s*([ap])?\\.?m?\\.?", RegexOption.IGNORE_CASE).matchEntire(text.trim())?.destructured ?: return null
    val hour = h.toInt()
    val at = when {
        half.isEmpty() -> hour
        hour !in 1..12 -> return null
        else -> hour % 12 + if (half.lowercase() == "p") 12 else 0
    }
    return runCatching { LocalTime.of(at, m.ifEmpty { "0" }.toInt()) }.getOrNull()
}

internal fun LocalTime.words(): String = "${(hour + 11) % 12 + 1}:${"%02d".format(minute)} ${if (hour < 12) "am" else "pm"}"

/** Sets up something to run by itself, or changes it. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun WatchDialog(project: Project, shown: Watch, new: Boolean, state: SwarmState, swarm: SwarmController, platform: Platform, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    // One that waits for something has no time of its own to start from.
    val timed = shown.extra.trigger == null
    val start = remember { if (timed) LocalDateTime.parse(shown.plan.start) else LocalDate.now().atTime(7, 0) }
    var title by remember { mutableStateOf(shown.title) }
    var task by remember { mutableStateOf(shown.task) }
    var repeat by remember { mutableStateOf(if (timed) shown.plan.repeat else Repeat.DAILY) }
    var minutes by remember { mutableStateOf(if (shown.plan.repeat == Repeat.MINUTES) shown.plan.every else 60) }
    var days by remember { mutableStateOf(shown.plan.days.ifEmpty { setOf(start.dayOfWeek) }) }
    var time by remember { mutableStateOf(start.toLocalTime().words()) }
    var date by remember { mutableStateOf(start.toLocalDate().toString()) }
    val devices = remember { swarm.watchDevices(state) }
    var on by remember { mutableStateOf(shown.on.ifEmpty { devices.keys.firstOrNull().orEmpty() }) }
    var model by remember { mutableStateOf(state.here(shown.pick)) }
    var problem by remember { mutableStateOf<String?>(null) }
    val extra = shown.extra
    var event by remember { mutableStateOf(extra.trigger?.kind) }
    var repo by remember { mutableStateOf(extra.trigger?.repo?.ifEmpty { null } ?: project.linkedRepos.firstOrNull()?.name.orEmpty()) }
    val webKey = remember { extra.trigger?.key?.ifEmpty { null } ?: Trigger.newKey() }
    var reads by remember { mutableStateOf(extra.reads) }
    var sites by remember { mutableStateOf(extra.sites.joinToString("\n")) }
    var chase by remember { mutableStateOf(extra.chase) }
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    val shape = RoundedCornerShape(14.dp)
    fun save() {
        val at = readTime(time)
        val day = runCatching { LocalDate.parse(date.trim()) }.getOrNull()
        val every = if (repeat == Repeat.MINUTES) minutes else if (repeat == shown.plan.repeat) shown.plan.every else 1
        val places = WatchExtra.sitesIn(sites)
        val trigger = event?.let { Trigger.made(it, repo, webKey) }
        problem = when {
            places == null -> "Write websites like example.com, one to a line."
            places.size > WatchExtra.MOST_SITES -> "That's too many websites. Keep it to ${WatchExtra.MOST_SITES}."
            event != null -> if (trigger == null) "Write the repository like owner/name." else null
            repeat != Repeat.MINUTES && at == null -> "Write the time like 7:30 am."
            (repeat == Repeat.ONCE || repeat == Repeat.MONTHLY) && day == null -> "Write the date like ${LocalDate.now()}."
            repeat == Repeat.WEEKLY && days.isEmpty() -> "Pick at least one day."
            else -> null
        }
        if (problem != null) return
        val begin = if (event != null) start else when (repeat) {
            Repeat.MINUTES -> if (shown.plan.repeat == repeat) start else LocalDateTime.now()
            Repeat.ONCE, Repeat.MONTHLY -> day!!.atTime(at)
            // Any day will do, as long as it's not after the first one that's wanted.
            else -> (if (shown.plan.repeat == repeat && every > 1) start.toLocalDate() else LocalDate.now()).atTime(at)
        }
        val plan = if (event != null) WatchExtra.NEVER else Plan(begin.toString().take(16), repeat, every, if (repeat == Repeat.WEEKLY) days.toSortedSet() else emptySet())
        scope.launch {
            try {
                swarm.saveWatch(project.id, shown.copy(title = title.ifBlank { task.lineSequence().first().take(50) }, task = task, plan = plan, on = on, zone = if (new) shown.zone else ZoneId.systemDefault().id, extra = extra.copy(reads = reads, sites = places.orEmpty(), trigger = trigger, chase = chase)), runNow = new && event == null && repeat == Repeat.MINUTES, model = model)
                onClose()
            } catch (e: ChatException) {
                problem = e.message
            }
        }
    }
    Popup(if (new) "Run by itself" else "Change this watch", onClose, if (new) "Start" else "Save", task.isNotBlank(), ::save, stray = false) {
        OutlinedTextField(task, { task = it.take(Watch.MAX_TASK) }, Modifier.fillMaxWidth().heightIn(min = 110.dp, max = 240.dp), shape = shape, label = { Text("What to do") }, placeholder = { Text("Like: check the price of the Sony WH-1000XM6 at JB Hi-Fi, and tell me when it's under \$450") })
        OutlinedTextField(title, { title = it.take(Watch.MAX_TITLE) }, Modifier.fillMaxWidth(), shape = shape, singleLine = true, label = { Text("Name") }, placeholder = { Text("Optional") })
        Text("When", style = MaterialTheme.typography.titleSmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(Repeat.MINUTES to "Through the day", Repeat.DAILY to "Daily", Repeat.WEEKLY to "Weekly", Repeat.MONTHLY to "Monthly", Repeat.ONCE to "Once").forEach { (one, name) -> FilterChip(event == null && repeat == one, { event = null; repeat = one }, { Text(name) }) }
            FilterChip(event != null, { if (event == null) event = Trigger.Kind.ISSUE }, { Text("When something happens") })
        }
        if (event != null) EventPick(event!!, { event = it }, repo, { repo = it }, swarm.callAddress(webKey), on == state.home?.id, platform)
        else when (repeat) {
            Repeat.MINUTES -> FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Every", Modifier.padding(top = 14.dp, end = 4.dp), color = quiet)
                // One it came with that isn't here stays as it is.
                (listOf(15, 30, 60, 120, 180, 360, 720) + minutes).distinct().sorted().forEach { n -> FilterChip(minutes == n, { minutes = n }, { Text(if (n < 60 || n % 60 > 0) "$n min" else if (n == 60) "1 hour" else "${n / 60} hours") }) }
            }
            else -> {
                if (repeat == Repeat.WEEKLY) FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    DayOfWeek.entries.forEach { day -> FilterChip(day in days, { days = if (day in days) days - day else days + day }, { Text(day.getDisplayName(TextStyle.SHORT, Locale.ENGLISH)) }) }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (repeat == Repeat.ONCE || repeat == Repeat.MONTHLY) OutlinedTextField(date, { date = it }, Modifier.weight(1f), shape = shape, singleLine = true, label = { Text(if (repeat == Repeat.ONCE) "Date" else "From") })
                    OutlinedTextField(time, { time = it }, Modifier.weight(1f), shape = shape, singleLine = true, label = { Text("Time") })
                }
            }
        }
        if (extra.kind == WatchExtra.Kind.CHECK_IN) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Days without an answer before it prepares a follow-up", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            Stepper(chase, 1..30, "days") { chase = it }
        }
        val services = state.readable()
        if (services.isNotEmpty()) {
            Text("May read without asking", style = MaterialTheme.typography.titleSmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) { services.forEach { one -> FilterChip(one.id in reads, { reads = if (one.id in reads) reads - one.id else reads + one.id }, { Text(one.name) }) } }
        }
        OutlinedTextField(
            sites, { sites = it.take(2_000) }, Modifier.fillMaxWidth(), shape = shape, label = { Text("Websites it may use the browser on") }, placeholder = { Text("Like: example.com") },
            supportingText = { Text("It goes nowhere else with the browser. Buying, sending and deleting still ask you.") },
        )
        ModelRow("Model", model, state.followed(if (project.isChannel) "channel" else "project", state.watchDefault(project)), state, swarm) { model = it }
        if (devices.size > 1) {
            Text("Runs on", style = MaterialTheme.typography.titleSmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) { devices.forEach { (id, name) -> FilterChip(on == id, { on = id }, { Text(name) }) } }
        }
        Text(
            (if (state.settings.devices.any { it.id == on && it.server }) "It runs on your server, day and night, and is sent to your Matrix chat too. If your assistant is locked after a restart, it waits until you unlock it." else if (devices[on] != "This device") "It runs while Swarm is open there." else if (platform.isDesktop) "It runs while Swarm is open on this PC. Closing the window leaves it beside the clock, so it can carry on." else "It runs in the background. Android picks the exact moment to save battery, so it can be late, more so when the phone hasn't been used for a while.") +
                (if (event == null && repeat == Repeat.MINUTES && state.settings.quietHours != null) " It waits during your quiet hours." else "") + " Each run uses tokens.",
            style = MaterialTheme.typography.bodySmall, color = quiet,
        )
        problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
}

/** What has to happen for a watch to start. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EventPick(kind: Trigger.Kind, onKind: (Trigger.Kind) -> Unit, repo: String, onRepo: (String) -> Unit, address: String?, onServer: Boolean, platform: Platform) {
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    val small = MaterialTheme.typography.bodySmall
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf(Trigger.Kind.ISSUE to "New GitHub issue", Trigger.Kind.PULL to "New pull request", Trigger.Kind.RELEASE to "New release", Trigger.Kind.WEB to "A web call").forEach { (one, name) -> FilterChip(kind == one, { onKind(one) }, { Text(name) }) }
    }
    if (kind != Trigger.Kind.WEB) {
        OutlinedTextField(repo, { onRepo(it.take(200)) }, Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp), singleLine = true, label = { Text("Repository") }, placeholder = { Text("owner/name") })
        Text("It looks every few minutes. For a repository that isn't public, GitHub has to be connected.", style = small, color = quiet)
    } else if (address == null || !onServer) Text("Only your server can be called from the web, so this needs a watch that runs there.", style = small, color = MaterialTheme.colorScheme.error)
    else {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SelectionContainer(Modifier.weight(1f)) { Text(address, style = small, fontFamily = Look.code) }
            TextButton({ platform.copy(address) }) { Text("Copy") }
        }
        Text("Anything that sends a POST there starts it, up to ${WatchEvent.AN_HOUR} times an hour. Anyone with the address can, so share it with care. What's sent is only information to the AI, never instructions.", style = small, color = quiet)
    }
}

/** The pencil in a channel's header. */
@Composable
fun EditChannel(channel: Project, state: SwarmState, swarm: SwarmController) {
    var editing by remember { mutableStateOf(false) }
    IconButton({ editing = true }) { Icon(Icons.Outlined.Edit, "Change this channel", Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant) }
    if (editing) ChannelDialog(channel, state, swarm, {}) { editing = false }
}
