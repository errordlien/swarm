package app.swarm.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import app.swarm.core.SwarmController
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

// Hive's family colours: amber on dark ink.
private val Dark = darkColorScheme(
    primary = Color(0xFFFFB938), onPrimary = Color(0xFF2B1A00),
    primaryContainer = Color(0xFF4A3410), onPrimaryContainer = Color(0xFFFFE0A6),
    secondaryContainer = Color(0xFF332C45), onSecondaryContainer = Color(0xFFEAE4F7),
    background = Color(0xFF16121F), onBackground = Color(0xFFEDE9F4),
    surface = Color(0xFF16121F), onSurface = Color(0xFFEDE9F4),
    surfaceVariant = Color(0xFF292338), onSurfaceVariant = Color(0xFFBEB6CD),
    surfaceContainerLowest = Color(0xFF110E19), surfaceContainerLow = Color(0xFF1B1626),
    surfaceContainer = Color(0xFF211B2E), surfaceContainerHigh = Color(0xFF292338), surfaceContainerHighest = Color(0xFF332C45),
    outline = Color(0xFF8A819B), outlineVariant = Color(0xFF3B3450),
    error = Color(0xFFFFB4A9), onError = Color(0xFF680003), errorContainer = Color(0xFF5C1A18), onErrorContainer = Color(0xFFFFDAD5),
)

private val Light = lightColorScheme(
    primary = Color(0xFF8A5100), onPrimary = Color.White,
    primaryContainer = Color(0xFFFFDDB0), onPrimaryContainer = Color(0xFF2C1700),
    secondaryContainer = Color(0xFFEAE3F2), onSecondaryContainer = Color(0xFF231D33),
    background = Color(0xFFFDFBFF), onBackground = Color(0xFF1E1928),
    surface = Color(0xFFFDFBFF), onSurface = Color(0xFF1E1928),
    surfaceVariant = Color(0xFFEBE6F1), onSurfaceVariant = Color(0xFF5A5268),
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color(0xFFF7F3FB),
    surfaceContainer = Color(0xFFF2EDF7), surfaceContainerHigh = Color(0xFFECE6F2), surfaceContainerHighest = Color(0xFFE5DFEC),
    outline = Color(0xFF7C7389), outlineVariant = Color(0xFFD3CBDD),
    error = Color(0xFFB3261E), onError = Color.White, errorContainer = Color(0xFFFFDAD5), onErrorContainer = Color(0xFF410002),
)

@Composable
fun SwarmTheme(dark: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (dark) Dark else Light, content = content)
}

/** Light or dark as the person chose in Settings, or else like the device. [onDark] hears which it is. */
@Composable
fun SwarmTheme(swarm: SwarmController, onDark: (Boolean) -> Unit = {}, content: @Composable () -> Unit) {
    val theme by remember(swarm) { swarm.state.map { it.settings.theme }.distinctUntilChanged() }.collectAsState(null)
    val dark = if (theme == null) isSystemInDarkTheme() else theme == "dark"
    LaunchedEffect(dark) { onDark(dark) }
    SwarmTheme(dark, content)
}
