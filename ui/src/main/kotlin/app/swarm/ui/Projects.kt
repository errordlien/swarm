package app.swarm.ui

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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.swarm.core.ChatException
import app.swarm.core.Conversation
import app.swarm.core.Project
import app.swarm.core.SwarmController
import app.swarm.core.SwarmState
import kotlinx.coroutines.launch

/** Gives a group in the sidebar another name. */
@Composable
fun GroupDialog(group: String, swarm: SwarmController, onClose: () -> Unit) {
    var name by remember { mutableStateOf(group) }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Rename group") },
        text = { OutlinedTextField(name, { name = it.take(Project.MAX_GROUP) }, singleLine = true) },
        confirmButton = { TextButton({ swarm.renameGroup(group, name); onClose() }, enabled = name.isNotBlank()) { Text("Save") } },
        dismissButton = { TextButton(onClose) { Text("Cancel") } },
    )
}

/** Makes a project, or changes [shown], starting from it as it was when this opened. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ProjectDialog(shown: Project?, state: SwarmState, swarm: SwarmController, platform: Platform, onClosed: () -> Unit) {
    // Folders are set up as they're picked, so the ones that weren't saved have to go.
    fun onClose() { swarm.dropLooseFolders(); onClosed() }
    val existing = remember { shown }
    val scope = rememberCoroutineScope()
    var project by remember { mutableStateOf(existing ?: Project(name = "")) }
    var problem by remember { mutableStateOf<String?>(null) }
    var adding by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    val state by swarm.state.collectAsState()
    // These stay on this device, so they aren't part of the project.
    var models by remember { mutableStateOf(state.settings.threadModels[project.id].orEmpty()) }
    var atOnce by remember { mutableStateOf(state.settings.threadsAtOnce) }
    var styling by remember { mutableStateOf(false) }
    if (deleting) {
        AlertDialog(
            onDismissRequest = { deleting = false },
            title = { Text("Delete this project?") },
            text = { Text("Its instructions and files will be gone, on your other devices too. Its chats and threads stay, outside any project. Work its coordinator has going stops.") },
            confirmButton = { TextButton({ swarm.deleteProject(project.id); onClose() }) { Text("Delete", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton({ deleting = false }) { Text("Cancel") } },
        )
        return
    }
    AlertDialog(
        onDismissRequest = ::onClose,
        title = { Text(if (existing == null) "New project" else "Edit project") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Box(Modifier.clip(RoundedCornerShape(14.dp)).clickable(onClickLabel = "Change the icon") { styling = !styling }.semantics { contentDescription = "Project icon" }) { ProjectIcon(project, 48.dp) }
                    OutlinedTextField(project.name, { project = project.copy(name = it) }, Modifier.weight(1f), label = { Text("Name") }, singleLine = true)
                }
                if (styling) IconPicker(project) { changed -> project = project.copy(icon = changed.icon, color = changed.color) }
                OutlinedTextField(
                    project.group, { project = project.copy(group = it.take(Project.MAX_GROUP)) }, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text("Group") }, placeholder = { Text("Like Work or Personal") },
                )
                val groups = state.groups.map { it.name }.filter { it.isNotEmpty() }
                if (groups.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    groups.forEach { name ->
                        val on = project.group.trim().equals(name, ignoreCase = true)
                        FilterChip(on, { project = project.copy(group = if (on) "" else name) }, { Text(name) })
                    }
                }
                OutlinedTextField(
                    project.instructions, { project = project.copy(instructions = it) }, Modifier.fillMaxWidth().heightIn(min = 120.dp, max = 260.dp),
                    label = { Text("Instructions") }, placeholder = { Text("What the AI should know or do in this project") },
                )
                Text("Files", style = MaterialTheme.typography.titleSmall)
                Text("Text and code the AI can see in every chat here. They're sent each time, so big ones cost more and leave less room.", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                project.files.forEach { file ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(file.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        IconButton({ project = project.copy(files = project.files - file) }) { Icon(Icons.Outlined.Close, "Remove ${file.name}") }
                    }
                }
                problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                TextButton({
                    scope.launch {
                        problem = null
                        try {
                            platform.pickFiles { file ->
                                adding = true
                                val added = swarm.attachTo(project, file.name, file.mime, file.bytes)
                                // Whatever else changed meanwhile stays.
                                project = project.copy(files = (project.files + added).distinctBy { it.id })
                            }
                        } catch (e: ChatException) {
                            problem = e.message
                        } finally {
                            adding = false
                        }
                    }
                }) { Text("Add files") }
                FolderLinks(project.links, state, swarm, platform, onBusy = { adding = it }, onAdd = { project = project.linking(it) }, onRemove = { project = project.unlinking(it.id) })
                ThreadSettings(state, swarm, models, atOnce) { picked, n -> models = picked; atOnce = n }
                if (existing != null) TextButton({ deleting = true }) { Text("Delete project", color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = { TextButton({ swarm.saveProject(project, existing); swarm.setThreads(project.id, models, atOnce); onClose() }, enabled = !adding && project.name.isNotBlank()) { Text("Save") } },
        dismissButton = { TextButton(::onClose) { Text("Cancel") } },
    )
}

@Composable
fun MoveDialog(chat: Conversation, projects: List<Project>, swarm: SwarmController, onClose: () -> Unit) {
    val now = projects.firstOrNull { it.id == chat.projectId }?.id
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Move to a project") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                (listOf(null to "No project") + projects.map { it.id to it.name }).forEach { (id, name) ->
                    Row(Modifier.fillMaxWidth().clickable { swarm.moveChat(chat.id, id); onClose() }.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(id == now, null, Modifier.padding(8.dp))
                        Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClose) { Text("Cancel") } },
    )
}
