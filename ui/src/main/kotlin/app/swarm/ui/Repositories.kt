package app.swarm.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.swarm.core.ChatException
import app.swarm.core.GitHubRepository
import app.swarm.core.Project
import app.swarm.core.SwarmController

/** The code a project is about, and more to add to it. */
@Composable
internal fun Repositories(project: Project, swarm: SwarmController) {
    var adding by remember { mutableStateOf(false) }
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    Text(
        "Each chat and thread here gets its own copy of these from GitHub. It can read and change it, test it in your server's sandbox, and push to a branch of its own for a pull request.",
        style = MaterialTheme.typography.bodyMedium, color = quiet,
    )
    val linked = project.linkedRepos
    if (linked.isNotEmpty()) Panel {
        linked.forEachIndexed { i, repo ->
            if (i > 0) Line()
            Row(Modifier.padding(start = 14.dp, end = 4.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Tile(Icons.Outlined.Code, 34.dp)
                Column(Modifier.weight(1f)) {
                    Text(repo.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                    if (!repo.copied) Text("Chats know about it, but can't open it from here", style = MaterialTheme.typography.bodySmall, color = quiet)
                }
                IconButton({ swarm.change(project.id) { it.unlinkingRepo(repo.name) } }) { Icon(Icons.Outlined.Close, "Remove ${repo.name}", Modifier.size(18.dp)) }
            }
        }
    }
    FilledTonalButton({ adding = true }) { Text("Add repositories") }
    if (adding) RepositoryDialog(project, swarm) { adding = false }
}

@Composable
fun RepositoryDialog(project: Project, swarm: SwarmController, onClose: () -> Unit) {
    var typed by remember { mutableStateOf("") }
    var all by remember { mutableStateOf<List<GitHubRepository>?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    var refused by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        try { all = swarm.repositories() } catch (e: ChatException) { problem = e.message; all = emptyList() }
    }
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    val linked = project.onGitHub.map { it.lowercase() }.toSet()
    fun turn(name: String, on: Boolean) {
        refused = null
        try { swarm.change(project.id) { if (on) it.linkingRepo(name) else it.unlinkingRepo(name) } } catch (e: ChatException) { refused = e.message }
    }
    Popup("Add repositories", onClose, action = "Done", onAction = onClose, scrolls = false) {
        SearchBox(typed, { typed = it }, "Search, or type owner/name", Icons.Outlined.Search, Modifier.fillMaxWidth())
        refused?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        LazyColumn(Modifier.weight(1f, fill = false).fillMaxWidth()) {
            val wanted = typed.trim()
            val some = all.orEmpty().filter { it.name.contains(wanted, ignoreCase = true) }
            if (all == null) item { Text("Looking on GitHub…", Modifier.padding(8.dp), color = quiet) }
            problem?.let { item { Text(it, Modifier.padding(8.dp), color = quiet) } }
            items(some, key = { it.name }) { repo ->
                RepositoryRow(repo.name, listOfNotNull("Private".takeIf { repo.closed }, repo.about.ifBlank { null }).joinToString(" · "), repo.name.lowercase() in linked) { turn(repo.name, it) }
            }
            if (all != null && "/" in wanted && some.none { it.name.equals(wanted, ignoreCase = true) }) item(key = "typed") {
                FilledTonalButton({ turn(wanted, true); if (refused == null) typed = "" }, Modifier.padding(vertical = 8.dp), shape = RoundedCornerShape(14.dp)) { Text("Add \"$wanted\"", maxLines = 1, overflow = TextOverflow.Ellipsis) }
            } else if (all != null && problem == null && some.isEmpty()) item { Text("None of yours match. Type owner/name to add one from someone else.", Modifier.padding(8.dp), color = quiet) }
        }
    }
}

@Composable
private fun RepositoryRow(name: String, about: String, on: Boolean, onChange: (Boolean) -> Unit) =
    Row(
        Modifier.fillMaxWidth().toggleable(on, role = Role.Checkbox, onValueChange = onChange).heightIn(min = 52.dp).padding(horizontal = 4.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Checkbox(on, null)
        Column(Modifier.weight(1f)) {
            Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
            if (about.isNotEmpty()) Text(about, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
