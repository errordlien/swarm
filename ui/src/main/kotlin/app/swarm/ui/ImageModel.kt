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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import app.swarm.core.ModelRef
import app.swarm.core.SwarmController
import app.swarm.core.SwarmState

/** Which model makes pictures, whatever the chat's own model is. */
@Composable
fun ImageModelRow(state: SwarmState, swarm: SwarmController) {
    var picking by remember { mutableStateOf(false) }
    val picked = state.settings.imageModel
    val provider = state.settings.providers.firstOrNull { it.id == picked?.providerId }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(if (provider != null) "Make pictures with ${picked?.model} at ${provider.name}" else "Make and change pictures", style = MaterialTheme.typography.titleSmall)
            Text(
                if (provider != null) "Any chat can use it. Pictures you ask it to change are sent there." else "Pick an image model from one of your providers, or one of your own. Any chat can then use it.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        TextButton({ picking = true }, enabled = state.settings.providers.isNotEmpty()) { Text(if (provider != null) "Change" else "Pick") }
    }
    if (picking) ImageModelDialog(state, swarm, provider != null) { picking = false }
}

@Composable
private fun ImageModelDialog(state: SwarmState, swarm: SwarmController, some: Boolean, onClose: () -> Unit) {
    var typed by remember { mutableStateOf("") }
    val lists by produceState(emptyMap<String, List<String>>(), state.settings.providers) {
        state.settings.providers.forEach { provider -> value = value + (provider.id to swarm.pictureModels(provider)) }
    }
    Popup("Pick an image model", onClose, other = if (some) "Turn off" else null, onOther = { swarm.pickImageModel(null); onClose() }, danger = true, scrolls = false) {
        SearchBox(typed, { typed = it }, "Search, or type a model's name", Icons.Outlined.Search, Modifier.fillMaxWidth())
        LazyColumn(Modifier.weight(1f, fill = false).fillMaxWidth()) {
            val wanted = typed.trim()
            state.settings.providers.forEach { provider ->
                val all = lists[provider.id]
                val models = all.orEmpty().filter { it.contains(wanted, ignoreCase = true) }
                item(key = provider.id) {
                    Text(provider.name, Modifier.padding(top = 12.dp, bottom = 4.dp), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (all == null) Text("Looking…", style = MaterialTheme.typography.bodyMedium)
                    else if (all.isEmpty() && wanted.isEmpty()) Text("No image models that Swarm knows by name. If it has one, type its name above.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                val rows = if (wanted.isNotEmpty() && all.orEmpty().none { it.equals(wanted, ignoreCase = true) }) models + wanted else models
                items(rows, key = { "${provider.id}/$it" }) { model ->
                    val ref = ModelRef(provider.id, model)
                    Text(
                        if (model in all.orEmpty()) model else "Use \"$model\"",
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                            .background(if (ref == state.settings.imageModel) MaterialTheme.colorScheme.primaryContainer else Color.Transparent)
                            .clickable { swarm.pickImageModel(ref); onClose() }.padding(12.dp),
                    )
                }
            }
        }
    }
}
