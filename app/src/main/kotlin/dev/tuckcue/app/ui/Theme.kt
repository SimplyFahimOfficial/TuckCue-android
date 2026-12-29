package dev.tuckcue.app.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val Forest = Color(0xFF064E3B)
private val Ivory = Color(0xFFFFF7E6)
private val Lime = Color(0xFFC6F66B)
private val Ink = Color(0xFF10231D)

// Lime is used only as a container behind dark text or as an accent on dark surfaces.
private val Light = lightColorScheme(
    primary = Forest,
    onPrimary = Ivory,
    primaryContainer = Lime,
    onPrimaryContainer = Ink,
    secondary = Forest,
    onSecondary = Ivory,
    secondaryContainer = Color(0xFFDDEBD0),
    onSecondaryContainer = Ink,
    background = Ivory,
    onBackground = Ink,
    surface = Ivory,
    onSurface = Ink,
    surfaceVariant = Color(0xFFF1E9D6),
    onSurfaceVariant = Color(0xFF414B45),
    surfaceContainer = Color(0xFFF8F0DD),
    surfaceContainerHigh = Color(0xFFF3EBD8),
    surfaceContainerHighest = Color(0xFFEDE5D2),
)

private val Dark = darkColorScheme(
    primary = Lime,
    onPrimary = Ink,
    primaryContainer = Forest,
    onPrimaryContainer = Ivory,
    secondary = Lime,
    onSecondary = Ink,
    secondaryContainer = Color(0xFF1F4A3B),
    onSecondaryContainer = Ivory,
    background = Color(0xFF0B1814),
    onBackground = Ivory,
    surface = Color(0xFF0B1814),
    onSurface = Ivory,
    surfaceVariant = Color(0xFF21332C),
    onSurfaceVariant = Color(0xFFC8D0C8),
    surfaceContainer = Color(0xFF12241E),
    surfaceContainerHigh = Color(0xFF182C25),
    surfaceContainerHighest = Color(0xFF1F352D),
)

@Composable
fun TuckCueTheme(content: @Composable () -> Unit) {
    MaterialExpressiveTheme(colorScheme = if (isSystemInDarkTheme()) Dark else Light, content = content)
}
