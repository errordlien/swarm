package app.swarm.ui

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
import androidx.compose.material3.Card
import androidx.compose.material3.FilledTonalButton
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
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import app.swarm.core.ChatException
import app.swarm.core.Homeserver
import app.swarm.core.KeyReplacedException
import app.swarm.core.ServerChatsState
import app.swarm.core.SettingsLock
import app.swarm.core.SwarmController
import app.swarm.core.SwarmState
import kotlinx.coroutines.launch

/** Settings that follow the person, through their Matrix account. */
@Composable
fun AccountSection(state: SwarmState, swarm: SwarmController, platform: Platform) {
    var signingIn by remember { mutableStateOf(false) }
    var unlocking by remember { mutableStateOf(false) }
    var leaving by remember { mutableStateOf(false) }
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    val body = MaterialTheme.typography.bodyMedium
    val scope = rememberCoroutineScope()
    var asking by remember { mutableStateOf(false) }
    var refused by remember { mutableStateOf<String?>(null) }
    fun verify() {
        asking = true
        refused = null
        scope.launch {
            try { swarm.checkDevice() } catch (e: ChatException) { refused = e.message } finally { asking = false }
        }
    }

    Text("Settings on every device", Modifier.padding(top = 16.dp), style = MaterialTheme.typography.titleMedium)
    val hive = state.settings.hive
    if (hive == null) {
        Text("Sign in with your Matrix account to keep your settings the same everywhere you use Swarm. Light or dark follows you to the other Hive apps too.", color = quiet)
        FilledTonalButton({ signingIn = true }) { Text("Sign in with Matrix") }
    } else Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(hive.userId, style = MaterialTheme.typography.titleSmall)
            val problem = state.sync.problem
            if (problem != null) Text("Not syncing right now. $problem", style = body, color = MaterialTheme.colorScheme.error)
            when (state.sync.lock) {
                SettingsLock.UNKNOWN -> if (problem == null) Text("Connecting…", style = body, color = quiet)
                SettingsLock.OPEN -> Text("Providers with their keys, tool servers and instructions are encrypted before they leave this device, so your homeserver can't read them. Anything at localhost and your folders stay here, and you sign in to each tool server on each device.", style = body, color = quiet)
                SettingsLock.LOCKED -> {
                    if (state.trust.verified) Text("This device is verified. It's waiting for another device to share the key to your settings. If they were saved before Swarm could verify devices, enter your recovery key once.", style = body)
                    else if (state.trust.available) Text("Verify this device to sync providers, tool servers, instructions and chats. Compare emoji with Nectar, Element or another Swarm you're signed in to, or use your recovery key.", style = body)
                    else Text("Providers, tool servers and instructions aren't syncing yet. They're encrypted, and your recovery key opens them.", style = body)
                    if (state.trust.available && !state.trust.verified) FilledTonalButton(::verify, enabled = !asking) { Text("Verify with another device") }
                    TextButton({ unlocking = true }) { Text("Use recovery key") }
                }
                SettingsLock.REPLACED -> {
                    Text("Your account has a new recovery key. Enter it here, so new devices can open your encrypted settings.", style = body)
                    FilledTonalButton({ unlocking = true }) { Text("Enter recovery key") }
                }
                SettingsLock.NO_RECOVERY -> Text("Providers, tool servers and instructions need a recovery key before they can sync. Set up recovery in Nectar or Element, then come back.", style = body)
            }
            if (state.trust.verified) Text("✓ Verified. Your other devices trust this one.", style = body, color = quiet)
            else if (state.trust.available && state.sync.lock != SettingsLock.LOCKED && state.sync.lock != SettingsLock.UNKNOWN) {
                Text("This device isn't verified yet, so it can't vouch for new ones.", style = body, color = quiet)
                TextButton(::verify, enabled = !asking) { Text("Verify with another device") }
                if (state.sync.lock == SettingsLock.OPEN) TextButton({ unlocking = true }) { Text("Verify with recovery key") }
            }
            state.trust.problem?.let { Text("Checking devices has a problem and will be tried again. $it", style = body, color = MaterialTheme.colorScheme.error) }
            val chats = state.serverChats
            when (chats.state) {
                ServerChatsState.UNKNOWN -> if (chats.problem != null) Text("Couldn't check for chat storage. ${chats.problem}", style = body, color = MaterialTheme.colorScheme.error)
                ServerChatsState.UNAVAILABLE -> Text("Your server can't keep chats. That needs the newest Honeycomb.", style = body, color = quiet)
                ServerChatsState.OFF, ServerChatsState.ON -> {
                    val on = chats.state == ServerChatsState.ON
                    Row(Modifier.fillMaxWidth().toggleable(on, role = Role.Switch) { swarm.keepChatsOnServer(it) }, verticalAlignment = Alignment.CenterVertically) {
                        Text("Keep chats on your server", Modifier.weight(1f))
                        Switch(on, null)
                    }
                    Text("Chats, files, projects and memory survive a reinstall and stay the same on all your devices. They're encrypted before they leave, so only your devices and your recovery key open them. " + if (on) "Turning this off leaves what's there." else "Every chat on this device is added to this account.", style = body, color = quiet)
                    if (on && chats.problem != null) Text("Chats aren't syncing right now. ${chats.problem}", style = body, color = MaterialTheme.colorScheme.error)
                    else if (on && chats.limit > 0) Text("${chats.used / 1_000_000} MB of ${chats.limit / 1_000_000} MB used", style = MaterialTheme.typography.bodySmall, color = quiet)
                }
            }
            refused?.let { Text(it, style = body, color = MaterialTheme.colorScheme.error) }
            TextButton({ leaving = true }) { Text("Sign out") }
        }
    }

    if (signingIn) SignInDialog(swarm, platform) { signingIn = false }
    if (unlocking) UnlockDialog(swarm) { unlocking = false }
    if (leaving) AlertDialog(
        onDismissRequest = { leaving = false },
        title = { Text("Stop syncing settings here?") },
        text = { Text("Your settings stay on this device as they are, and in your account for your other devices.") },
        confirmButton = { TextButton({ swarm.signOutOfMatrix(); leaving = false }) { Text("Sign out") } },
        dismissButton = { TextButton({ leaving = false }) { Text("Cancel") } },
    )
}

