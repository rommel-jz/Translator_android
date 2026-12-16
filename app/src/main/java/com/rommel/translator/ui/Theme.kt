package com.rommel.translator.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val LightColors = lightColorScheme(
    primary = Color(0xFF5B5BFF),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFE4E3FF),
    onPrimaryContainer = Color(0xFF16145C),
    secondary = Color(0xFF00A8A8),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFD5F7F6),
    onSecondaryContainer = Color(0xFF003737),
    background = Color(0xFFF7F7FC),
    onBackground = Color(0xFF1B1B22),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF1B1B22),
    surfaceVariant = Color(0xFFEDEDF6),
    onSurfaceVariant = Color(0xFF5A5A6E),
    outline = Color(0xFFC9C9DA),
    error = Color(0xFFD93A3A),
    errorContainer = Color(0xFFFFE3E3),
    onErrorContainer = Color(0xFF5C0F0F)
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFFB9B8FF),
    onPrimary = Color(0xFF26238A),
    primaryContainer = Color(0xFF3E3CB8),
    onPrimaryContainer = Color(0xFFE4E3FF),
    secondary = Color(0xFF7FE7E5),
    onSecondary = Color(0xFF003737),
    secondaryContainer = Color(0xFF00504F),
    onSecondaryContainer = Color(0xFFD5F7F6),
    background = Color(0xFF121218),
    onBackground = Color(0xFFE8E8F2),
    surface = Color(0xFF1B1B24),
    onSurface = Color(0xFFE8E8F2),
    surfaceVariant = Color(0xFF282834),
    onSurfaceVariant = Color(0xFFC6C6D8),
    outline = Color(0xFF444456),
    error = Color(0xFFFF8A8A),
    errorContainer = Color(0xFF5C0F0F),
    onErrorContainer = Color(0xFFFFE3E3)
)

@Composable
fun TranslatorTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) DarkColors else LightColors,
        content = content
    )
}
