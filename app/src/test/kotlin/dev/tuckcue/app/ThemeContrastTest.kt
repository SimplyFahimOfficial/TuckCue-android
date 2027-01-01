package dev.tuckcue.app

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import dev.tuckcue.app.ui.Dark
import dev.tuckcue.app.ui.Light
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemeContrastTest {
    private fun contrast(a: Color, b: Color): Float {
        val (high, low) = listOf(a.luminance(), b.luminance()).sortedDescending()
        return (high + 0.05f) / (low + 0.05f)
    }

    @Test
    fun theRolesSetFromThePaletteAreReadable() {
        for (scheme: ColorScheme in listOf(Light, Dark)) {
            listOf(
                scheme.inversePrimary to scheme.inverseSurface,
                scheme.inverseOnSurface to scheme.inverseSurface,
                scheme.onTertiary to scheme.tertiary,
                scheme.onTertiaryContainer to scheme.tertiaryContainer,
                scheme.onSurface to scheme.surfaceContainerLowest,
                scheme.onSurface to scheme.surfaceContainerHighest,
                scheme.onSurfaceVariant to scheme.surfaceContainerHighest,
            ).forEach { (text, behind) -> assertTrue("$text on $behind", contrast(text, behind) >= 4.5f) }
            assertTrue(contrast(scheme.outline, scheme.surface) >= 3f)
        }
    }
}
