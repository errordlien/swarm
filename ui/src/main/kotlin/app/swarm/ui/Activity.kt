package app.swarm.ui

import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.MoreHoriz
import androidx.compose.material.icons.outlined.PauseCircle
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.key
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.saveable.rememberSaveable
import app.swarm.core.waitingDrafts
import app.swarm.core.waitingChats
import app.swarm.core.standing
import app.swarm.core.places
import app.swarm.core.openQuestion
import app.swarm.core.Conversation
import app.swarm.core.Project
import app.swarm.core.QuietHours
import app.swarm.core.SwarmController
import app.swarm.core.SwarmState
import app.swarm.core.ThreadState
import app.swarm.core.Watch
import app.swarm.core.WatchRun
import app.swarm.core.isThread
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** When something is next, in as few words as will do. */
internal fun soon(at: Long, now: Long = System.currentTimeMillis()): String {
    val zone = ZoneId.systemDefault()
    val then = Instant.ofEpochMilli(at).atZone(zone)
    val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    val time = then.toLocalTime().words()
    return when {
        at <= now -> "due now"
        then.toLocalDate() == today -> time
        then.toLocalDate() == today.plusDays(1) -> "tomorrow, $time"
        then.toLocalDate() < today.plusDays(7) -> DateTimeFormatter.ofPattern("EEEE", Locale.ENGLISH).format(then) + ", $time"
        else -> DateTimeFormatter.ofPattern("d MMM", Locale.ENGLISH).format(then) + ", $time"
    }
}

