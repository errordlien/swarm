package app.swarm.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Devices
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material.icons.outlined.SystemUpdateAlt
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.swarm.core.BrowserPlace
import app.swarm.core.ChatException
import app.swarm.core.HERE
import app.swarm.core.NoModelListException
import app.swarm.core.Provider
import app.swarm.core.SwarmController
import app.swarm.core.SwarmState
import app.swarm.core.isExposed
import app.swarm.core.normaliseBaseUrl
import app.swarm.core.providerPresets
import kotlinx.coroutines.launch

/** The parts of Settings, in the order they're listed. */
enum class SettingsPage(val title: String, val about: String, val icon: ImageVector) {
    MODELS("Models", "Where your models run. API keys are encrypted on this device and only sent to their own provider.", Icons.Outlined.AutoAwesome),
    TOOLS("Tools", "What models can do besides talk, if they support it.", Icons.Outlined.Build),
    PERSONAL("Instructions and memory", "What every chat knows from the start.", Icons.Outlined.Psychology),
    DEVICES("Devices", "Linked devices can use each other's models. The whole job runs on the device you pick, with its keys and tools, and only the reply comes back. Swarm has to be open on both.", Icons.Outlined.Devices),
    ACCOUNT("Account and sync", "Keep your settings the same everywhere you use Swarm, through your Matrix account.", Icons.Outlined.Sync),
    LOOK("Appearance", "Light or dark follows you to the other Hive apps if you're signed in with Matrix.", Icons.Outlined.Palette),
    UPDATES("Updates", "Swarm looks for a new version every few hours while it's open.", Icons.Outlined.SystemUpdateAlt),
}

