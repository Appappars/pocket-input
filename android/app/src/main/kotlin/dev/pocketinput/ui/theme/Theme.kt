package dev.pocketinput.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import dev.pocketinput.data.SettingsState

private val DarkColors = darkColorScheme(
    primary = Color(0xFFF0BD7E),
    onPrimary = Color(0xFF241A10),
    primaryContainer = Color(0xFF453629),
    onPrimaryContainer = Color(0xFFFFD8AC),
    secondary = Color(0xFFD8C2A7),
    onSecondary = Color(0xFF30281F),
    secondaryContainer = Color(0xFF443C31),
    onSecondaryContainer = Color(0xFFF4E1C9),
    tertiary = Color(0xFFEDBB7D),
    onTertiary = Color(0xFF241A10),
    background = Color(0xFF242623),
    onBackground = Color(0xFFFAF5EC),
    surface = Color(0xFF282A27),
    onSurface = Color(0xFFFAF5EC),
    surfaceVariant = Color(0xFF393D36),
    onSurfaceVariant = Color(0xFFC4C2B7),
    surfaceContainerLowest = Color(0xFF1B1D1A),
    surfaceContainerLow = Color(0xFF242623),
    surfaceContainer = Color(0xFF2E312C),
    surfaceContainerHigh = Color(0xFF393D36),
    surfaceContainerHighest = Color(0xFF43483F),
    outline = Color(0xFF989B90),
    outlineVariant = Color(0xFF707568),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF642D23),
    onErrorContainer = Color(0xFFFFDBD0),
)

private val LightColors = lightColorScheme(
    primary = Color(0xFF78501F),
    onPrimary = Color(0xFFFFFAF2),
    primaryContainer = Color(0xFFEBDCCC),
    onPrimaryContainer = Color(0xFF3B260D),
    secondary = Color(0xFF685945),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFEDE0CE),
    onSecondaryContainer = Color(0xFF31291D),
    tertiary = Color(0xFF78501F),
    onTertiary = Color(0xFFFFFAF2),
    background = Color(0xFFF4F0E9),
    onBackground = Color(0xFF24221D),
    surface = Color(0xFFF9F5EE),
    onSurface = Color(0xFF24221D),
    surfaceVariant = Color(0xFFEFE8DE),
    onSurfaceVariant = Color(0xFF524C42),
    surfaceContainerLowest = Color(0xFFE9E4DA),
    surfaceContainerLow = Color(0xFFF4F0E9),
    surfaceContainer = Color(0xFFFFFAF3),
    surfaceContainerHigh = Color(0xFFEFE8DE),
    surfaceContainerHighest = Color(0xFFE6DCCC),
    outline = Color(0xFF7C6F62),
    outlineVariant = Color(0xFF8B8071),
    error = Color(0xFF963A25),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFF8E0D5),
    onErrorContainer = Color(0xFF532218),
)

/** Тело текста чуть крупнее дефолта — читаемость на телефоне, который держат одной рукой. */
private val PocketTypography = Typography().let { base ->
    base.copy(
        headlineSmall = base.headlineSmall.copy(fontWeight = FontWeight.SemiBold),
        titleLarge = base.titleLarge.copy(fontSize = 24.sp, fontWeight = FontWeight.Bold),
        titleMedium = base.titleMedium.copy(fontSize = 18.sp, fontWeight = FontWeight.Medium),
        bodyLarge = base.bodyLarge.copy(fontSize = 17.sp, lineHeight = 24.sp),
        bodyMedium = base.bodyMedium.copy(fontSize = 15.sp, lineHeight = 21.sp),
        bodySmall = base.bodySmall.copy(fontSize = 13.sp, lineHeight = 18.sp),
        labelLarge = base.labelLarge.copy(fontSize = 15.sp, fontWeight = FontWeight.Medium),
        labelMedium = TextStyle(fontSize = 13.sp, fontWeight = FontWeight.Medium),
    )
}

@Composable
fun PocketInputTheme(theme: String = SettingsState.THEME_SYSTEM, content: @Composable () -> Unit) {
    val dark = when (theme) {
        SettingsState.THEME_DARK -> true
        SettingsState.THEME_LIGHT -> false
        else -> isSystemInDarkTheme()
    }
    MaterialTheme(
        colorScheme = if (dark) DarkColors else LightColors,
        typography = PocketTypography,
        content = content,
    )
}
