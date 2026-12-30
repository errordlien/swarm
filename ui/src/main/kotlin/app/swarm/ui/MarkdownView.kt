package app.swarm.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import app.swarm.core.Block
import app.swarm.core.artifactKind
import app.swarm.core.parseInline
import app.swarm.core.parseMarkdown
import app.swarm.core.parsePatch
import kotlinx.coroutines.delay

/** With [onOpen], a page, document or long code shows as a card, which says which code block it was. */
@Composable
fun MarkdownView(text: String, platform: Platform, modifier: Modifier = Modifier, onOpen: ((Int) -> Unit)? = null) {
    val blocks = remember(text) { parseMarkdown(text) }
    Blocks(blocks, platform, modifier, onOpen)
}

@Composable
private fun Blocks(blocks: List<Block>, platform: Platform, modifier: Modifier = Modifier, onOpen: ((Int) -> Unit)? = null) {
    val type = MaterialTheme.typography
    Column(modifier, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        blocks.forEach { block ->
            when (block) {
                is Block.Paragraph -> Inline(block.text, type.bodyLarge, platform)
                is Block.Heading -> Inline(
                    block.text,
                    (when (block.level) { 1 -> type.headlineSmall; 2 -> type.titleLarge; else -> type.titleMedium }).copy(fontWeight = FontWeight.SemiBold),
                    platform, Modifier.padding(top = 6.dp),
                )
                is Block.Item -> Row(Modifier.padding(start = (block.depth.coerceAtMost(6) * 20).dp)) {
                    Text(block.marker, Modifier.widthIn(min = 22.dp).padding(end = 6.dp), style = type.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Inline(block.text, type.bodyLarge, platform, Modifier.weight(1f))
                }
                is Block.Code -> if (onOpen != null && block.artifactKind() != null) DisableSelection { ArtifactCard(block) { onOpen(blocks.filterIsInstance<Block.Code>().indexOfFirst { it === block }) } } else CodeBlock(block, platform)
                is Block.Quote -> Row(Modifier.height(IntrinsicSize.Min)) {
                    Spacer(Modifier.width(3.dp).fillMaxHeight().clip(RoundedCornerShape(2.dp)).background(MaterialTheme.colorScheme.outlineVariant))
                    // Tables and code scroll sideways, which can't be measured in advance, so quotes show them as text.
                    Column(Modifier.padding(start = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        block.blocks.forEach { QuoteLine(it, platform) }
                    }
                }
                is Block.Table -> Table(block, platform)
                Block.Rule -> HorizontalDivider(Modifier.padding(vertical = 6.dp))
            }
        }
    }
}

@Composable
private fun QuoteLine(block: Block, platform: Platform) {
    val style = MaterialTheme.typography.bodyLarge
    when (block) {
        is Block.Paragraph -> Inline(block.text, style, platform)
        is Block.Heading -> Inline(block.text, style.copy(fontWeight = FontWeight.SemiBold), platform)
        is Block.Item -> Inline("${block.marker} ${block.text}", style, platform)
        is Block.Code -> Text(block.code, style = style.copy(fontFamily = Look.code))
        is Block.Quote -> block.blocks.forEach { QuoteLine(it, platform) }
        is Block.Table -> Text(block.rows.joinToString("\n") { it.joinToString("  |  ") }, style = style)
        Block.Rule -> Unit
    }
}

@Composable
private fun Inline(text: String, style: TextStyle, platform: Platform, modifier: Modifier = Modifier) {
    val codeBack = MaterialTheme.colorScheme.surfaceContainerHigh
    val linkColour = MaterialTheme.colorScheme.primary
    val codeFont = Look.code
    val styled = remember(text, codeBack, linkColour, codeFont) { annotate(text, codeBack, codeFont, linkColour, platform) }
    Text(styled, modifier, style = style)
}

private fun annotate(text: String, codeBack: Color, codeFont: FontFamily, linkColour: Color, platform: Platform): AnnotatedString = buildAnnotatedString {
    parseInline(text).forEach { span ->
        val style = SpanStyle(
            fontWeight = if (span.bold) FontWeight.SemiBold else null,
            fontStyle = if (span.italic) FontStyle.Italic else null,
            fontFamily = if (span.code) codeFont else null,
            background = if (span.code) codeBack else Color.Unspecified,
            textDecoration = if (span.strike) TextDecoration.LineThrough else null,
        )
        val url = span.link
        if (url == null) {
            withStyle(style) { append(span.text) }
        } else {
            pushLink(LinkAnnotation.Clickable(url, TextLinkStyles(SpanStyle(color = linkColour, textDecoration = TextDecoration.Underline))) { platform.openUrl(url) })
            withStyle(style) { append(span.text) }
            pop()
        }
    }
}

@Composable
private fun CodeBlock(block: Block.Code, platform: Platform) {
    val patch = remember(block) { if (block.language.lowercase() in setOf("diff", "patch")) parsePatch(block.code) else emptyList() }
    if (patch.isNotEmpty()) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            patch.forEachIndexed { i, file -> DiffView(file.rows, Modifier.heightIn(max = 480.dp), file.name) { if (i == 0) TextButton({ platform.copy(block.code) }) { Text("Copy") } } }
        }
        return
    }
    Panel {
        DisableSelection {
            Row(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainer).padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(block.language.ifEmpty { "Code" }, Modifier.weight(1f), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                CopyButton { platform.copy(block.code) }
            }
        }
        Text(
            coloured(block.code, block.language), Modifier.horizontalScroll(rememberScrollState()).padding(16.dp),
            style = MaterialTheme.typography.bodyMedium.copy(fontFamily = Look.code), softWrap = false,
        )
    }
}

/** Says that it worked, as nothing else shows it. */
@Composable
private fun CopyButton(onCopy: () -> Unit) {
    var copied by remember { mutableStateOf(0) }
    LaunchedEffect(copied) { if (copied > 0) { delay(1_800); copied = 0 } }
    TextButton({ onCopy(); copied++ }, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onSurfaceVariant)) {
        Icon(if (copied > 0) Icons.Outlined.Check else Icons.Outlined.ContentCopy, null, Modifier.size(15.dp))
        Text(if (copied > 0) "Copied" else "Copy", Modifier.padding(start = 6.dp), style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
private fun Table(table: Block.Table, platform: Platform) {
    val shape = RoundedCornerShape(14.dp)
    val columns = table.rows.first().indices
    // Each column is as wide as its longest cell needs, within reason.
    val widths = remember(table) { columns.map { c -> (table.rows.maxOf { it[c].length } * 8 + 24).coerceIn(72, 280) } }
    Column(Modifier.clip(shape).border(1.dp, MaterialTheme.colorScheme.outlineVariant, shape).horizontalScroll(rememberScrollState())) {
        table.rows.forEachIndexed { index, row ->
            if (index > 0) HorizontalDivider(Modifier.width(widths.sum().dp), color = MaterialTheme.colorScheme.outlineVariant)
            Row(if (index == 0) Modifier.background(MaterialTheme.colorScheme.surfaceContainer) else Modifier) {
                columns.forEach { c ->
                    val style = MaterialTheme.typography.bodyMedium
                    Inline(row[c], if (index == 0) style.copy(fontWeight = FontWeight.SemiBold) else style, platform, Modifier.width(widths[c].dp).padding(horizontal = 12.dp, vertical = 8.dp))
                }
            }
        }
    }
}
