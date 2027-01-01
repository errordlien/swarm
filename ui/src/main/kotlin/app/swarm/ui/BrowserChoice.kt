package app.swarm.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import app.swarm.core.BrowserPlace
import app.swarm.core.ChatException
import app.swarm.core.HERE
import app.swarm.core.SwarmController
import app.swarm.core.SwarmState
import kotlinx.coroutines.launch

/** Where the AI's browser runs. Only what works now is offered, and what was picked before. */
@Composable
fun BrowserChoice(state: SwarmState, swarm: SwarmController, platform: Platform) {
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
