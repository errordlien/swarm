package app.swarm.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.swarm.core.ChatException
import app.swarm.core.CloudService
import app.swarm.core.FolderKind
import app.swarm.core.HeldFolder
import app.swarm.core.NewServerException
import app.swarm.core.ProjectFolder
import app.swarm.core.SwarmController
import app.swarm.core.SwarmState
import app.swarm.core.TERMINAL
import app.swarm.core.codes
import app.swarm.core.away
import app.swarm.core.holders
import app.swarm.core.networkAddress
import app.swarm.core.whereabouts
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** The part of a project's page where folders are linked. */
@Composable
fun FolderLinks(links: List<ProjectFolder>, state: SwarmState, swarm: SwarmController, platform: Platform, onAdd: (ProjectFolder) -> Unit, onRemove: (ProjectFolder) -> Unit) {
    val scope = rememberCoroutineScope()
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    var picked by remember { mutableStateOf<PickedFolder?>(null) }
    // A network folder being set up, and the link it's for if other devices reach it already.
    var network by remember { mutableStateOf<Pair<FolderKind, ProjectFolder?>?>(null) }
    var cloud by remember { mutableStateOf<Pair<FolderKind, ProjectFolder?>?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    Text("Folders", Modifier.padding(start = 2.dp, top = 12.dp), style = MaterialTheme.typography.titleSmall)
    Text("The AI can look through these in every chat here, and asks before it changes a file. Nothing is copied: each folder stays where it is, and your linked devices use it through the device that set it up.", color = quiet, style = MaterialTheme.typography.bodyMedium)
    if (links.isNotEmpty()) Panel { links.forEachIndexed { i, folder ->
        if (i > 0) Line()
        val here = folder.id in state.settings.held
        Row(Modifier.padding(start = 14.dp, end = 4.dp, top = 10.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Tile(if (CloudService.of(folder.kind) != null) Icons.Outlined.Cloud else if (folder.kind == FolderKind.DEVICE) Icons.Outlined.FolderOpen else Icons.Outlined.Dns, 34.dp)
            Column(Modifier.weight(1f)) {
                Text(folder.name + if (folder.readOnly) " (read only)" else "", maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                val away = state.away(folder)
                Text(
                    folder.whereabouts(if (here) "this device" else folder.holders()) + away?.let { "\n$it" }.orEmpty(),
                    maxLines = 3, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = if (away == null) quiet else MaterialTheme.colorScheme.error,
                )
                swarm.signedOut(folder, state)?.let { account ->
                    TextButton({
                        problem = null
                        scope.launch {
                            try { swarm.signInToCloud(CloudService.of(folder.kind)!!, account.client, null, account.writes, account, platform::openUrl) } catch (e: ChatException) { problem = e.message }
                        }
                    }) { Text("Sign in again") }
                }
                if (!here && folder.kind != FolderKind.DEVICE && swarm.linksNetworkFolders) TextButton({ if (CloudService.of(folder.kind) != null) cloud = folder.kind to folder else network = folder.kind to folder }) { Text("Reach it from this device too") }
            }
            IconButton({ onRemove(folder) }) { Icon(Icons.Outlined.Close, "Unlink ${folder.name}", Modifier.size(18.dp)) }
        }
        if (folder.forTrees && state.codes(TERMINAL)) SwitchRow("A working copy for each thread", !folder.shared, "If it's a Git repository, threads work on branches of their own and don't get in each other's way") { onAdd(folder.copy(shared = !it)) }
    } }
    problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    if (swarm.linksOwnFolders || swarm.linksNetworkFolders) Panel {
        if (swarm.linksOwnFolders) OpenRow("On this device", "A folder it stays in, for your other devices too", {
            scope.launch {
                problem = null
                try { picked = platform.pickProjectFolder() } catch (e: ChatException) { problem = e.message }
            }
        }, start = { Icon(Icons.Outlined.FolderOpen, null, Modifier.size(20.dp), tint = quiet) }) { Icon(Icons.Outlined.Add, "Link a folder on this device", Modifier.size(20.dp), tint = quiet) }
        if (swarm.linksNetworkFolders) {
            if (swarm.linksOwnFolders) Line()
            OpenRow("On your network", "SMB, SFTP or WebDAV, like a NAS or Nextcloud", { problem = null; network = FolderKind.SMB to null }, start = { Icon(Icons.Outlined.Dns, null, Modifier.size(20.dp), tint = quiet) }) { Icon(Icons.Outlined.Add, "Link a network folder", Modifier.size(20.dp), tint = quiet) }
            Line()
            OpenRow("In the cloud", "OneDrive, Google Drive or Dropbox", { problem = null; cloud = FolderKind.ONEDRIVE to null }, start = { Icon(Icons.Outlined.Cloud, null, Modifier.size(20.dp), tint = quiet) }) { Icon(Icons.Outlined.Add, "Link a cloud folder", Modifier.size(20.dp), tint = quiet) }
        }
    }
    picked?.let { folder ->
        LinkFolderDialog(folder, onClose = { picked = null }) { name, readOnly ->
            picked = null
            scope.launch {
                try {
                    onAdd(swarm.holdFolder(name, HeldFolder(FolderKind.DEVICE, folder.address, readOnly), folder.where))
                } catch (e: ChatException) {
                    problem = e.message
                }
            }
        }
    }
    network?.let { (kind, same) -> NetworkFolderDialog(kind, same, swarm, onClose = { network = null }) { network = null; onAdd(it) } }
    cloud?.let { (kind, same) -> CloudFolderDialog(kind, same, swarm, platform, onClose = { cloud = null }) { cloud = null; onAdd(it) } }
}

/** Sets up a folder on another computer. [same] is one that's linked already, for this device to reach by itself. */
@Composable
internal fun NetworkFolderDialog(first: FolderKind, same: ProjectFolder?, swarm: SwarmController, onClose: () -> Unit, onLinked: (ProjectFolder) -> Unit) {
    val scope = rememberCoroutineScope()
    var kind by remember { mutableStateOf(first) }
    var address by remember { mutableStateOf(same?.where.orEmpty()) }
    var user by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var withKey by remember { mutableStateOf(false) }
    var key by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var readOnly by remember { mutableStateOf(same?.readOnly == true) }
    var problem by remember { mutableStateOf<String?>(null) }
    var newServer by remember { mutableStateOf<NewServerException?>(null) }
    var trying by remember { mutableStateOf<Job?>(null) }
    fun link(hostKey: String? = null) {
        problem = null
        newServer = null
        trying = scope.launch {
            try {
                val where = networkAddress(kind, address)
                val held = HeldFolder(kind, where, readOnly, user.trim().ifEmpty { null }, hostKey)
                val called = name.ifBlank { where.trimEnd('/').substringAfterLast('/') }
                onLinked(swarm.holdFolder(called, held, where, password.ifEmpty { null }, key.takeIf { withKey && kind == FolderKind.SFTP }, same))
            } catch (e: NewServerException) {
                newServer = e
            } catch (e: ChatException) {
                problem = e.message
            } finally {
                trying = null
            }
        }
    }
    val busy = trying != null
    Popup(
        if (same == null) "Link a network folder" else "Reach ${same.name} from here", { trying?.cancel(); onClose() }, if (newServer != null) "Trust and link" else "Link", !busy && address.isNotBlank(), { link(newServer?.key) }, "Cancel",
        // Not by tapping beside it, with all that typed.
        stray = false,
    ) {
        if (same == null) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(FolderKind.SMB to "SMB", FolderKind.SFTP to "SFTP", FolderKind.WEBDAV to "WebDAV").forEach { (it, label) ->
                FilterChip(kind == it, { kind = it; problem = null; newServer = null }, { Text(label) }, enabled = !busy)
            }
        }
        Text(
            when (kind) {
                FolderKind.SFTP -> "For Linux servers and anything else with SSH."
                FolderKind.WEBDAV -> "For Nextcloud, ownCloud and others. Nextcloud shows the address under Files settings, and wants an app password."
                else -> "For shares from Windows, Unraid, Synology and other NAS."
            }, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall,
        )
        val example = when (kind) { FolderKind.SFTP -> "server/mnt/user/photos"; FolderKind.WEBDAV -> "https://cloud.example.com/remote.php/dav/files/me"; else -> "tower/photos" }
        OutlinedTextField(address, { address = it; newServer = null }, Modifier.fillMaxWidth(), enabled = !busy && same == null, label = { Text("Address") }, placeholder = { Text(example) }, singleLine = true)
        OutlinedTextField(user, { user = it }, Modifier.fillMaxWidth(), enabled = !busy, label = { Text(if (kind == FolderKind.SMB) "User name (blank for a public share)" else "User name") }, singleLine = true)
        if (kind == FolderKind.SFTP) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(!withKey, { withKey = false }, { Text("Password") }, enabled = !busy)
            FilterChip(withKey, { withKey = true }, { Text("Private key") }, enabled = !busy)
        }
        val keyed = withKey && kind == FolderKind.SFTP
        if (keyed) OutlinedTextField(key, { key = it }, Modifier.fillMaxWidth(), enabled = !busy, label = { Text("Private key") }, placeholder = { Text("-----BEGIN OPENSSH PRIVATE KEY-----") }, maxLines = 4)
        OutlinedTextField(
            password, { password = it }, Modifier.fillMaxWidth(), enabled = !busy, label = { Text(if (keyed) "The key's passphrase, if it has one" else "Password") }, singleLine = true,
            visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        )
        Text("Saved encrypted on this device only.", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        if (same == null) {
            OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), enabled = !busy, label = { Text("What the AI calls it") }, placeholder = { Text("The folder's own name") }, singleLine = true)
            ReadOnlySwitch(readOnly) { readOnly = it }
        }
        if (busy) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) { CircularProgressIndicator(Modifier.size(20.dp)); Text("Connecting") }
        problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        newServer?.let { Text("Swarm hasn't seen this server before. If you can, check its fingerprint on the server itself. Then choose Trust and link.\n\n${it.fingerprint}") }
    }
}

@Composable
private fun LinkFolderDialog(folder: PickedFolder, onClose: () -> Unit, onLink: (String, Boolean) -> Unit) {
    var name by remember { mutableStateOf(folder.name) }
    var readOnly by remember { mutableStateOf(false) }
    Popup("Link this folder?", onClose, "Link", name.isNotBlank(), { onLink(name, readOnly) }, "Cancel") {
        Text(folder.where, style = MaterialTheme.typography.bodySmall)
        OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), label = { Text("What the AI calls it") }, singleLine = true)
        ReadOnlySwitch(readOnly) { readOnly = it }
    }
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
