package app.swarm.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.swarm.core.SwarmState
import app.swarm.core.Update
import app.swarm.core.UpdateState
import app.swarm.core.Updater

/** Across the top while there's an update to get, or the last one didn't install. Not [shown], it still remembers what was put off. */
@Composable
fun UpdateBanner(state: SwarmState, platform: Platform, shown: Boolean, onOpen: () -> Unit) {
    val updates = platform.updates ?: return
    val now by updates.state.collectAsState()
    // The version "Later" was pressed for. It's still in Settings.
    var later by rememberSaveable { mutableStateOf<String?>(null) }
    var failure by remember { mutableStateOf(updates.lastFailure) }
    val update = (now as? UpdateState.Available)?.update ?: (now as? UpdateState.Ready)?.update
    if (!shown) return
    if (failure != null) Banner(failure!!, { failure = null }, "Details") { failure = null; onOpen() }
    else if (update != null && update.version != later) Banner("Swarm ${update.version} is ready" + if (now is UpdateState.Ready) "." else " to download.", { later = update.version }, if (now is UpdateState.Ready && platform.isDesktop) "Restart to update" else "Update") {
        // Restarting has its own button, which says what it would interrupt.
        if (now is UpdateState.Available) updates.download() else if (!platform.isDesktop || !state.occupied) updates.install()
        onOpen()
    }
}

@Composable
internal fun Banner(text: String, onLater: (() -> Unit)?, action: String, onAction: () -> Unit) {
    Surface(Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.primaryContainer) {
        Row(Modifier.padding(start = 16.dp, end = 8.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(text, Modifier.weight(1f).padding(end = 8.dp), style = MaterialTheme.typography.bodyMedium)
            if (onLater != null) TextButton(onLater) { Text("Later") }
            TextButton(onAction) { Text(action) }
        }
    }
}

/** Something would be cut off if Swarm closed. */
private val SwarmState.occupied get() = working || hosting > 0

/** How things stand, for the list of settings on a phone. */
@Composable
internal fun updateSummary(updates: Updater): String {
    val now by updates.state.collectAsState()
    return when (val it = now) {
        is UpdateState.Available -> "${it.update.version} is available"
        is UpdateState.Downloading -> "Downloading, ${it.percent}%"
        is UpdateState.Ready -> "${it.update.version} is ready to install"
        else -> "Version ${updates.version}"
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun UpdatesPage(state: SwarmState, platform: Platform) {
    val updates = platform.updates
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    val now = updates?.state?.collectAsState()?.value
    Panel {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Swarm ${platform.version}", style = MaterialTheme.typography.titleMedium)
            Text(
                when (now) {
                    null -> "This copy doesn't update itself. Install Swarm from its release page to get updates."
                    UpdateState.Idle -> "Not checked yet."
                    UpdateState.Checking -> "Checking…"
                    UpdateState.UpToDate -> "This is the newest version."
                    is UpdateState.Available -> "${now.update.version} is available (${now.update.megabytes})."
                    is UpdateState.Downloading -> "Downloading ${now.update.version} (${now.update.megabytes}), ${now.percent}%"
                    is UpdateState.Ready -> "${now.update.version} is ready to install." + if (platform.isDesktop) " Swarm closes and opens again by itself." else " Android asks you to confirm."
                    is UpdateState.Installing -> "Closing to install ${now.update.version}. Swarm opens again by itself."
                    is UpdateState.Failed -> now.message
                },
                style = MaterialTheme.typography.bodyMedium, color = if (now is UpdateState.Failed) MaterialTheme.colorScheme.error else quiet,
            )
            if (now is UpdateState.Downloading) LinearProgressIndicator({ now.percent / 100f }, Modifier.fillMaxWidth())
            if (now is UpdateState.Ready && state.occupied) Text("Swarm is still working on something. Updating now stops it.", style = MaterialTheme.typography.bodyMedium)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                when (now) {
                    null, is UpdateState.Downloading, is UpdateState.Installing -> Unit
                    is UpdateState.Available -> Button(updates::download) { Text("Download") }
                    is UpdateState.Ready -> Button(updates::install) { Text(if (platform.isDesktop) "Restart to update" else "Install") }
                    else -> FilledTonalButton(updates::check, enabled = now != UpdateState.Checking) { Text("Check for updates") }
                }
                TextButton({ platform.openUrl(Updater.PAGE) }) { Text("What's new") }
            }
        }
    }
    updates?.lastFailure?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error) }
}

private val Update.megabytes get() = "${(size + 500_000) / 1_000_000} MB"
