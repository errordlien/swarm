package app.swarm.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.unit.dp
import app.swarm.core.ChatException
import app.swarm.core.CloudAccount
import app.swarm.core.CloudService
import app.swarm.core.FolderKind
import app.swarm.core.HeldFolder
import app.swarm.core.ProjectFolder
import app.swarm.core.SwarmController
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Signs in to a cloud drive and picks a folder there. [same] is one that's linked already, for this device to reach by itself. */
@Composable
internal fun CloudFolderDialog(first: FolderKind, same: ProjectFolder?, swarm: SwarmController, platform: Platform, onClose: () -> Unit, onLinked: (ProjectFolder) -> Unit) {
    val scope = rememberCoroutineScope()
    var service by remember { mutableStateOf(CloudService.of(first) ?: CloudService.ONEDRIVE) }
    var client by remember { mutableStateOf("") }
    var secret by remember { mutableStateOf("") }
    var readOnly by remember { mutableStateOf(same?.readOnly == true) }
    var account by remember { mutableStateOf<CloudAccount?>(null) }
    var path by remember { mutableStateOf("") }
    var inside by remember { mutableStateOf(emptyList<String>()) }
    var name by remember { mutableStateOf("") }
    var problem by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf<String?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }
    fun work(what: String, does: suspend () -> Unit) {
        problem = null
        busy = what
        job = scope.launch { try { does() } catch (e: ChatException) { problem = e.message } finally { busy = null } }
    }
    suspend fun look(at: CloudAccount, to: String) { inside = swarm.cloudFolders(service, at, to); path = to }
    // The first part says which service it is.
    val fixed = same?.where?.substringAfter('/', "")
    suspend fun use(it: CloudAccount) {
        if (fixed == null) look(it, "")
        account = it
    }
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    val signedIn = account
    AlertDialog(
        // Not by tapping beside it, as coming back from the browser can do.
        onDismissRequest = {},
        title = { Text(if (same != null) "Reach ${same.name} from here" else if (signedIn == null) "Link a cloud folder" else "Pick a folder") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (signedIn == null) Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (same == null) {
                        CloudService.entries.forEach { FilterChip(service == it, { service = it; client = ""; secret = ""; problem = null }, { Text(it.title) }, enabled = busy == null) }
                        ReadOnlySwitch(readOnly) { readOnly = it }
                    }
                    swarm.cloudAccounts(service).filter { it.writes || readOnly }.forEach { old ->
                        TextButton({ work("Opening ${service.title}") { use(old) } }, enabled = busy == null) { Text("Use ${old.who}") }
                    }
                    if (service.app == null) {
                        Text("${service.title} only lets in apps it knows, so you need to make one there once. ${service.steps}", color = quiet, style = MaterialTheme.typography.bodySmall)
                        TextButton({ platform.openUrl(service.registerAt) }) { Text("Open ${service.title}'s app page") }
                        OutlinedTextField(client, { client = it }, Modifier.fillMaxWidth(), enabled = busy == null, label = { Text(if (service == CloudService.DROPBOX) "App key" else "Client ID") }, singleLine = true)
                        if (service.secret) OutlinedTextField(secret, { secret = it }, Modifier.fillMaxWidth(), enabled = busy == null, label = { Text("Client secret") }, singleLine = true)
                    }
                    Text("You sign in on ${service.title}'s own page. The sign-in is saved encrypted on this device only.", color = quiet, style = MaterialTheme.typography.bodySmall)
                } else {
                    Text("${service.title} of ${signedIn.who}" + (fixed ?: path).let { if (it.isEmpty()) "" else "\n$it" }, color = quiet, style = MaterialTheme.typography.bodySmall)
                    if (fixed == null) {
                        if (path.isNotEmpty()) TextButton({ work("Opening") { look(signedIn, path.substringBeforeLast('/', "")) } }, enabled = busy == null) { Text("Up") }
                        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 260.dp).weight(1f, fill = false)) {
                            // A name with a / in it can't be part of a path.
                            items(inside.filter { '/' !in it && '\\' !in it }) { folder ->
                                Text(folder, Modifier.fillMaxWidth().clickable(enabled = busy == null) { work("Opening") { look(signedIn, if (path.isEmpty()) folder else "$path/$folder") } }.padding(vertical = 12.dp))
                            }
                        }
                        if (inside.isEmpty() && busy == null) Text("No folders in here.", color = quiet)
                        OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), enabled = busy == null, label = { Text("What the AI calls it") }, placeholder = { Text("The folder's own name") }, singleLine = true)
                    }
                }
                busy?.let { Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) { CircularProgressIndicator(Modifier.size(20.dp)); Text(it) } }
                problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            if (signedIn == null) TextButton({
                work("Waiting for you to sign in in your browser") { use(swarm.signInToCloud(service, service.app ?: client, secret.ifBlank { null }, writes = !readOnly, open = platform::openUrl)) }
            }, enabled = busy == null && (service.app != null || client.isNotBlank()) && (!service.secret || service.app != null || secret.isNotBlank())) { Text("Sign in") }
            else TextButton({
                work("Linking") {
                    val at = fixed ?: path
                    val called = name.ifBlank { at.substringAfterLast('/').ifEmpty { service.title } }
                    onLinked(swarm.holdFolder(called, HeldFolder(service.kind, at, readOnly, account = signedIn), if (at.isEmpty()) service.title else "${service.title}/$at", same = same))
                }
            }, enabled = busy == null) { Text(if (fixed == null && path.isEmpty()) "Link the whole drive" else "Link this folder") }
        },
        dismissButton = { TextButton({ job?.cancel(); onClose() }) { Text("Cancel") } },
    )
}
