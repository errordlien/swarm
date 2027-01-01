package app.swarm.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.School
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.swarm.core.ChatException
import app.swarm.core.Skill
import app.swarm.core.SwarmController
import app.swarm.core.SwarmState
import app.swarm.core.skillIn
import kotlinx.coroutines.launch

/** Every skill, with a switch, and ways to add more. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SkillsPage(state: SwarmState, swarm: SwarmController, platform: Platform) {
    val scope = rememberCoroutineScope()
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    var opened by remember { mutableStateOf<String?>(null) }
    /** What the editor starts with. Without a text it's a new one. */
    var writing by remember { mutableStateOf<Skill?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    val skills = state.skills
    Panel {
        skills.forEachIndexed { i, skill ->
            if (i > 0) Line()
            Row(Modifier.fillMaxWidth().clickable(role = Role.Button) { opened = skill.id }.padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Tile(Icons.Outlined.School, 38.dp)
                Column(Modifier.weight(1f)) {
                    Text(skill.name, style = MaterialTheme.typography.titleSmall)
                    Text(skill.about, maxLines = 3, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = quiet)
                    if (skill.builtIn) Text("Comes with Swarm", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                }
                Switch(skill.on, { swarm.switchSkill(skill.id, it) })
            }
        }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilledTonalButton({ writing = Skill(name = "", about = "", text = "") }) { Text("Write a skill") }
        FilledTonalButton({
            problem = null
            scope.launch { try { platform.pickFiles { file -> writing = skillIn(file.name, file.bytes) } } catch (e: ChatException) { problem = e.message } }
        }) { Text("Open a SKILL.md") }
    }
    problem?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
    Text("Skills made for Claude work here too, if they're only a SKILL.md: Swarm doesn't take scripts and other files that come with one. Models do what a skill says, so read one from someone else before you add it.", style = MaterialTheme.typography.bodySmall, color = quiet)
    // Gone once it's deleted, here or on another device.
    opened?.let { id -> skills.firstOrNull { it.id == id } }?.let { skill ->
        SkillPopup(skill, swarm, { opened = null }) { opened = null; writing = it }
    }
    writing?.let { start -> key(start.id) { SkillEditor(start, skills.any { it.id == start.id }, swarm) { writing = null } } }
}

@Composable
private fun SkillPopup(skill: Skill, swarm: SwarmController, onClose: () -> Unit, onEdit: (Skill) -> Unit) {
    var deleting by remember { mutableStateOf(false) }
    Popup(
        skill.name, onClose, if (skill.builtIn) "Make my own version" else "Edit",
        onAction = { onEdit(if (skill.builtIn) Skill(name = "My " + skill.name.replaceFirstChar { it.lowercase() }, about = skill.about, text = skill.text) else skill) },
        other = if (skill.builtIn) null else "Delete", onOther = { deleting = true }, danger = true,
    ) {
        Text(skill.about, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (skill.builtIn) Text("This one comes with Swarm and changes with its updates. If you make your own version, turn this one off.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        SelectionContainer { Text(skill.text, style = MaterialTheme.typography.bodyMedium) }
    }
    if (deleting) AlertDialog(
        onDismissRequest = { deleting = false },
        title = { Text("Delete \"${skill.name}\"?") },
        text = { Text("It goes from your other devices that share chats too.") },
        confirmButton = { TextButton({ deleting = false; swarm.deleteSkill(skill.id); onClose() }) { Text("Delete", color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton({ deleting = false }) { Text("Cancel") } },
    )
}

@Composable
fun SkillEditor(start: Skill, exists: Boolean, swarm: SwarmController, onClose: () -> Unit) {
    var name by remember { mutableStateOf(start.name) }
    var about by remember { mutableStateOf(start.about) }
    var text by remember { mutableStateOf(start.text) }
    var problem by remember { mutableStateOf<String?>(null) }
    val shape = RoundedCornerShape(14.dp)
    Popup(
        if (exists) "Change skill" else "New skill", onClose, "Save", name.isNotBlank() && about.isNotBlank() && text.isNotBlank(),
        { try { swarm.saveSkill(name, about, text, start.id.takeIf { exists }); onClose() } catch (e: ChatException) { problem = e.message } }, "Cancel",
        // Closing by a stray press would lose what was typed.
        stray = false,
    ) {
        problem?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
        OutlinedTextField(name, { name = it.take(Skill.MAX_NAME) }, Modifier.fillMaxWidth(), shape = shape, singleLine = true, label = { Text("Name") }, placeholder = { Text("Write a change request") })
        OutlinedTextField(
            about, { about = it.take(Skill.MAX_ABOUT) }, Modifier.fillMaxWidth(), shape = shape, minLines = 2, maxLines = 5, label = { Text("When to use it") },
            placeholder = { Text("For writing up a change to a server or service before it's made.") },
        )
        Text("Models see these two in every chat, and pick the skill by them. They read the rest once they use it.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth().heightIn(min = 220.dp, max = 460.dp), shape = shape, label = { Text("Instructions") }, placeholder = { Text("1. Ask what's changing and when.\n2. List the risks, and how to undo it.") })
        if (text.length > Skill.MAX_TEXT) Text("That's ${text.length - Skill.MAX_TEXT} letters too long.", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    }
}

/** Picks one of the skills that are on, for the next message. */
@Composable
fun SkillPicker(skills: List<Skill>, onManage: () -> Unit, onPick: (Skill) -> Unit, onClose: () -> Unit) {
    Popup("Use a skill", onClose, other = "Manage skills", onOther = { onClose(); onManage() }) {
        if (skills.isEmpty()) Text("They're all off. Turn one on or write your own in Settings.", style = MaterialTheme.typography.bodyMedium)
        else {
            Text("Models that can use tools pick these up by themselves when a job calls for one. Pick one here to be sure, or for a model without tools.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Panel {
                skills.forEachIndexed { i, skill ->
                    if (i > 0) Line()
                    OpenRow(skill.name, skill.about, { onPick(skill); onClose() }, start = { Tile(Icons.Outlined.School, 34.dp) }, end = {})
                }
            }
        }
    }
}
