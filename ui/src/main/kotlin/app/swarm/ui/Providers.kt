package app.swarm.ui

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.Computer
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import app.swarm.core.ChatException
import app.swarm.core.NoModelListException
import app.swarm.core.Provider
import app.swarm.core.ProviderPreset
import app.swarm.core.SettingsLock
import app.swarm.core.SwarmController
import app.swarm.core.SwarmState
import app.swarm.core.home
import app.swarm.core.isExposed
import app.swarm.core.isThisDevice
import app.swarm.core.modelGroups
import app.swarm.core.nameOf
import app.swarm.core.newId
import app.swarm.core.normaliseBaseUrl
import app.swarm.core.providerPresets
import kotlinx.coroutines.launch

/** The well-known service this is, if it's one. */
internal fun preset(provider: Provider): ProviderPreset? = providerPresets.firstOrNull { it.baseUrl == provider.baseUrl }

/** What it has, wherever it runs. */
private fun SwarmState.modelsOf(provider: Provider): List<String> = (settings.models[provider.id].orEmpty() + modelGroups.filter { g -> g.devices.any { d -> g.on(d, "")?.providerId == provider.id } }.flatMap { it.models }).distinct()

private fun SwarmState.place(id: String) = if (id == settings.me) "this device" else nameOf(id)

/** How a provider stands, in a line. */
internal fun providerLine(state: SwarmState, provider: Provider): String {
    val models = state.modelsOf(provider)
    val hidden = models.count { state.settings.hides(provider.id, it) }
    return listOfNotNull(
        if (models.isEmpty()) "No models found yet" else "${models.size} ${if (models.size == 1) "model" else "models"}" + if (hidden > 0) ", $hidden hidden" else "",
        if (provider.local) "on " + provider.on!!.joinToString(" and ") { state.place(it) } else null,
        "key saved".takeIf { provider.id in state.withKey },
    ).joinToString(", ")
}

/** Adds a provider, or changes one. A new one starts with the choice between a custom one and the well-known clouds. */
@Composable
fun ProviderDialog(existing: Provider?, state: SwarmState, swarm: SwarmController, onClose: () -> Unit) {
    var cloud by remember { mutableStateOf(existing?.let(::preset)) }
    var custom by remember { mutableStateOf(existing != null && cloud == null) }
    if (cloud != null || custom) ProviderForm(existing, cloud, state, swarm, onClose) else Popup("Add models", onClose) {
        Panel {
            OpenRow("Custom", "Ollama, LM Studio, or any other OpenAI-compatible address.", { custom = true }, { Tile(Icons.Outlined.Computer, 38.dp) })
            // One that's there already is changed in the list, and not added twice.
            providerPresets.filter { p -> state.settings.providers.none { it.baseUrl == p.baseUrl } }.forEach { one ->
                Line()
                OpenRow(one.name, one.hint, { cloud = one }, { Tile(Icons.Outlined.Cloud, 38.dp) })
            }
        }
    }
}

