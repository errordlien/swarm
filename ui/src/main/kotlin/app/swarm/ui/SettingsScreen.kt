package app.swarm.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Card
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import app.swarm.core.ChatException
import app.swarm.core.NoModelListException
import app.swarm.core.Provider
import app.swarm.core.SwarmController
import app.swarm.core.SwarmState
import app.swarm.core.ToolServer
import app.swarm.core.isExposed
import app.swarm.core.normaliseBaseUrl
import app.swarm.core.providerPresets
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(state: SwarmState, swarm: SwarmController, platform: Platform, onClose: () -> Unit) {
    var editing by remember { mutableStateOf<Provider?>(null) }
    var adding by remember { mutableStateOf(false) }
    var changing by remember { mutableStateOf<ToolServer?>(null) }
    var connecting by remember { mutableStateOf(false) }
    var instructions by remember { mutableStateOf(state.settings.instructions) }
    LaunchedEffect(Unit) { swarm.checkOffers() }
    // Changed on another device while this was open.
    LaunchedEffect(state.settings.instructions) { instructions = swarm.state.value.settings.instructions }
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Column(Modifier.widthIn(max = 640.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Settings", Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall)
                IconButton(onClose) { Icon(Icons.Outlined.Close, "Close settings") }
            }
            Text("Providers", style = MaterialTheme.typography.titleMedium)
            Text("Where your models run. API keys are encrypted on this device and only sent to their own provider.", color = quiet)
            state.settings.providers.forEach { provider ->
                Card(Modifier.fillMaxWidth().clickable { editing = provider }) {
                    Column(Modifier.padding(16.dp)) {
                        Text(provider.name, style = MaterialTheme.typography.titleSmall)
                        Text(provider.baseUrl, style = MaterialTheme.typography.bodyMedium, color = quiet)
                        val count = state.settings.models[provider.id].orEmpty().size
                        Text("$count ${if (count == 1) "model" else "models"}" + if (provider.id in state.withKey) ", key saved" else "", style = MaterialTheme.typography.bodySmall, color = quiet)
                    }
                }
            }
            FilledTonalButton({ adding = true }) { Text("Add a provider") }

            DevicesSection(state, swarm, platform)
            AccountSection(state, swarm, platform)

            Text("Tools", Modifier.padding(top = 16.dp), style = MaterialTheme.typography.titleMedium)
            Text("What models can do besides talk, if they support it." + if (platform.isDesktop) " To let one work with files and run commands on this PC, pick a folder beside the message box." else "", color = quiet)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Read web pages, asking first for each site unless a search found it", Modifier.weight(1f))
                Switch(state.settings.webPages, swarm::allowWebPages)
            }
            val offers = listOfNotNull("run code".takeIf { state.offers.code }, "search the web".takeIf { state.offers.search }).joinToString(" and ")
            if (offers.isNotEmpty()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).padding(end = 12.dp)) {
                        Text("Use your Honeycomb to $offers")
                        Text(
                            listOfNotNull(
                                "Code, and the files it works on, are sent there without the encryption your saved chats have, and deleted afterwards.".takeIf { state.offers.code },
                                "Searches go through it to several search engines.".takeIf { state.offers.search },
                            ).joinToString(" "),
                            style = MaterialTheme.typography.bodySmall, color = quiet,
                        )
                    }
                    Switch(state.settings.serverTools, swarm::useServerTools)
                }
            } else if (!state.searches) {
                Text("To search the web, turn on AI tools in your Honeycomb and sign in with Matrix above, or add Exa or Tavily below.", color = quiet, style = MaterialTheme.typography.bodySmall)
            }
            if (swarm.runsCode && !(state.offers.code && state.settings.serverTools)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).padding(end = 12.dp)) {
                        Text("Run code on this device")
                        Text(
                            "For calculations, charts and data. It runs in a sandbox without internet or access to your files. The first time, Swarm downloads Python (about 6 MB), and packages like pandas as they're needed.",
                            style = MaterialTheme.typography.bodySmall, color = quiet,
                        )
                    }
                    Switch(state.settings.localCode, swarm::runCodeHere)
                }
            }
            ImageModelRow(state, swarm)
            state.settings.servers.forEach { server ->
                Card(Modifier.fillMaxWidth().clickable { changing = server }) {
                    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(server.name, style = MaterialTheme.typography.titleSmall)
                            if (server.preset == null || server.preset == "home-assistant") Text(server.url, style = MaterialTheme.typography.bodyMedium, color = quiet)
                            Text(if (server.tools.isEmpty()) "Open this to connect it on this device" else "${server.tools.size} ${if (server.tools.size == 1) "tool" else "tools"}, " + if (server.asks) "asks first" else "doesn't ask", style = MaterialTheme.typography.bodySmall, color = quiet)
                        }
                        Switch(server.on, { swarm.switchServer(server.id, it) })
                    }
                }
            }
            if (state.settings.servers.filter { it.on }.sumOf { it.tools.size } > SwarmController.MAX_TOOLS - 10) {
                Text("That's more tools than models can take at once, so some will be left out. Switch off a server you don't need.", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
            }
            FilledTonalButton({ connecting = true }) { Text("Add tools (MCP)") }

            Text("Instructions", Modifier.padding(top = 16.dp), style = MaterialTheme.typography.titleMedium)
            Text("Sent with every chat, on top of your message.", color = quiet)
            OutlinedTextField(
                instructions, { instructions = it; swarm.setInstructions(it) }, Modifier.fillMaxWidth().heightIn(min = 120.dp, max = 320.dp),
                placeholder = { Text("Use Australian English. Keep answers short.") },
            )
            MemorySection(state, swarm, platform)
            Text("Appearance", Modifier.padding(top = 16.dp), style = MaterialTheme.typography.titleMedium)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(null to "Like this device", "light" to "Light", "dark" to "Dark").forEach { (theme, name) ->
                    FilterChip(state.settings.theme == theme, { swarm.setTheme(theme) }, { Text(name) })
                }
            }
            Text("Swarm ${platform.version}", Modifier.padding(top = 16.dp), style = MaterialTheme.typography.bodySmall, color = quiet)
        }
    }
    if (adding) ProviderDialog(null, false, swarm) { adding = false }
    if (connecting) ServerPicker(state, swarm, platform) { connecting = false }
    changing?.let { ServerDialog(it, null, state, swarm, platform) { changing = null } }
    editing?.let { ProviderDialog(it, it.id in state.withKey, swarm) { editing = null } }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProviderDialog(existing: Provider?, hasKey: Boolean, swarm: SwarmController, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf(existing?.name.orEmpty()) }
    var address by remember { mutableStateOf(existing?.baseUrl.orEmpty()) }
    var key by remember { mutableStateOf("") }
    var hint by remember { mutableStateOf<String?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    var unlisted by remember { mutableStateOf(false) }
    var checking by remember { mutableStateOf(false) }
    val url = normaliseBaseUrl(address)
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(if (existing == null) "Add a provider" else existing.name) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (existing == null) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        providerPresets.forEach { preset ->
                            AssistChip({ name = preset.name; address = preset.baseUrl; unlisted = false; hint = preset.hint; problem = null }, { Text(preset.name) })
                        }
                    }
                }
                hint?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), label = { Text("Name") }, singleLine = true)
                OutlinedTextField(
                    address, { address = it; unlisted = false }, Modifier.fillMaxWidth(), label = { Text("Address") }, singleLine = true,
                    placeholder = { Text("192.168.1.20:11434") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                )
                if (url == null && address.isNotBlank()) Text("Type an address like 192.168.1.20:11434 or https://example.com/v1, with no key or question mark in it.", style = MaterialTheme.typography.bodyMedium)
                val sameAddress = url == existing?.baseUrl
                OutlinedTextField(
                    key, { key = it }, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text(if (hasKey && sameAddress) "API key (saved, type to replace)" else "API key (if it needs one)") },
                    visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                )
                if (hasKey && !sameAddress) Text("The address changed, so the saved key won't be used. Enter it again if this address needs one.", style = MaterialTheme.typography.bodyMedium)
                if (url != null && isExposed(url)) Text("This address isn't encrypted. Your chats and key could be read on the way. Use https if you can.", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                problem?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
                if (existing != null) TextButton({ swarm.removeProvider(existing.id); onClose() }) { Text("Remove provider", color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(enabled = !checking && url != null, onClick = {
                checking = true
                problem = null
                scope.launch {
                    try {
                        val provider = Provider(existing?.id ?: app.swarm.core.newId(), name.trim().ifEmpty { url!!.substringAfter("://").substringBefore('/') }, url!!)
                        swarm.saveProvider(provider, key.ifBlank { null }, unlisted)
                        onClose()
                    } catch (e: ChatException) {
                        problem = e.message
                        unlisted = e is NoModelListException
                    } finally {
                        checking = false
                    }
                }
            }) { Text(if (checking) "Checking…" else if (unlisted) "Save anyway" else "Check and save") }
        },
        dismissButton = { TextButton(onClose) { Text("Cancel") } },
    )
}
