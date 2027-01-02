package app.swarm.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Devices
import androidx.compose.material.icons.outlined.LinkOff
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import app.swarm.core.Device
import app.swarm.core.DeviceCard
import app.swarm.core.SwarmController
import app.swarm.core.SwarmState
import app.swarm.core.qrCode
import app.swarm.core.visible
import kotlinx.coroutines.launch

@Composable
fun DevicesSection(state: SwarmState, swarm: SwarmController, platform: Platform) {
    val scope = rememberCoroutineScope()
    var linking by remember { mutableStateOf(false) }
    var unlinking by remember { mutableStateOf<Device?>(null) }
    var removing by remember { mutableStateOf<DeviceCard?>(null) }
    var showHidden by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf(swarm.deviceName) }
    val listed = state.settings.known.map { it.id }.toSet()
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    LaunchedEffect(Unit) { swarm.refreshDevices() }

    OutlinedTextField(name, { name = it; swarm.nameDevice(it) }, Modifier.fillMaxWidth(), label = { Text("This device's name") }, singleLine = true, shape = RoundedCornerShape(14.dp))
    if (state.settings.hive != null) Panel {
        SwitchRow(
            "Link my devices automatically", state.settings.linksItself,
            if (state.settings.hive?.sealed == true) "Every Swarm that's verified in your Matrix account links with this one, with no code to scan. Your assistant on a server counts too."
            else "This starts once this device is verified. See Account and sync.",
        ) { swarm.linkByItself(it) }
    }
    if (state.shutOut) Text("Your server is closed with a key from your Matrix account that this device doesn't have. Verify this device under Account and sync, and it lets you in.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
    state.settings.devices.forEach { device ->
        Panel {
            Row(Modifier.padding(start = 14.dp, end = 8.dp, top = 12.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Tile(Icons.Outlined.Devices, 38.dp)
                Column(Modifier.weight(1f)) {
                    Text(visible(device.name), style = MaterialTheme.typography.titleSmall)
                    val count = device.offers.sumOf { it.models.size }
                    val status = when (state.reached[device.id]) { true -> "Connected"; false -> "Not answering"; null -> "Looking for it" }
                    if (device.id == state.home?.id) Text("Does the work for all your devices", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                    Text("$status, $count ${if (count == 1) "model" else "models"}", style = MaterialTheme.typography.bodySmall, color = quiet)
                }
                IconButton({ unlinking = device }) { if (device.id in listed) Icon(Icons.Outlined.VisibilityOff, "Hide ${device.name}") else Icon(Icons.Outlined.LinkOff, "Unlink ${device.name}") }
            }
            if (device.home) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                val on = state.settings.homeDevice?.id == device.id
                SwitchRow("Does the work for this device", on, if (on) null else "Your chats, settings, keys and sign-ins move there. Only turn this on for your own server.") { swarm.useHome(device.id, it) }
            }
            if (!state.sharesThroughServer(device) || device.home) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                SwitchRow("Same chats, projects and memory on both", device.chats) { swarm.syncChats(device.id, it) }
            }
            if (platform.isDesktop || state.settings.held.isNotEmpty()) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                SwitchRow(if (device.id == state.home?.id) (if (platform.isDesktop) "Can use this PC's folders, network and the AI's browser" else "Can use this device's folders and network") else if (platform.isDesktop) "Can use this PC's folders and the AI's browser" else "Can use this device's folders", device.folderAccess, if (device.folderAccess) null else "Off until you allow it, because it linked by itself.".takeIf { device.auto }) { swarm.allowFolders(device.id, it) }
            }
        }
    }
    val hidden = state.settings.known.filter { it.id in state.settings.hidden }
    if (hidden.isNotEmpty()) {
        TextButton({ showHidden = !showHidden }) { Text(if (showHidden) "Close hidden devices" else "Hidden devices (${hidden.size})") }
        if (showHidden) hidden.forEach { card ->
            Panel {
                Row(Modifier.padding(start = 14.dp, end = 8.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(visible(card.name), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                    TextButton({ swarm.showDevice(card.id) }) { Text("Show") }
                    TextButton({ removing = card }) { Text("Remove", color = MaterialTheme.colorScheme.error) }
                }
            }
        }
    }
    if (state.hosting > 0) Text("Working on ${state.hosting} ${if (state.hosting == 1) "reply" else "replies"} for a linked device.", color = MaterialTheme.colorScheme.primary)
    FilledTonalButton({ linking = true; swarm.invite() }) { Text(if (state.settings.hive == null) "Link a device" else "Link with a code") }

    if (platform.isDesktop && state.settings.devices.isNotEmpty()) {
        Text("Folders linked devices can work in", Modifier.padding(top = 14.dp), style = MaterialTheme.typography.titleMedium)
        Text("From your phone, the AI can read these folders. It asks you there before it changes a file or runs a command here. Commands can reach the rest of this PC.", style = MaterialTheme.typography.bodyMedium, color = quiet)
        state.settings.sharedFolders.forEach { folder ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(folder, Modifier.weight(1f))
                IconButton({ swarm.shareFolder(folder, false) }) { Icon(Icons.Outlined.Close, "Stop allowing $folder") }
            }
        }
        FilledTonalButton({ scope.launch { platform.pickFolder()?.let { swarm.shareFolder(it, true) } } }) { Text("Add a folder") }
    }

    if (linking) {
        // The other device has used the code, so there's nothing left to show.
        var shown by remember { mutableStateOf(false) }
        fun close() { linking = false; swarm.endInvite() }
        LaunchedEffect(state.code) { if (state.code != null) shown = true else if (shown) close() }
        LinkDialog(state.code, swarm, platform, ::close)
    }
    removing?.let { card ->
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text("Remove ${visible(card.name)} everywhere?") },
            text = { Text("For a device you no longer have. All your devices that linked with it by themselves drop it. If it was lost or stolen, also sign it out of your Matrix account, and change your API keys. Any you linked with a code have to be unlinked there.") },
            confirmButton = { TextButton({ swarm.removeDevice(card.id); removing = null }) { Text("Remove", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton({ removing = null }) { Text("Cancel") } },
        )
    }
    unlinking?.let { device ->
        val hide = device.id in listed
        AlertDialog(
            onDismissRequest = { unlinking = null },
            title = { Text("${if (hide) "Hide" else "Unlink"} ${visible(device.name)}?") },
            text = { Text(if (hide) "This device and that one stop using each other. Your other devices stay linked with both, so chats can still reach it through them, unless you hide it there too. You can show it again any time, under Hidden devices. Chats already on each one stay." else "The two devices won't be able to share chats, models or folders until you link them again. Chats already on each one stay.") },
            confirmButton = { TextButton({ swarm.unlink(device.id); unlinking = null }) { Text(if (hide) "Hide" else "Unlink", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton({ unlinking = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun LinkDialog(code: String?, swarm: SwarmController, platform: Platform, onClose: () -> Unit) {
    var typed by remember { mutableStateOf("") }
    Popup("Link a device", onClose, "Use pasted code", typed.isNotBlank(), { if (swarm.offered(typed)) onClose() }) {
        Text("Scan this with your phone's camera, with Swarm installed there. It works once, for ten minutes. Anyone who has it can read your chats and use this device's models, so don't share it.")
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (code == null) CircularProgressIndicator() else {
            QrCode(code)
            TextButton({ platform.copy(code) }) { Text("Copy the code instead") }
            }
        }
        OutlinedTextField(typed, { typed = it }, Modifier.fillMaxWidth(), label = { Text("Or paste the other device's code") }, singleLine = true)
    }
}

@Composable
private fun QrCode(text: String) {
    val rows = remember(text) { qrCode(text) }
    // Always dark on white: many cameras can't read it the other way round.
    Canvas(Modifier.size(264.dp).background(Color.White)) {
        val side = size.width / rows.size
        rows.forEachIndexed { y, row ->
            row.forEachIndexed { x, dark ->
                // A hair bigger, so no white lines show between squares.
                if (dark) drawRect(Color.Black, Offset(x * side, y * side), Size(side + 0.5f, side + 0.5f))
            }
        }
    }
}

/** Asks before taking a code, because any web page can hand one to the app. */
@Composable
fun InvitationDialog(swarm: SwarmController) {
    AlertDialog(
        onDismissRequest = swarm::declineInvitation,
        title = { Text("Link with this device?") },
        text = { Text("Only say yes if you just scanned or copied this code from your own device. Linked devices share your chats, each other's models and the folders you allow.") },
        confirmButton = { TextButton(swarm::acceptInvitation) { Text("Link") } },
        dismissButton = { TextButton(swarm::declineInvitation) { Text("Cancel") } },
    )
}
