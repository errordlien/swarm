package app.swarm.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.unit.dp
import app.swarm.core.NeedsClientException
import app.swarm.core.OwnClient
import app.swarm.core.ServerAccess
import app.swarm.core.ServerPreset
import app.swarm.core.SwarmController
import app.swarm.core.SwarmState
import app.swarm.core.ToolServer
import app.swarm.core.approvalPage
import app.swarm.core.isExposed
import app.swarm.core.normaliseServerUrl
import app.swarm.core.serverPresets
import kotlinx.coroutines.launch

/** The services Swarm knows, and a way to add any other. */
@Composable
internal fun ServerPicker(state: SwarmState, swarm: SwarmController, platform: Platform, onClose: () -> Unit) {
    var picked by remember { mutableStateOf<ServerPreset?>(null) }
    var custom by remember { mutableStateOf(false) }
    if (custom || picked != null) return ServerDialog(null, picked, state, swarm, platform, onClose)
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Add tools") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Entry("Your own server", "Any MCP server with a web address.") { custom = true }
                HorizontalDivider(Modifier.padding(vertical = 6.dp))
                Text("Services Swarm knows", Modifier.padding(vertical = 6.dp), style = MaterialTheme.typography.labelLarge, color = quiet)
                val have = state.settings.servers.mapNotNull { it.preset }.toSet()
                serverPresets.filter { it.id !in have || it.many }.forEach { preset -> Entry(preset.name, preset.about) { picked = preset } }
            }
        },
        confirmButton = { TextButton(onClose) { Text("Close") } },
    )
}