@Composable
private fun ProviderForm(existing: Provider?, cloud: ProviderPreset?, state: SwarmState, swarm: SwarmController, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    val body = MaterialTheme.typography.bodyMedium
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    val red = MaterialTheme.colorScheme.error
    var name by remember { mutableStateOf(existing?.name ?: cloud?.name.orEmpty()) }
    var address by remember { mutableStateOf(existing?.baseUrl ?: cloud?.baseUrl.orEmpty()) }
    var key by remember { mutableStateOf("") }
    var problem by remember { mutableStateOf<String?>(null) }
    var unlisted by remember { mutableStateOf(false) }
    var checking by remember { mutableStateOf(false) }
    var choosing by remember { mutableStateOf(false) }
    val url = normaliseBaseUrl(address)
    val hasKey = existing != null && existing.id in state.withKey

    LaunchedEffect(Unit) { try { swarm.thisDevice() } catch (e: ChatException) { problem = e.message } }
    val me = state.settings.me
    val shared = state.sync.lock == SettingsLock.OPEN
    /** Null until the person says, and then it goes by the address. */
    var ticked by remember { mutableStateOf<Boolean?>(existing?.on?.isNotEmpty()) }
    var chosen by remember { mutableStateOf<Set<String>?>(existing?.on?.toSet()?.ifEmpty { null }) }
    val ownMachine = url != null && isThisDevice(url)
    val local = cloud == null && (ownMachine || (ticked ?: (url != null && Provider(name = "", baseUrl = url).home)))
    val places = (listOfNotNull(me) + (if (shared) state.settings.known.map { it.id } else emptyList()) + existing?.on.orEmpty()).distinct()
    // One from before this could be said was open to all of them.
    val on = chosen ?: if (existing != null && !ownMachine) places.toSet() else setOfNotNull(me)

    fun save() {
        checking = true
        problem = null
        scope.launch {
            try {
                // Left as it was if nobody touched it, so it stays open to devices that come later.
                val devices = if (existing != null && existing.on == null && ticked == null && chosen == null && !ownMachine) null else if (local) places.filter { it in on }.sorted() else emptyList()
                swarm.saveProvider((existing ?: Provider(newId(), "", "")).copy(name = name.trim().ifEmpty { url!!.substringAfter("://").substringBefore('/') }, baseUrl = url!!, on = devices), key.ifBlank { null }, unlisted)
                onClose()
            } catch (e: ChatException) {
                problem = e.message
                unlisted = e is NoModelListException
            } finally {
                checking = false
            }
        }
    }
    val asked = !local || me == null || me in on
    Popup(
        existing?.name ?: cloud?.name ?: "Custom", onClose, if (checking) "Checking…" else if (unlisted) "Save anyway" else if (asked) "Check and save" else "Save",
        !checking && url != null && !(local && places.none { it in on }) && !(cloud != null && !hasKey && key.isBlank()), ::save, "Cancel",
        stray = address == (existing?.baseUrl ?: cloud?.baseUrl.orEmpty()) && key.isEmpty(),
    ) {
        if (existing != null) Panel {
            val models = state.modelsOf(existing)
            OpenRow("Choose which models to show", if (models.isEmpty()) "None found yet" else "${models.count { !state.settings.hides(existing.id, it) }} of ${models.size} shown", { choosing = true })
        }
        if (cloud != null && existing == null) Text(cloud.hint, style = body)
        if (cloud == null || existing != null) OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), label = { Text("Name") }, singleLine = true)
        if (cloud == null) {
            OutlinedTextField(
                address, { address = it; unlisted = false }, Modifier.fillMaxWidth(), label = { Text("Address") }, singleLine = true,
                placeholder = { Text("192.168.1.20:11434") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
            )
            if (url == null && address.isNotBlank()) Text("Type an address like localhost:11434 or https://example.com/v1, with no key or question mark in it.", style = body)
        }
        val sameAddress = url == existing?.baseUrl
        OutlinedTextField(
            key, { key = it }, Modifier.fillMaxWidth(), singleLine = true,
            label = { Text(if (hasKey && sameAddress) "API key (saved, type to replace)" else if (cloud != null) "API key" else "API key (if it needs one)") },
            visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
        )
        if (hasKey && !sameAddress) Text("The address changed, so the saved key won't be used. Enter it again if this address needs one.", style = body)
        if (cloud == null) Panel {
            SwitchRow("Local", local, if (ownMachine) "Localhost is always local: it's each device's own." else "It runs on your own hardware, and only the devices you tick can reach it. The others go through them.") { ticked = it }
            if (local) places.forEach { id ->
                Line()
                Row(
                    Modifier.fillMaxWidth().toggleable(id in on, role = Role.Checkbox) { chosen = if (it) on + id else on - id }.heightIn(min = 48.dp).padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(if (id == me) "This device (${swarm.deviceName})" else state.nameOf(id).replaceFirstChar { it.uppercase() }, Modifier.weight(1f), style = body)
                    Checkbox(id in on, null)
                }
            }
        }
        if (local && !shared) Text("To tick your other devices, sign in with Matrix under Account and sync, and verify this one.", style = body, color = quiet)
        if (local && !asked) Text("This device can't check the address. Its models show up once Swarm is open on a device you ticked.", style = body, color = quiet)
        if (url != null && isExposed(url)) Text("This address isn't encrypted. Your chats and key could be read on the way. Use https if you can.", color = red, style = body)
        problem?.let { Text(it, color = red, style = body) }
        if (existing != null) {
            state.settings.providers.firstOrNull { it.id != existing.id && it.baseUrl == existing.baseUrl }?.let { twin ->
                Text("${twin.name} has the same address, with another key.", style = body, color = quiet)
                TextButton({ swarm.mergeProvider(existing.id, twin.id); onClose() }) { Text("Use ${twin.name}'s key for both") }
            }
            TextButton({ swarm.removeProvider(existing.id); onClose() }) { Text(if (shared) "Remove from all your devices" else "Remove", color = red) }
        }
    }
    if (choosing && existing != null) ShownModels(existing, state, swarm) { choosing = false }
}

/** Which of a provider's models the pickers show. */
@Composable
fun ShownModels(provider: Provider, state: SwarmState, swarm: SwarmController, onClose: () -> Unit) {
    var query by remember { mutableStateOf("") }
    val models = remember(state.settings) { state.modelsOf(provider) }
    val hidden = models.count { state.settings.hides(provider.id, it) }
    Popup("Models from ${provider.name}", onClose, scrolls = false) {
        Text("Ones you turn off are left out wherever you pick a model, on all your devices. Chats that use one keep working.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        SearchBox(query, { query = it }, "Search models", Icons.Outlined.Search, Modifier.fillMaxWidth())
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("${models.size - hidden} of ${models.size} shown", Modifier.weight(1f), style = MaterialTheme.typography.labelMedium)
            TextButton({ swarm.hideModels(provider.id, false) }, enabled = hidden > 0) { Text("Show all") }
            TextButton({ swarm.hideModels(provider.id, true) }, enabled = hidden < models.size) { Text("Hide all") }
        }
        LazyColumn(Modifier.weight(1f, fill = false).fillMaxWidth()) {
            items(models.filter { it.contains(query.trim(), ignoreCase = true) }, key = { it }) { model ->
                SwitchRow(model, !state.settings.hides(provider.id, model)) { swarm.hideModel(provider.id, model, !it) }
            }
        }
    }
}
