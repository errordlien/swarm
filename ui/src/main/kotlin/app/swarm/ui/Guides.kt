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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Description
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
import app.swarm.core.Guide
import app.swarm.core.GuideNow
import app.swarm.core.Project
import app.swarm.core.SwarmController
import app.swarm.core.SwarmState
import app.swarm.core.builtInGuides
import app.swarm.core.guideIn
import app.swarm.core.sent
import kotlinx.coroutines.launch

/** The instruction files for every chat, or for those in [project], with a switch for each. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun GuidesSection(project: Project?, state: SwarmState, swarm: SwarmController, platform: Platform) {
    val scope = rememberCoroutineScope()
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    var opened by remember { mutableStateOf<String?>(null) }
    /** What the editor for a new one starts with. */
    var writing by remember { mutableStateOf<Guide?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    val all = state.guides(project)
    val sent = all.sent(project != null)
    Panel {
        all.forEachIndexed { i, now ->
            val guide = now.guide
            if (i > 0) Line()
            Row(Modifier.fillMaxWidth().clickable(role = Role.Button) { opened = guide.id }.padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Tile(Icons.Outlined.Description, 34.dp)
                Column(Modifier.weight(1f)) {
                    Text(guide.fileName, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                    Text(standing(now, project != null), style = MaterialTheme.typography.bodySmall, color = if (now.ownVersion || now.changed) MaterialTheme.colorScheme.primary else quiet)
                }
                Switch(guide.on, { swarm.switchGuide(guide.id, it, project?.id) })
            }
        }
    }
    val left = all.filter { it.guide.on && it !in sent }
    if (left.isNotEmpty()) Text("These don't fit with the others, so they aren't sent: ${left.joinToString { it.guide.fileName }}. Shorten one or turn one off.", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilledTonalButton({ writing = Guide(name = "") }) { Text("Write a file") }
        FilledTonalButton({
            problem = null
            scope.launch { try { platform.pickFiles { file -> writing = guideIn(file.name, file.bytes) } } catch (e: ChatException) { problem = e.message } }
        }) { Text("Open a .md file") }
    }
    problem?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
    // Gone once it's deleted, here or on another device.
    opened?.let { id -> all.firstOrNull { it.guide.id == id } }?.let { now -> key(now.guide.id) { GuideEditor(now.guide, now, project, swarm) { opened = null } } }
    writing?.let { start -> key(start.id) { GuideEditor(start, null, project, swarm) { writing = null } } }
}

/** Where a file comes from, in a few words. */
private fun standing(now: GuideNow, inProject: Boolean): String = when {
    now.newer -> "Changed by you. Swarm has a newer version"
    now.changed -> "Changed by you"
    now.ownVersion -> "This project's own version"
    now.general -> "Same as in Settings"
    inProject -> "Only in this project"
    now.guide.builtIn -> "Comes with Swarm"
    else -> "Yours"
}

/** Changes a file, or with no [now], adds one that starts as [start]. */
@Composable
fun GuideEditor(start: Guide, now: GuideNow?, project: Project?, swarm: SwarmController, onClose: () -> Unit) {
    var name by remember { mutableStateOf(start.name) }
    var text by remember { mutableStateOf(start.text) }
    var problem by remember { mutableStateOf<String?>(null) }
    var deleting by remember { mutableStateOf(false) }
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    val small = MaterialTheme.typography.bodySmall
    val general = now?.general == true
    val named = now != null && (general || now.guide.builtIn)
    val mine = now != null && !named
    val ours = if (project == null && now != null) builtInGuides.firstOrNull { it.id == now.guide.id }?.text else null
    Popup(
        if (now == null) "New instruction file" else start.fileName, onClose, if (general && !now!!.ownVersion) "Save for this project" else "Save",
        // A newer default can be turned down by saving what's there.
        name.isNotBlank() && text.isNotBlank() && text.length <= Guide.MAX_TEXT && (text.trim() != start.text.trim() || name != start.name || now == null || now.newer),
        { try { swarm.saveGuide(name, text, now?.guide?.id, project?.id); onClose() } catch (e: ChatException) { problem = e.message } },
        other = if (mine) "Delete" else "Cancel", onOther = { if (mine) deleting = true else onClose() }, danger = mine,
        // Closing by a stray press would lose what was typed.
        stray = false,
    ) {
        problem?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
        val about = when {
            general && now!!.ownVersion -> "This version is only for \"${project?.name}\". Other chats use the one in Settings."
            general -> "This is the one in Settings. If you change it here, this project gets a version of its own, and the one in Settings stays as it is."
            now?.newer == true -> "Swarm's version has changed since you changed this. Yours is still the one in use. Have a look at Swarm's below, then save the one you want."
            now != null && now.guide.builtIn && !now.changed -> "Comes with Swarm, and gets better with its updates. Once you change it, it stays the way you left it."
            else -> null
        }
        about?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = quiet) }
        if (!named) OutlinedTextField(name, { name = it.take(Guide.MAX_NAME) }, Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp), singleLine = true, label = { Text("Name") }, suffix = { Text(".md") }, placeholder = { Text("Emails") })
        OutlinedTextField(
            text, { text = it }, Modifier.fillMaxWidth().heightIn(min = 240.dp, max = 460.dp), shape = RoundedCornerShape(14.dp), label = { Text("Instructions") },
            placeholder = { Text("- Keep emails under ten lines.\n- Sign off with \"Cheers\" to people I know.") },
        )
        if (text.length > Guide.MAX_TEXT) Text("That's ${text.length - Guide.MAX_TEXT} letters too long.", color = MaterialTheme.colorScheme.error, style = small)
        else if (now == null) Text("Short files work best: they go with every message ${if (project == null) "you send" else "in this project"}, and small models at home have little room.", style = small, color = quiet)
        if (ours != null && text.trim() != ours) TextButton({ text = ours }) { Text("Show Swarm's version") }
        if (ours != null && text.trim() == ours && now!!.changed) TextButton({ text = start.text }) { Text("Show my version") }
        if (now?.ownVersion == true) TextButton({ swarm.dropGuide(now.guide.id, project?.id); onClose() }) { Text("Use the one in Settings again") }
    }
    if (deleting) AlertDialog(
        onDismissRequest = { deleting = false },
        title = { Text("Delete ${start.fileName}?") },
        text = { Text("It goes from your other devices that share chats too.") },
        confirmButton = { TextButton({ deleting = false; swarm.dropGuide(start.id, project?.id); onClose() }) { Text("Delete", color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton({ deleting = false }) { Text("Cancel") } },
    )
}
