package app.swarm.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.QuestionAnswer
import androidx.compose.material.icons.outlined.Checklist
import androidx.compose.material.icons.outlined.Bookmark
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.EditNote
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Forum
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Mail
import androidx.compose.material.icons.outlined.Map
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.School
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.swarm.core.Answer
import app.swarm.core.CHECKLIST
import app.swarm.core.CallState
import app.swarm.core.HAND_OVER
import app.swarm.core.PROPOSE_PLAN
import app.swarm.core.ToolCall
import app.swarm.core.checklist
import app.swarm.core.fileChange
import app.swarm.core.plan
import app.swarm.core.toolArguments

/** One use of a tool: a line to tap for the details, or a question the person has to answer. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ToolView(call: ToolCall, platform: Platform, /** Shows the browser it used. */ onBrowser: (() -> Unit)? = null, onAnswer: (Answer, Map<String, List<String>>?) -> Unit) {
    var opened by remember { mutableStateOf(false) }
    val arguments = remember(call.arguments) { toolArguments(call.arguments) }
    val items = remember(call.arguments) { call.checklist() }
    val plan = remember(call.arguments) { call.plan() }
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    val shape = RoundedCornerShape(14.dp)
    Column(
        Modifier.fillMaxWidth().clip(shape).background(MaterialTheme.colorScheme.surfaceContainerLow)
            .border(1.dp, if (call.asking) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant, shape),
    ) {
        Row(
            Modifier.fillMaxWidth().clickable(enabled = !call.asking) { opened = !opened }.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Tile(iconOf(call.name), 30.dp, if (call.asking) MaterialTheme.colorScheme.primary else quiet)
            Text(if (call.asking && call.name != HAND_OVER && call.form == null) "${call.title}?" else call.title, style = MaterialTheme.typography.titleSmall)
            Text(if (call.asking || opened) "" else items?.let(::howFar) ?: (plan ?: arguments.firstOrNull()?.second.orEmpty()).replace(Regex("\\s+"), " "), Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = quiet)
            if (onBrowser != null && !call.asking) TextButton(onBrowser, contentPadding = PaddingValues(horizontal = 8.dp)) { Text("Watch") }
            Status(call)
        }
        if (call.asking || opened) {
            Column(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 2.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                call.why?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                // All of it, always: this is what the person is saying yes to.
                val change = remember(call.arguments, call.before) { fileChange(call) }
                items?.let { CheckItems(it) }
                plan?.let { MarkdownView(it, platform, Modifier.heightIn(max = 560.dp).verticalScroll(rememberScrollState())) }
                if (items == null && plan == null) arguments.filter { (name, _) -> (change == null || name !in CHANGED) && !(call.about != null && name == "Ref") && !(call.name == HAND_OVER && call.asking) }.forEach { (name, value) -> Block(name, value) }
                call.about?.let { Block(when { call.name in setOf("remember", "forget") -> "The note now"; call.name.endsWith("_thread") -> "Thread"; else -> "Where" }, it) }
                change?.let { DiffView(it, Modifier.heightIn(max = 420.dp)) }
                if (!call.asking && items == null && (plan == null || call.state == CallState.FAILED)) call.result?.let { Block("Result", it) }
                val form = call.form
                if (call.asking && form != null) FormView(form, platform::openUrl) { onAnswer(if (it == null) Answer.NO else Answer.ONCE, it) }
                else if (call.asking && call.name == HAND_OVER) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (onBrowser != null) Button(onBrowser) { Text("Open the browser") }
                        OutlinedButton({ onAnswer(Answer.ONCE, null) }) { Text("I'm done") }
                        TextButton({ onAnswer(Answer.NO, null) }) { Text("Skip this") }
                    }
                } else if (call.asking && plan != null) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button({ onAnswer(Answer.ONCE, null) }) { Text("Approve and start") }
                        OutlinedButton({ onAnswer(Answer.NO, null) }) { Text("Keep planning") }
                    }
                } else if (call.asking) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button({ onAnswer(Answer.ONCE, null) }) { Text(if (call.once) "Allow" else "Allow once") }
                        if (!call.once) OutlinedButton({ onAnswer(Answer.ALWAYS, null) }) { Text(call.always ?: always(call.name)) }
                        TextButton({ onAnswer(Answer.NO, null) }) { Text("Don't allow") }
                    }
                }
            }
        }
    }
}

