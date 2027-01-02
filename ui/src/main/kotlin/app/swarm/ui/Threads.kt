package app.swarm.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.PanTool
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.swarm.core.Conversation
import app.swarm.core.Project
import app.swarm.core.coordinatorModel
import app.swarm.core.here
import app.swarm.core.threadPick
import app.swarm.core.Stage
import app.swarm.core.SwarmController
import app.swarm.core.SwarmState
import app.swarm.core.ThreadState
import app.swarm.core.nameOf
import app.swarm.core.stage
import app.swarm.core.usable
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

internal val ThreadState.words: String
    get() = when (this) {
        ThreadState.QUEUED -> "Waiting its turn"
        ThreadState.WORKING -> "Working"
        ThreadState.NEEDS_YOU -> "Needs you"
        ThreadState.DONE -> "Done"
        ThreadState.FAILED -> "Didn't work"
        ThreadState.STOPPED -> "Stopped"
    }

internal val Stage.words: String
    get() = when (this) {
        Stage.ACTIVE -> "Active"
        Stage.IDLE -> "Idle"
        Stage.ARCHIVE -> "Archive"
    }

/** Threads by where they are in their life, newest first. Those that need the person come before the rest. */
internal fun SwarmState.staged(threads: Collection<Conversation>): Map<Stage, List<Conversation>> {
    val now = System.currentTimeMillis()
    return threads.sortedWith(compareBy({ threadState(it) != ThreadState.NEEDS_YOU }, { -it.updatedAt })).groupBy { stage(it, now) }
}

@Composable
fun ThreadMark(state: ThreadState) {
    val size = Modifier.size(18.dp)
    val colors = MaterialTheme.colorScheme
    when (state) {
        ThreadState.WORKING -> Box(size, contentAlignment = Alignment.Center) { CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp) }
        ThreadState.NEEDS_YOU -> Icon(Icons.Outlined.PanTool, state.words, size, tint = colors.error)
        ThreadState.QUEUED -> Icon(Icons.Outlined.Schedule, state.words, size, tint = colors.onSurfaceVariant)
        ThreadState.DONE -> Icon(Icons.Outlined.Check, state.words, size, tint = colors.onSurfaceVariant)
        ThreadState.FAILED -> Icon(Icons.Outlined.ErrorOutline, state.words, size, tint = colors.error)
        ThreadState.STOPPED -> Icon(Icons.Outlined.Close, state.words, size, tint = colors.onSurfaceVariant)
    }
}

