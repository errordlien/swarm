package app.swarm.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material.icons.outlined.RemoveCircleOutline
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.swarm.core.ChatException
import app.swarm.core.CheckResult
import app.swarm.core.Conversation
import app.swarm.core.PanelAsk
import app.swarm.core.Pull
import app.swarm.core.pullsShown
import app.swarm.core.pullsSorted
import app.swarm.core.PullAct
import app.swarm.core.PullCheck
import app.swarm.core.PullState
import app.swarm.core.SwarmController
import app.swarm.core.visible
import kotlinx.coroutines.launch

/** What's beside a chat that works on code: on the right where there's room, and over the chat on a phone. */
@Composable
internal fun CodePanel(chat: Conversation, swarm: SwarmController, platform: Platform, onClose: () -> Unit) {
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(if (chat.pulls.size == 1) "Pull request" else "Pull requests", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            IconButton(onClose) { Icon(Icons.Outlined.Close, "Close") }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        PullList(chat, swarm, platform)
    }
}

// Pull requests

private val Good: Color @Composable get() = if (Look.dark) Color(0xFF6FCF83) else Color(0xFF1F7A35)

@Composable
private fun Pull.mark(): Pair<ImageVector, Color> = when {
    bad -> Icons.Outlined.ErrorOutline to MaterialTheme.colorScheme.error
    ready || state == PullState.MERGED -> Icons.Outlined.CheckCircle to Good
    else -> Icons.Outlined.Schedule to MaterialTheme.colorScheme.onSurfaceVariant
}

/** Above the message box: how the pull requests of this chat are going. */
@Composable
internal fun PullStrip(chat: Conversation, onOpen: () -> Unit) = Column(Modifier.fillMaxWidth()) {
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    chat.pullsShown.forEach { pull ->
        val (icon, tint) = pull.mark()
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(onClickLabel = "Show its checks", onClick = onOpen).heightIn(min = 36.dp).padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(icon, null, Modifier.size(18.dp), tint = tint)
            Text(pull.short, maxLines = 1, style = MaterialTheme.typography.labelLarge)
            Text(pull.status, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium, color = quiet)
            Text(if (pull.ready) "Merge" else "Details", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        }
    }
}

@Composable
private fun PullList(chat: Conversation, swarm: SwarmController, platform: Platform) = Column(
    Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp),
) {
    if (chat.pulls.isEmpty()) Text("This chat looks after no pull requests. Once it opens one, or you ask it to watch one, its checks show here.", color = MaterialTheme.colorScheme.onSurfaceVariant)
    chat.pullsSorted.forEach { PullCard(chat, it, swarm, platform) }
}

@Composable
internal fun PullCard(chat: Conversation, pull: Pull, swarm: SwarmController, platform: Platform) = Panel(Modifier.fillMaxWidth()) {
    val scope = rememberCoroutineScope()
    val colors = MaterialTheme.colorScheme
    var doing by remember(pull.link) { mutableStateOf(false) }
    var problem by remember(pull.link) { mutableStateOf<String?>(null) }
    var asking by remember(pull.link) { mutableStateOf(false) }
    var all by rememberSaveable(pull.link) { mutableStateOf(false) }
    fun act(what: PullAct) {
        if (doing) return
        doing = true
        problem = null
        scope.launch { try { swarm.panel(chat.id, PanelAsk.Pull(what, pull.repository, pull.number)) } catch (e: ChatException) { problem = e.message } finally { doing = false } }
    }
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(visible(pull.title).ifEmpty { pull.short }, style = MaterialTheme.typography.titleMedium)
                Text(pull.about, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
            IconButton({ platform.openUrl(pull.link) }) { Icon(Icons.AutoMirrored.Outlined.OpenInNew, "Open on GitHub", Modifier.size(20.dp)) }
        }
        val (icon, tint) = pull.mark()
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(icon, null, Modifier.size(20.dp), tint = tint)
            Text(pull.status, style = MaterialTheme.typography.titleSmall)
        }
        (problem ?: pull.trouble)?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = colors.error) }
        if (!pull.over) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (pull.ready) Button({ asking = true }, enabled = !doing) { Text("Merge") }
            if (pull.broken) Button({ act(PullAct.FIX) }, enabled = !doing && !chat.busy) { Text(if (chat.busy) "Working on it" else "Fix it now") }
            OutlinedButton({ act(PullAct.LOOK) }, enabled = !doing) { Text(if (doing) "Looking…" else "Look again") }
        }
        if (pull.checks.isNotEmpty()) {
            // The ones to worry about first, and only those if there are many.
            val sorted = pull.checksSorted
            val some = if (all || sorted.size <= FEW) sorted else sorted.filter { it.result == CheckResult.FAILED || it.result == CheckResult.WAITING }.take(FEW)
            Column { some.forEach { Check(it, platform) } }
            if (sorted.size > FEW) TextButton({ all = !all }) {
                Text(if (all) "Show fewer" else "Show all ${sorted.size} checks")
                Icon(if (all) Icons.Outlined.KeyboardArrowUp else Icons.Outlined.KeyboardArrowDown, null, Modifier.size(18.dp))
            }
        }
    }
    if (!pull.over) {
        Line()
        SwitchRow("Fix what comes up", pull.fixes, "Failed checks, conflicts and comments from people who work on it") { act(if (it) PullAct.FIXES else PullAct.NO_FIXES) }
        Line()
        SwitchRow("Merge when it's ready", pull.merges, "Once the checks have passed and GitHub allows it") { act(if (it) PullAct.MERGES else PullAct.NO_MERGES) }
    }
    Line()
    TextButton({ act(PullAct.FORGET) }, Modifier.padding(horizontal = 6.dp)) { Text(if (pull.over) "Take it off this list" else "Stop looking after it") }
    if (asking) AlertDialog(
        onDismissRequest = { asking = false },
        title = { Text("Merge ${pull.short}?") },
        text = { Text("${visible(pull.title)} goes into ${visible(pull.base)}.") },
        confirmButton = { TextButton({ asking = false; act(PullAct.MERGE) }) { Text("Merge") } },
        dismissButton = { TextButton({ asking = false }) { Text("Cancel") } },
    )
}

private const val FEW = 6

@Composable
private fun Check(check: PullCheck, platform: Platform) {
    val colors = MaterialTheme.colorScheme
    val (icon, tint, says) = when (check.result) {
        CheckResult.PASSED -> Triple(Icons.Outlined.CheckCircle, Good, "Passed")
        CheckResult.FAILED -> Triple(Icons.Outlined.ErrorOutline, colors.error, "Failed")
        CheckResult.WAITING -> Triple(Icons.Outlined.Schedule, colors.onSurfaceVariant, "Running")
        CheckResult.SKIPPED -> Triple(Icons.Outlined.RemoveCircleOutline, colors.onSurfaceVariant, "Skipped")
    }
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable(enabled = check.link.isNotEmpty(), onClickLabel = "Open it on the web") { platform.openUrl(check.link) }.heightIn(min = 34.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(icon, null, Modifier.size(16.dp), tint = tint)
        Text(visible(check.name), Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
        Text(says, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
    }
}
