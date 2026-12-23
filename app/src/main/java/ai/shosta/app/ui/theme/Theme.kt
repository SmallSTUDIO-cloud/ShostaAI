package ai.shosta.app.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

// -----------------------------------------------------------------------
// Shosta brand tokens (build 2.0).
// AMOLED black foundation, restrained electric/royal blue, white/grey text.
// No purple, no teal, no indigo. Brand = Shosta AI.
// -----------------------------------------------------------------------
object ShostaColors {
    // Dark (AMOLED)
    val Black = Color(0xFF050505)
    val Surface1 = Color(0xFF101012)   // base panels / drawer
    val Surface2 = Color(0xFF161618)   // cards
    val Surface3 = Color(0xFF1C1C1F)   // inputs, sheets
    val Outline = Color(0xFF26262A)    // hairlines
    val SelectedRow = Color(0xFF2A2A2E) // drawer selected row (reference-derived)
    val TextPrimary = Color(0xFFF5F5F7)
    val TextSecondary = Color(0xFFA1A1A6)
    val TextDisabled = Color(0xFF5A5A60)

    // Brand blue
    const val BRAND_BLUE = 0xFF2563EB   // primary
    val Primary = Color(0xFF2563EB)
    val PrimaryBright = Color(0xFF60A5FA)
    val PrimaryDeep = Color(0xFF1D4ED8)

    // Light theme
    val LightBg = Color(0xFFF7F7F8)
    val LightSurface = Color(0xFFFFFFFF)
    val LightSurface2 = Color(0xFFEDEDEF)
    val LightOutline = Color(0xFFD9D9DE)
    val LightText = Color(0xFF111113)
    val LightTextSecondary = Color(0xFF55555C)

    // State colors (blue is progress/focus/selection; green/red only semantics)
    val Ready = Color(0xFF22C55E)
    val Downloading = Color(0xFF2563EB)
    val Verifying = Color(0xFF60A5FA)
    val Loading = Color(0xFFD97706)
    val NotInstalled = Color(0xFF71717A)
    val Error = Color(0xFFEF4444)
}

private val DarkColors = darkColorScheme(
    primary = ShostaColors.Primary,
    onPrimary = Color.White,
    primaryContainer = ShostaColors.PrimaryDeep,
    onPrimaryContainer = Color(0xFFDBEAFF),
    secondary = ShostaColors.PrimaryBright,
    onSecondary = Color(0xFF0A1A33),
    secondaryContainer = ShostaColors.Surface3,
    onSecondaryContainer = ShostaColors.TextPrimary,
    background = ShostaColors.Black,
    onBackground = ShostaColors.TextPrimary,
    surface = ShostaColors.Surface1,
    onSurface = ShostaColors.TextPrimary,
    surfaceVariant = ShostaColors.Surface2,
    onSurfaceVariant = ShostaColors.TextSecondary,
    outline = ShostaColors.Outline,
    outlineVariant = ShostaColors.Surface3,
    error = ShostaColors.Error,
    onError = Color.White,
)

private val LightColors = lightColorScheme(
    primary = ShostaColors.Primary,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFDBEAFE),
    onPrimaryContainer = Color(0xFF0A1A33),
    secondary = ShostaColors.PrimaryDeep,
    onSecondary = Color.White,
    secondaryContainer = ShostaColors.LightSurface2,
    onSecondaryContainer = ShostaColors.LightText,
    background = ShostaColors.LightBg,
    onBackground = ShostaColors.LightText,
    surface = ShostaColors.LightSurface,
    onSurface = ShostaColors.LightText,
    surfaceVariant = ShostaColors.LightSurface2,
    onSurfaceVariant = ShostaColors.LightTextSecondary,
    outline = ShostaColors.LightOutline,
    outlineVariant = ShostaColors.LightSurface2,
    error = Color(0xFFDC2626),
    onError = Color.White,
)

/** Status indicator colors (shared by status strip, drawer card, sheets). */
object StatusColors {
    val Ready = ShostaColors.Ready
    val Downloading = ShostaColors.Downloading
    val Verifying = ShostaColors.Verifying
    val Loading = ShostaColors.Loading
    val NotInstalled = ShostaColors.NotInstalled
    val Error = ShostaColors.Error
}

/** Theme selection persisted in shosta_settings: system | dark | light. */
enum class ShostaThemeMode { SYSTEM, DARK, LIGHT }

fun themeModeFromPref(value: String?): ShostaThemeMode = when (value?.lowercase()) {
    "dark" -> ShostaThemeMode.DARK
    "light" -> ShostaThemeMode.LIGHT
    else -> ShostaThemeMode.SYSTEM
}

@Composable
fun ShostaTheme(
    mode: ShostaThemeMode = ShostaThemeMode.SYSTEM,
    content: @Composable () -> Unit,
) {
    val dark = when (mode) {
        ShostaThemeMode.DARK -> true
        ShostaThemeMode.LIGHT -> false
        ShostaThemeMode.SYSTEM -> isSystemInDarkTheme()
    }
    MaterialTheme(
        colorScheme = if (dark) DarkColors else LightColors,
        content = content,
    )
}
