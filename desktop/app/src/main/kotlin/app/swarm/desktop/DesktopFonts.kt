package app.swarm.desktop

import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.platform.Font
import app.swarm.ui.Fonts

val desktopFonts = Fonts(
    FontFamily(Font("font/geist_regular.ttf"), Font("font/geist_italic.ttf", style = FontStyle.Italic), Font("font/geist_medium.ttf", FontWeight.Medium), Font("font/geist_semibold.ttf", FontWeight.SemiBold)),
    FontFamily(Font("font/geist_mono_regular.ttf")),
)
