package app.swarm.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import app.swarm.core.ChatException
import app.swarm.core.Program
import app.swarm.core.SwarmController
import app.swarm.core.SwarmState
import app.swarm.core.ToolServer
import kotlinx.coroutines.launch

/** Adds a tool server that's a program on this PC, or changes [existing]. */
@Composable
internal fun ProgramDialog(existing: ToolServer?, state: SwarmState, swarm: SwarmController, platform: Platform, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    val fresh = remember { ToolServer(name = "", url = "") }
    var name by remember { mutableStateOf(existing?.name.orEmpty()) }
    var command by remember { mutableStateOf(existing?.program?.toString().orEmpty()) }
    var variables by remember { mutableStateOf("") }
    var added by remember { mutableStateOf<String?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    var connecting by remember { mutableStateOf<SwarmController.Connecting?>(null) }
    added?.let { id -> state.settings.servers.firstOrNull { it.id == id } }?.let { return ToolPermissions(it, state, swarm, platform, onClose) }
    val body = MaterialTheme.typography.bodyMedium
    val has = existing != null && existing.id in state.withKey
    fun connect() {
        problem = null
        val (server, lines) = try {
            val typed = Program.read(command)
            // What's under Variables wins over the same name in what was pasted.
            val all = Program.variables(typed.variables) + Program.variables(variables)
            // Another command is another server, and mustn't get what was kept for this one.
            val program = if (typed.program.toString() == existing?.program?.toString()) existing.program!! else typed.program
            (existing ?: fresh).copy(name = name.trim().ifEmpty { typed.name ?: program.command.substringAfterLast('/').substringAfterLast('\\') }, url = program.url, program = program) to
                all.entries.joinToString("\n") { "${it.key}=${it.value}" }.ifEmpty { null }
        } catch (e: ChatException) {
            problem = e.message
            return
        }
        val now = swarm.connect(server, lines) { false }
        connecting = now
        scope.launch {
            val failed = now.result()
            connecting = null
            if (failed == null) { if (existing == null) added = server.id else onClose() } else problem = failed.message
        }
    }
    fun leave() {
        connecting?.cancel()
        onClose()
    }
    Popup(
        existing?.name ?: "A program on this PC", ::leave, if (connecting != null) "Starting…" else if (existing != null) "Check and save" else "Add",
        connecting == null && command.isNotBlank(), ::connect, "Cancel", stray = variables.isEmpty() && command == existing?.program?.toString().orEmpty(),
    ) {
        Text("Paste the command from the server's instructions, or its JSON for Claude Desktop or VS Code. What it runs with, like Node.js, Python or Docker, has to be installed on this PC.", style = body)
        OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), label = { Text("Name (optional)") }, singleLine = true)
        OutlinedTextField(
            command, { command = it }, Modifier.fillMaxWidth(), label = { Text("Command") }, placeholder = { Text("npx -y @modelcontextprotocol/server-everything") }, minLines = 2, maxLines = 10,
            textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = Look.code), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false),
        )
        OutlinedTextField(
            variables, { variables = it }, Modifier.fillMaxWidth(), label = { Text(if (has) "Variables (saved, type to replace them all)" else "Variables, like keys (optional)") }, placeholder = { Text("API_KEY=abc123") }, minLines = 2, maxLines = 8,
            textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = Look.code), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
        )
        state.vault?.takeIf { it.count != null }?.let { Text("To keep a value in ${it.name}, write where it is there, like API_KEY=pass://Vault/Item/password.", style = body) }
        Text("It runs as you, so it can do anything you can on this PC. Only add ones you trust.", color = MaterialTheme.colorScheme.error, style = body)
        Text("It stays on this PC and isn't added to your other devices. Chats there can use it while Swarm is open here, and its tools ask you first.", style = body)
        problem?.let { Text(it, color = MaterialTheme.colorScheme.error, style = body) }
        if (existing != null) TextButton({ swarm.removeServer(existing.id); leave() }) { Text("Remove", color = MaterialTheme.colorScheme.error) }
    }
}