/** Shows [page]. On a phone, null is the list of pages. */
@Composable
fun SettingsScreen(state: SwarmState, swarm: SwarmController, platform: Platform, page: SettingsPage?, onPage: (SettingsPage?) -> Unit, onClose: () -> Unit) {
    LaunchedEffect(Unit) { swarm.checkOffers() }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        if (maxWidth >= 720.dp) {
            val now = page ?: SettingsPage.MODELS
            Column(Modifier.fillMaxSize()) {
                Bar("Settings", null, onClose)
                Row(Modifier.weight(1f)) {
                    Column(Modifier.width(236.dp).verticalScroll(rememberScrollState()).padding(start = 12.dp, end = 4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        SettingsPage.entries.forEach { one ->
                            Row(
                                Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(if (one == now) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
                                    .selectable(one == now, role = Role.Tab) { onPage(one) }.heightIn(min = 42.dp).padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Icon(one.icon, null, Modifier.size(19.dp), tint = if (one == now) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(one.title, style = MaterialTheme.typography.labelLarge)
                            }
                        }
                        Text("Swarm ${platform.version}", Modifier.padding(12.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    PageBody(now, true, state, swarm, platform, Modifier.weight(1f))
                }
            }
        } else {
            val now = page
            platform.OnBack(now != null) { onPage(null) }
            Column(Modifier.fillMaxSize()) {
                Bar(now?.title ?: "Settings", if (now != null) ({ onPage(null) }) else null, onClose)
                if (now != null) PageBody(now, false, state, swarm, platform, Modifier.weight(1f))
                else Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    Panel {
                        SettingsPage.entries.forEachIndexed { i, one ->
                            if (i > 0) HorizontalDivider(Modifier.padding(start = 66.dp), color = MaterialTheme.colorScheme.outlineVariant)
                            Row(Modifier.fillMaxWidth().clickable(role = Role.Button) { onPage(one) }.padding(14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                                Tile(one.icon, 38.dp)
                                Column(Modifier.weight(1f)) {
                                    Text(one.title, style = MaterialTheme.typography.titleSmall)
                                    Text(summary(one, state, platform), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Icon(Icons.Outlined.ChevronRight, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                    Text("Swarm ${platform.version}", Modifier.padding(horizontal = 4.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

/** How a page stands, for the list on a phone. */
@Composable
private fun summary(page: SettingsPage, state: SwarmState, platform: Platform): String {
    val settings = state.settings
    return when (page) {
        SettingsPage.MODELS -> settings.providers.joinToString { it.name }.ifEmpty { "None connected yet" }
        SettingsPage.TOOLS -> settings.servers.filter { it.on }.joinToString { it.name }.ifEmpty { "Web pages, pictures, code and services" }
        SettingsPage.PERSONAL -> if (!settings.memory) "Memory is off" else if (state.notes.isEmpty()) "Nothing remembered yet" else if (state.notes.size == 1) "1 note" else "${state.notes.size} notes"
        SettingsPage.DEVICES -> settings.devices.joinToString { it.name }.ifEmpty { "None linked yet" }
        SettingsPage.ACCOUNT -> settings.hive?.userId ?: "Not signed in"
        SettingsPage.LOOK -> Themes.first { it.first == settings.theme || it.first == null && settings.theme !in setOf("light", "dark") }.second
        SettingsPage.UPDATES -> platform.updates?.let { updateSummary(it) } ?: "Version ${platform.version}"
    }
}

private val Themes = listOf("light" to "Light", "dark" to "Dark", null to "Like this device")

@Composable
private fun Bar(title: String, onBack: (() -> Unit)?, onClose: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(start = if (onBack == null) 24.dp else 8.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        if (onBack != null) IconButton(onBack) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "All settings") }
        Text(title, Modifier.weight(1f).padding(start = if (onBack == null) 0.dp else 4.dp), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleLarge)
        IconButton(onClose) { Icon(Icons.Outlined.Close, "Close settings") }
    }
}

@Composable
private fun PageBody(page: SettingsPage, titled: Boolean, state: SwarmState, swarm: SwarmController, platform: Platform, modifier: Modifier) {
    // Each page starts at its top.
    key(page) {
        Column(modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = if (titled) 28.dp else 16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Column(Modifier.widthIn(max = 640.dp).fillMaxWidth().padding(top = 8.dp, bottom = 32.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                if (titled) Text(page.title, style = MaterialTheme.typography.headlineSmall)
                Text(page.about, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                when (page) {
                    SettingsPage.MODELS -> ModelsPage(state, swarm)
                    SettingsPage.TOOLS -> ToolsPage(state, swarm, platform)
                    SettingsPage.PERSONAL -> PersonalPage(state, swarm, platform)
                    SettingsPage.DEVICES -> DevicesSection(state, swarm, platform)
                    SettingsPage.ACCOUNT -> AccountSection(state, swarm, platform)
                    SettingsPage.LOOK -> LookPage(state, swarm)
                    SettingsPage.UPDATES -> UpdatesPage(state, platform)
                }
            }
        }
    }
}

/** A provider or tool server, to open and change. */
@Composable
private fun Entry(icon: ImageVector, name: String, about: String, address: String? = null, onClick: () -> Unit, end: @Composable () -> Unit) {
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        Tile(icon, 38.dp)
        Column(Modifier.weight(1f)) {
            Text(name, style = MaterialTheme.typography.titleSmall)
            if (address != null) Text(address, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = quiet)
            Text(about, style = MaterialTheme.typography.bodySmall, color = quiet)
        }
        end()
    }
}

@Composable
private fun ModelsPage(state: SwarmState, swarm: SwarmController) {
    var editing by remember { mutableStateOf<Provider?>(null) }
    var adding by remember { mutableStateOf(false) }
    if (state.settings.providers.isNotEmpty()) Panel {
        state.settings.providers.forEachIndexed { i, provider ->
            if (i > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            val count = state.settings.models[provider.id].orEmpty().size
            Entry(Icons.Outlined.Storage, provider.name, "$count ${if (count == 1) "model" else "models"}" + if (provider.id in state.withKey) ", key saved" else "", provider.baseUrl, { editing = provider }) {
                Icon(Icons.Outlined.ChevronRight, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
    FilledTonalButton({ adding = true }) { Text("Add a provider") }
    Text("Pictures", Modifier.padding(top = 14.dp), style = MaterialTheme.typography.titleMedium)
    Panel { Box(Modifier.padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 12.dp)) { ImageModelRow(state, swarm) } }
    Text("Threads", Modifier.padding(top = 14.dp), style = MaterialTheme.typography.titleMedium)
    Text("In a project, the coordinator splits big jobs into threads that work side by side.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    ThreadLimit(state, swarm)
    if (adding) ProviderDialog(null, false, swarm) { adding = false }
    editing?.let { ProviderDialog(it, it.id in state.withKey, swarm) { editing = null } }
}

/** Where the AI's browser runs. Only what works now is offered, and what was picked before. */
@Composable
private fun BrowserChoice(state: SwarmState, swarm: SwarmController, platform: Platform) {
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    val scope = rememberCoroutineScope()
    val now = swarm.browserPlace(state)
    val places = swarm.browserPlaces(state)
    var showing by remember { mutableStateOf<String?>(null) }
    var emptying by remember { mutableStateOf<String?>(null) }
    var said by remember { mutableStateOf<String?>(null) }
    Text("The AI's browser", Modifier.padding(top = 14.dp), style = MaterialTheme.typography.titleMedium)
    Text("For sites the AI has to click through or fill in. You can watch, step in or stop it from the chat. You type passwords, codes and card details yourself, and the AI never sees them. It asks before it changes anything on a site, and every time before it sends, buys or deletes something.", style = MaterialTheme.typography.bodyMedium, color = quiet)
    if (places.isEmpty() && now == null) {
        Text("There's nowhere to run it at the moment. It needs Swarm open on a linked PC that lets this device use its browser, or a Honeycomb whose admin turned on the browser under AI tools.", style = MaterialTheme.typography.bodyMedium, color = quiet)
        return
    }
    Panel {
        val away = now?.takeIf { place -> places.none { it.id == place.id } }
        (places.map { it to true } + listOfNotNull(away?.let { BrowserPlace(it.id, it.name.replaceFirstChar(Char::uppercase)) to false })).forEach { (place, there) ->
            Picked(
                place.name, now?.id == place.id,
                when {
                    !there -> "Can't be reached now."
                    place.id == HERE -> "It has its own sign-ins, apart from the browser you normally use. Your linked devices can use it too, if you let them use this PC."
                    place.id == BrowserPlace.HONEYCOMB -> "You get one of your own there, so it works with your PC off. Your sign-ins are kept apart from everyone else's, but whoever runs the server could get at them."
                    else -> "In a window on that PC, while Swarm is open there. Its sign-ins stay there."
                },
            ) { swarm.pickBrowser(place.id) }
            Line()
        }
        Picked("Off", now == null, null) { swarm.pickBrowser(BrowserPlace.OFF) }
    }
    if (now != null && places.any { it.id == now.id }) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton({ showing = now.id }) { Text("Open it") }
        if (now.id == HERE || now.id == BrowserPlace.HONEYCOMB) TextButton({ emptying = now.id }) { Text("Delete what it keeps") }
    }
    said?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = quiet) }
    showing?.let { BrowserWindow(it, null, state, swarm, platform) { showing = null } }
    emptying?.let { place ->
        AlertDialog(
            onDismissRequest = { emptying = null },
            title = { Text("Delete what the browser keeps?") },
            text = { Text("It closes, and forgets every sign-in, cookie and site it has on ${state.browserOn(place)}. You'd have to sign in again there.") },
            confirmButton = { TextButton({
                emptying = null
                scope.launch { said = try { swarm.emptyBrowser(place); "Deleted." } catch (e: ChatException) { e.message } }
            }) { Text("Delete") } },
            dismissButton = { TextButton({ emptying = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun Picked(title: String, on: Boolean, about: String?, onPick: () -> Unit) {
    Row(Modifier.fillMaxWidth().selectable(on, role = Role.RadioButton, onClick = onPick).heightIn(min = 52.dp).padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        RadioButton(on, null)
        Column {
            Text(title, style = MaterialTheme.typography.titleSmall)
            about?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
    }
}

@Composable
private fun ToolsPage(state: SwarmState, swarm: SwarmController, platform: Platform) {
    var changing by remember { mutableStateOf<String?>(null) }
    var connecting by remember { mutableStateOf(false) }
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    val line = MaterialTheme.colorScheme.outlineVariant
    if (platform.isDesktop) Text("To let one work with files and run commands on this PC, press + beside the message box and pick a folder.", style = MaterialTheme.typography.bodyMedium, color = quiet)
    val offers = listOfNotNull((if (state.offers.office) "run code and work on documents" else "run code").takeIf { state.offers.code }, "search the web".takeIf { state.offers.search }).joinToString(if (state.offers.office) ", and " else " and ")
    Panel {
        SwitchRow("Do routine work without asking", state.settings.routine, "Reading public websites, changing files in a Git repository, everyday Git commands, and pushing to a branch of its own. It still asks about the main branch, your home network, passwords and keys, and anything it can't be sure of. Turn this off to be asked every time on this device.", swarm::allowRoutine)
        HorizontalDivider(color = line)
        SwitchRow("Read web pages", state.settings.webPages, if (state.settings.routine) "Asks first if an address could carry something out of the chat, or is on your own network." else "Asks first for each site, unless a search found it.", swarm::allowWebPages)
        if (offers.isNotEmpty()) {
            HorizontalDivider(color = line)
            SwitchRow(
                "Use your Honeycomb to $offers", state.settings.serverTools,
                listOfNotNull(
                    "Code, and the files it works on, are sent there without the encryption your saved chats have, and deleted ${if (state.offers.office) "within two hours of the last use" else "afterwards"}.".takeIf { state.offers.code },
                    "Code reaches the internet only to install packages, or when you allow it, and then only the sites you're shown.".takeIf { state.offers.code && state.offers.internet },
                    "Searches go through it to several search engines.".takeIf { state.offers.search },
                ).joinToString(" "),
                swarm::useServerTools,
            )
        }
        if (swarm.runsDocker) {
            HorizontalDivider(color = line)
            SwitchRow(
                "Run code in Docker on this PC", state.settings.dockerCode,
                state.dockerNote ?: ("For when your Honeycomb can't, here and on your linked devices. It's the same sandbox, with PowerShell, Terraform and LibreOffice. It can't see your files or your network, and reaches the internet only when you allow it. " +
                    "Needs Docker Desktop, and downloads about 1 GB."),
                swarm::useDocker,
            )
        }
        if (swarm.runsCode && !(state.offers.code && state.settings.serverTools)) {
            HorizontalDivider(color = line)
            SwitchRow(
                "Run code on this device", state.settings.localCode,
                "For calculations, charts and data. It runs in a sandbox without internet or access to your files. The first time, Swarm downloads Python (about 6 MB), and packages like pandas as they're needed.",
                swarm::runCodeHere,
            )
        }
    }
    if (swarm.canBrowse) BrowserChoice(state, swarm, platform)
    if (offers.isEmpty() && !state.searches) Text("To search the web, turn on AI tools in your Honeycomb and sign in with Matrix under Account and sync, or add Exa or Tavily below.", color = quiet, style = MaterialTheme.typography.bodySmall)
    Text("Services", Modifier.padding(top = 14.dp), style = MaterialTheme.typography.titleMedium)
    if (state.settings.servers.isEmpty()) Text("Connect Microsoft 365, GitHub, Home Assistant and others, or any MCP server.", style = MaterialTheme.typography.bodyMedium, color = quiet)
    else Panel {
        state.settings.servers.forEachIndexed { i, server ->
            if (i > 0) HorizontalDivider(color = line)
            Entry(
                Icons.Outlined.Extension, server.name,
                if (server.tools.isEmpty()) "Open this to connect it on this device" else toolsLine(server),
                server.url.takeIf { server.preset == null || server.preset == "home-assistant" }, { changing = server.id },
            ) { Switch(server.on, { swarm.switchServer(server.id, it) }) }
        }
    }
    if (state.settings.servers.filter { it.on }.sumOf { it.offered.size } > SwarmController.MAX_TOOLS - 10) {
        Text("That's more tools than models can take at once, so some will be left out. Open a service and turn off tools you don't need.", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
    }
    FilledTonalButton({ connecting = true }) { Text("Add tools (MCP)") }
    if (connecting) ServerPicker(state, swarm, platform) { connecting = false }
    // Gone once it's removed, here or on another device.
    changing?.let { id -> state.settings.servers.firstOrNull { it.id == id } }?.let { server ->
        val connected = remember(server.id) { server.tools.isNotEmpty() }
        if (connected) ToolPermissions(server, state, swarm, platform) { changing = null } else ServerDialog(server, null, state, swarm, platform) { changing = null }
    }
}

@Composable
private fun PersonalPage(state: SwarmState, swarm: SwarmController, platform: Platform) {
    var instructions by remember { mutableStateOf(state.settings.instructions) }
    // Changed on another device while this was open.
    LaunchedEffect(state.settings.instructions) { instructions = swarm.state.value.settings.instructions }
    Text("Instructions", Modifier.padding(top = 6.dp), style = MaterialTheme.typography.titleMedium)
    Text("Sent with every chat, on top of your message.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    OutlinedTextField(
        instructions, { instructions = it; swarm.setInstructions(it) }, Modifier.fillMaxWidth().heightIn(min = 120.dp, max = 320.dp),
        placeholder = { Text("Use Australian English. Keep answers short.") }, shape = RoundedCornerShape(16.dp),
    )
    MemorySection(state, swarm, platform)
}

/** Each theme as a small picture of the app in it. */
@Composable
private fun LookPage(state: SwarmState, swarm: SwarmController) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Themes.forEach { (theme, name) ->
            val on = state.settings.theme == theme
            val colors = MaterialTheme.colorScheme
            val shape = RoundedCornerShape(16.dp)
            Column(
                Modifier.weight(1f).clip(shape).border(if (on) 2.dp else 1.dp, if (on) colors.primary else colors.outlineVariant, shape).selectable(on, role = Role.RadioButton) { swarm.setTheme(theme) }.padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(Modifier.fillMaxWidth().height(84.dp).clip(RoundedCornerShape(10.dp))) {
                    if (theme != "dark") Sample(false)
                    if (theme != "light") Sample(true)
                }
                Text(name, Modifier.padding(horizontal = 2.dp), style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

@Composable
private fun RowScope.Sample(dark: Boolean) {
    val line = if (dark) Color(0xFF3A3447) else Color(0xFFDDD6E4)
    val shape = RoundedCornerShape(4.dp)
    Column(Modifier.weight(1f).fillMaxHeight().background(if (dark) Color(0xFF141219) else Color(0xFFF6F3F9)).padding(9.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(Modifier.align(Alignment.End).fillMaxWidth(0.5f).height(11.dp).clip(shape).background(line))
        Box(Modifier.fillMaxWidth(0.85f).height(5.dp).clip(shape).background(line))
        Box(Modifier.fillMaxWidth(0.6f).height(5.dp).clip(shape).background(line))
        Spacer(Modifier.weight(1f))
        Row(Modifier.fillMaxWidth().height(14.dp).clip(RoundedCornerShape(7.dp)).background(line).padding(2.dp), horizontalArrangement = Arrangement.End) { Box(Modifier.size(10.dp).clip(RoundedCornerShape(5.dp)).background(Look.honey)) }
    }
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
    fun save() {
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
    }
    Popup(
        if (existing == null) "Add a provider" else existing.name, onClose, if (checking) "Checking…" else if (unlisted) "Save anyway" else "Check and save", !checking && url != null, ::save, "Cancel",
        stray = address == existing?.baseUrl.orEmpty() && key.isEmpty(),
    ) {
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
}
