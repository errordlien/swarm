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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.swarm.core.Conversation
import app.swarm.core.Project
import app.swarm.core.SwarmController
import app.swarm.core.SwarmState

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

/** A project's name, picture and group, which is all it takes to start one. */
@Composable
fun NewProject(state: SwarmState, swarm: SwarmController, onMade: (String) -> Unit, onClose: () -> Unit) {
    var project by remember { mutableStateOf(Project(name = "")) }
    var styling by remember { mutableStateOf(false) }
    Popup("New project", onClose, "Create project", project.name.isNotBlank(), { swarm.saveProject(project); onClose(); onMade(project.id) }, stray = project.name.isBlank() && project.instructions.isBlank()) {
        NameRow(project, project.name, { project = project.copy(name = it) }) { styling = !styling }
        if (styling) IconPicker(project) { changed -> project = project.copy(icon = changed.icon, color = changed.color) }
        GoalField(project.goal) { project = project.copy(goal = it) }
        OutlinedTextField(
            project.instructions, { project = project.copy(instructions = it) }, Modifier.fillMaxWidth().heightIn(min = 110.dp, max = 220.dp), shape = RoundedCornerShape(14.dp),
            label = { Text("Instructions") }, placeholder = { Text("What the AI should know or do in every chat here") },
        )
        GroupPicker(project.group, state) { project = project.copy(group = it) }
        Text("You can add files, folders and models for its threads once it's made.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun GoalField(goal: String, onGoal: (String) -> Unit) = OutlinedTextField(
    goal, { onGoal(it.replace('\n', ' ').take(Project.MAX_GOAL)) }, Modifier.fillMaxWidth(), singleLine = true, shape = RoundedCornerShape(14.dp),
    label = { Text("What's it for?") }, placeholder = { Text("The goal, in a line") },
)

/** A project's picture, to press and change, beside its name. */
@Composable
internal fun NameRow(project: Project, name: String, onName: (String) -> Unit, onIcon: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(Modifier.padding(top = 6.dp).clip(RoundedCornerShape(16.dp)).clickable(onClickLabel = "Change the icon", onClick = onIcon).semantics { contentDescription = "Project icon" }) { ProjectIcon(project, 54.dp) }
        OutlinedTextField(name, onName, Modifier.weight(1f), label = { Text("Name") }, singleLine = true, shape = RoundedCornerShape(14.dp))
    }
}

/** The heading a project is under: one there is already, or a new one. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun GroupPicker(group: String, state: SwarmState, onGroup: (String) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedTextField(
            group, { onGroup(it.take(Project.MAX_GROUP)) }, Modifier.fillMaxWidth(), singleLine = true, shape = RoundedCornerShape(14.dp),
            label = { Text("Group in the sidebar") }, placeholder = { Text("Like Work or Personal") },
        )
        val groups = state.groups.map { it.name }.filter { it.isNotEmpty() }
        if (groups.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            groups.forEach { name ->
                val on = group.trim().equals(name, ignoreCase = true)
                FilterChip(on, { onGroup(if (on) "" else name) }, { Text(name) })
            }
        }
    }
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
