package app.swarm.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import app.swarm.core.Ink
import app.swarm.core.inks

@Composable
fun coloured(code: String, language: String): AnnotatedString {
    val dark = Look.dark
    return remember(code, language, dark) { inked(code, language, dark) }
}

internal fun inked(code: String, language: String, dark: Boolean) = AnnotatedString(code, inks(code, language).map { AnnotatedString.Range(SpanStyle(color = colourOf(it.ink, dark)), it.start, it.end) })

private fun colourOf(ink: Ink, dark: Boolean) = when (ink) {
    Ink.WORD -> if (dark) Color(0xFFFFB454) else Color(0xFF9A4B00)
    Ink.TEXT -> if (dark) Color(0xFFA5D68A) else Color(0xFF2F6B1B)
    Ink.NUMBER -> if (dark) Color(0xFFF79AC0) else Color(0xFFA0286A)
    Ink.NOTE -> if (dark) Color(0xFF8C839C) else Color(0xFF756C84)
    Ink.NAME -> if (dark) Color(0xFF9CC4FF) else Color(0xFF1F5FA8)
}
