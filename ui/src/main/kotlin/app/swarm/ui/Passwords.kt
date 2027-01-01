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

private const val HELP = "https://proton.me/support/pass-access-tokens"

/** Connects the password manager, on devices where its tool runs. */
@Composable
internal fun PasswordsSection(state: SwarmState, swarm: SwarmController, platform: Platform) {
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    val small = MaterialTheme.typography.bodySmall
    Text("Passwords", Modifier.padding(top = 14.dp), style = MaterialTheme.typography.titleMedium)
    val name = swarm.passwordManager
    if (name == null) {
        Text("Connect Proton Pass in Swarm on your PC. Chats that run there can use it, and ask you here first. Proton's tool for this doesn't run on a phone.", style = MaterialTheme.typography.bodyMedium, color = quiet)
        return
    }
    val count = state.settings.vault
    var token by remember { mutableStateOf("") }
    LaunchedEffect(count) { if (count != null) token = "" }
    Panel {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(name, style = MaterialTheme.typography.titleSmall)
            Text(
                "Swarm can give commands the keys they need, and connect services with a key that stays in $name. " +
                    "The AI model only learns the names of what's there, never a password, and Swarm asks you before each new use.",
                style = small, color = quiet,
            )
            if (count != null) {
                Text("Connected. Swarm can see $count ${if (count == 1) "entry" else "entries"}.", style = MaterialTheme.typography.bodyMedium)
                state.vaultNote?.let { Text(it, style = small, color = quiet) }
                TextButton(swarm::disconnectVault) { Text("Disconnect") }
            } else {
                Text("You need a paid Proton plan. In Proton Pass on the web, make an access token for an AI agent and give it a vault with only what Swarm needs, not your whole account. Then paste the token here.", style = small, color = quiet)
                OutlinedTextField(
                    token, { token = it }, Modifier.fillMaxWidth(), singleLine = true, enabled = !state.vaultBusy, label = { Text("Access token") },
                    visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                )
                state.vaultNote?.let { Text(it, style = small, color = if (state.vaultBusy) quiet else MaterialTheme.colorScheme.error) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    FilledTonalButton({ swarm.connectVault(token) }, enabled = token.isNotBlank() && !state.vaultBusy) { Text(if (state.vaultBusy) "Connecting…" else "Connect") }
                    TextButton({ platform.openUrl(HELP) }) { Text("How to make one") }
                }
            }
        }
    }
}