private fun iconOf(tool: String): ImageVector = when {
    tool == CHECKLIST -> Icons.Outlined.Checklist
    tool == PROPOSE_PLAN -> Icons.Outlined.Map
    tool == "run_command" || tool == "run_in_repository" -> Icons.Outlined.Terminal
    tool == "run_code" || "pull_request" in tool || tool == "push_changes" || tool == "repository_changes" -> Icons.Outlined.Code
    tool == "read_web_page" || tool.startsWith("browser_") || "web" in tool -> Icons.Outlined.Language
    tool == "edit_file" || tool == "edit_github_file" || tool == "write_file" || tool == "save_to_folder" -> Icons.Outlined.EditNote
    tool.startsWith("search") || tool.endsWith("search") -> Icons.Outlined.Search
    tool == "make_image" || tool == "edit_image" -> Icons.Outlined.Image
    tool.endsWith("_todo") || tool == "list_todos" -> Icons.Outlined.Checklist
    tool == "ask_person" -> Icons.Outlined.QuestionAnswer
    tool.endsWith("_thread") || tool == "suggest_threads" || tool == "read_project" || tool == "message_project" -> Icons.Outlined.Hub
    tool.endsWith("_channel") -> Icons.Outlined.Forum
    tool in setOf("remember", "forget", "recall") -> Icons.Outlined.Bookmark
    tool.startsWith("list_f") -> Icons.Outlined.FolderOpen
    "mail" in tool -> Icons.Outlined.Mail
    "event" in tool -> Icons.Outlined.CalendarMonth
    tool == "update_project_doc" || tool == "create_project_doc" -> Icons.Outlined.EditNote
    tool == "list_project_docs" -> Icons.Outlined.Description
    tool == "edit_document" || tool == "edit_spreadsheet" || tool == "edit_pdf" -> Icons.Outlined.EditNote
    tool == "use_skill" -> Icons.Outlined.School
    tool.startsWith("make_") || tool.startsWith("read_") || tool == "open_document" -> Icons.Outlined.Description
    else -> Icons.Outlined.Build
}

/** The arguments [fileChange] shows as a comparison instead. */
private val CHANGED = setOf("Content", "Old text", "New text")

private fun always(tool: String) = when (tool) {
    "run_command" -> "Allow this exact command in this chat"
    "read_pull_request", "read_github_file" -> "Allow this repository in this chat"
    "edit_github_file" -> "Allow changes on this branch in this chat"
    "review_pull_request" -> "Allow on this pull request in this chat"
    "read_web_page" -> "Allow this site in this chat"
    else -> "Always allow in this chat"
}

@Composable
private fun Status(call: ToolCall) {
    val size = Modifier.size(18.dp)
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    when (call.state) {
        CallState.RUNNING -> CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
        CallState.WAITING -> Icon(Icons.Outlined.Schedule, "Waiting", size, tint = quiet)
        CallState.DONE -> Icon(Icons.Outlined.Check, "Done", size, tint = quiet)
        CallState.FAILED -> Icon(Icons.Outlined.ErrorOutline, "Didn't work", size, tint = MaterialTheme.colorScheme.error)
        CallState.REFUSED -> Icon(Icons.Outlined.Close, "Not allowed", size, tint = quiet)
        CallState.STOPPED -> Icon(Icons.Outlined.Close, "Stopped", size, tint = quiet)
    }
}

@Composable
private fun Block(label: String, text: String) {
    val lines = remember(text) { text.count { it == '\n' } + 1 }
    Column {
        // Otherwise it isn't clear there's more below.
        Text(if (lines > 12) "$label ($lines lines, scroll to see them all)" else label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        SelectionContainer(Modifier.padding(top = 4.dp)) {
            Text(
                text,
                Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh).heightIn(max = 280.dp).verticalScroll(rememberScrollState()).padding(10.dp),
                fontFamily = Look.code, style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}
