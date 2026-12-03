package ai.shosta.app.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

// Brand: deep indigo (offline, trustworthy) with a teal secondary.
private val IndigoPrimary = Color(0xFF4338CA)
private val IndigoPrimaryDark = Color(0xFFA5B4FC)
private val TealSecondary = Color(0xFF0F766E)
private val TealSecondaryDark = Color(0xFF5EEAD4)

private val LightColors = lightColorScheme(
    primary = IndigoPrimary,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFE0E7FF),
    onPrimaryContainer = Color(0xFF1E1B4B),
    secondary = TealSecondary,
    onSecondary = Color.White,
    error = Color(0xFFB91C1C),
)

private val DarkColors = darkColorScheme(
    primary = IndigoPrimaryDark,
    onPrimary = Color(0xFF1E1B4B),
    primaryContainer = Color(0xFF3730A3),
    onPrimaryContainer = Color(0xFFE0E7FF),
    secondary = TealSecondaryDark,
    onSecondary = Color(0xFF042F2E),
)

/** Status indicator colors (shared by the status strip and sheets). */
object StatusColors {
    val Ready = Color(0xFF16A34A)
    val Downloading = Color(0xFF2563EB)
    val Verifying = Color(0xFF7C3AED)
    val Loading = Color(0xFFD97706)
    val NotInstalled = Color(0xFF6B7280)
    val Error = Color(0xFFDC2626)
}

@Composable
fun ShostaTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        content = content,
    )
}