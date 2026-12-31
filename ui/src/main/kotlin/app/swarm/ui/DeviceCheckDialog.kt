package app.swarm.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.ui.unit.sp
import app.swarm.core.CheckEmoji
import app.swarm.core.DeviceCheck
import app.swarm.core.SwarmController
import kotlinx.coroutines.launch

/** Comparing emoji with another of the person's Matrix devices, whichever of the two asked. */
@Composable
fun DeviceCheckDialog(check: DeviceCheck, problem: String?, swarm: SwarmController) {
    val scope = rememberCoroutineScope()
    // One tap each.
    var busy by remember(check.id, check.step) { mutableStateOf(false) }
    fun go(work: suspend () -> Unit) {
        busy = true
        scope.launch { try { work() } finally { busy = false } }
    }
    val other = check.device ?: "your other device"
    val body = MaterialTheme.typography.bodyMedium
    AlertDialog(
        // A stray tap shouldn't cancel it on both devices.
        onDismissRequest = { if (check.over) go { swarm.leaveCheck() } },
        title = {
            Text(
                when (check.step) {
                    DeviceCheck.Step.ASKED -> "Verify $other?"
                    DeviceCheck.Step.COMPARE -> "Do these match?"
                    DeviceCheck.Step.DONE -> "Verified"
                    DeviceCheck.Step.FAILED -> "Not verified"
                    else -> "Verify this device"
                },
            )
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                when (check.step) {
                    DeviceCheck.Step.WAITING -> {
                        if (check.phoneNotified) Text("Nectar on your phone should show a notification shortly. Tap it to accept. Or accept in Nectar, Element or Swarm on any other device you're signed in to.", style = body)
                        else Text("Open Nectar, Element or Swarm on another device you're signed in to, and accept the request there. If it's on this phone, switch to it and come back.", style = body)
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text("Nothing showing there? Leave that app open and ask again.", style = body, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    DeviceCheck.Step.ASKED -> Text("It's signed in to your Matrix account and wants to be verified. Only go on if you have it in front of you. Once verified, it can open your encrypted settings and chats.", style = body)
                    DeviceCheck.Step.CONNECTING -> {
                        Text("Connecting to $other…", style = body)
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                    DeviceCheck.Step.COMPARE -> {
                        Text("Check that $other shows the same emoji, in the same order.", style = body)
                        check.emoji.chunked(4).forEach { row -> Row(Modifier.fillMaxWidth(), Arrangement.SpaceEvenly) { row.forEach { Picture(it) } } }
                    }
                    DeviceCheck.Step.CONFIRMING -> {
                        Text("Now confirm on $other as well.", style = body)
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                    DeviceCheck.Step.DONE -> Text("Your devices trust each other now.", style = body)
                    DeviceCheck.Step.FAILED -> Text(check.problem ?: "Try again.", style = body)
                }
                if (problem != null && !check.over) Text("That didn't get through. Trying again. $problem", style = body, color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            when (check.step) {
                DeviceCheck.Step.ASKED -> TextButton({ go { swarm.acceptCheck() } }, enabled = !busy) { Text("Compare emoji") }
                DeviceCheck.Step.COMPARE -> TextButton({ go { swarm.confirmCheck() } }, enabled = !busy) { Text("They match") }
                DeviceCheck.Step.WAITING -> TextButton({ go { swarm.askAgain() } }, enabled = !busy) { Text("Ask again") }
                DeviceCheck.Step.DONE, DeviceCheck.Step.FAILED -> TextButton({ go { swarm.leaveCheck() } }, enabled = !busy) { Text("Done") }
                else -> Unit
            }
        },
        dismissButton = {
            when (check.step) {
                DeviceCheck.Step.ASKED -> TextButton({ go { swarm.leaveCheck() } }, enabled = !busy) { Text("Not now") }
                DeviceCheck.Step.COMPARE -> TextButton({ go { swarm.leaveCheck(different = true) } }, enabled = !busy) { Text("They don't match", color = MaterialTheme.colorScheme.error) }
                DeviceCheck.Step.DONE, DeviceCheck.Step.FAILED -> Unit
                else -> TextButton({ go { swarm.leaveCheck() } }, enabled = !busy) { Text("Cancel") }
            }
        },
    )
}

@Composable
private fun Picture(emoji: CheckEmoji) {
    Column(Modifier.width(64.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(emoji.picture, fontSize = 30.sp)
        Text(emoji.name, textAlign = TextAlign.Center, style = MaterialTheme.typography.labelSmall)
    }
}
