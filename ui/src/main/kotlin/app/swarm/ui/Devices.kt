package app.swarm.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.LinkOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import app.swarm.core.Device
import app.swarm.core.SwarmController
import app.swarm.core.SwarmState
import app.swarm.core.qrCode
import kotlinx.coroutines.launch

@Composable
fun DevicesSection(state: SwarmState, swarm: SwarmController, platform: Platform) {
    val scope = rememberCoroutineScope()
    var linking by remember { mutableStateOf(false) }
    var unlinking by remember { mutableStateOf<Device?>(null) }
    var name by remember { mutableStateOf(swarm.deviceName) }
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    LaunchedEffect(Unit) { swarm.refreshDevices() }

    Text("Devices", Modifier.padding(top = 16.dp), style = MaterialTheme.typography.titleMedium)
    Text("Linked devices can use each other's models. The whole job runs on the device you pick, with its keys and tools, and only the reply comes back. Chats are kept the same on both. Swarm has to be open on both for that.", color = quiet)
    OutlinedTextField(name, { name = it; swarm.nameDevice(it) }, Modifier.fillMaxWidth(), label = { Text("This device's name") }, singleLine = true)
    state.settings.devices.forEach { device ->
        Card(Modifier.fillMaxWidth()) {
            Row(Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(device.name, style = MaterialTheme.typography.titleSmall)
                    val count = device.offers.sumOf { it.models.size }
                    val status = when (state.reached[device.id]) { true -> "Connected"; false -> "Not answering"; null -> "Looking for it" }
                    Text("$status, $count ${if (count == 1) "model" else "models"}", style = MaterialTheme.typography.bodySmall, color = quiet)
                }
                IconButton({ unlinking = device }) { Icon(Icons.Outlined.LinkOff, "Unlink ${device.name}") }
            }
            Row(
                Modifier.fillMaxWidth().toggleable(device.chats, role = Role.Switch) { swarm.syncChats(device.id, it) }.padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Same chats, projects and memory on both", Modifier.weight(1f))
                Switch(device.chats, null)
            }
        }
    }
    if (state.hosting > 0) Text("Working on ${state.hosting} ${if (state.hosting == 1) "reply" else "replies"} for a linked device.", color = MaterialTheme.colorScheme.primary)
    FilledTonalButton({ linking = true; swarm.invite() }) { Text("Link a device") }

    if (platform.isDesktop && state.settings.devices.isNotEmpty()) {
        Text("Folders linked devices can work in", Modifier.padding(top = 8.dp), style = MaterialTheme.typography.titleSmall)
        Text("From your phone, the AI can read these folders. It asks you there before it changes a file or runs a command here. Commands can reach the rest of this PC.", color = quiet)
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
        val before = remember { state.settings.devices.size }
        fun close() { linking = false; swarm.endInvite() }
        LaunchedEffect(state.settings.devices.size) { if (state.settings.devices.size > before) close() }
        LinkDialog(state.code, swarm, platform, ::close)
    }
    unlinking?.let { device ->
        AlertDialog(
            onDismissRequest = { unlinking = null },
            title = { Text("Unlink ${device.name}?") },
            text = { Text("The two devices won't be able to share chats, models or folders until you link them again. Chats already on each one stay.") },
            confirmButton = { TextButton({ swarm.unlink(device.id); unlinking = null }) { Text("Unlink", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton({ unlinking = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun LinkDialog(code: String?, swarm: SwarmController, platform: Platform, onClose: () -> Unit) {
    var typed by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Link a device") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text("Scan this with your phone's camera, with Swarm installed there. It works once, for ten minutes. Anyone who has it can read your chats and use this device's models, so don't share it.")
                if (code == null) CircularProgressIndicator() else {
                    QrCode(code)
                    TextButton({ platform.copy(code) }) { Text("Copy the code instead") }
                }
                OutlinedTextField(typed, { typed = it }, Modifier.fillMaxWidth(), label = { Text("Or paste the other device's code") }, singleLine = true)
            }
        },
        confirmButton = { TextButton({ if (swarm.offered(typed)) onClose() }, enabled = typed.isNotBlank()) { Text("Use pasted code") } },
        dismissButton = { TextButton(onClose) { Text("Close") } },
    )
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
