package app.swarm.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Drafts
import androidx.compose.material.icons.outlined.Gavel
import androidx.compose.material.icons.outlined.Lightbulb
import androidx.compose.material.icons.outlined.MoreHoriz
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.swarm.core.Conversation
import app.swarm.core.MAIN_CHANNEL
import app.swarm.core.Project
import app.swarm.core.Question
import app.swarm.core.StandingRule
import app.swarm.core.SwarmController
import app.swarm.core.SwarmState
import app.swarm.core.ThreadIdea
import app.swarm.core.Tip
import app.swarm.core.Todo
import app.swarm.core.ToolCall
import app.swarm.core.allTodos
import app.swarm.core.draft
import app.swarm.core.draftId
import app.swarm.core.isChannel
import app.swarm.core.limits
import app.swarm.core.places
import app.swarm.core.question
import app.swarm.core.rule
import app.swarm.core.standing
import app.swarm.core.threadIdeas
import app.swarm.core.tips
import app.swarm.core.todoList
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import app.swarm.core.Draft as Letter

/*
 * What the AI puts in front of the person, and what they share with it:
 * questions to tap an answer to, drafts to send, standing rules, suggested
 * threads and the to-do list.
 */

/** The card for a call that has one. Returns whether there was. */
@Composable
internal fun DeskCard(call: ToolCall, chat: Conversation, state: SwarmState, swarm: SwarmController): Boolean {
    val draft = call.draftId()?.let(state::draft)
    val rule = call.rule()
    val ideas = call.threadIdeas()
    when {
        draft != null -> DraftCard(draft.first, draft.second, state, swarm)
        rule != null -> RuleCard(rule, chat, state, swarm)
        ideas.isNotEmpty() -> IdeaCards(ideas, chat.id, state, swarm)
        // The choices go under the reply's text, which is the question.
        else -> return call.question() != null
    }
    return true
}

/** Choices to tap. What's picked goes out as the person's message, so they can also just type something else. */
@Composable
internal fun QuestionCard(question: Question, answer: String?, titled: Boolean, onSay: (String) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val said = answer?.lines()?.map { it.trim() }?.toSet()
    var picked by remember(question) { mutableStateOf(emptySet<String>()) }
    Panel {
        if (titled) { Text(question.text, Modifier.padding(horizontal = 16.dp, vertical = 12.dp), style = MaterialTheme.typography.titleSmall); Line() }
        question.choices.forEachIndexed { i, choice ->
            if (i > 0) Line()
            val on = if (said != null) choice in said else choice in picked
            val press = when {
                said != null -> Modifier
                question.several -> Modifier.toggleable(on, role = Role.Checkbox) { picked = if (it) picked + choice else picked - choice }
                else -> Modifier.clickable(role = Role.Button) { onSay(choice) }
            }
            Row(Modifier.fillMaxWidth().then(press).heightIn(min = 48.dp).padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                if (said == null && question.several) Checkbox(on, null)
                else if (said != null && on) Icon(Icons.Outlined.CheckCircle, "Your answer", Modifier.size(20.dp), tint = colors.primary)
                else Box(Modifier.size(22.dp).clip(RoundedCornerShape(7.dp)).background(colors.surfaceContainerHighest), contentAlignment = Alignment.Center) { Text("${i + 1}", style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant) }
                Text(choice, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = if (said != null && !on) colors.onSurfaceVariant else colors.onSurface)
            }
        }
        if (said == null) {
            Line()
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 10.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Or answer in your own words below.", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                if (question.several) Button({ onSay(question.choices.filter { it in picked }.joinToString("\n")) }, enabled = picked.isNotEmpty()) { Text("Send") }
            }
        }
    }
}

/** An argument's name as people would write it. */
private fun named(argument: String) = argument.replace(Regex("([a-z])([A-Z])"), "$1 $2").replace('_', ' ').lowercase().replaceFirstChar { it.uppercase() }