/** A thread the coordinator started, to tap where it did. */
@Composable
fun ThreadCard(thread: Conversation, state: SwarmState, onClick: () -> Unit) {
    val shape = RoundedCornerShape(14.dp)
    val now = state.threadState(thread)
    Row(
        Modifier.fillMaxWidth().clip(shape).background(MaterialTheme.colorScheme.surfaceContainerLow)
            .border(1.dp, if (now == ThreadState.NEEDS_YOU) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.outlineVariant, shape)
            .clickable(onClickLabel = "Open this thread", onClick = onClick).padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        ThreadMark(now)
        Text(thread.title, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
        Text(now.words, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** A message from the coordinator or a thread. It never looks like the person's own. */
@Composable
fun TeamMessage(label: String, text: String, versions: @Composable () -> Unit = {}) {
    var opened by remember { mutableStateOf(false) }
    val long = text.length > 400 || text.count { it == '\n' } > 5
    val shape = RoundedCornerShape(14.dp)
    Column(
        Modifier.fillMaxWidth().padding(top = 4.dp).clip(shape).border(1.dp, MaterialTheme.colorScheme.outlineVariant, shape).padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(Icons.Outlined.Hub, null, Modifier.size(15.dp), tint = MaterialTheme.colorScheme.primary)
            Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        SelectionContainer {
            Text(text, maxLines = if (long && !opened) 5 else Int.MAX_VALUE, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (long) TextButton({ opened = !opened }) { Text(if (opened) "Show less" else "Show all") }
        Row(verticalAlignment = Alignment.CenterVertically) { versions() }
    }
}

/** Above the message box in a coordinator's chat: how its threads are going, and what's held up. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TeamStrip(chat: Conversation, state: SwarmState, swarm: SwarmController) {
    val projectId = chat.projectId ?: return
    val threads = state.threads(projectId)
    val states = threads.groupingBy(state::threadState).eachCount()
    val waiting = if (state.waitsForPerson(chat)) state.mailFor(chat.id).size else 0
    val going = listOf(ThreadState.NEEDS_YOU, ThreadState.WORKING, ThreadState.QUEUED).filter { it in states }
    if (going.isEmpty() && waiting == 0) return
    FlowRow(Modifier.padding(start = 10.dp), horizontalArrangement = Arrangement.spacedBy(4.dp), itemVerticalAlignment = Alignment.CenterVertically) {
        if (going.isNotEmpty()) {
            Text("Threads: " + going.joinToString { "${states[it]} ${it.words.lowercase()}" }, style = MaterialTheme.typography.bodySmall, color = if (ThreadState.NEEDS_YOU in states) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
            // The first one that's asking, as that's the one to deal with.
            threads.lastOrNull { state.threadState(it) == ThreadState.NEEDS_YOU }?.let { asking -> TextButton({ swarm.open(asking.id) }) { Text("Open it") } }
            TextButton({ swarm.stopTeam(projectId) }) { Text("Stop all") }
        }
        if (waiting > 0) {
            Text(if (waiting == 1) "A thread has news" else "$waiting updates from threads", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            TextButton({ swarm.carryOn(chat.id) }) { Text("Carry on") }
        }
    }
}

/** What an empty coordinator chat says. */
@Composable
fun MeetCoordinator() {
    Column(Modifier.widthIn(max = 460.dp).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SwarmMark(60.dp)
        Text("What should get done?", style = MaterialTheme.typography.headlineSmall)
        Text(
            "The coordinator can split work into threads that run side by side, and tells you how they went. Open any thread to watch it or join in.\n\n" +
                "It needs a model that's good with tools. Large ones do well. Small ones on your own PC often lose track, so give those a normal chat or a single thread. Every thread uses the model too, so this costs more than one chat.",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** How many threads work at once. It's the same for every project on this device. */
@Composable
fun ThreadLimit(state: SwarmState, swarm: SwarmController) {
    val settings = state.settings
    Panel {
        SwitchRow("Automatic", settings.threadsAuto, "Runs as many threads as your models can keep up with. Models on your own hardware take one at a time, and cloud models run side by side.") { swarm.limitThreads(it, settings.threadsAtOnce) }
        Line()
        Row(Modifier.padding(start = 16.dp, end = 12.dp, top = 10.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("Maximum at once", style = MaterialTheme.typography.titleSmall)
                Text(if (settings.threadsAuto) "Never more than this, in all projects on this device." else "Always up to this many, in all projects on this device.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Stepper(settings.threadsAtOnce, 1..SwarmController.MOST_THREADS, "threads") { swarm.limitThreads(settings.threadsAuto, it) }
        }
    }
}

/** What a project's coordinator and its threads run on. */
@Composable
fun TeamModels(project: Project, state: SwarmState, swarm: SwarmController) {
    ModelRow("Coordinator", state.here(project.picks[Project.COORDINATOR]), "Whatever's picked in its chat" + state.coordinatorModel(project)?.let { " (${it.words})" }.orEmpty(), state, swarm) { swarm.setCoordinatorModel(project.id, it) }
    ModelRow("Threads", state.threadPick(project), state.followed("coordinator", state.coordinatorModel(project)), state, swarm) { swarm.setThreadDefault(project.id, it) }
}

/** What else the coordinator can have a thread run on. */
@Composable
fun ThreadModels(projectId: String, state: SwarmState, swarm: SwarmController) {
    var picking by remember { mutableStateOf(false) }
    val models = state.settings.threadModels[projectId].orEmpty()
    Panel {
        if (models.isEmpty()) Text("Add models the coordinator can pick for a thread by itself, like a quick one for small jobs.", Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        models.forEachIndexed { i, ref ->
            if (i > 0) Line()
            Row(Modifier.padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                    Text(ref.words, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                    // Wherever the coordinator has to run, its threads do too.
                    val place = state.usable(ref, state.coordinator(projectId)?.tied)?.let { now -> if (now.device == null) state.settings.providers.firstOrNull { it.id == now.providerId }?.name else state.nameOf(now.device!!) }
                    Text(place ?: "Not available here", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                IconButton({ swarm.setThreadModels(projectId, models - ref) }) { Icon(Icons.Outlined.Close, "Remove ${ref.model}", Modifier.size(18.dp)) }
            }
        }
        Line()
        TextButton({ picking = true }, Modifier.padding(horizontal = 6.dp, vertical = 4.dp)) { Text("Add a model") }
    }
    if (picking) ModelPicker(state, swarm, null, { swarm.setThreadModels(projectId, models + it) }) { picking = false }
}

/** When the person wants to come back to this thread, if that's still to come or it's time now. */
internal fun Conversation.reminder(now: Long = System.currentTimeMillis()): String? = when {
    reminds(now) -> "Time to come back to this"
    remindAt > now -> "Reminder " + DateTimeFormatter.ofPattern("EEE d MMM").format(Instant.ofEpochMilli(remindAt).atZone(ZoneId.systemDefault()))
    else -> null
}

/** Nine in the morning, so many [days] from now. */
private fun morning(days: Int) = ZonedDateTime.now().plusDays(days.toLong()).toLocalDate().atTime(9, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

@Composable
internal fun RemindDialog(thread: Conversation, swarm: SwarmController, onClose: () -> Unit) = AlertDialog(
    onDismissRequest = onClose,
    title = { Text("Remind me about this") },
    text = {
        Column {
            Text("You get a notification at 9 in the morning. Nothing in the thread changes until then.", style = MaterialTheme.typography.bodyMedium)
            listOf("Tomorrow" to 1, "In 3 days" to 3, "In a week" to 7, "In 2 weeks" to 14, "In 30 days" to 30).forEach { (name, days) ->
                TextButton({ swarm.remind(thread.id, morning(days)); onClose() }, Modifier.fillMaxWidth()) { Text(name, Modifier.fillMaxWidth()) }
            }
        }
    },
    confirmButton = { TextButton(onClose) { Text("Cancel") } },
)
