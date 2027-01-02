package app.swarm.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import app.swarm.core.SwarmController
import app.swarm.core.SwarmState
import app.swarm.core.visible

private const val HELP = "https://proton.me/support/pass-access-tokens"

/** Connects the password manager: on the server that does the work, or on a device where its tool runs. */
@Composable
internal fun PasswordsSection(state: SwarmState, swarm: SwarmController, platform: Platform) {
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    val small = MaterialTheme.typography.bodySmall
    Text("Passwords", Modifier.padding(top = 14.dp), style = MaterialTheme.typography.titleMedium)
    val vault = state.vault
    val server = state.home?.let { visible(it.name) }
    if (vault == null) {
        Text(
            if (server != null) "$server hasn't said yet whether it can use a password manager. It may be out of reach, or need an update."
            else "Connect Proton Pass in Swarm on your PC. Chats that run there can use it, and ask you here first. Proton's tool for this doesn't run on a phone.",
            style = MaterialTheme.typography.bodyMedium, color = quiet,
        )
        return
    }
    val name = vault.name
    val count = vault.count
    var token by remember { mutableStateOf("") }
    LaunchedEffect(count) { if (count != null) token = "" }
    Panel {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(name, style = MaterialTheme.typography.titleSmall)
            Text(
                "Swarm can give commands the keys they need, and connect services with a key that stays in $name. " +
                    "The AI model only learns the names of what's there, never a password, and Swarm asks you before each new use." +
                    if (server != null) " It's connected on $server, for all your devices." else "",
                style = small, color = quiet,
            )
            if (count != null) {
                Text("Connected. Swarm can see $count ${if (count == 1) "entry" else "entries"}.", style = MaterialTheme.typography.bodyMedium)
                vault.note?.let { Text(it, style = small, color = quiet) }
                TextButton(swarm::disconnectVault) { Text("Disconnect") }
            } else {
                Text("You need a paid Proton plan. In Proton Pass on the web, make an access token for an AI agent and give it a vault with only what Swarm needs, not your whole account. Then paste the token here, or the whole note Proton gives you with it. Don't paste that note in a chat, as the AI model would read the token.", style = small, color = quiet)
                OutlinedTextField(
                    token, { token = it }, Modifier.fillMaxWidth(), singleLine = true, enabled = !vault.busy, label = { Text("Access token") },
                    visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                )
                vault.note?.let { Text(it, style = small, color = if (vault.busy) quiet else MaterialTheme.colorScheme.error) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    FilledTonalButton({ swarm.connectVault(token) }, enabled = token.isNotBlank() && !vault.busy) { Text(if (vault.busy) "Connecting…" else "Connect") }
                    TextButton({ platform.openUrl(HELP) }) { Text("How to make one") }
                }
            }
        }
    }
}
