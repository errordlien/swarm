package app.swarm.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import app.swarm.core.ModelRef
import app.swarm.core.PictureModels
import app.swarm.core.SwarmController
import app.swarm.core.SwarmState
import app.swarm.core.pictureModel
import kotlinx.coroutines.launch

/** Which model makes pictures, whatever the chat's own model is. */
@Composable
fun ImageModelRow(state: SwarmState, swarm: SwarmController) {
    var picking by remember { mutableStateOf(false) }
    val used = state.settings.pictureModel()
    val provider = state.settings.near.firstOrNull { it.id == used?.providerId }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(if (provider != null) "Make pictures with ${used?.model} at ${provider.name}" else "Make and change pictures", style = MaterialTheme.typography.titleSmall)
            Text(
                when {
                    provider == null -> "Pick an image model from one of your providers. Any chat can then use it."
                    state.settings.imageModel == null -> "Swarm picked it, as it's the only image model you have. Any chat can use it. Pictures you ask it to change are sent there."
                    else -> "Any chat can use it. Pictures you ask it to change are sent there."
                },
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        TextButton({ picking = true }, enabled = state.settings.near.isNotEmpty()) { Text(if (provider != null) "Change" else "Pick") }
    }
    if (picking) ImageModelDialog(state, swarm) { picking = false }
}

@Composable
fun ImageModelDialog(state: SwarmState, swarm: SwarmController, onClose: () -> Unit) {
    var typed by remember { mutableStateOf("") }
    /** Providers whose other models are shown too. */
    var opened by remember { mutableStateOf(emptySet<String>()) }
    val lists = remember { mutableStateMapOf<String, PictureModels>() }
    LaunchedEffect(state.settings.near) { state.settings.near.forEach { provider -> launch { lists[provider.id] = swarm.pictureModels(provider) } } }
    val used = state.settings.pictureModel()
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    val small = MaterialTheme.typography.bodySmall
    Popup("Pick an image model", onClose, other = if (used != null) "Turn off" else null, onOther = { swarm.pickImageModel(null); onClose() }, danger = true, scrolls = false) {
        SearchBox(typed, { typed = it }, "Search models", Icons.Outlined.Search, Modifier.fillMaxWidth())
        LazyColumn(Modifier.weight(1f, fill = false).fillMaxWidth()) {
            val wanted = typed.trim()
            state.settings.near.forEach { provider ->
                fun List<String>?.wanted() = orEmpty().filter { it.contains(wanted, ignoreCase = true) && !state.settings.hides(provider.id, it) }
                val list = lists[provider.id]
                val known = list?.known.wanted()
                val others = list?.others.wanted()
                fun models(names: List<String>, typed: Boolean = false) = items(names, key = { "${provider.id}/$it" }) { model ->
                    val ref = ModelRef(provider.id, model)
                    Text(
                        if (typed) "Use \"$model\"" else model,
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                            .background(if (ref == used) MaterialTheme.colorScheme.primaryContainer else Color.Transparent)
                            .clickable { swarm.pickImageModel(ref); onClose() }.padding(12.dp),
                    )
                }
                item(key = provider.id) {
                    Text(provider.name, Modifier.padding(top = 12.dp, bottom = 4.dp), style = MaterialTheme.typography.labelMedium, color = quiet)
                    if (list == null) Text("Looking…", style = MaterialTheme.typography.bodyMedium)
                    list?.problem?.let { Text(it, Modifier.padding(bottom = 4.dp), style = small, color = quiet) }
                    if (list != null && list.known.isEmpty()) Text(
                        if (list.others.isEmpty()) "It didn't list any models. If you know the name of one, type it above."
                        else "Swarm can't tell which of these make pictures, so pick the one you know does.",
                        Modifier.padding(bottom = 4.dp), style = small, color = quiet,
                    )
                }
                models(known)
                if (list != null && list.known.isNotEmpty() && others.isNotEmpty() && wanted.isEmpty()) item(key = "${provider.id} others") {
                    val open = provider.id in opened
                    TextButton({ opened = if (open) opened - provider.id else opened + provider.id }) { Text(if (open) "Hide other models" else "Show ${others.size} other models") }
                }
                // They're all there is to go by when none is known, and a search looks through them too.
                if (list != null && (list.known.isEmpty() || wanted.isNotEmpty() || provider.id in opened)) models(others)
                if (list != null && wanted.isNotEmpty() && (list.known + list.others).none { it.contains(wanted, ignoreCase = true) }) models(listOf(wanted), typed = true)
            }
        }
    }
}
