package app.swarm.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import app.swarm.core.ChatException
import app.swarm.core.MicrosoftPart
import app.swarm.core.NeedsClientException
import app.swarm.core.OwnClient
import app.swarm.core.ServerAccess
import app.swarm.core.ServerPreset
import app.swarm.core.SwarmController
import app.swarm.core.SwarmState
import app.swarm.core.ToolServer
import app.swarm.core.approvalPage
import app.swarm.core.familyApp
import app.swarm.core.isExposed
import app.swarm.core.mailboxes
import app.swarm.core.microsoftParts
import app.swarm.core.normaliseServerUrl
import app.swarm.core.serverPresets
import kotlinx.coroutines.launch

/** The services Swarm knows, and a way to add any other. */
@Composable
internal fun ServerPicker(state: SwarmState, swarm: SwarmController, platform: Platform, onClose: () -> Unit) {
    var picked by remember { mutableStateOf<ServerPreset?>(null) }
    var custom by remember { mutableStateOf(false) }
    var program by remember { mutableStateOf(false) }
    if (program) return ProgramDialog(null, state, swarm, platform, onClose)
    if (custom || picked != null) return ServerDialog(null, picked, state, swarm, platform, onClose)
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    Popup("Add tools", onClose) {
        Panel {
            OpenRow("Your own server", "Any MCP server with a web address.", { custom = true }, start = { Tile(Icons.Outlined.Add, 34.dp) })
            if (swarm.runsPrograms) {
                Line()
                OpenRow("A program on this PC", "An MCP server you start with a command, like npx, uvx or docker.", { program = true }, start = { Tile(Icons.Outlined.Terminal, 34.dp) })
            }
        }
        if (!swarm.runsPrograms) Text("Servers that run as a program are added in Swarm on a PC. Chats here can use them while it's open there.", style = MaterialTheme.typography.bodySmall, color = quiet)
        Text("Services Swarm knows", Modifier.padding(top = 6.dp), style = MaterialTheme.typography.labelLarge, color = quiet)
        val have = state.settings.servers.mapNotNull { it.preset }.toSet()
        Panel {
            serverPresets.filter { it.id !in have || it.many }.forEachIndexed { i, preset ->
                if (i > 0) Line()
                OpenRow(preset.name, preset.about, { picked = preset }, start = { Tile(Icons.Outlined.Extension, 34.dp) })
            }
        }
    }
}

