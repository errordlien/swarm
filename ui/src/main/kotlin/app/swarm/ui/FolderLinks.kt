package app.swarm.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.swarm.core.ChatException
import app.swarm.core.FolderKind
import app.swarm.core.HeldFolder
import app.swarm.core.ProjectFolder
import app.swarm.core.SwarmController
import app.swarm.core.SwarmState
import app.swarm.core.away
import app.swarm.core.holders
import kotlinx.coroutines.launch

/** The part of a project's dialog where folders are linked. */
@Composable
fun FolderLinks(links: List<ProjectFolder>, state: SwarmState, swarm: SwarmController, platform: Platform, onBusy: (Boolean) -> Unit, onAdd: (ProjectFolder) -> Unit, onRemove: (ProjectFolder) -> Unit) {
    val scope = rememberCoroutineScope()
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    var picked by remember { mutableStateOf<PickedFolder?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    Text("Folders", style = MaterialTheme.typography.titleSmall)
    Text("The AI can look through these in every chat here, and asks before it changes a file. Nothing is copied: each folder stays where it is, and your linked devices use it through the device that has it.", color = quiet, style = MaterialTheme.typography.bodySmall)
    links.forEach { folder ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(folder.name + if (folder.readOnly) " (read only)" else "", maxLines = 1, overflow = TextOverflow.Ellipsis)
                val away = state.away(folder)
                Text(
                    "${folder.where} on ${if (folder.id in state.settings.held) "this device" else folder.holders()}" + away?.let { "\n$it" }.orEmpty(),
                    maxLines = 3, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = if (away == null) quiet else MaterialTheme.colorScheme.error,
                )
            }
            IconButton({ onRemove(folder) }) { Icon(Icons.Outlined.Close, "Unlink ${folder.name}") }
        }
    }
    problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    if (swarm.linksOwnFolders) TextButton({
        scope.launch {
            problem = null
            try { picked = platform.pickProjectFolder() } catch (e: ChatException) { problem = e.message }
        }
    }) { Text("Link a folder on this device") }
    picked?.let { folder ->
        LinkFolderDialog(folder, onClose = { picked = null }) { name, readOnly ->
            picked = null
            scope.launch {
                onBusy(true)
                try {
                    onAdd(swarm.holdFolder(name, HeldFolder(FolderKind.DEVICE, folder.address, readOnly), folder.where))
                } catch (e: ChatException) {
                    problem = e.message
                } finally {
                    onBusy(false)
                }
            }
        }
    }
}

@Composable
private fun LinkFolderDialog(folder: PickedFolder, onClose: () -> Unit, onLink: (String, Boolean) -> Unit) {
    var name by remember { mutableStateOf(folder.name) }
    var readOnly by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Link this folder?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(folder.where, style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), label = { Text("What the AI calls it") }, singleLine = true)
                ReadOnlySwitch(readOnly) { readOnly = it }
            }
        },
        confirmButton = { TextButton({ onLink(name, readOnly) }, enabled = name.isNotBlank()) { Text("Link") } },
        dismissButton = { TextButton(onClose) { Text("Cancel") } },
    )
}

@Composable
internal fun ReadOnlySwitch(on: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(on, role = Role.Switch, onValueChange = onChange), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Read only")
            Text("The AI can't change files or run commands here", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
        Switch(on, null)
    }
}