/** What the AI is doing, wants, and will do, everywhere. */
@Composable
fun ActivityScreen(state: SwarmState, swarm: SwarmController, platform: Platform, onMenu: (() -> Unit)?, tab: Int = 0, onOpen: (String) -> Unit) {
    // Times on screen go stale by themselves.
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { delay(30_000); now = System.currentTimeMillis() } }
    var editing by remember { mutableStateOf<Pair<Project, Watch>?>(null) }
    val busy = state.chats.values.filter { it.busy || (it.isThread && state.onTeam(it) && state.threadState(it) == ThreadState.QUEUED) }.sortedByDescending { it.updatedAt }.groupBy(state::threadState)
    val watches = (state.channels + state.projects).flatMap { p -> p.watching.map { p to it } }
    val next = watches.mapNotNull { (p, w) -> w.next(now, state.settings.quietHours)?.takeIf { !w.running }?.let { Triple(p, w, it) } }.sortedBy { it.third }
    val idle = watches.filter { (_, w) -> !w.running && next.none { it.second.id == w.id } }
    val drafts = state.places.flatMap { p -> p.waitingDrafts().map { p to it } }
    val done = state.chats.values.filter { it.isThread && state.onTeam(it) && state.threadState(it) in setOf(ThreadState.DONE) }.sortedByDescending { it.updatedAt }.take(8)
    var shown by rememberSaveable { mutableStateOf(tab) }
    val side = if (onMenu == null) 28.dp else 16.dp
    Column(Modifier.fillMaxSize()) {
        PageHead("Activity", onMenu)
        Choices(listOf("What's on", "To-do", "Rules"), shown, Modifier.padding(start = side, bottom = 8.dp)) { shown = it }
        if (shown > 0) return@Column Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).widthIn(max = 760.dp).padding(start = side, end = side, top = 6.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            if (shown == 1) TodoSection(null, state, swarm) { project, todo -> onOpen(project.id); swarm.hand(project, todo) }
            else {
                Text("Say something once, and it holds from then on, also for what runs by itself. These apply everywhere.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                val main = state.channels.first()
                RulesSection(main, state, swarm) { onOpen(main.id) }
                state.places.filter { it.id != main.id && it.standing.isNotEmpty() }.forEach { place ->
                    Text("Only in ${place.name}", Modifier.padding(top = 8.dp), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    RulesSection(place, state, swarm, adds = false) {}
                }
            }
        }
        LazyColumn(Modifier.weight(1f).widthIn(max = 760.dp), contentPadding = PaddingValues(start = if (onMenu == null) 28.dp else 16.dp, end = if (onMenu == null) 28.dp else 16.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item(key = "pause") { Pause(state, swarm) }
            val asking = state.waitingChats(now)
            val going = busy[ThreadState.WORKING].orEmpty() + busy[ThreadState.QUEUED].orEmpty()
            part("Needs you", asking) { ChatLine(it, state, state.need(it, now), onOpen) }
            if (drafts.isNotEmpty()) item(key = "drafts") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Ready for you to send", Modifier.padding(start = 2.dp, top = 12.dp), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    drafts.forEach { (project, draft) -> key(draft.id) { DraftCard(project, draft, state, swarm, folded = drafts.size > 1) } }
                }
            }
            part("Working now", going) { ChatLine(it, state, if (state.threadState(it) == ThreadState.QUEUED) "Waiting its turn" else "Started ${ago(it.messages.maxOf { m -> m.createdAt }, now).lowercase()}", onOpen) }
            part("Coming up", next) { (project, watch, at) -> WatchRow(project, watch, state, swarm, soon(at, now), onOpen) { editing = project to watch } }
            part("Not running", idle) { (project, watch) -> WatchRow(project, watch, state, swarm, null, onOpen) { editing = project to watch } }
            part("Finished", done) { ChatLine(it, state, ago(it.updatedAt, now), onOpen) }
            if (asking.isEmpty() && drafts.isEmpty() && going.isEmpty() && watches.isEmpty() && done.isEmpty()) item {
                Column(Modifier.fillMaxWidth().padding(vertical = 40.dp, horizontal = 24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Tile(Icons.Outlined.Bolt, 64.dp)
                    Text("Nothing going on yet", style = MaterialTheme.typography.titleLarge)
                    Text("Ask in a channel for something to be watched, checked every morning or brought up later. What's running, what's next and what needs you shows here.", Modifier.widthIn(max = 420.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
                    Button({ onOpen(state.channels.first().id) }, shape = RoundedCornerShape(14.dp)) { Text("Open the main channel") }
                }
            }
            item { Limits(state, swarm, platform) }
        }
    }
    editing?.let { (project, watch) -> WatchDialog(project, watch, false, state, swarm, platform) { editing = null } }
}

/** Why a chat waits for the person. */
internal fun SwarmState.need(chat: Conversation, now: Long = System.currentTimeMillis()): String = chat.openQuestion()?.text ?: chat.reminder(now).takeIf { chat.reminds(now) } ?: when (threadState(chat)) {
    ThreadState.FAILED -> "It didn't work"
    ThreadState.STOPPED -> "It stopped before it was done"
    else -> "Waiting for your OK"
}

private fun <T> LazyListScope.part(name: String, all: List<T>, row: @Composable (T) -> Unit) {
    if (all.isEmpty()) return
    item(key = name) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(name, Modifier.padding(start = 2.dp, top = 12.dp), style = MaterialTheme.typography.labelLarge, color = if (name == "Needs you") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
            Panel { all.forEachIndexed { i, one -> if (i > 0) Line(); row(one) } }
        }
    }
}

@Composable
private fun ChatLine(chat: Conversation, state: SwarmState, about: String, onOpen: (String) -> Unit) {
    val project = state.project(chat.projectId)
    OpenRow(state.watch(chat)?.title ?: chat.title, listOfNotNull(project?.name, about).joinToString(" · "), { onOpen(chat.id) }, start = { ThreadMark(state.threadState(chat)) })
}

/** One watch, with everything that can be done to it. [at] is when it's next, where that's worth a place of its own. */
@Composable
fun WatchRow(project: Project, watch: Watch, state: SwarmState, swarm: SwarmController, at: String?, onOpen: (String) -> Unit, onEdit: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val last = watch.last
    val here = swarm.watchDevices(state)
    // Where it works is only on the device that runs it.
    val log = state.chats[watch.chatId]
    val how = when (last?.outcome) {
        null -> null
        WatchRun.Outcome.RUNNING -> if (log != null && state.threadState(log) == ThreadState.NEEDS_YOU) "needs you" else "running now"
        WatchRun.Outcome.DONE -> "told you something ${ago(last.at).lowercase()}"
        WatchRun.Outcome.NOTHING -> "nothing new ${ago(last.at).lowercase()}"
        WatchRun.Outcome.FAILED -> "didn't work ${ago(last.at).lowercase()}: ${last.text}"
        WatchRun.Outcome.STOPPED -> "stopped ${ago(last.at).lowercase()}"
    }
    // Without an answer there's no telling a locked assistant from a server that's off.
    val server = state.settings.devices.firstOrNull { it.id == watch.on && it.server }
    val locked = server != null && !watch.paused && state.reached[server.id] == false
    val where = if (locked) "waiting for ${server!!.name}, which isn't answering" else here[watch.on].let { if (it == "This device" || watch.on == state.home?.id) null else "on ${it ?: "a device that isn't linked"}" }
    Row(Modifier.fillMaxWidth().clickable(onClickLabel = "Change it", onClick = onEdit).heightIn(min = 56.dp).padding(start = 14.dp, top = 10.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        if (watch.running) ThreadMark(if (how == "needs you") ThreadState.NEEDS_YOU else ThreadState.WORKING)
        else Icon(if (watch.paused) Icons.Outlined.PauseCircle else Icons.Outlined.Schedule, null, Modifier.size(20.dp), tint = if (watch.paused) colors.onSurfaceVariant else colors.primary)
        Column(Modifier.weight(1f)) {
            Text(watch.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
            Text((if (locked) listOf(where) else listOfNotNull(project.name.takeIf { at != null }, watch.whenWords, if (watch.paused) "paused" else null, watch.pick.model?.words, how, where)).joinToString(" · "), maxLines = if (locked) 4 else 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = if (locked || last?.outcome == WatchRun.Outcome.FAILED) colors.error else colors.onSurfaceVariant)
        }
        if (at != null && !locked) Text(at, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
        Box {
            IconButton({ menu = true }) { Icon(Icons.Outlined.MoreHoriz, "Options for ${watch.title}", Modifier.size(18.dp), tint = colors.onSurfaceVariant) }
            DropdownMenu(menu, { menu = false }) {
                if (!watch.running) DropdownMenuItem({ Text("Run now") }, { menu = false; swarm.runWatch(watch.id) })
                if (log != null) DropdownMenuItem({ Text("See how it went") }, { menu = false; onOpen(log.id) })
                DropdownMenuItem({ Text(if (watch.paused) "Resume" else "Pause") }, { menu = false; swarm.pauseWatch(watch.id, !watch.paused) })
                DropdownMenuItem({ Text("Change") }, { menu = false; onEdit() })
                DropdownMenuItem({ Text("Delete") }, { menu = false; deleting = true })
            }
        }
    }
    if (deleting) AlertDialog(
        onDismissRequest = { deleting = false },
        title = { Text("Delete \"${watch.title}\"?") },
        text = { Text("It won't run any more. What it told you stays.") },
        confirmButton = { TextButton({ deleting = false; swarm.deleteWatch(watch.id) }) { Text("Delete", color = colors.error) } },
        dismissButton = { TextButton({ deleting = false }) { Text("Cancel") } },
    )
}

/** What watches may use, and when they may make a sound. */
@Composable
private fun Limits(state: SwarmState, swarm: SwarmController, platform: Platform) = Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
    val colors = MaterialTheme.colorScheme
    val small = MaterialTheme.typography.bodySmall
    val settings = state.settings
    Text("On this device", Modifier.padding(start = 2.dp, top = 12.dp), style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant)
    Panel {
        SwitchRow("Notifications", settings.notify, "When something answers, finishes, reports or needs your OK while you aren't looking at it", swarm::setNotify)
        platform.waking?.takeIf { settings.notify }?.let { Waked(it, settings.unifiedPush, state.home?.tells == true) }
        Line()
        val quiet = settings.quietHours
        SwitchRow("Quiet hours", quiet != null, if (platform.isDesktop) "No notifications, and what runs through the day waits" else "Notifications make no sound, and what runs through the day waits") { swarm.setQuietHours(if (it) QuietHours() else null) }
        if (quiet != null) Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Hour("From", quiet.from) { swarm.setQuietHours(quiet.copy(from = it)) }
            Hour("to", quiet.to) { swarm.setQuietHours(quiet.copy(to = it)) }
        }
        Line()
        val used = if (settings.watchSpentOn == LocalDate.now().toString()) settings.watchSpent else 0
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Tokens for watches, each day", style = MaterialTheme.typography.titleSmall)
                    Text("${"%,d".format(used)} used today. They stop at the limit and carry on tomorrow.", style = small, color = colors.onSurfaceVariant)
                }
                var picking by remember { mutableStateOf(false) }
                Box {
                    TextButton({ picking = true }) { Text(tokens(settings.watchLimit)) }
                    DropdownMenu(picking, { picking = false }) { listOf(100_000L, 250_000L, 500_000L, 1_000_000L, 2_000_000L, 5_000_000L).forEach { n -> DropdownMenuItem({ Text(tokens(n)) }, { picking = false; swarm.setWatchLimit(n) }) } }
                }
            }
            LinearProgressIndicator({ (used.toFloat() / settings.watchLimit).coerceIn(0f, 1f) }, Modifier.fillMaxWidth())
        }
    }
}

