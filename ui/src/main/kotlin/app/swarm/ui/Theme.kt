package app.swarm.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import app.swarm.core.SwarmController
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

// Hive's family colours: amber on dark ink. Amber is for what to press and what's alive, not for every link and label.
private val Dark = darkColorScheme(
    primary = Color(0xFFFFBC42), onPrimary = Color(0xFF2B1A00),
    primaryContainer = Color(0xFF3D2C10), onPrimaryContainer = Color(0xFFFFE0A6),
    secondary = Color(0xFFCFC6DD), onSecondary = Color(0xFF2A2534),
    secondaryContainer = Color(0xFF383145), onSecondaryContainer = Color(0xFFF1EDF7),
    background = Color(0xFF141219), onBackground = Color(0xFFF1EDF7),
    surface = Color(0xFF141219), onSurface = Color(0xFFF1EDF7),
    surfaceVariant = Color(0xFF2B2635), onSurfaceVariant = Color(0xFFA9A1B8),
    surfaceContainerLowest = Color(0xFF0E0C12), surfaceContainerLow = Color(0xFF1A1721),
    surfaceContainer = Color(0xFF1F1B27), surfaceContainerHigh = Color(0xFF26222F), surfaceContainerHighest = Color(0xFF312C3C),
    outline = Color(0xFF7D748D), outlineVariant = Color(0xFF302B3B),
    error = Color(0xFFFFB4A9), onError = Color(0xFF680003), errorContainer = Color(0xFF4A1A1A), onErrorContainer = Color(0xFFFFDAD5),
)

private val Light = lightColorScheme(
    primary = Color(0xFF8F5200), onPrimary = Color.White,
    primaryContainer = Color(0xFFFFE6BF), onPrimaryContainer = Color(0xFF3A2000),
    secondary = Color(0xFF5F566E), onSecondary = Color.White,
    secondaryContainer = Color(0xFFE6E0EE), onSecondaryContainer = Color(0xFF1C1824),
    background = Color.White, onBackground = Color(0xFF1C1824),
    surface = Color.White, onSurface = Color(0xFF1C1824),
    surfaceVariant = Color(0xFFEFEBF4), onSurfaceVariant = Color(0xFF655D74),
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color(0xFFFAF8FC),
    surfaceContainer = Color(0xFFF6F3F9), surfaceContainerHigh = Color(0xFFF0ECF4), surfaceContainerHighest = Color(0xFFE7E2ED),
    outline = Color(0xFF857C93), outlineVariant = Color(0xFFE4DFEA),
    error = Color(0xFFB3261E), onError = Color.White, errorContainer = Color(0xFFFFE5E1), onErrorContainer = Color(0xFF410002),
)

/** The lettering, which Android and Windows each load their own way from ui/src/main/res/font. */
class Fonts(val text: FontFamily = FontFamily.Default, val code: FontFamily = FontFamily.Monospace)

private val LocalFonts = staticCompositionLocalOf { Fonts() }
private val LocalDark = staticCompositionLocalOf { false }

/** What Material's own colours have no place for. */
object Look {
    val code: FontFamily @Composable get() = LocalFonts.current.code
    val dark: Boolean @Composable get() = LocalDark.current

    /** Behind the chats and Settings' sections, a step back from the page. */
    val sidebar: Color @Composable get() = if (dark) Color(0xFF0F0D14) else Color(0xFFF7F5FA)

    /** The honey in Hive's icons, for the one thing on screen to press. Dark lettering goes on it in both themes. */
    val honey = Brush.linearGradient(listOf(Color(0xFFFFD15C), Color(0xFFFFA81E), Color(0xFFF98A20)))
    val onHoney = Color(0xFF2B1A00)
}

private fun typography(font: FontFamily): Typography {
    // Material's own spacing is made for Roboto, and is too loose for this.
    fun style(size: Int, line: Int, weight: FontWeight = FontWeight.Normal, spacing: Double = 0.0) =
        TextStyle(fontFamily = font, fontSize = size.sp, lineHeight = line.sp, fontWeight = weight, letterSpacing = spacing.em)
    return Typography(
        displaySmall = style(34, 40, FontWeight.SemiBold, -0.025), headlineLarge = style(30, 36, FontWeight.SemiBold, -0.025),
        headlineMedium = style(27, 34, FontWeight.SemiBold, -0.022), headlineSmall = style(23, 30, FontWeight.SemiBold, -0.018),
        titleLarge = style(19, 26, FontWeight.SemiBold, -0.012), titleMedium = style(16, 22, FontWeight.SemiBold, -0.008), titleSmall = style(14, 20, FontWeight.Medium),
        bodyLarge = style(16, 26), bodyMedium = style(14, 21), bodySmall = style(13, 18),
        labelLarge = style(14, 20, FontWeight.Medium), labelMedium = style(12, 16, FontWeight.Medium), labelSmall = style(11, 15, FontWeight.Medium),
    )
}

private val Corners = Shapes(
    extraSmall = RoundedCornerShape(10.dp), small = RoundedCornerShape(10.dp), medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(18.dp), extraLarge = RoundedCornerShape(24.dp),
)

@Composable
fun SwarmTheme(dark: Boolean = isSystemInDarkTheme(), fonts: Fonts = Fonts(), content: @Composable () -> Unit) {
    val type = remember(fonts) { typography(fonts.text) }
    CompositionLocalProvider(LocalFonts provides fonts, LocalDark provides dark) {
        MaterialTheme(if (dark) Dark else Light, Corners, type, content)
    }
}

/** Light or dark as the person chose in Settings, or else like the device. [onDark] hears which it is. */
@Composable
fun SwarmTheme(swarm: SwarmController, fonts: Fonts, onDark: (Boolean) -> Unit = {}, content: @Composable () -> Unit) {
    val theme by remember(swarm) { swarm.state.map { it.settings.theme }.distinctUntilChanged() }.collectAsState(null)
    val dark = if (theme == null) isSystemInDarkTheme() else theme == "dark"
    LaunchedEffect(dark) { onDark(dark) }
    SwarmTheme(dark, fonts, content)
}
