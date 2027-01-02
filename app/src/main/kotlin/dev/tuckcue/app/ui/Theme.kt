package dev.tuckcue.app.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.material3.Typography
import androidx.compose.material3.Shapes
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color

private val Forest = Color(0xFF064E3B)
private val Ivory = Color(0xFFFFF7E6)
private val Lime = Color(0xFFC6F66B)
private val Ink = Color(0xFF10231D)

// Lime is used only as a container behind dark text or as an accent on dark surfaces.
internal val Light = lightColorScheme(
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
    surfaceContainerLowest = Color(0xFFFFFCF4),
    surfaceContainerLow = Color(0xFFFCF4E2),
    surfaceContainer = Color(0xFFF8F0DD),
    surfaceContainerHigh = Color(0xFFF3EBD8),
    surfaceContainerHighest = Color(0xFFEDE5D2),
    surfaceDim = Color(0xFFE6DFCC),
    surfaceBright = Ivory,
    inversePrimary = Lime,
    inverseSurface = Color(0xFF22352E),
    inverseOnSurface = Ivory,
    tertiary = Color(0xFF3F5B0A),
    onTertiary = Ivory,
    tertiaryContainer = Color(0xFFE6F9BC),
    onTertiaryContainer = Ink,
    outline = Color(0xFF6B756E),
    outlineVariant = Color(0xFFCDC9B6),
)

internal val Dark = darkColorScheme(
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
    surfaceContainerLowest = Color(0xFF07110E),
    surfaceContainerLow = Color(0xFF0F1F1A),
    surfaceContainer = Color(0xFF12241E),
    surfaceContainerHigh = Color(0xFF182C25),
    surfaceContainerHighest = Color(0xFF1F352D),
    surfaceDim = Color(0xFF0B1814),
    surfaceBright = Color(0xFF2A4138),
    inversePrimary = Forest,
    inverseSurface = Ivory,
    inverseOnSurface = Ink,
    tertiary = Color(0xFFDDF6A8),
    onTertiary = Ink,
    tertiaryContainer = Color(0xFF3B5214),
    onTertiaryContainer = Ivory,
    outline = Color(0xFF8A978F),
    outlineVariant = Color(0xFF3B4C44),
)

/** The spacing scale. Screens use these and nothing in between. */
object Space {
    val xs = 4.dp
    val s = 8.dp
    val m = 16.dp
    val l = 24.dp
    val xl = 32.dp

    /** Content does not stretch past a comfortable reading width on large screens. */
    val contentWidth = 720.dp
}

private val TuckCueShapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

// The platform font, so every script the phone can show is covered. Headings are tightened and weighted.
private val TuckCueType = Typography().let {
    it.copy(
        headlineMedium = it.headlineMedium.copy(fontWeight = FontWeight.SemiBold, letterSpacing = (-0.5).sp),
        headlineSmall = it.headlineSmall.copy(fontWeight = FontWeight.SemiBold, letterSpacing = (-0.25).sp),
        titleLarge = it.titleLarge.copy(fontWeight = FontWeight.SemiBold),
        titleMedium = it.titleMedium.copy(fontWeight = FontWeight.SemiBold),
        titleSmall = it.titleSmall.copy(fontWeight = FontWeight.SemiBold),
        bodyLarge = it.bodyLarge.copy(lineHeight = 26.sp),
    )
}

@Composable
fun TuckCueTheme(content: @Composable () -> Unit) {
    MaterialExpressiveTheme(
        colorScheme = if (isSystemInDarkTheme()) Dark else Light,
        shapes = TuckCueShapes,
        typography = TuckCueType,
        content = content,
    )
}
