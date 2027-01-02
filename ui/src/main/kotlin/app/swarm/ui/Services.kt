package app.swarm.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Dashboard
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.FormatQuote
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.swarm.core.Attachment
import app.swarm.core.ChatException
import app.swarm.core.Form
import app.swarm.core.Screen
import app.swarm.core.ServiceOffer
import app.swarm.core.SwarmController
import app.swarm.core.answer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Adds words to the message that's being written. */
internal val LocalWriting = compositionLocalOf<(String) -> Unit> { {} }

/** A tool server's own screen for what its tool came back with. */
@Composable
internal fun ScreenCard(file: Attachment, swarm: SwarmController, platform: Platform) {
    val scope = rememberCoroutineScope()
    val write = LocalWriting.current
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    val shape = RoundedCornerShape(14.dp)
    var shown by remember(file.id) { mutableStateOf<Screen?>(null) }
    var problem by remember(file.id) { mutableStateOf<String?>(null) }
    suspend fun answer(screen: Screen, question: String) = swarm.answer(screen, question, { withContext(Dispatchers.Main) { platform.openUrl(it) } }, { withContext(Dispatchers.Main) { write(it) } })
    fun open() {
        scope.launch {
            problem = null
            try {
                val screen = withContext(Dispatchers.Default) { swarm.file(file.id)?.let(Screen::read) } ?: throw ChatException("This isn't on this device yet. Open Swarm on the device it was made on.")
                if (platform.showsPages) shown = screen else platform.openLivePage({ screen.page(it, dark) }, { answer(screen, it) })
            } catch (e: ChatException) {
                problem = e.message
            }
        }
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            Modifier.fillMaxWidth().clip(shape).background(MaterialTheme.colorScheme.surfaceContainerLow).border(1.dp, MaterialTheme.colorScheme.outlineVariant, shape).clickable(onClickLabel = "Open", onClick = ::open).padding(10.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Tile(Icons.Outlined.Dashboard)
            Column(Modifier.weight(1f)) {
                Text(file.name.removeSuffix(".screen"), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                Text(if (platform.showsPages) "A screen from the service" else "A screen from the service, in your browser", style = MaterialTheme.typography.bodySmall, color = quiet)
            }
            Text("Open", Modifier.padding(end = 6.dp), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        }
        problem?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
    }
    shown?.let { screen ->
        Popup(screen.title, { shown = null }, scrolls = false, stray = false) {
            Text(screenLine(screen), style = MaterialTheme.typography.bodySmall, color = quiet)
            platform.LivePage({ screen.page(it, dark) }, { answer(screen, it) }, Modifier.fillMaxWidth().weight(1f).clip(RoundedCornerShape(12.dp)))
        }
    }
}

private fun screenLine(screen: Screen) = "From ${screen.from}. It can't see your chats or keys, and asks before it uses a tool." + if (screen.reaches.isEmpty()) "" else " It can reach ${screen.reaches.joinToString()}."

/** Prompts and files that services have ready. [onPick] gets words to add to the message, and files to attach. */
@Composable
internal fun OfferPicker(swarm: SwarmController, onPick: (String, List<Attachment>) -> Unit, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    var all by remember { mutableStateOf<List<ServiceOffer>?>(null) }
    var find by remember { mutableStateOf("") }
    var filling by remember { mutableStateOf<ServiceOffer?>(null) }
    var busy by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { all = swarm.offers() }
    fun take(offer: ServiceOffer, filled: Map<String, List<String>>) {
        busy = true
        problem = null
        scope.launch {
            try { swarm.take(offer, filled).let { (text, files) -> onPick(text, files) }; onClose() } catch (e: ChatException) { problem = e.message } finally { busy = false }
        }
    }
    Popup("From a service", onClose) {
        val offers = all
        val asked = filling
        problem?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
        if (offers == null || busy) Box(Modifier.fillMaxWidth().height(96.dp), Alignment.Center) { CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp) }
        else if (asked != null) FormView(remember(asked) { Form(asked.from, listOf(asked.title, asked.about).filter { it.isNotBlank() }.joinToString("\n"), asked.fields) }, {}) { if (it == null) filling = null else take(asked, it) }
        else if (offers.isEmpty()) Text("None of your services have prompts or files of their own. Models can still use their tools.", style = MaterialTheme.typography.bodyMedium)
        else {
            Text("What you pick goes in your message, so you can read it before you send it.", style = MaterialTheme.typography.bodyMedium, color = quiet)
            if (offers.size > 8) SearchBox(find, { find = it }, "Find", Icons.Outlined.Search, Modifier.fillMaxWidth())
            val some = offers.filter { find.isBlank() || find.trim().lowercase() in "${it.title} ${it.about} ${it.from}".lowercase() }
            some.take(MOST_SHOWN).groupBy { it.server }.values.forEach { group ->
                Text(group.first().from, style = MaterialTheme.typography.labelLarge, color = quiet)
                Panel {
                    group.forEachIndexed { i, offer ->
                        if (i > 0) Line()
                        OpenRow(offer.title, offer.about.ifBlank { null }, { if (offer.fields.isEmpty()) take(offer, emptyMap()) else filling = offer }, start = { Tile(if (offer.kind == ServiceOffer.Kind.PROMPT) Icons.Outlined.FormatQuote else Icons.Outlined.Description, 34.dp) }, end = {})
                    }
                }
            }
            if (some.size > MOST_SHOWN) Text("And ${some.size - MOST_SHOWN} more. Type part of a name to find them.", style = MaterialTheme.typography.bodySmall, color = quiet)
        }
    }
}

private const val MOST_SHOWN = 100
