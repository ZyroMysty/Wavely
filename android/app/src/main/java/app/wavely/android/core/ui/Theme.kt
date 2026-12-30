package app.wavely.android.core.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import app.wavely.android.core.store.Settings

/** Farben wie in `native/ui/theme.slint` */
@Immutable
data class WavelyColors(
    val dark: Boolean,
    val bg: Color,
    val surface: Color,
    val surface2: Color,
    val hover: Color,
    val border: Color,
    val text: Color,
    val textDim: Color,
    val accent: Color,
) {
    val accentSoft get() = accent.copy(alpha = 0.14f)

    /** Lesbare Schrift auf der Akzentfarbe */
    val onAccent get() = if (accent.luminance() > 0.45f) Color(0xFF16161C) else Color.White
}

private val dark = WavelyColors(
    dark = true,
    bg = Color(0xFF0E0E11), surface = Color(0xFF16161B), surface2 = Color(0xFF1E1E25), hover = Color(0xFF26262F),
    border = Color(0xFF2A2A34), text = Color(0xFFF3F3F6), textDim = Color(0xFF9B9BA8), accent = Color(0xFFFF4F7B),
)
private val light = WavelyColors(
    dark = false,
    bg = Color(0xFFF4F4F7), surface = Color(0xFFFFFFFF), surface2 = Color(0xFFECECF1), hover = Color(0xFFE0E0E8),
    border = Color(0xFFE1E1E8), text = Color(0xFF16161C), textDim = Color(0xFF66667A), accent = Color(0xFFFF4F7B),
)

/** Akzentfarben zur Auswahl (gleiche Reihenfolge wie am PC) */
val accents = listOf("#ff4f7b", "#8b5cf6", "#3b82f6", "#14b8a6", "#22c55e", "#eab308", "#f97316", "#ef4444")

fun parseColor(hex: String): Color? =
    hex.removePrefix("#").takeIf { it.length == 6 }?.toLongOrNull(16)?.let { Color(0xFF000000 or it) }

private val LocalColors = staticCompositionLocalOf { dark }

/** Zugriff in der Oberfläche: `colors.accent` */
val colors: WavelyColors
    @Composable get() = LocalColors.current

@Composable
fun isDark(settings: Settings) = when (settings.theme) {
    "light" -> false
    "system" -> isSystemInDarkTheme()
    else -> true
}

@Composable
fun WavelyTheme(settings: Settings, content: @Composable () -> Unit) {
    val base = if (isDark(settings)) dark else light
    val c = base.copy(accent = parseColor(settings.accent) ?: base.accent)
    val scheme = (if (c.dark) darkColorScheme() else lightColorScheme()).copy(
        primary = c.accent, onPrimary = c.onAccent, primaryContainer = c.accentSoft, onPrimaryContainer = c.text,
        secondary = c.accent, onSecondary = c.onAccent, secondaryContainer = c.accentSoft, onSecondaryContainer = c.text,
        background = c.bg, onBackground = c.text,
        surface = c.bg, onSurface = c.text, surfaceVariant = c.surface2, onSurfaceVariant = c.textDim,
        surfaceContainerLowest = c.bg, surfaceContainerLow = c.surface, surfaceContainer = c.surface,
        surfaceContainerHigh = c.surface2, surfaceContainerHighest = c.hover,
        outline = c.textDim, outlineVariant = c.border,
        inverseSurface = c.hover, inverseOnSurface = c.text, inversePrimary = c.accent,
    )
    CompositionLocalProvider(LocalColors provides c) {
        MaterialTheme(colorScheme = scheme, content = content)
    }
}