/** Adds a server, from [picked] or typed in, or changes [existing]. */
@Composable
internal fun ServerDialog(existing: ToolServer?, picked: ServerPreset?, state: SwarmState, swarm: SwarmController, platform: Platform, onClose: () -> Unit) {
    if (existing?.program != null) return ProgramDialog(existing, state, swarm, platform, onClose)
    val scope = rememberCoroutineScope()
    val preset = picked ?: serverPresets.firstOrNull { it.id == existing?.preset }
    val hasKey = existing != null && existing.id in state.withKey
    val signedIn = existing != null && state.signedInTo(existing.id)
    var name by remember { mutableStateOf(existing?.name ?: preset?.name?.let { base -> generateSequence(1) { it + 1 }.map { if (it == 1) base else "$base $it" }.first { n -> state.settings.servers.none { it.name == n } } }.orEmpty()) }
    var address by remember { mutableStateOf(existing?.url ?: preset?.url.orEmpty()) }
    var key by remember { mutableStateOf("") }
    var clientId by remember { mutableStateOf((if (existing != null) existing.client else familyApp(preset, state.settings.servers))?.id.orEmpty()) }
    var tenant by remember { mutableStateOf(existing?.client?.tenant.orEmpty()) }
    var secret by remember { mutableStateOf("") }
    // The same one each try, as it may have been saved with a mailbox that needs fixing.
    val fresh = remember { ToolServer(name = "", url = "", preset = preset?.id) }
    var shared by remember { mutableStateOf(existing?.mailboxes.orEmpty().joinToString("\n")) }
    var parts by remember { mutableStateOf(existing?.parts ?: if (preset?.parts == true) MicrosoftPart.USUAL else emptySet()) }
    // Microsoft is only asked for what the person didn't already say yes to.
    val more = signedIn && (microsoftParts(parts) - microsoftParts(existing.parts)).isNotEmpty()
    var added by remember { mutableStateOf<String?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    var connecting by remember { mutableStateOf<SwarmController.Connecting?>(null) }
    var copied by remember { mutableStateOf(false) }
    var browser by remember { mutableStateOf(false) }
    var ownApp by remember { mutableStateOf((preset?.access == ServerAccess.OWN_APP && preset.app == null) || existing?.client != null) }
    // Straight on to what it brought.
    added?.let { id -> state.settings.servers.firstOrNull { it.id == id } }?.let { return ToolPermissions(it, state, swarm, platform, onClose) }
    val url = normaliseServerUrl(address)
    val same = url == existing?.url
    val takesKey = preset == null || preset.access == ServerAccess.KEY
    val client = if (ownApp && clientId.isNotBlank()) OwnClient(clientId, tenant.ifBlank { null }) else null
    // A secret typed for one Google service does for the next.
    val hasSecret = url != null && swarm.hasAppSecret((existing ?: fresh).copy(url = url, client = client))
    val missing = (preset?.secret == true && secret.isBlank() && !hasSecret && !signedIn) || (preset?.access == ServerAccess.OWN_APP && ownApp && (clientId.isBlank() || (tenant.isBlank() && !preset.many))) || (preset?.access == ServerAccess.KEY && key.isBlank() && !(hasKey && same))
    val body = MaterialTheme.typography.bodyMedium
    fun connect(again: Boolean) {
        problem = null
        val boxes = try { if (preset?.mailboxes == true) mailboxes(shared) else emptyList() } catch (e: ChatException) { problem = e.message; return }
        val named = name.trim().ifEmpty { url!!.substringAfter("://").substringBefore('/') }
        val server = (existing ?: fresh).copy(name = named, url = url!!, client = client, mailboxes = boxes, parts = if (preset?.parts == true) parts else emptySet())
        val now = swarm.connect(server, key.ifBlank { null }, again, secret.ifBlank { null }) { page -> browser = true; platform.openUrl(page) }
        connecting = now
        scope.launch {
            val failed = now.result()
            connecting = null
            browser = false
            if (failed == null) return@launch if (existing == null) added = server.id else onClose()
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
    Popup(
        existing?.name ?: preset?.name ?: "Add your own server", ::leave,
        if (browser) "Waiting…" else if (connecting != null) "Checking…" else if (existing != null) "Check and save" else if (preset?.access == ServerAccess.SIGN_IN || preset?.access == ServerAccess.OWN_APP) "Sign in" else "Add",
        connecting == null && url != null && !missing, { connect(false) }, "Cancel",
        // A stray tap shouldn't undo a sign-in that's half done, or a token that's been pasted.
        stray = !browser && key.isEmpty() && secret.isEmpty() && shared == existing?.mailboxes.orEmpty().joinToString("\n") && clientId == existing?.client?.id.orEmpty() && (existing == null || parts == existing.parts),
    ) {
        if (preset != null) {
            Text(preset.about, style = body)
            val how = if (preset.app != null && !ownApp) preset.ready else preset.setup
            if (how.isNotEmpty() && !hasKey && !signedIn) Text(how, style = body)
            if (!ownApp && (!signedIn || more || (shared.isNotBlank() && existing?.mailboxes.isNullOrEmpty()))) approvalPage(preset, shared.isNotBlank(), microsoftParts(parts))?.let { page ->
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
        if (preset?.parts == true) {
            Text("It always reads your own mail, calendar and OneDrive. Turn on what else it may do. Each of these asks you first, unless you change that later.", style = body)
            Panel {
                MicrosoftPart.entries.filter { it != MicrosoftPart.CHANNELS || MicrosoftPart.TEAMS.name in parts }.forEachIndexed { i, part ->
                    if (i > 0) Line()
                    SwitchRow(part.title, part.name in parts, part.about, { on -> parts = if (on) parts + part.name else parts - part.name })
                }
            }
            if (more) Text("You'll sign in again to allow it. At work, an admin may have to approve it first.", style = body)
        }
        if (preset?.mailboxes == true) {
            OutlinedTextField(
                shared, { shared = it }, Modifier.fillMaxWidth(), label = { Text("Shared mailboxes (optional)") }, placeholder = { Text("support@example.com") }, minLines = 2, maxLines = 5,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, autoCorrectEnabled = false),
            )
            Text("One address per line, for mailboxes you can already open in Outlook. Work and school accounts only." + if (signedIn && shared.isNotBlank() && existing.mailboxes.isEmpty()) " You'll sign in again to allow it." else "", style = body)
        }
        if (takesKey) {
            OutlinedTextField(
                key, { key = it }, Modifier.fillMaxWidth(), singleLine = true,
                label = { Text(if (hasKey && same) "Key (saved, type to replace)" else if (preset != null) "Token" else "Key (if it needs one)") },
                visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
            )
            state.vault?.takeIf { it.count != null }?.let { Text("To keep the key in ${it.name}, write where it is there, like pass://Vault/Item/password.", style = body) }
            if (hasKey && !same) Text("The address changed, so the saved key won't be used. Enter it again if this address needs one.", style = body)
        }
        if (ownApp) {
            OutlinedTextField(clientId, { clientId = it.trim() }, Modifier.fillMaxWidth(), label = { Text("Client ID") }, singleLine = true)
            if (preset?.secret == true || (preset?.access != ServerAccess.OWN_APP && clientId.isNotBlank())) OutlinedTextField(
                secret, { secret = it.trim() }, Modifier.fillMaxWidth(), singleLine = true,
                label = { Text(if (hasSecret) "Client secret (saved, type to replace)" else if (preset?.secret == true) "Client secret" else "Client secret (if it has one)") },
                visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
            )
            if (preset?.secret == true) Text("The secret stays on this device and the server that does the work.", style = body)
            else if (preset?.access == ServerAccess.OWN_APP) OutlinedTextField(tenant, { tenant = it.trim() }, Modifier.fillMaxWidth(), label = { Text(if (preset.many) "Tenant ID (if it's for one organisation)" else "Tenant ID") }, singleLine = true)
            else Text("Register an app with the service, as a desktop or public app that comes back to http://localhost, and put its client ID here.", style = body)
        }
        if (!ownApp && preset?.app != null && !browser) TextButton({ ownApp = true }) { Text("Use my organisation's own app") }
        if (url != null && isExposed(url)) Text("This address isn't encrypted. What's sent, and your key, could be read on the way. Use https if you can.", color = MaterialTheme.colorScheme.error, style = body)
        if (existing == null) Text("Its tools ask you before each use. You can change that for each one once it's added.", style = body)
        if (browser) Text("Finish signing in in your browser, then come back here.", style = body, color = MaterialTheme.colorScheme.primary)
        problem?.let { Text(it, color = MaterialTheme.colorScheme.error, style = body) }
        // Some let anyone see their tools, and only ask when one is used.
        if (existing != null && !hasKey && !browser && preset?.access != ServerAccess.OPEN && preset?.access != ServerAccess.KEY) TextButton({ connect(true) }, enabled = connecting == null && url != null && !missing) { Text(if (signedIn) "Sign in again" else "Sign in") }
        if (existing != null) TextButton({ swarm.removeServer(existing.id); leave() }) { Text("Remove", color = MaterialTheme.colorScheme.error) }
    }
}