@Composable
private fun SignInDialog(swarm: SwarmController, platform: Platform, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    var address by remember { mutableStateOf("") }
    var server by remember { mutableStateOf<Homeserver?>(null) }
    var user by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var problem by remember { mutableStateOf<String?>(null) }
    var checking by remember { mutableStateOf(false) }
    var browser by remember { mutableStateOf(false) }
    var connecting by remember { mutableStateOf<SwarmController.Connecting?>(null) }
    val body = MaterialTheme.typography.bodyMedium
    val busy = checking || connecting != null

    fun signIn(home: Homeserver, withPassword: Boolean) {
        problem = null
        val now = swarm.signInTo(home, user, if (withPassword) password else null) { page -> browser = true; platform.openUrl(page) }
        connecting = now
        scope.launch {
            val failed = now.result()
            connecting = null
            browser = false
            if (failed == null) onClose() else problem = failed.message
        }
    }
    fun find() {
        checking = true
        problem = null
        scope.launch {
            try {
                val home = swarm.findHomeserver(address)
                user = if (address.trim().startsWith("@")) address.trim().drop(1).substringBefore(':') else ""
                if (home.password) server = home else signIn(home, false)
            } catch (e: ChatException) {
                problem = e.message
            } finally {
                checking = false
            }
        }
    }
    // Android can close the screen while the person is in their browser. Signing in carries on without it.
    DisposableEffect(Unit) { onDispose { connecting?.watched = false } }
    fun leave() {
        connecting?.cancel()
        onClose()
    }
    val home = server
    AlertDialog(
        // A stray tap shouldn't undo a sign-in that's half done.
        onDismissRequest = { if (!browser) leave() },
        title = { Text(if (home == null) "Sign in with Matrix" else "Sign in to ${home.name}") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (home == null) {
                    OutlinedTextField(
                        address, { address = it }, Modifier.fillMaxWidth(), label = { Text("Matrix ID or homeserver") }, singleLine = true, enabled = !busy,
                        placeholder = { Text("@you:example.org") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                    )
                    Text("Swarm uses your account to sync itself. It never reads your chats there.", style = body)
                } else {
                    if (home.browser) TextButton({ signIn(home, false) }, enabled = !busy) { Text("Sign in in your browser") }
                    OutlinedTextField(user, { user = it }, Modifier.fillMaxWidth(), label = { Text("Username") }, singleLine = true, enabled = !busy, keyboardOptions = KeyboardOptions(autoCorrectEnabled = false))
                    OutlinedTextField(
                        password, { password = it }, Modifier.fillMaxWidth(), label = { Text("Password") }, singleLine = true, enabled = !busy,
                        visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                    )
                }
                if (browser) Text("Finish signing in in your browser, then come back here.", style = body, color = MaterialTheme.colorScheme.primary)
                problem?.let { Text(it, color = MaterialTheme.colorScheme.error, style = body) }
            }
        },
        confirmButton = {
            if (home == null) TextButton(::find, enabled = !busy && address.isNotBlank()) { Text(if (busy) "Waiting…" else "Next") }
            else TextButton({ signIn(home, true) }, enabled = !busy && user.isNotBlank() && password.isNotEmpty()) { Text(if (busy) "Waiting…" else "Sign in") }
        },
        dismissButton = { TextButton(::leave) { Text("Cancel") } },
    )
}

@Composable
private fun UnlockDialog(swarm: SwarmController, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    var key by remember { mutableStateOf("") }
    var problem by remember { mutableStateOf<String?>(null) }
    var replaced by remember { mutableStateOf(false) }
    var shown by remember { mutableStateOf(false) }
    var checking by remember { mutableStateOf(false) }
    val body = MaterialTheme.typography.bodyMedium
    fun unlock(startOver: Boolean) {
        checking = true
        problem = null
        scope.launch {
            try {
                swarm.unlockSettings(key, startOver)
                onClose()
            } catch (e: ChatException) {
                problem = e.message
                replaced = e is KeyReplacedException
            } finally {
                checking = false
            }
        }
    }
    AlertDialog(
        onDismissRequest = { if (!checking) onClose() },
        title = { Text("Recovery key") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("The 48 letters and numbers you saved when you set up encryption in Nectar or Element. If you chose a security phrase in Element, that works too. Swarm uses it once and doesn't keep it.", style = body)
                OutlinedTextField(
                    key, { key = it; replaced = false }, Modifier.fillMaxWidth(), label = { Text("Recovery key or phrase") }, enabled = !checking,
                    visualTransformation = if (shown) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = { TextButton({ shown = !shown }) { Text(if (shown) "Hide" else "Show") } },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                )
                problem?.let { Text(it, color = MaterialTheme.colorScheme.error, style = body) }
                if (replaced) TextButton({ unlock(true) }, enabled = !checking) { Text("Start over", color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = { TextButton({ unlock(false) }, enabled = !checking && key.isNotBlank()) { Text(if (checking) "Checking…" else "Unlock") } },
        dismissButton = { TextButton(onClose) { Text("Cancel") } },
    )
}