/** Something the AI prepared, to check, change and send. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DraftCard(project: Project, draft: Letter, state: SwarmState, swarm: SwarmController, folded: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    val small = MaterialTheme.typography.bodySmall
    val fields = remember(draft.args) { draft.fields }
    var now by remember(draft.id, draft.args) { mutableStateOf(fields) }
    var opened by remember(draft.id) { mutableStateOf(draft.waits && !folded) }
    val service = state.settings.servers.firstOrNull { it.id == draft.server }
    val going = draft.state == Letter.State.SEND || draft.state == Letter.State.SENDING
    val how = when (draft.state) {
        Letter.State.OPEN -> if (service == null) "For a service that isn't connected any more" else "Ready to send with ${service.name}"
        Letter.State.SEND, Letter.State.SENDING -> "Sending…"
        Letter.State.SENT -> "Sent"
        Letter.State.SKIPPED -> "Not sent"
        Letter.State.FAILED -> "It didn't go out"
    }
    Panel {
        Row(Modifier.fillMaxWidth().clickable(onClickLabel = if (opened) "Hide it" else "Show it") { opened = !opened }.padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Tile(Icons.Outlined.Drafts, 34.dp, if (draft.waits) colors.primary else colors.onSurfaceVariant)
            Column(Modifier.weight(1f)) {
                Text(draft.title, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                Text(how, style = small, color = if (draft.state == Letter.State.FAILED) colors.error else colors.onSurfaceVariant)
            }
        }
        if (opened) Column(Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, bottom = 14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (draft.why.isNotBlank()) Text(draft.why, style = small, color = colors.onSurfaceVariant)
            if (draft.reach.isNotBlank()) Text("When it was written: ${draft.reach}", style = small, color = colors.onSurfaceVariant)
            if (draft.note.isNotBlank()) Text(draft.note, style = small, color = colors.error)
            fields.forEach { (name, _) ->
                val value = now[name].orEmpty()
                val long = value.length > 80 || '\n' in value
                OutlinedTextField(
                    value, { now = now + (name to it) }, Modifier.fillMaxWidth().then(if (long) Modifier.heightIn(min = 120.dp, max = 360.dp) else Modifier), readOnly = !draft.waits,
                    shape = RoundedCornerShape(14.dp), label = { Text(named(name)) }, textStyle = MaterialTheme.typography.bodyMedium,
                )
            }
            draft.fixed.forEach { (name, value) -> Column { Text(name, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant); SelectionContainer { Text(value, style = small) } } }
            if (draft.waits) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button({ swarm.sendDraft(project.id, draft.id, now.filter { (name, value) -> fields[name] != value }) }, enabled = service != null && !going) { Text(if (draft.state == Letter.State.FAILED) "Send again" else "Send") }
                TextButton({ swarm.skipDraft(project.id, draft.id) }) { Text("Don't send") }
            }
        }
    }
}

/** A standing rule the AI wrote down from what the person said, to turn on. What it lets through is in Swarm's own words. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RuleCard(rule: StandingRule, chat: Conversation, state: SwarmState, swarm: SwarmController) {
    val colors = MaterialTheme.colorScheme
    val (project, now) = state.rule(rule.id) ?: (null to null)
    Panel {
        Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Tile(Icons.Outlined.Gavel, 34.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Standing rule", style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                Text(rule.text, style = MaterialTheme.typography.bodyMedium)
                Text(rule.limits(), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                val place = project ?: state.project(chat.projectId) ?: state.channels.first()
                val where = if (place.id == MAIN_CHANNEL.id) "everywhere" else "in ${place.name}"
                when {
                    now == null -> FlowRow(Modifier.padding(top = 4.dp)) { Button({ swarm.acceptRule(chat.id, rule) }) { Text("Turn on $where") } }
                    now.gone -> Text("You removed this rule.", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    else -> Text(if (now.on) "On $where" else "Turned off", style = MaterialTheme.typography.labelLarge, color = if (now.on) colors.primary else colors.onSurfaceVariant)
                }
            }
        }
    }
}

/** Threads worth starting, each with one tap. */
@Composable
internal fun IdeaCards(ideas: Map<String, ThreadIdea>, coordinator: String, state: SwarmState, swarm: SwarmController) = Panel {
    ideas.entries.forEachIndexed { i, (id, idea) ->
        if (i > 0) Line()
        var opened by remember(id) { mutableStateOf(false) }
        val thread = state.chats[id]
        if (thread != null) OpenRow(thread.title, state.threadState(thread).words, { swarm.open(id) }, start = { ThreadMark(state.threadState(thread)) })
        else Row(Modifier.fillMaxWidth().clickable(onClickLabel = if (opened) "Show less" else "Show all of it") { opened = !opened }.padding(start = 14.dp, end = 10.dp, top = 10.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(idea.title, style = MaterialTheme.typography.titleSmall)
                Text(idea.task, maxLines = if (opened) Int.MAX_VALUE else 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (id !in state.settings.deleted) OutlinedButton({ swarm.startIdea(coordinator, id, idea) }, shape = RoundedCornerShape(12.dp)) { Text("Start") }
        }
    }
}

// The to-do list

private val DAY = DateTimeFormatter.ofPattern("EEE d MMM", Locale.ENGLISH)

private fun dueWords(due: String, today: LocalDate): String? = runCatching { LocalDate.parse(due) }.getOrNull()?.let { day ->
    when {
        day == today -> "today"
        day == today.plusDays(1) -> "tomorrow"
        day == today.minusDays(1) -> "was due yesterday"
        day < today -> "was due ${DAY.format(day)}"
        else -> DAY.format(day)
    }
}

/** The list the person shares with the AI: of one project or channel, or with null, all of them. [onDo] hands one over to the AI. */
@Composable
internal fun TodoSection(only: Project?, state: SwarmState, swarm: SwarmController, onDo: (Project, Todo) -> Unit) {
    val all = remember(state.settings.projects, only?.id) { state.allTodos().filter { (p, _) -> only == null || p.id == only.id } }
    var typed by rememberSaveable { mutableStateOf("") }
    var editing by remember { mutableStateOf<Pair<Project, Todo>?>(null) }
    var showDone by rememberSaveable { mutableStateOf(false) }
    val into = only ?: state.channels.first()
    val by = all.groupBy { it.second.state }
    fun add() { if (typed.isNotBlank()) { swarm.saveTodo(into.id, Todo(text = typed)); typed = "" } }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        OutlinedTextField(
            typed, { typed = it.take(Todo.MAX_TEXT) }, Modifier.fillMaxWidth(), singleLine = true, shape = RoundedCornerShape(14.dp), placeholder = { Text("Add something to do") },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done), keyboardActions = KeyboardActions { add() },
            trailingIcon = { IconButton(::add, enabled = typed.isNotBlank()) { Icon(Icons.Outlined.Add, "Add it") } },
        )
        @Composable fun list(name: String?, some: List<Pair<Project, Todo>>) {
            if (some.isEmpty()) return
            if (name != null) Text(name, Modifier.padding(start = 2.dp, top = 6.dp), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Panel { some.forEachIndexed { i, (p, todo) -> if (i > 0) Line(); TodoRow(p, todo, only == null, swarm, { onDo(p, todo) }) { editing = p to todo } } }
        }
        list("Suggested by the AI", by[Todo.State.SUGGESTED].orEmpty())
        list(if (by.size > 1) "To do" else null, by[Todo.State.OPEN].orEmpty())
        list("Saved for later", by[Todo.State.LATER].orEmpty())
        val done = by[Todo.State.DONE].orEmpty().sortedByDescending { it.second.at }
        if (done.isNotEmpty()) {
            TextButton({ showDone = !showDone }) { Text(if (showDone) "Hide what's done" else "Show what's done (${done.size})") }
            if (showDone) list(null, done.take(50))
        }
        if (all.isEmpty()) Text("You and the AI share this list. Add things yourself, or say them in any chat. What the AI thinks is worth doing shows here as a suggestion first.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    editing?.let { (p, todo) -> TodoDialog(p, todo, swarm) { editing = null } }
}

@Composable
private fun TodoRow(project: Project, todo: Todo, placed: Boolean, swarm: SwarmController, onDo: () -> Unit, onEdit: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val today = LocalDate.now()
    val done = todo.state == Todo.State.DONE
    var menu by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().clickable(onClickLabel = "Change it", onClick = onEdit).heightIn(min = 52.dp).padding(start = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        if (todo.state == Todo.State.SUGGESTED) Icon(Icons.Outlined.Lightbulb, null, Modifier.padding(horizontal = 14.dp).size(20.dp), tint = colors.primary)
        else IconButton({ swarm.setTodo(project.id, todo.id, if (done) Todo.State.OPEN else Todo.State.DONE) }) { Icon(if (done) Icons.Outlined.CheckCircle else Icons.Outlined.RadioButtonUnchecked, if (done) "Not done after all" else "Done", Modifier.size(22.dp), tint = if (done) colors.onSurfaceVariant else colors.primary) }
        Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
            Text(todo.text, maxLines = 3, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium, color = if (done) colors.onSurfaceVariant else colors.onSurface, textDecoration = if (done) TextDecoration.LineThrough else null)
            val late = todo.state == Todo.State.OPEN && todo.due.isNotEmpty() && todo.due < today.toString()
            listOfNotNull(project.name.takeIf { placed }, if (done) null else dueWords(todo.due, today), todo.notes.lineSequence().firstOrNull { it.isNotBlank() }).ifEmpty { null }?.let { Text(it.joinToString(" · "), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = if (late) colors.error else colors.onSurfaceVariant) }
        }
        if (todo.state == Todo.State.SUGGESTED) {
            TextButton({ swarm.setTodo(project.id, todo.id, Todo.State.OPEN) }) { Text("Add") }
            IconButton({ swarm.removeTodo(project.id, todo.id) }) { Icon(Icons.Outlined.Close, "No, take it off", Modifier.size(18.dp), tint = colors.onSurfaceVariant) }
        } else Box {
            IconButton({ menu = true }) { Icon(Icons.Outlined.MoreHoriz, "Options for ${todo.text}", Modifier.size(18.dp), tint = colors.onSurfaceVariant) }
            DropdownMenu(menu, { menu = false }) {
                if (!done) DropdownMenuItem({ Text("Have the AI do it") }, { menu = false; onDo() })
                if (todo.state == Todo.State.OPEN) DropdownMenuItem({ Text("Save for later") }, { menu = false; swarm.setTodo(project.id, todo.id, Todo.State.LATER) })
                if (todo.state == Todo.State.LATER) DropdownMenuItem({ Text("Put it back on the list") }, { menu = false; swarm.setTodo(project.id, todo.id, Todo.State.OPEN) })
                DropdownMenuItem({ Text("Change") }, { menu = false; onEdit() })
                DropdownMenuItem({ Text("Remove") }, { menu = false; swarm.removeTodo(project.id, todo.id) })
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TodoDialog(project: Project, shown: Todo, swarm: SwarmController, onClose: () -> Unit) {
    var text by remember { mutableStateOf(shown.text) }
    var notes by remember { mutableStateOf(shown.notes) }
    var due by remember { mutableStateOf(shown.due) }
    val day = due.trim().ifEmpty { null }?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
    val wrong = due.isNotBlank() && day == null
    val today = LocalDate.now()
    val shape = RoundedCornerShape(14.dp)
    Popup("To-do", onClose, "Save", text.isNotBlank() && !wrong, {
        // Whatever else changed about it meanwhile stays.
        val now = swarm.state.value.project(project.id)?.todoList?.firstOrNull { it.id == shown.id } ?: shown
        swarm.saveTodo(project.id, now.copy(text = text, notes = notes, due = day?.toString().orEmpty()))
        onClose()
    }, stray = false) {
        OutlinedTextField(text, { text = it.replace('\n', ' ').take(Todo.MAX_TEXT) }, Modifier.fillMaxWidth(), shape = shape, label = { Text("What to do") })
        OutlinedTextField(notes, { notes = it.take(Todo.MAX_NOTES) }, Modifier.fillMaxWidth().heightIn(min = 110.dp, max = 260.dp), shape = shape, label = { Text("Notes") }, placeholder = { Text("What you or the AI should know to do it") })
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("No date" to "", "Today" to "$today", "Tomorrow" to "${today.plusDays(1)}", "In a week" to "${today.plusDays(7)}").forEach { (name, at) -> FilterChip(due == at, { due = at }, { Text(name) }) }
        }
        OutlinedTextField(due, { due = it.take(10) }, Modifier.fillMaxWidth(), shape = shape, singleLine = true, label = { Text("Due") }, placeholder = { Text("Like $today") }, isError = wrong)
        if (shown.chat.isNotEmpty()) Text("The AI added this.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Has the AI of a project or channel do something on the list. */
internal fun SwarmController.hand(project: Project, todo: Todo) {
    if (project.isChannel) openChannel(project.id) else openCoordinator(project.id)
    begin("Do this from our to-do list, and mark it done when it is: ${todo.text}" + if (todo.notes.isBlank()) "" else "\n\n${todo.notes}")
}

/** Says something to the AI that looks after a project or channel. */
internal fun SwarmController.tell(project: Project, text: String) {
    if (project.isChannel) openChannel(project.id) else openCoordinator(project.id)
    begin(text)
}

// Standing rules

/** The rules of one project or channel, and a place to say another. [onSaid] is once one has gone to the AI to write down. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RulesSection(project: Project, state: SwarmState, swarm: SwarmController, adds: Boolean = true, onSaid: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val small = MaterialTheme.typography.bodySmall
    val rules = state.places.firstOrNull { it.id == project.id }?.standing.orEmpty()
    var typed by rememberSaveable(project.id) { mutableStateOf("") }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (rules.isNotEmpty()) Panel {
            rules.forEachIndexed { i, rule ->
                if (i > 0) Line()
                Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 10.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(rule.text, style = MaterialTheme.typography.bodyMedium)
                        Text(rule.limits(), style = small, color = colors.onSurfaceVariant)
                    }
                    Switch(rule.on, { swarm.saveRule(project.id, rule.copy(on = it)) })
                    IconButton({ swarm.removeRule(project.id, rule.id) }) { Icon(Icons.Outlined.Close, "Remove this rule", Modifier.size(18.dp), tint = colors.onSurfaceVariant) }
                }
            }
        }
        if (!adds) return@Column
        OutlinedTextField(typed, { typed = it.take(StandingRule.MAX_TEXT) }, Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp), label = { Text("Add a rule") }, placeholder = { Text("Like: archive newsletters without asking me") })
        if (typed.isNotBlank()) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button({ val said = typed.trim(); typed = ""; swarm.tell(project, "Make this a standing rule: $said"); onSaid() }) { Text("Set it up with the AI") }
            TextButton({ swarm.saveRule(project.id, StandingRule(text = typed.trim())); typed = "" }) { Text("Only keep it in mind") }
        }
        Text("Set up with the AI, a rule can let watches use certain tools without asking. It shows you which, and you turn it on. Kept in mind, it only guides what the AI does.", style = small, color = colors.onSurfaceVariant)
    }
}

/** What would make this project work better, until it's done or waved away. */
@Composable
internal fun Tips(project: Project, state: SwarmState, swarm: SwarmController, onTip: (Tip) -> Unit) {
    val tips = state.tips(project).take(2).ifEmpty { return }
    Panel {
        tips.forEachIndexed { i, tip ->
            if (i > 0) Line()
            OpenRow(tip.title, tip.text, { onTip(tip) }, start = { Tile(Icons.Outlined.Lightbulb, 34.dp) }) {
                IconButton({ swarm.hideTip(project.id, tip) }) { Icon(Icons.Outlined.Close, "Hide this tip", Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
        }
    }
}
