package app.swarm.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ChevronLeft
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.SaveAlt
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.swarm.core.Artifact
import app.swarm.core.ArtifactKind
import app.swarm.core.Block
import app.swarm.core.ChatException
import app.swarm.core.artifactKind
import app.swarm.core.artifactName
import app.swarm.core.boxedPage
import app.swarm.core.fileName
import kotlinx.coroutines.launch

/** Which one is open. A null [version] follows the newest. */
data class OpenArtifact(val key: String, val version: Int? = null)

/** Stands in for the code in a reply. */
@Composable
fun ArtifactCard(block: Block.Code, onOpen: () -> Unit) {
    val shape = RoundedCornerShape(10.dp)
    Row(
        Modifier.fillMaxWidth().clip(shape).background(MaterialTheme.colorScheme.surfaceContainerLow).border(1.dp, MaterialTheme.colorScheme.outlineVariant, shape)
            .clickable(onClickLabel = "Open", onClick = onOpen).padding(14.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(Icons.Outlined.Description, null, tint = MaterialTheme.colorScheme.primary)
        Column(Modifier.weight(1f)) {
            Text(block.artifactName(), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
            val lines = block.code.count { it == '\n' } + 1
            Text("${block.artifactKind()?.label}, $lines ${if (lines == 1) "line" else "lines"}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text("Open", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
    }
}

@Composable
fun ArtifactPanel(artifact: Artifact, at: Int?, platform: Platform, onVersion: (Int?) -> Unit, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    val last = artifact.versions.lastIndex
    val index = (at ?: last).coerceIn(0, last)
    val version = artifact.versions[index]
    var code by remember(artifact.key) { mutableStateOf(false) }
    var problem by remember(artifact.key) { mutableStateOf<String?>(null) }
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(artifact.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
            IconButton({ platform.copy(version.code) }) { Icon(Icons.Outlined.ContentCopy, "Copy") }
            IconButton({
                scope.launch {
                    problem = null
                    try { platform.saveFile(artifact.fileName(), version.code.encodeToByteArray()) } catch (e: ChatException) { problem = e.message }
                }
            }) { Icon(Icons.Outlined.SaveAlt, "Save as a file") }
            IconButton(onClose) { Icon(Icons.Outlined.Close, "Close") }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (artifact.kind != ArtifactKind.CODE) {
                FilterChip(!code, { code = false }, { Text("Preview") })
                FilterChip(code, { code = true }, { Text("Code") })
            }
            Box(Modifier.weight(1f))
            if (last > 0) {
                IconButton({ onVersion(index - 1) }, enabled = index > 0) { Icon(Icons.Outlined.ChevronLeft, "Earlier version") }
                Text("${index + 1}/${last + 1}", style = MaterialTheme.typography.labelMedium)
                IconButton({ onVersion((index + 1).takeIf { it < last }) }, enabled = index < last) { Icon(Icons.Outlined.ChevronRight, "Later version") }
            }
        }
        problem?.let { Text(it, Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.error) }
        HorizontalDivider(Modifier.padding(top = 4.dp), color = MaterialTheme.colorScheme.outlineVariant)
        when {
            code || artifact.kind == ArtifactKind.CODE -> SelectionContainer(Modifier.weight(1f)) {
                Text(
                    version.code, Modifier.fillMaxSize().verticalScroll(rememberScrollState()).horizontalScroll(rememberScrollState()).padding(16.dp),
                    style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace), softWrap = false,
                )
            }
            artifact.kind == ArtifactKind.DOCUMENT -> SelectionContainer(Modifier.weight(1f)) {
                Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp)) { MarkdownView(version.code, platform) }
            }
            // Half a page would flicker and throw errors.
            !version.finished -> Text("It'll show here once it's written.", Modifier.padding(20.dp), color = quiet)
            else -> {
                val page = remember(version.code) { boxedPage(version.code) }
                if (platform.showsPages) platform.Page(page, Modifier.weight(1f).fillMaxWidth())
                else Column(Modifier.weight(1f).fillMaxWidth().padding(24.dp), Arrangement.spacedBy(12.dp, Alignment.CenterVertically), Alignment.CenterHorizontally) {
                    Button({
                        problem = null
                        scope.launch { try { platform.openPage(page) } catch (e: ChatException) { problem = e.message } }
                    }) { Text("Open in your browser") }
                    Text("It runs boxed in. It can't see your files or go online, except to load common code libraries.", color = quiet, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}
