package app.swarm.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.swarm.core.ChatException
import app.swarm.core.SwarmController
import app.swarm.core.SwarmState
import app.swarm.core.visible
import kotlinx.coroutines.launch

/** What there is before anything else: who this is. Their account finds the server that does the work, and its key opens what's there. */
@Composable
fun Welcome(state: SwarmState, swarm: SwarmController, platform: Platform) {
    var signingIn by remember { mutableStateOf(false) }
    val before = state.settings.paused?.userId ?: state.settings.lastAccount
    Page("Sign in to Swarm") {
        Text(
            "Swarm uses your Matrix account. It finds your server with it, and your chats and settings there only open with your account's key.",
            style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center,
        )
        if (state.chats.isNotEmpty() || state.settings.providers.isNotEmpty()) Text(
            "What's on this device stays. " + if (before != null) "You were signed in as ${visible(before)}." else "If you have a server that does the work, it moves there.",
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center,
        )
        Button({ signingIn = true }) { Text("Sign in with Matrix") }
    }
    if (signingIn) SignInDialog(swarm, platform) { signingIn = false }
}

/** Right after signing in: this device doesn't have the account's key yet. */
@Composable
fun Verify(state: SwarmState, swarm: SwarmController, onLater: () -> Unit) {
    val scope = rememberCoroutineScope()
    var asking by remember { mutableStateOf(false) }
    var unlocking by remember { mutableStateOf(false) }
    var refused by remember { mutableStateOf<String?>(null) }
    Page("One more step") {
        Text(
            if (state.trust.verified) "This device is verified, and waits for another one to share the key to your settings. Your recovery key works too."
            else "Show that this device is yours. Compare emoji with Nectar, Element or another Swarm you're signed in to, or use your recovery key. You only do this once on each device.",
            style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center,
        )
        if (state.trust.available && !state.trust.verified) Button({
            asking = true
            refused = null
            scope.launch { try { swarm.checkDevice() } catch (e: ChatException) { refused = e.message } finally { asking = false } }
        }, enabled = !asking) { Text("Compare emoji") }
        TextButton({ unlocking = true }) { Text("Use recovery key") }
        refused?.let { Text(it, color = MaterialTheme.colorScheme.error, textAlign = TextAlign.Center) }
        TextButton(onLater) { Text("Later") }
    }
    if (unlocking) UnlockDialog(swarm) { unlocking = false }
}

@Composable
fun Connecting() = Page("Signing in") { CircularProgressIndicator() }

@Composable
private fun Page(title: String, content: @Composable () -> Unit) = Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
    Column(Modifier.widthIn(max = 440.dp).verticalScroll(rememberScrollState()).padding(28.dp), verticalArrangement = Arrangement.spacedBy(18.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        SwarmMark(64.dp)
        Text(title, style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
        content()
    }
}