@Composable
private fun Entry(name: String, about: String, onClick: () -> Unit) {
    Column(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).padding(vertical = 10.dp)) {
        Text(name, style = MaterialTheme.typography.titleSmall)
        Text(about, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Adds a server, from [picked] or typed in, or changes [existing]. */
@Composable
internal fun ServerDialog(existing: ToolServer?, picked: ServerPreset?, state: SwarmState, swarm: SwarmController, platform: Platform, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    val preset = picked ?: serverPresets.firstOrNull { it.id == existing?.preset }
    val hasKey = existing != null && existing.id in state.withKey
    val signedIn = existing != null && existing.id + SwarmController.SIGN_IN in state.withKey
    var name by remember { mutableStateOf(existing?.name ?: preset?.name?.let { base -> generateSequence(1) { it + 1 }.map { if (it == 1) base else "$base $it" }.first { n -> state.settings.servers.none { it.name == n } } }.orEmpty()) }
    var address by remember { mutableStateOf(existing?.url ?: preset?.url.orEmpty()) }
    var key by remember { mutableStateOf("") }
    var clientId by remember { mutableStateOf(existing?.client?.id.orEmpty()) }
    var tenant by remember { mutableStateOf(existing?.client?.tenant.orEmpty()) }
    var asks by remember { mutableStateOf(existing?.asks ?: true) }
    var problem by remember { mutableStateOf<String?>(null) }
    var connecting by remember { mutableStateOf<SwarmController.Connecting?>(null) }
    var copied by remember { mutableStateOf(false) }
    var browser by remember { mutableStateOf(false) }
    var ownApp by remember { mutableStateOf((preset?.access == ServerAccess.OWN_APP && preset.app == null) || existing?.client != null) }
    val url = normaliseServerUrl(address)
    val same = url == existing?.url
    val takesKey = preset == null || preset.access == ServerAccess.KEY
    val missing = (preset?.access == ServerAccess.OWN_APP && ownApp && (clientId.isBlank() || (tenant.isBlank() && !preset.many))) || (preset?.access == ServerAccess.KEY && key.isBlank() && !(hasKey && same))
    val body = MaterialTheme.typography.bodyMedium
    fun connect(again: Boolean) {
        problem = null
        val named = name.trim().ifEmpty { url!!.substringAfter("://").substringBefore('/') }
        val client = if (ownApp && clientId.isNotBlank()) OwnClient(clientId, tenant.ifBlank { null }) else null
        val server = (existing ?: ToolServer(name = named, url = url!!, preset = preset?.id)).copy(name = named, url = url!!, asks = asks, client = client)
        val now = swarm.connect(server, key.ifBlank { null }, again) { page -> browser = true; platform.openUrl(page) }
        connecting = now
        scope.launch {
            val failed = now.result()
            connecting = null
            browser = false
            if (failed == null) return@launch onClose()
            problem = failed.message
            if (failed is NeedsClientException) ownApp = true
        }
    }
    // Android can close the screen while the person is in their browser. Signing in carries on without it.
    DisposableEffect(Unit) { onDispose { connecting?.watched = false } }
    fun leave() {
        connecting?.cancel()
        onClose()
    }
    AlertDialog(
        // A stray tap shouldn't undo a sign-in that's half done.
        onDismissRequest = { if (!browser) leave() },
        title = { Text(existing?.name ?: preset?.name ?: "Add your own server") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (preset != null) {
                    Text(preset.about, style = body)
                    val how = if (preset.app != null && !ownApp) preset.ready else preset.setup
                    if (how.isNotEmpty() && !hasKey && !signedIn) Text(how, style = body)
                    if (!ownApp && !signedIn) approvalPage(preset)?.let { page ->
                        TextButton({ platform.openUrl(page) }) { Text("I'm an admin: approve Swarm") }
                        TextButton({ platform.copy(page); copied = true }) { Text(if (copied) "Copied. Send it to your admin" else "Copy a link for my admin") }
                        Text("Approving ends on a blank page. Then sign in here.", style = body)
                    }
                    if (preset.app == null || ownApp) preset.help?.let { help -> TextButton({ platform.openUrl(help) }) { Text(if ("token" in help) "Make a token" else "How to set it up") } }
                    if (preset.access == ServerAccess.SIGN_IN && !signedIn) Text("You'll sign in on ${preset.name}'s own page, in your browser.", style = body)
                } else if (existing == null) {
                    Text("An MCP server gives models new tools. Only add ones you trust: they see what the model sends them. If it wants you to sign in, your browser will open.", style = body)
                }
                if (preset == null || preset.many) {
                    OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), label = { Text("Name") }, singleLine = true)
                }
                if (preset == null || preset.url == null) {
                    OutlinedTextField(
                        address, { address = it }, Modifier.fillMaxWidth(), label = { Text("Address") }, singleLine = true,
                        placeholder = { Text(preset?.example ?: "https://example.com/mcp") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                    )
                }
                if (takesKey) {
                    OutlinedTextField(
                        key, { key = it }, Modifier.fillMaxWidth(), singleLine = true,
                        label = { Text(if (hasKey && same) "Key (saved, type to replace)" else if (preset != null) "Token" else "Key (if it needs one)") },
                        visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                    )
                    if (hasKey && !same) Text("The address changed, so the saved key won't be used. Enter it again if this address needs one.", style = body)
                }
                if (ownApp) {
                    OutlinedTextField(clientId, { clientId = it.trim() }, Modifier.fillMaxWidth(), label = { Text("Client ID") }, singleLine = true)
                    if (preset?.access == ServerAccess.OWN_APP) OutlinedTextField(tenant, { tenant = it.trim() }, Modifier.fillMaxWidth(), label = { Text(if (preset.many) "Tenant ID (if it's for one organisation)" else "Tenant ID") }, singleLine = true)
                    else Text("Register an app with the service, as a desktop or public app that comes back to http://localhost, and put its client ID here.", style = body)
                }
                if (!ownApp && preset?.app != null && !browser) TextButton({ ownApp = true }) { Text("Use my organisation's own app") }
                if (url != null && isExposed(url)) Text("This address isn't encrypted. What's sent, and your key, could be read on the way. Use https if you can.", color = MaterialTheme.colorScheme.error, style = body)
                Row(Modifier.fillMaxWidth().toggleable(asks, role = Role.Switch) { asks = it }, verticalAlignment = Alignment.CenterVertically) {
                    Text("Ask before using its tools", Modifier.weight(1f))
                    Switch(asks, null)
                }
                if (!asks) Text("Models will use these tools on their own. A web page or file a model reads could trick it into misusing them.", style = body, color = MaterialTheme.colorScheme.error)
                if (browser) Text("Finish signing in in your browser, then come back here.", style = body, color = MaterialTheme.colorScheme.primary)
                problem?.let { Text(it, color = MaterialTheme.colorScheme.error, style = body) }
                // Some let anyone see their tools, and only ask when one is used.
                if (existing != null && !hasKey && !browser && preset?.access != ServerAccess.OPEN && preset?.access != ServerAccess.KEY) TextButton({ connect(true) }, enabled = connecting == null && url != null && !missing) { Text(if (signedIn) "Sign in again" else "Sign in") }
                if (existing != null) TextButton({ swarm.removeServer(existing.id); leave() }) { Text("Remove", color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(enabled = connecting == null && url != null && !missing, onClick = {
                connect(false)
            }) { Text(if (browser) "Waiting…" else if (connecting != null) "Checking…" else if (existing != null) "Check and save" else if (preset?.access == ServerAccess.SIGN_IN || preset?.access == ServerAccess.OWN_APP) "Sign in" else "Add") }
        },
        dismissButton = { TextButton(::leave) { Text("Cancel") } },
    )
}
