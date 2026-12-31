package app.swarm.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Forum
import androidx.compose.material.icons.outlined.Newspaper
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.AccountBalance
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.CameraAlt
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.DirectionsCar
import androidx.compose.material.icons.outlined.Favorite
import androidx.compose.material.icons.outlined.Flight
import androidx.compose.material.icons.outlined.Groups
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Lightbulb
import androidx.compose.material.icons.outlined.MusicNote
import androidx.compose.material.icons.outlined.Pets
import androidx.compose.material.icons.outlined.Restaurant
import androidx.compose.material.icons.outlined.School
import androidx.compose.material.icons.outlined.Science
import androidx.compose.material.icons.outlined.ShoppingCart
import androidx.compose.material.icons.outlined.SportsEsports
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material.icons.outlined.Topic
import androidx.compose.material.icons.outlined.Work
import androidx.compose.material.icons.outlined.Yard
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.swarm.core.Project
import app.swarm.core.emojiIn

/** By the name saved in [Project.icon]. Names can be added, but not changed. */
private val Symbols: Map<String, ImageVector> = linkedMapOf(
    "work" to Icons.Outlined.Work, "home" to Icons.Outlined.Home, "code" to Icons.Outlined.Code, "server" to Icons.Outlined.Storage,
    "idea" to Icons.Outlined.Lightbulb, "people" to Icons.Outlined.Groups, "study" to Icons.Outlined.School, "science" to Icons.Outlined.Science,
    "money" to Icons.Outlined.AccountBalance, "shopping" to Icons.Outlined.ShoppingCart, "travel" to Icons.Outlined.Flight, "car" to Icons.Outlined.DirectionsCar,
    "health" to Icons.Outlined.Favorite, "food" to Icons.Outlined.Restaurant, "garden" to Icons.Outlined.Yard, "pets" to Icons.Outlined.Pets,
    "tools" to Icons.Outlined.Build, "photos" to Icons.Outlined.CameraAlt, "music" to Icons.Outlined.MusicNote, "games" to Icons.Outlined.SportsEsports,
    "chat" to Icons.Outlined.Forum, "news" to Icons.Outlined.Newspaper, "calendar" to Icons.Outlined.CalendarMonth, "watch" to Icons.Outlined.Visibility,
)

/** By the name saved in [Project.color]: for a dark background, and for a light one. */
private val Colors: Map<String, Pair<Color, Color>> = linkedMapOf(
    "" to (Color(0xFFFFB95C) to Color(0xFF8A5100)),
    "red" to (Color(0xFFFFB4A9) to Color(0xFFB3261E)),
    "pink" to (Color(0xFFFFB0CF) to Color(0xFFA0286A)),
    "purple" to (Color(0xFFD5BBFF) to Color(0xFF6B45B5)),
    "blue" to (Color(0xFFA8C8FF) to Color(0xFF1F5FA8)),
    "teal" to (Color(0xFF80D5D0) to Color(0xFF00696A)),
    "green" to (Color(0xFF9CD67D) to Color(0xFF356A1C)),
    "grey" to (Color(0xFFCAC4D0) to Color(0xFF5A5268)),
)

@Composable
private fun colorOf(name: String): Color {
    val (onDark, onLight) = Colors[name] ?: Colors.getValue("")
    return if (MaterialTheme.colorScheme.background.luminance() < 0.5f) onDark else onLight
}

@Composable
fun ProjectIcon(project: Project, size: Dp = 28.dp) {
    val color = colorOf(project.color)
    Box(Modifier.size(size).clip(RoundedCornerShape(size / 3.5f)).background(color.copy(alpha = 0.16f)), contentAlignment = Alignment.Center) {
        val emoji = emojiIn(project.icon)
        if (emoji != null) Text(emoji, fontSize = (size.value * 0.56f).sp, lineHeight = (size.value * 0.7f).sp, maxLines = 1)
        else Icon(Symbols[project.icon] ?: Icons.Outlined.Topic, null, Modifier.size(size * 0.64f), tint = color)
    }
}

/** Picks a symbol or any emoji, and a colour. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun IconPicker(project: Project, onChange: (Project) -> Unit) {
    var typed by remember { mutableStateOf(emojiIn(project.icon).orEmpty()) }
    val picked = MaterialTheme.colorScheme.primary
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Colors.keys.forEach { name ->
                val on = project.color == name
                Box(
                    Modifier.size(36.dp).clip(CircleShape).then(if (on) Modifier.border(2.dp, picked, CircleShape) else Modifier)
                        .clickable(role = Role.RadioButton) { onChange(project.copy(color = name)) }
                        .semantics { contentDescription = "Colour ${name.ifEmpty { "amber" }}"; selected = on },
                    contentAlignment = Alignment.Center,
                ) { Box(Modifier.size(24.dp).clip(CircleShape).background(colorOf(name))) }
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            (listOf("" to Icons.Outlined.Topic) + Symbols.toList()).forEach { (name, symbol) ->
                val on = project.icon == name
                val shape = RoundedCornerShape(10.dp)
                Box(
                    Modifier.size(40.dp).clip(shape).then(if (on) Modifier.border(2.dp, picked, shape) else Modifier)
                        .clickable(role = Role.RadioButton) { typed = ""; onChange(project.copy(icon = name)) }
                        .semantics { contentDescription = "Icon ${name.ifEmpty { "folder" }}"; selected = on },
                    contentAlignment = Alignment.Center,
                ) { Icon(symbol, null, Modifier.size(22.dp), tint = colorOf(project.color)) }
            }
        }
        OutlinedTextField(
            typed,
            { text ->
                // The newest one, when there's one already.
                val emoji = emojiIn(text.removePrefix(typed)) ?: emojiIn(text)
                if (text.isBlank()) { typed = ""; if (emojiIn(project.icon) != null) onChange(project.copy(icon = "")) }
                else if (emoji != null) { typed = emoji; onChange(project.copy(icon = emoji)) }
            },
            Modifier.fillMaxWidth(), singleLine = true, label = { Text("Or any emoji") },
        )
    }
}
