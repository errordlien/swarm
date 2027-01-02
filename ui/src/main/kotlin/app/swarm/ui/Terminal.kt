package app.swarm.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.swarm.core.BuildSetup
import app.swarm.core.ChatException
import app.swarm.core.Conversation
import app.swarm.core.PanelAnswer
import app.swarm.core.PanelAsk
import app.swarm.core.Project
import app.swarm.core.RunBy
import app.swarm.core.SwarmController
import app.swarm.core.SwarmState
import app.swarm.core.TermRun
import app.swarm.core.Toolchain
import app.swarm.core.WorkPlace
import app.swarm.core.visible
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** The terminal beside one chat, as the person left it. */
@Stable
internal class TermDesk {
    /** What each run said so far, and up to where that goes. */
    val said = mutableStateMapOf<String, Pair<String, Long>>()
    /** Folded or not, where the person said so. */
    val open = mutableStateMapOf<String, Boolean>()
    /** Where the next command starts, by folder. */
    val at = mutableStateMapOf<String, String>()
    var place by mutableStateOf<String?>(null)
    var typed by mutableStateOf("")
    /** The one that was started last, to go on from where it ends. */
    var last by mutableStateOf<String?>(null)
}

/** The folder a command starts in, like the one before it left it. */
internal fun WorkPlace.prompt(at: String?): String {
    val inside = at?.takeIf { it.isNotEmpty() && it != name } ?: return visible(name)
    return visible(if (repository) inside else "$name ${inside.substringAfterLast('/').substringAfterLast('\\')}")
}

/** What runs or ran for a chat, whoever started it, and a line to type another command. */
@Composable
internal fun Terminal(chat: Conversation, state: SwarmState, swarm: SwarmController, platform: Platform, desk: TermDesk, again: Int, ask: suspend (PanelAsk) -> PanelAnswer) {
    var all by remember(chat.id) { mutableStateOf<PanelAnswer.Runs?>(null) }
    var problem by remember(chat.id) { mutableStateOf<String?>(null) }
    var poke by remember { mutableStateOf(0) }
    var watching by remember { mutableStateOf<String?>(null) }
    var starting by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val colors = MaterialTheme.colorScheme
    fun unfolded(run: TermRun) = desk.open[run.id] ?: (run.running || run.id == all?.runs?.lastOrNull()?.id)
    LaunchedEffect(chat.id, again, poke) {
        while (true) {
            try {
                val now = ask(PanelAsk.Runs) as PanelAnswer.Runs
                all = now
                desk.said.keys.retainAll(now.runs.map { it.id }.toSet())
                for (run in now.runs.filter(::unfolded)) {
                    val (text, from) = desk.said[run.id] ?: ("" to 0L)
                    val news = ask(PanelAsk.Output(run.id, from)) as PanelAnswer.Output
                    if (news.upTo != from || run.id !in desk.said) desk.said[run.id] = ((if (news.upTo < from) "" else text) + news.text).takeLast(MOST_SHOWN) to news.upTo
                }
                now.runs.firstOrNull { it.id == desk.last && !it.running }?.let { run -> desk.last = null; if (run.exit == null || run.at.isEmpty()) desk.at -= run.key else desk.at[run.key] = run.at }
                problem = null
            } catch (e: ChatException) { problem = e.message }
            delay(if (all?.runs?.any { it.running } == true) 700 else 3_000)
        }
    }
    fun act(what: PanelAsk, then: (PanelAnswer) -> Unit = {}) { scope.launch { try { then(ask(what)); problem = null; poke++ } catch (e: ChatException) { problem = e.message } } }
    watching?.let { BrowserWindow(it, chat.id, state, swarm, platform) { watching = null } }
    val now = all ?: return Text(problem ?: "Looking…", Modifier.padding(16.dp), color = if (problem != null) colors.error else colors.onSurfaceVariant)
    val place = now.places.firstOrNull { it.key == desk.place } ?: now.places.firstOrNull()
    fun run() {
        val command = desk.typed.trim().ifEmpty { return }
        act(PanelAsk.Run(place!!.key, command, desk.at[place.key])) { desk.last = (it as PanelAnswer.Started).run.id; desk.typed = "" }
    }
    Column(Modifier.fillMaxSize()) {
        val scroll = rememberScrollState()
        val length = desk.said.values.sumOf { it.second } + now.runs.size
        // Along with what's said, unless they scrolled up to read.
        val atEnd = scroll.maxValue - scroll.value < 200
        LaunchedEffect(length) { if (atEnd) scroll.scrollTo(Int.MAX_VALUE) }
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(scroll).padding(vertical = 8.dp)) {
            listOfNotNull(now.without, now.trouble).forEach { Text(visible(it), Modifier.padding(horizontal = 16.dp, vertical = 6.dp), style = MaterialTheme.typography.bodyMedium, color = colors.error) }
            if (now.runs.isEmpty() && place != null) Text("Type a command below. What the AI runs in its copies of repositories shows here too.", Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
            if (place == null && now.without == null) Text("There's nowhere to run commands now. Folders need Swarm open on the PC that has them, and up to date.", Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
            now.runs.forEach { one ->
                RunView(one, now.places.firstOrNull { it.key == one.key }?.name.orEmpty().takeIf { now.places.size > 1 }, desk.said[one.id]?.first, unfolded(one), now.shows, { desk.open[one.id] = !unfolded(one); poke++ }, { act(PanelAsk.Stop(one.id)) }) {
                    act(PanelAsk.Show(one.id)) { watching = (it as PanelAnswer.Shown).place }
                }
            }
        }
        problem?.let { Text(it, Modifier.padding(horizontal = 16.dp, vertical = 6.dp), style = MaterialTheme.typography.bodyMedium, color = colors.error) }
        if (place != null) {
            HorizontalDivider(color = colors.outlineVariant)
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                now.places.forEach { one -> FilterChip(one.key == place.key, { desk.place = one.key }, { Text(one.prompt(desk.at[one.key]), maxLines = 1) }) }
                if (place.repository && now.runs.none { it.by == RunBy.APP && it.running }) TextButton({ starting = true }) { Text("Run the app") }
            }
            OutlinedTextField(
                desk.typed, { desk.typed = it },
                Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 12.dp).onPreviewKeyEvent { e ->
                    // The one before, as in any terminal.
                    if (e.key == Key.DirectionUp && desk.typed.isEmpty()) { if (e.type == KeyEventType.KeyDown) desk.typed = now.runs.lastOrNull { it.by == RunBy.PERSON }?.command.orEmpty(); true } else false
                },
                placeholder = { Text("Command") }, singleLine = true, textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = Look.code),
                keyboardOptions = KeyboardOptions(KeyboardCapitalization.None, autoCorrectEnabled = false, imeAction = ImeAction.Send), keyboardActions = KeyboardActions(onSend = { run() }),
                trailingIcon = { IconButton(::run, enabled = desk.typed.isNotBlank()) { Icon(Icons.AutoMirrored.Outlined.Send, "Run it") } },
            )
        }
    }
    if (starting && place != null) AppStart(now.app?.command.orEmpty(), now.app?.port ?: 3000, { starting = false }) { command, port -> starting = false; act(PanelAsk.Start(place.key, command, port)) }
}