/** How this phone hears of news while Swarm is closed. */
@Composable
private fun Waked(waking: Waking, other: Boolean, able: Boolean) = Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 8.dp)) {
    val status by waking.status.collectAsState()
    val scope = rememberCoroutineScope()
    var trying by remember { mutableStateOf(false) }
    var said by remember { mutableStateOf<String?>(null) }
    Text("While Swarm is closed", style = MaterialTheme.typography.titleSmall)
    Text(status, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    said?.let { Text(it, Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodySmall) }
    if (able) FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        TextButton({ trying = true; said = null; scope.launch { try { said = waking.attempt() ?: "Your server sent one. It should be here in a few seconds." } finally { trying = false } } }, enabled = !trying) { Text(if (trying) "Trying" else "Try it") }
        if (other && waking.canGoogle) TextButton(waking::useGoogle) { Text("Use Google") }
        TextButton(waking::pickOther) { Text(if (other) "Pick another app" else "Use another app") }
    }
}

/** The one switch for all that goes on without the person. */
@Composable
private fun Pause(state: SwarmState, swarm: SwarmController) = Panel {
    SwitchRow("Pause all background work", state.settings.resting, if (state.home != null) "Watches, tasks, threads and reading for memory wait, on your server too. What you ask yourself still gets answered." else "Watches, threads and reading for memory wait on this device. What you ask yourself still gets answered.", swarm::setResting)
}

internal fun tokens(n: Long) = if (n >= 1_000_000) "${n / 1_000_000} million" else "${"%,d".format(n)}"

@Composable
private fun Hour(name: String, now: Int, onPick: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Text(name, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Box {
        TextButton({ open = true }) { Text(LocalTime.of(now, 0).words()) }
        DropdownMenu(open, { open = false }, Modifier.heightIn(max = 320.dp)) { (0..23).forEach { h -> DropdownMenuItem({ Text(LocalTime.of(h, 0).words()) }, { open = false; onPick(h) }) } }
    }
}
