package net.assaga.hub

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.sp

/** Colors for the View-based app screen (always dark, so every app's page sits in the same frame). */
object Hub {
    const val BG = 0xFF0E0F0C.toInt()
    const val INK = 0xFFEDE8DF.toInt()
    const val MUTED = 0xFF8F8B82.toInt()
    const val LINE = 0xFF26272A.toInt()
    const val LINE_STRONG = 0xFF3A3B3F.toInt()
    const val ACCENT = 0xFFFF7A1A.toInt()
}

/**
 * The hub's look: warm off-black (or paper in light mode), hairlines instead of shadows,
 * one signal-orange accent, and each app's own color only on its mark.
 */
@Immutable
data class HubColors(
    val bg: Color,
    val surface: Color,
    val surfacePressed: Color,
    val line: Color,
    val ink: Color,
    val muted: Color,
    val faint: Color,
    val accent: Color,
    val onAccent: Color,
    val up: Color,
    val down: Color,
)

val DarkHub = HubColors(
    bg = Color(0xFF0E0F0C), surface = Color(0xFF16171A), surfacePressed = Color(0xFF1E2024),
    line = Color(0xFF26272A), ink = Color(0xFFEDE8DF), muted = Color(0xFF8F8B82), faint = Color(0xFF55534E),
    accent = Color(0xFFFF7A1A), onAccent = Color(0xFF140A02), up = Color(0xFF7ED957), down = Color(0xFFFF5A4A),
)

val LightHub = HubColors(
    bg = Color(0xFFF2EEE6), surface = Color(0xFFFBF9F4), surfacePressed = Color(0xFFEFEAE0),
    line = Color(0xFFDDD7CB), ink = Color(0xFF17150F), muted = Color(0xFF6E695F), faint = Color(0xFFA9A397),
    accent = Color(0xFFE8620A), onAccent = Color(0xFFFFFFFF), up = Color(0xFF2F9E44), down = Color(0xFFD9381E),
)

val LocalHub = staticCompositionLocalOf { DarkHub }

object Type {
    val mono = FontFamily.Monospace
    val display = TextStyle(fontSize = 40.sp, lineHeight = 42.sp, fontWeight = FontWeight.Black, letterSpacing = (-1.2).sp)
    val title = TextStyle(fontSize = 17.sp, lineHeight = 21.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = (-0.2).sp)
    val body = TextStyle(fontSize = 13.5.sp, lineHeight = 18.sp, fontWeight = FontWeight.Normal)
    val label = TextStyle(fontSize = 11.sp, lineHeight = 14.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.6.sp, fontFamily = mono)
    val monoSmall = TextStyle(fontSize = 11.sp, lineHeight = 14.sp, fontFamily = mono, fontWeight = FontWeight.Medium)
}

@Composable
fun HubTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val c = if (dark) DarkHub else LightHub
    val scheme = (if (dark) darkColorScheme() else lightColorScheme()).copy(
        primary = c.accent, onPrimary = c.onAccent, background = c.bg, surface = c.surface,
        onSurface = c.ink, onBackground = c.ink, outline = c.line, surfaceContainerLow = c.surface,
        surfaceContainer = c.surface, surfaceContainerHigh = c.surface, onSurfaceVariant = c.muted,
    )
    MaterialTheme(colorScheme = scheme) {
        CompositionLocalProvider(LocalHub provides c, LocalLayoutDirection provides LayoutDirection.Rtl) {
            content()
        }
    }
}
