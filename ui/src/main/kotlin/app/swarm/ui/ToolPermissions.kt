package app.swarm.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.swarm.core.ChatException
import app.swarm.core.Permission
import app.swarm.core.ServerTool
import app.swarm.core.SwarmController
import app.swarm.core.SwarmState
import app.swarm.core.ToolServer
import app.swarm.core.visible

/** What can be picked for [server]. Auto needs Swarm to know what the tools do. */
private fun picks(server: ToolServer) = Permission.entries.filter { it != Permission.AUTO || server.known }

private fun name(may: Permission) = when (may) { Permission.ALLOW -> "Allow"; Permission.AUTO -> "Auto"; Permission.ASK -> "Ask"; Permission.OFF -> "Off" }

/** How many tools a server has, and what they may do. */
internal fun toolsLine(server: ToolServer): String {
    val by = server.tools.groupingBy { server.permission(it.name) }.eachCount()
    val said = listOf(Permission.ALLOW to "allowed", Permission.AUTO to "on auto", Permission.ASK to "ask first", Permission.OFF to "off").mapNotNull { (may, word) -> by[may]?.let { it to word } }
    if (server.tools.isEmpty()) return "0 tools"
    val total = "${server.tools.size} ${if (server.tools.size == 1) "tool" else "tools"}"
    return total + (if (said.size == 1) ", " else ": ") + if (said.size == 1) (if (server.tools.size == 1 && said[0].second == "ask first") "asks first" else said[0].second) else said.joinToString { (count, word) -> "$count ${if (count == 1 && word == "ask first") "asks first" else word}" }
}

/** What a server offers, and what models may do with each tool, some of them, or all. */
@Composable
internal fun ToolPermissions(server: ToolServer, state: SwarmState, swarm: SwarmController, platform: Platform, onClose: () -> Unit) {
    var connection by remember { mutableStateOf(false) }
    var search by remember { mutableStateOf("") }
    var problem by remember { mutableStateOf<String?>(null) }
    // It may have more, or others, than when it was connected.
    LaunchedEffect(server.id, server.url) { if (server.on) try { swarm.refreshTools(server); problem = null } catch (e: ChatException) { problem = e.message } }
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    val small = MaterialTheme.typography.bodySmall
    val (looks, others) = server.tools.partition { it.reads }
    Popup(server.name, onClose, scrolls = false) {
        LazyColumn(Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                Panel { OpenRow("Connection", "Address, sign-in and removing it.", { connection = true }, start = { Tile(Icons.Outlined.Link, 34.dp) }) }
            }
            problem?.let { item { Text("Couldn't check for new tools. $it", style = small, color = MaterialTheme.colorScheme.error) } }
            item {
                Panel {
                    val later = when (server.permission("")) { Permission.ALLOW -> "Tools it adds later are allowed too."; Permission.AUTO -> "Tools it adds later are on auto too."; Permission.ASK -> "Tools it adds later will ask first."; Permission.OFF -> "Tools it adds later will be off." }
                    Bulk("All ${server.tools.size} tools", later, server, server.tools) { swarm.permit(server.id, it) }
                }
            }
            item {
                Text("Allow runs a tool without asking. ${if (server.known) "Auto goes ahead with routine work and asks about the rest. " else ""}Ask shows you each use first, unless you've said always in that chat. Off hides it from models. Watches and scheduled tasks always ask, until you say always there.", style = small, color = quiet)
            }
            if (server.tools.any { server.permission(it.name) == Permission.ALLOW && !it.reads }) item {
                Text("Models use allowed tools on their own. A web page or file a model reads could trick it into misusing them.", style = small, color = MaterialTheme.colorScheme.error)
            }
            if (server.tools.size > 8) item { SearchBox(search, { search = it }, "Find a tool", Icons.Outlined.Search, Modifier.fillMaxWidth()) }
            fun set(tool: ServerTool, may: Permission) = swarm.permit(server.id, may, listOf(tool.name))
            when {
                search.isNotBlank() -> {
                    val found = server.tools.filter { tool -> search.trim().split(' ').all { word -> listOfNotNull(tool.name, tool.title, tool.description).any { it.contains(word, ignoreCase = true) } } }
                    if (found.isEmpty()) item { Text("No tool like that.", style = small, color = quiet) } else tools(found, server, ::set)
                }
                looks.isEmpty() || others.isEmpty() -> {
                    if (others.isEmpty()) item { Text(LOOKS, style = small, color = quiet) }
                    tools(server.tools, server, ::set)
                }
                else -> {
                    item { Panel { Bulk("Only look things up", LOOKS, server, looks) { swarm.permit(server.id, it, looks.map { tool -> tool.name }) } } }
                    tools(looks, server, ::set)
                    item { Panel { Bulk("May change things", "Also those the service says nothing about.", server, others) { swarm.permit(server.id, it, others.map { tool -> tool.name }) } } }
                    tools(others, server, ::set)
                }
            }
        }
    }
    if (connection) ServerDialog(server, null, state, swarm, platform) { connection = false }
}

private const val LOOKS = "That's what the service says about them. Swarm can't check."

private fun LazyListScope.tools(tools: List<ServerTool>, server: ToolServer, set: (ServerTool, Permission) -> Unit) = itemsIndexed(tools) { i, tool ->
    if (i > 0) Line()
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    var whole by remember(tool.name) { mutableStateOf(false) }
    val about = remember(tool.description) { visible(tool.description.trim()) }
    Column(Modifier.fillMaxWidth().padding(top = if (i > 0) 12.dp else 0.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(visible(tool.title ?: tool.name), Modifier.weight(1f), maxLines = 3, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
            val picks = picks(server)
            Choices(picks.map(::name), picks.indexOf(server.permission(tool.name))) { set(tool, picks[it]) }
        }
        if (about.isNotEmpty()) Text(about, Modifier.fillMaxWidth().clickable(onClickLabel = if (whole) "Show less" else "Show all of it") { whole = !whole }, maxLines = if (whole) Int.MAX_VALUE else 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = quiet)
    }
}

/** One choice for many tools. None is on while they differ. */
@Composable
private fun Bulk(title: String, about: String, server: ToolServer, tools: List<ServerTool>, onPick: (Permission) -> Unit) {
    val same = tools.map { server.permission(it.name) }.distinct().singleOrNull()
    Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            val picks = picks(server)
            Choices(picks.map(::name), picks.indexOf(same)) { onPick(picks[it]) }
        }
        Text(if (same == null) "$about They differ now, and picking one sets them all." else about, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
