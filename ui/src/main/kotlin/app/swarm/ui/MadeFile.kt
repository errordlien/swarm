package app.swarm.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.SaveAlt
import androidx.compose.material.icons.outlined.Slideshow
import androidx.compose.material.icons.outlined.TableChart
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.swarm.core.Attachment
import app.swarm.core.AttachmentKind
import app.swarm.core.ChatException
import app.swarm.core.SwarmController
import app.swarm.core.isScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Kinds that only show something when opened. Anything else could be a program, so it's only for saving. */
private val OPENS = setOf("pdf", "docx", "xlsx", "pptx", "png", "jpg", "jpeg", "gif", "webp", "csv", "txt", "md", "mp3", "wav", "ogg", "m4a", "flac")

/** Something a tool made: a picture as it is, anything else as a card. [arrived] changes when a missing file may have come. */
@Composable
fun MadeFile(file: Attachment, swarm: SwarmController, platform: Platform, arrived: Int) {
    if (file.isScreen) return ScreenCard(file, swarm, platform)
    val scope = rememberCoroutineScope()
    var problem by remember(file.id) { mutableStateOf<String?>(null) }
    val ending = file.name.substringAfterLast('.', "").lowercase()
    fun with(action: suspend (ByteArray) -> Unit) {
        scope.launch {
            problem = null
            try {
                action(swarm.file(file.id) ?: throw ChatException("This file isn't on this device yet. Open Swarm on the device it was made on."))
            } catch (e: ChatException) {
                problem = e.message
            }
        }
    }
    val open = if (ending in OPENS) ({ with { platform.openFile(file.name, file.mime, it) } }) else null
    val shape = RoundedCornerShape(14.dp)
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (file.kind == AttachmentKind.IMAGE) {
            val picture by produceState<ImageBitmap?>(null, file.id, arrived) {
                if (value == null) value = withContext(Dispatchers.Default) { swarm.file(file.id)?.let { platform.decodeImage(it, 1600) } }
            }
            picture?.let {
                Image(
                    it, file.name, Modifier.widthIn(max = 560.dp).heightIn(max = 480.dp).clip(shape).clickable(enabled = open != null, onClickLabel = "Open") { open?.invoke() },
                    contentScale = ContentScale.Fit,
                )
            }
        }
        Row(
            Modifier.fillMaxWidth().clip(shape).background(MaterialTheme.colorScheme.surfaceContainerLow).border(1.dp, MaterialTheme.colorScheme.outlineVariant, shape)
                .clickable(enabled = open != null, onClickLabel = "Open") { open?.invoke() }.padding(start = 10.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val icon = when {
                file.kind == AttachmentKind.IMAGE -> Icons.Outlined.Image
                ending in setOf("xlsx", "csv") -> Icons.Outlined.TableChart
                ending == "pptx" -> Icons.Outlined.Slideshow
                else -> Icons.Outlined.Description
            }
            Tile(icon)
            Column(Modifier.weight(1f).padding(vertical = 10.dp)) {
                Text(file.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                Text(size(file.size), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (open != null) Text("Open", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            IconButton({ with { platform.saveFile(file.name, it) } }) { Icon(Icons.Outlined.SaveAlt, "Save ${file.name}") }
        }
        problem?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
    }
}

private fun size(bytes: Long) = if (bytes < 1_000_000) "${maxOf(1, bytes / 1000)} KB" else "%.1f MB".format(bytes / 1_000_000.0)