private const val MOST_SHOWN = 40_000

@Composable
internal fun RunView(run: TermRun, where: String?, said: String?, open: Boolean, shows: Boolean, onFold: () -> Unit, onStop: () -> Unit, onShow: () -> Unit) = Column(Modifier.fillMaxWidth()) {
    val colors = MaterialTheme.colorScheme
    val small = MaterialTheme.typography.bodySmall.copy(fontFamily = Look.code)
    Row(Modifier.fillMaxWidth().clickable(onClickLabel = if (open) "Fold it" else "Show what it said", onClick = onFold).heightIn(min = 40.dp).padding(start = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(if (open) Icons.Outlined.KeyboardArrowDown else Icons.Outlined.ChevronRight, null, Modifier.size(18.dp), tint = colors.onSurfaceVariant)
        Column(Modifier.weight(1f).padding(vertical = 4.dp)) {
            Text(visible(run.command), maxLines = if (open) 6 else 1, overflow = TextOverflow.Ellipsis, style = small.copy(color = colors.onSurface))
            val about = listOfNotNull(where?.let(::visible), when (run.by) { RunBy.PERSON -> null; RunBy.AI -> "the AI"; RunBy.SETUP -> "setting up"; RunBy.APP -> "app on port ${run.port}" }, run.state)
            Text(about.joinToString(" · "), style = MaterialTheme.typography.labelMedium, color = if (run.failed) colors.error else colors.onSurfaceVariant)
        }
        if (run.running && run.by == RunBy.APP && shows) FilledTonalButton(onShow) { Text("Open") }
        if (run.running) IconButton(onStop) { Icon(Icons.Outlined.Close, "Stop it") }
    }
    if (open) {
        SelectionContainer { Text(said?.trimEnd('\n')?.ifEmpty { null } ?: if (run.running) "…" else "It printed nothing.", Modifier.fillMaxWidth().background(colors.surfaceContainer).padding(horizontal = 16.dp, vertical = 10.dp), style = small, color = if (said.isNullOrBlank()) colors.onSurfaceVariant else colors.onSurface) }
        run.note?.let { Text(visible(it), Modifier.padding(horizontal = 16.dp, vertical = 6.dp), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant) }
    }
}

private val TermRun.failed get() = !running && exit != 0
private val TermRun.state get() = when { running -> "running"; exit == 0 -> "done"; exit != null -> "error code $exit"; else -> "stopped" }

@Composable
internal fun AppStart(command: String, port: Int, onClose: () -> Unit, onStart: (String, Int) -> Unit) {
    var typed by remember { mutableStateOf(command) }
    var on by remember { mutableStateOf("$port") }
    Popup("Run the app", onClose, "Start", typed.isNotBlank() && on.toIntOrNull() in 1024..65_535, { onStart(typed.trim(), on.toInt()) }) {
        Text("It runs in this chat's workspace on your server, and sees changes to files at once. It's stopped when nobody has used it for an hour.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        OutlinedTextField(typed, { typed = it }, Modifier.fillMaxWidth(), label = { Text("How it starts") }, placeholder = { Text("npm install && npm run dev") }, textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = Look.code), maxLines = 5)
        OutlinedTextField(on, { on = it.filter(Char::isDigit).take(5) }, Modifier.fillMaxWidth(), label = { Text("Port it answers on") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
    }
}

/** What a project's workspaces start with. */
@Composable
internal fun BuildSettings(project: Project, swarm: SwarmController) {
    val scope = rememberCoroutineScope()
    val colors = MaterialTheme.colorScheme
    val build = project.build
    var wrong by remember { mutableStateOf<String?>(null) }
    var adding by remember { mutableStateOf<String?>(null) }
    fun change(how: (BuildSetup) -> BuildSetup) = swarm.change(project.id) { it.copy(build = how(it.build)) }
    var script by typed(build.script) { new -> change { it.copy(script = new) } }
    var sites by typed(build.sites.joinToString("\n")) { new ->
        val next = new.split(Regex("[\\s,]+")).filter { it.isNotEmpty() }
        wrong = try { BuildSetup(sites = next).checked(); null } catch (e: ChatException) { e.message }
        if (wrong == null) change { it.copy(sites = next) }
    }
    Text("Each chat that runs its copies of repositories gets a workspace on your server, with Python, Node, PowerShell and Terraform. This is what else goes in when one starts.", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Toolchain.entries.forEach { tool -> FilterChip(tool.id in build.tools, { change { it.copy(tools = if (tool.id in it.tools) it.tools - tool.id else it.tools + tool.id) } }, { Text(tool.title) }) }
    }
    OutlinedTextField(
        script, { script = it }, Modifier.fillMaxWidth().heightIn(max = 300.dp), label = { Text("Setup script") }, placeholder = { Text("npm ci") }, minLines = 3,
        textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = Look.code), keyboardOptions = KeyboardOptions(KeyboardCapitalization.None, autoCorrectEnabled = false),
        supportingText = { Text("Runs once in the first repository, before anything else does.") },
    )
    OutlinedTextField(
        sites, { sites = it }, Modifier.fillMaxWidth(), label = { Text("Sites it may use without asking") }, placeholder = { Text("registry.npmjs.org") }, maxLines = 8, isError = wrong != null,
        keyboardOptions = KeyboardOptions(KeyboardCapitalization.None, autoCorrectEnabled = false), supportingText = { Text(wrong ?: "One on each line. npm, python, terraform, powershell and github stand for their usual ones.") },
    )
    Text("Secrets", style = MaterialTheme.typography.titleSmall)
    Text("Commands there get these as environment variables. They're kept on your server only. The AI sees their names, and not what they are, but code it runs can use them.", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
    if (project.secrets.isNotEmpty()) Panel {
        project.secrets.forEachIndexed { i, name ->
            if (i > 0) Line()
            Row(Modifier.padding(start = 14.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(visible(name), Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium.copy(fontFamily = Look.code))
                TextButton({ adding = name }) { Text("Replace") }
                IconButton({ scope.launch { try { swarm.panel(project.id, PanelAsk.Secret(name, null)); wrong = null } catch (e: ChatException) { wrong = e.message } } }) { Icon(Icons.Outlined.Close, "Remove $name", Modifier.size(18.dp)) }
            }
        }
    }
    FilledTonalButton({ adding = "" }) { Text("Add a secret") }
    adding?.let { SecretDialog(it, project.id, swarm) { adding = null } }
}

@Composable
private fun SecretDialog(known: String, projectId: String, swarm: SwarmController, onClose: () -> Unit) {
    var name by remember { mutableStateOf(known) }
    var value by remember { mutableStateOf("") }
    var problem by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    Popup(if (known.isEmpty()) "Add a secret" else "Replace $known", onClose, "Save", name.isNotBlank() && value.isNotBlank() && !busy, {
        busy = true
        scope.launch { try { swarm.panel(projectId, PanelAsk.Secret(name.trim(), value)); onClose() } catch (e: ChatException) { problem = e.message } finally { busy = false } }
    }, stray = false) {
        if (known.isEmpty()) OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), label = { Text("Name") }, placeholder = { Text("API_KEY") }, singleLine = true, keyboardOptions = KeyboardOptions(KeyboardCapitalization.Characters, autoCorrectEnabled = false))
        OutlinedTextField(value, { value = it }, Modifier.fillMaxWidth(), label = { Text("What it is") }, maxLines = 4, visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false))
        problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
}
