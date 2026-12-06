package com.comicbox.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable

private val ComicColors = darkColorScheme(
    primary = Accent,
    onPrimary = Background,
    background = Background,
    onBackground = TextPrimary,
    surface = Surface,
    onSurface = TextPrimary,
    onSurfaceVariant = TextSecondary
)

@Composable
fun ComicBoxTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = ComicColors, typography = ComicTypography, content = content)
}
